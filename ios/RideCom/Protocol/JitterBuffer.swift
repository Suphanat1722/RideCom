import Foundation

enum JitterPreset: String, CaseIterable, Identifiable {
    case ultraLow = "Ultra-Low (20ms)"
    case balanced = "Balanced (40ms)"
    case stable = "Stable (80ms)"
    case auto = "Auto Ride (60–200ms)"

    var id: String { rawValue }

    var targetFrames: Int {
        switch self {
        case .ultraLow: return 1
        case .balanced: return 2
        case .stable: return 4
        case .auto: return 3
        }
    }

    var isAdaptive: Bool { self == .auto }
}

enum PopResult {
    case frame(Data, UInt8)
    case fecRecovery(Data)
    case missing
    case buffering
}

final class JitterBuffer {
    private struct Slot {
        let seq: Int
        let payload: Data
        let flags: UInt8
    }

    private static let musicTargetFrames = 12

    private let lock = NSLock()
    private let isMusicStream: Bool
    private let capacity: Int
    private var slots: [Slot?]

    private var preset: JitterPreset
    private var currentTargetFrames: Int
    private var initialized = false
    private var buffering = true
    private var nextReadSeq = 0
    private var highestSeenSeq = 0
    private var stableReads = 0
    private var consecutiveMissing = 0
    private var pendingLost = 0
    private var bufferingWaitPops = 0

    private(set) var totalExpected: Int64 = 0
    private(set) var totalLost: Int64 = 0

    init(preset: JitterPreset = .auto, isMusicStream: Bool = false) {
        self.preset = preset
        self.isMusicStream = isMusicStream
        let cap = isMusicStream ? 64 : 32
        self.capacity = cap
        self.slots = Array(repeating: nil, count: cap)
        self.currentTargetFrames = isMusicStream ? Self.musicTargetFrames : preset.targetFrames
    }

    func setPreset(_ newPreset: JitterPreset) {
        lock.lock()
        defer { lock.unlock() }
        preset = newPreset
        currentTargetFrames = isMusicStream ? Self.musicTargetFrames : newPreset.targetFrames
    }

    func reset() {
        lock.lock()
        defer { lock.unlock() }
        rearmUnlocked()
        totalExpected = 0
        totalLost = 0
    }

    func currentBufferMs() -> Int {
        lock.lock()
        defer { lock.unlock() }
        return currentTargetFrames * RideComProtocol.frameMs
    }

    func packetLossPercent() -> Float {
        lock.lock()
        defer { lock.unlock() }
        guard totalExpected > 0 else { return 0 }
        return (Float(totalLost) / Float(totalExpected)) * 100.0
    }

    func push(seq: UInt16, payload: Data, flags: UInt8) {
        lock.lock()
        defer { lock.unlock() }

        let normSeq = Int(seq) & 0xFFFF
        if !initialized {
            initialized = true
            buffering = true
            nextReadSeq = normSeq
            highestSeenSeq = normSeq
            consecutiveMissing = 0
            pendingLost = 0
            bufferingWaitPops = 0
        } else {
            if let existing = slots[normSeq % capacity], existing.seq == normSeq {
                return
            }
            let diffFromRead = seqDiff(normSeq, nextReadSeq)
            let resyncLimit = isMusicStream ? 52 : 28
            if diffFromRead < -resyncLimit || diffFromRead > resyncLimit {
                slots = Array(repeating: nil, count: capacity)
                nextReadSeq = normSeq
                highestSeenSeq = normSeq
                buffering = true
                consecutiveMissing = 0
                pendingLost = 0
                bufferingWaitPops = 0
            } else if diffFromRead < 0 {
                // Late packet already played past nextReadSeq
                return
            } else if pendingLost > 0 {
                if diffFromRead == 0 {
                    let tailGap = pendingLost
                    pendingLost = 0
                    consecutiveMissing = 0
                    stableReads = 0
                    if preset.isAdaptive && !isMusicStream && currentTargetFrames < 10 {
                        currentTargetFrames = min(currentTargetFrames + min(tailGap, 2), 10)
                    }
                } else {
                    let advance = min(diffFromRead, pendingLost)
                    nextReadSeq = (nextReadSeq + advance) & 0xFFFF
                    commitPendingLossUnlocked(advance)
                    consecutiveMissing = 0
                }
            }
            if seqDiff(normSeq, highestSeenSeq) > 0 {
                highestSeenSeq = normSeq
            }
        }
        slots[normSeq % capacity] = Slot(seq: normSeq, payload: payload, flags: flags)
    }

    func pop() -> PopResult {
        lock.lock()
        defer { lock.unlock() }

        guard initialized else { return .buffering }

        let bufferedDepth = seqDiff(highestSeenSeq, nextReadSeq) + 1
        if buffering {
            let hasEndMarker = hasTalkspurtEndQueuedUnlocked(depth: bufferedDepth)
            if bufferedDepth >= currentTargetFrames || hasEndMarker {
                buffering = false
                consecutiveMissing = 0
                pendingLost = 0
                bufferingWaitPops = 0
            } else {
                bufferingWaitPops += 1
                let maxWaitPops = isMusicStream ? 36 : 10
                if bufferingWaitPops >= maxWaitPops {
                    rearmUnlocked()
                }
                return .buffering
            }
        }

        let maxAllowedDepth = isMusicStream ? 28 : min(max(currentTargetFrames + 16, 24), 28)
        if bufferedDepth > maxAllowedDepth {
            slots[nextReadSeq % capacity] = nil
            nextReadSeq = (nextReadSeq + 1) & 0xFFFF
        }

        let idx = nextReadSeq % capacity
        if let slot = slots[idx], slot.seq == nextReadSeq {
            slots[idx] = nil
            nextReadSeq = (nextReadSeq + 1) & 0xFFFF
            if pendingLost > 0 {
                pendingLost = 0
            }
            consecutiveMissing = 0
            totalExpected += 1
            if preset.isAdaptive && !isMusicStream {
                stableReads += 1
                if stableReads >= 750 && currentTargetFrames > 3 {
                    currentTargetFrames -= 1
                    stableReads = 0
                }
            }
            let isEndOfTalkspurt = (slot.flags & RideComProtocol.flagTalkspurtEnd) != 0
            if isEndOfTalkspurt && seqDiff(highestSeenSeq, nextReadSeq) < 0 {
                rearmUnlocked()
            }
            return .frame(slot.payload, slot.flags)
        }

        let newerPacketsQueued = seqDiff(highestSeenSeq, nextReadSeq) > 0
        consecutiveMissing += 1
        if !newerPacketsQueued {
            let rearmMissingLimit = isMusicStream ? 25 : 18
            if consecutiveMissing >= rearmMissingLimit {
                rearmUnlocked()
                return .buffering
            }
            pendingLost += 1
            return .missing
        }

        if pendingLost > 0 {
            commitPendingLossUnlocked()
        }
        totalExpected += 1
        totalLost += 1
        stableReads = 0
        if preset.isAdaptive && !isMusicStream && currentTargetFrames < 10 {
            currentTargetFrames += 1
        }

        let peekSeq = (nextReadSeq + 1) & 0xFFFF
        let nextSlot = slots[peekSeq % capacity]
        nextReadSeq = peekSeq

        if !isMusicStream, let next = nextSlot, next.seq == peekSeq {
            return .fecRecovery(next.payload)
        }
        return .missing
    }

    private func commitPendingLossUnlocked(_ lostBurst: Int? = nil) {
        let count = lostBurst ?? pendingLost
        guard count > 0 else {
            pendingLost = 0
            return
        }
        totalExpected += Int64(count)
        totalLost += Int64(count)
        pendingLost = 0
        stableReads = 0
        if preset.isAdaptive && !isMusicStream && currentTargetFrames < 10 {
            let step = count >= 3 ? 2 : 1
            currentTargetFrames = min(currentTargetFrames + step, 10)
        }
    }

    private func hasTalkspurtEndQueuedUnlocked(depth: Int) -> Bool {
        guard depth > 0 else { return false }
        let scan = min(depth, capacity)
        for i in 0..<scan {
            let sSeq = (nextReadSeq + i) & 0xFFFF
            if let s = slots[sSeq % capacity], s.seq == sSeq,
               (s.flags & RideComProtocol.flagTalkspurtEnd) != 0 {
                return true
            }
        }
        return false
    }

    private func rearmUnlocked() {
        slots = Array(repeating: nil, count: capacity)
        initialized = false
        buffering = true
        consecutiveMissing = 0
        pendingLost = 0
        bufferingWaitPops = 0
    }

    private func seqDiff(_ a: Int, _ b: Int) -> Int {
        var diff = (a & 0xFFFF) - (b & 0xFFFF)
        if diff > 32768 { diff -= 65536 }
        if diff < -32768 { diff += 65536 }
        return diff
    }
}
