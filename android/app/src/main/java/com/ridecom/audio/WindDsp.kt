package com.ridecom.audio

enum class WindMode(val code: Int, val label: String, val shortLabel: String) {
    OFF(0, "Off (City / Raw)", "Off"),
    CRUISE(1, "Cruise (~60 km/h)", "Cruise 60"),
    HIGHWAY(2, "Highway (100+ km/h)", "Highway 100+");

    companion object {
        fun fromCode(code: Int): WindMode = entries.firstOrNull { it.code == code } ?: CRUISE
    }
}

/**
 * Kotlin wrapper around native C++ MotorcycleWindDsp (compiled with -O3 NEON inside libridecom_opus.so).
 * Runs 4th-order Butterworth HPF + 256-pt STFT Wiener wind suppressor + adaptive noise floor tracker
 * in ~0.15ms per 20ms frame.
 */
class WindDsp(initialMode: WindMode = WindMode.CRUISE) {
    private val lock = Any()
    private var handle: Long = nativeCreate(initialMode.code)
    private val statsBuf = FloatArray(3)

    @Volatile var lastFilteredDb: Float = -90f
        private set
    @Volatile var lastNoiseFloorDb: Float = -52f
        private set
    @Volatile var lastSpeechConfidence: Float = 0f
        private set

    fun setMode(mode: WindMode) {
        synchronized(lock) {
            if (handle != 0L) {
                nativeSetMode(handle, mode.code)
            }
        }
    }

    fun processInPlace(pcm: ShortArray) {
        synchronized(lock) {
            if (handle == 0L) return
            nativeProcess(handle, pcm, statsBuf)
            lastFilteredDb = statsBuf[0]
            lastNoiseFloorDb = statsBuf[1]
            lastSpeechConfidence = statsBuf[2]
        }
    }

    fun release() {
        synchronized(lock) {
            if (handle != 0L) {
                nativeDestroy(handle)
                handle = 0L
            }
        }
    }

    private external fun nativeCreate(mode: Int): Long
    private external fun nativeDestroy(handle: Long)
    private external fun nativeSetMode(handle: Long, mode: Int)
    private external fun nativeProcess(handle: Long, pcm: ShortArray, statsOut: FloatArray)

    companion object {
        init {
            System.loadLibrary("ridecom_opus")
        }
    }
}
