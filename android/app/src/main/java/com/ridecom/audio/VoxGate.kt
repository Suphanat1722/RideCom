package com.ridecom.audio

/**
 * Dual-mode VOX gate:
 *  - Slider at <= -68 dB: Always-Open Mic mode (continuous transmission while WindDsp filters wind).
 *  - WindMode.OFF: uses manual thresholdDb directly.
 *  - WindMode.CRUISE / HIGHWAY: uses Adaptive SNR VOX with a protective -40 dB default ceiling
 *    so direct fan wind or 100+ km/h highway wind can NEVER lock out human speech.
 */
class VoxGate(
    @Volatile var thresholdDb: Float = -54f,
    @Volatile var hangoverMs: Long = 600L
) {
    @Volatile
    var lastLevelDb: Float = -90f
        private set

    @Volatile
    var lastNoiseFloorDb: Float = -58f
        private set

    private var lastOpenTimeMs: Long = 0L

    fun isAlwaysOpen(): Boolean = thresholdDb <= -68f

    fun effectiveThresholdDb(windMode: WindMode, noiseFloorDb: Float = lastNoiseFloorDb): Float {
        if (thresholdDb <= -68f) return -90f
        return when (windMode) {
            WindMode.OFF -> thresholdDb
            WindMode.CRUISE, WindMode.HIGHWAY -> {
                val normalized = ((thresholdDb + 70f) / 60f).coerceIn(0f, 1f)
                val requiredSnrDb = 1.0f + normalized * 5.0f
                // Default -54dB => ceiling is -40.3dB, guaranteeing normal voice (-35..-12dB) ALWAYS opens!
                val ceilingDb = -44.0f + normalized * 14.0f
                val clampedFloor = noiseFloorDb.coerceIn(-72f, -40f)
                (clampedFloor + requiredSnrDb).coerceIn(-64f, ceilingDb)
            }
        }
    }

    fun processWithDsp(
        filteredDb: Float,
        noiseFloorDb: Float,
        windMode: WindMode,
        nowMs: Long = System.currentTimeMillis()
    ): Boolean {
        lastLevelDb = filteredDb
        lastNoiseFloorDb = noiseFloorDb

        if (thresholdDb <= -68f) {
            lastOpenTimeMs = nowMs
            return true
        }

        val activeThreshold = effectiveThresholdDb(windMode, noiseFloorDb)
        val triggered = filteredDb >= activeThreshold

        return if (triggered) {
            lastOpenTimeMs = nowMs
            true
        } else {
            (nowMs - lastOpenTimeMs) <= hangoverMs
        }
    }
}
