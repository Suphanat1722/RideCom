package com.ridecom.protocol

enum class JitterPreset(val label: String, val targetFrames: Int, val adaptive: Boolean) {
    ULTRA_LOW("Ultra-Low (20ms)", 1, false),
    BALANCED("Balanced (40ms)", 2, false),
    STABLE("Stable (80ms)", 4, false),
    AUTO("Auto Ride (60–200ms)", 3, true)
}

sealed class PopResult {
    data class Frame(val payload: ByteArray, val flags: Int) : PopResult()
    data class FecRecovery(val nextPayload: ByteArray) : PopResult()
    data object Missing : PopResult()
    data object Buffering : PopResult()
}

/**
 * Thread-safe, uint16 wrap-around-safe ring jitter buffer for 20ms Opus frames.
 * Distinguishes real mid-stream packet loss from end-of-talkspurt (VOX silence) so pause gaps
 * never inflate packet-loss telemetry or push the adaptive buffer to maximum latency.
 */
class JitterBuffer(
    preset: JitterPreset = JitterPreset.BALANCED,
    private val isMusicStream: Boolean = false
) {
    private val capacity = if (isMusicStream) 64 else 32
    private val slots = arrayOfNulls<Slot>(capacity)

    private var preset: JitterPreset = preset
    private var currentTargetFrames: Int = if (isMusicStream) MUSIC_TARGET_FRAMES else preset.targetFrames
    private var initialized = false
    private var buffering = true
    private var nextReadSeq = 0
    private var highestSeenSeq = 0
    private var stableReads = 0
    private var consecutiveMissing = 0
    private var pendingLost = 0
    private var bufferingWaitPops = 0

    var totalExpected: Long = 0L
        private set
    var totalLost: Long = 0L
        private set

    private data class Slot(val seq: Int, val payload: ByteArray, val flags: Int)

    @Synchronized
    fun setPreset(newPreset: JitterPreset) {
        preset = newPreset
        currentTargetFrames = if (isMusicStream) MUSIC_TARGET_FRAMES else newPreset.targetFrames
    }

    @Synchronized
    fun reset() {
        slots.fill(null)
        initialized = false
        buffering = true
        nextReadSeq = 0
        highestSeenSeq = 0
        stableReads = 0
        consecutiveMissing = 0
        pendingLost = 0
        bufferingWaitPops = 0
        totalExpected = 0L
        totalLost = 0L
    }

    @Synchronized
    fun currentBufferMs(): Int = currentTargetFrames * RideComProtocol.FRAME_MS

    @Synchronized
    fun packetLossPercent(): Float {
        if (totalExpected <= 0L) return 0f
        return (totalLost.toFloat() / totalExpected.toFloat()) * 100f
    }

    @Synchronized
    fun push(seq: Int, payload: ByteArray, flags: Int) {
        val normSeq = seq and 0xFFFF
        if (!initialized) {
            initialized = true
            buffering = true
            nextReadSeq = normSeq
            highestSeenSeq = normSeq
            consecutiveMissing = 0
            pendingLost = 0
            bufferingWaitPops = 0
        } else {
            val existing = slots[normSeq % capacity]
            if (existing != null && existing.seq == normSeq) {
                // Already received this frame (e.g. via piggyback redundancy)
                return
            }
            val diffFromRead = seqDiff(normSeq, nextReadSeq)
            val resyncLimit = if (isMusicStream) 52 else 28
            if (diffFromRead < -resyncLimit || diffFromRead > resyncLimit) {
                slots.fill(null)
                nextReadSeq = normSeq
                highestSeenSeq = normSeq
                buffering = true
                consecutiveMissing = 0
                pendingLost = 0
                bufferingWaitPops = 0
            } else if (diffFromRead < 0) {
                // Late packet already played/skipped past nextReadSeq
                return
            } else if (pendingLost > 0) {
                if (diffFromRead == 0) {
                    // Delayed burst arrived right at the awaited sequence: 0 frames actually lost,
                    // just grow adaptive burst cushion cleanly.
                    val tailGap = pendingLost
                    pendingLost = 0
                    consecutiveMissing = 0
                    stableReads = 0
                    if (preset.adaptive && !isMusicStream && currentTargetFrames < 10) {
                        currentTargetFrames = (currentTargetFrames + tailGap.coerceAtMost(2)).coerceAtMost(10)
                    }
                } else {
                    // Genuine loss before the new burst while tail-stalled: advance up to diffFromRead
                    val advance = minOf(diffFromRead, pendingLost)
                    nextReadSeq = (nextReadSeq + advance) and 0xFFFF
                    commitPendingLoss(advance)
                    consecutiveMissing = 0
                }
            }
            if (seqDiff(normSeq, highestSeenSeq) > 0) {
                highestSeenSeq = normSeq
            }
        }
        slots[normSeq % capacity] = Slot(normSeq, payload, flags)
    }

    @Synchronized
    fun pop(): PopResult {
        if (!initialized) return PopResult.Buffering

        val bufferedDepth = seqDiff(highestSeenSeq, nextReadSeq) + 1
        if (buffering) {
            val hasEndMarker = hasTalkspurtEndQueued(bufferedDepth)
            if (bufferedDepth >= currentTargetFrames || hasEndMarker) {
                buffering = false
                consecutiveMissing = 0
                pendingLost = 0
                bufferingWaitPops = 0
            } else {
                bufferingWaitPops++
                val maxWaitPops = if (isMusicStream) 36 else 10
                if (bufferingWaitPops >= maxWaitPops) {
                    rearmForNextTalkspurt()
                }
                return PopResult.Buffering
            }
        }

        // Gentle catch-up: allow full iOS 256ms tap burst headroom before trimming oldest queued frame
        val maxAllowedDepth = if (isMusicStream) 28 else maxOf(currentTargetFrames + 16, 24).coerceAtMost(28)
        if (bufferedDepth > maxAllowedDepth) {
            slots[nextReadSeq % capacity] = null
            nextReadSeq = (nextReadSeq + 1) and 0xFFFF
        }

        val idx = nextReadSeq % capacity
        val slot = slots[idx]
        if (slot != null && slot.seq == nextReadSeq) {
            slots[idx] = null
            nextReadSeq = (nextReadSeq + 1) and 0xFFFF
            if (pendingLost > 0) {
                pendingLost = 0
            }
            consecutiveMissing = 0
            totalExpected++
            if (preset.adaptive && !isMusicStream) {
                stableReads++
                // Shrink slowly after 15.0s (750 frames) of 0-loss stability so bursty iOS tap cushions stay intact
                if (stableReads >= 750 && currentTargetFrames > 3) {
                    currentTargetFrames--
                    stableReads = 0
                }
            }
            val isEndOfTalkspurt = (slot.flags and RideComProtocol.FLAG_TALKSPURT_END) != 0
            if (isEndOfTalkspurt && seqDiff(highestSeenSeq, nextReadSeq) < 0) {
                rearmForNextTalkspurt()
            }
            return PopResult.Frame(slot.payload, slot.flags)
        }

        val newerPacketsQueued = seqDiff(highestSeenSeq, nextReadSeq) > 0
        consecutiveMissing++
        if (!newerPacketsQueued) {
            // Tail stall: hold 360ms (18 frames) above iOS 256ms HFP tap cadence and KEEP nextReadSeq
            // pinned so the next arriving burst never has its leading frames discarded as "late".
            val rearmMissingLimit = if (isMusicStream) 25 else 18
            if (consecutiveMissing >= rearmMissingLimit) {
                rearmForNextTalkspurt()
                return PopResult.Buffering
            }
            pendingLost++
            return PopResult.Missing
        }

        // Newer packets are already in the buffer ahead of nextReadSeq -> confirmed mid-stream loss
        if (pendingLost > 0) {
            commitPendingLoss()
        }
        totalExpected++
        totalLost++
        stableReads = 0
        if (preset.adaptive && !isMusicStream && currentTargetFrames < 10) {
            currentTargetFrames++
        }

        val peekSeq = (nextReadSeq + 1) and 0xFFFF
        val nextSlot = slots[peekSeq % capacity]
        nextReadSeq = peekSeq

        return if (!isMusicStream && nextSlot != null && nextSlot.seq == peekSeq) {
            PopResult.FecRecovery(nextSlot.payload)
        } else {
            PopResult.Missing
        }
    }

    private fun commitPendingLoss(lostBurst: Int = pendingLost) {
        if (lostBurst <= 0) {
            pendingLost = 0
            return
        }
        totalExpected += lostBurst
        totalLost += lostBurst
        pendingLost = 0
        stableReads = 0
        if (preset.adaptive && !isMusicStream && currentTargetFrames < 10) {
            val step = if (lostBurst >= 3) 2 else 1
            currentTargetFrames = (currentTargetFrames + step).coerceAtMost(10)
        }
    }

    private fun hasTalkspurtEndQueued(depth: Int): Boolean {
        if (depth <= 0) return false
        val scan = depth.coerceAtMost(capacity)
        for (i in 0 until scan) {
            val sSeq = (nextReadSeq + i) and 0xFFFF
            val s = slots[sSeq % capacity]
            if (s != null && s.seq == sSeq && (s.flags and RideComProtocol.FLAG_TALKSPURT_END) != 0) {
                return true
            }
        }
        return false
    }

    private fun rearmForNextTalkspurt() {
        slots.fill(null)
        initialized = false
        buffering = true
        consecutiveMissing = 0
        pendingLost = 0
        bufferingWaitPops = 0
    }

    private fun seqDiff(a: Int, b: Int): Int {
        var diff = (a and 0xFFFF) - (b and 0xFFFF)
        if (diff > 32768) diff -= 65536
        if (diff < -32768) diff += 65536
        return diff
    }

    companion object {
        const val MUSIC_TARGET_FRAMES = 12
    }
}
