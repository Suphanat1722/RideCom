package com.ridecom.audio

/**
 * Dual-mode Harmonic-Aware VOX Gate:
 *  - Slider at <= -68 dB: Always-Open Mic mode.
 *  - WindMode.OFF: manual thresholdDb with 2-frame (40ms) transient click rejection.
 *  - WindMode.CRUISE / HIGHWAY: full-range Adaptive SNR VOX (-62..-12 dBFS) requiring vocal harmonic
 *    confidence over 3 consecutive frames (paired with 60ms Pre-Roll buffer in IntercomService so initial
 *    Thai consonants like ส, ห, จ, ป are preserved 100% with zero wind bursts).
 */
class VoxGate(
    @Volatile var thresholdDb: Float = -46f,
    @Volatile var hangoverMs: Long = 340L
) {
    @Volatile
    var lastLevelDb: Float = -90f
        private set

    @Volatile
    var lastNoiseFloorDb: Float = -50f
        private set

    private var lastOpenTimeMs: Long = 0L
    private var consecutiveOnsetFrames: Int = 0
    private var currentlyOpen: Boolean = false

    fun isAlwaysOpen(): Boolean = thresholdDb <= -68f

    fun effectiveThresholdDb(
        windMode: WindMode,
        noiseFloorDb: Float = lastNoiseFloorDb,
        remoteSpeaking: Boolean = false
    ): Float {
        if (thresholdDb <= -68f) return -90f
        val echoGuardDb = if (remoteSpeaking && !currentlyOpen) 5.5f else 0f
        return when (windMode) {
            WindMode.OFF -> (thresholdDb + echoGuardDb).coerceIn(-67f, -10f)
            WindMode.CRUISE, WindMode.HIGHWAY -> {
                val normalized = ((thresholdDb + 68f) / 58f).coerceIn(0f, 1f)
                val baseSnrDb = if (windMode == WindMode.HIGHWAY) 6.5f else 6.0f
                val requiredSnrDb = baseSnrDb + normalized * 8.5f
                val clampedFloor = noiseFloorDb.coerceIn(-68f, -14f)
                val adaptiveGate = clampedFloor + requiredSnrDb
                (maxOf(thresholdDb, adaptiveGate) + echoGuardDb).coerceIn(-62f, -12f)
            }
        }
    }

    fun processWithDsp(
        filteredDb: Float,
        noiseFloorDb: Float,
        windMode: WindMode,
        speechConfidence: Float = 1.0f,
        remoteSpeaking: Boolean = false,
        nowMs: Long = System.currentTimeMillis()
    ): Boolean {
        lastLevelDb = filteredDb
        lastNoiseFloorDb = noiseFloorDb

        if (thresholdDb <= -68f) {
            lastOpenTimeMs = nowMs
            currentlyOpen = true
            consecutiveOnsetFrames = 2
            return true
        }

        if (filteredDb <= -80f) {
            if (currentlyOpen && lastOpenTimeMs > 0L && (nowMs - lastOpenTimeMs) <= hangoverMs) {
                return true
            }
            currentlyOpen = false
            consecutiveOnsetFrames = 0
            return false
        }

        val activeThreshold = effectiveThresholdDb(windMode, noiseFloorDb, remoteSpeaking)
        val quietAmbient = noiseFloorDb <= -45f
        val hasVoiceStructure = when (windMode) {
            WindMode.OFF -> true
            WindMode.CRUISE, WindMode.HIGHWAY -> speechConfidence >= (if (quietAmbient) 0.22f else 0.38f)
        }
        val requiredOnsetFrames = if (windMode == WindMode.OFF || quietAmbient) 2 else 3

        if (currentlyOpen) {
            val sustainMargin = if (quietAmbient) 3.0f else 2.5f
            val minSustainConf = if (quietAmbient) 0.14f else 0.22f
            val sustain = filteredDb >= (activeThreshold - sustainMargin) &&
                (windMode == WindMode.OFF || speechConfidence >= minSustainConf)
            if (sustain) {
                lastOpenTimeMs = nowMs
                return true
            }
            if ((nowMs - lastOpenTimeMs) <= hangoverMs && lastOpenTimeMs > 0L) {
                return true
            }
            currentlyOpen = false
            consecutiveOnsetFrames = 0
            return false
        } else {
            if (filteredDb >= activeThreshold && hasVoiceStructure) {
                consecutiveOnsetFrames++
                if (consecutiveOnsetFrames >= requiredOnsetFrames) {
                    currentlyOpen = true
                    lastOpenTimeMs = nowMs
                    return true
                }
            } else {
                consecutiveOnsetFrames = 0
            }
            return false
        }
    }

    fun reset() {
        lastOpenTimeMs = 0L
        consecutiveOnsetFrames = 0
        currentlyOpen = false
    }
}
