package com.ridecom.audio

import android.annotation.SuppressLint
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioPlaybackCaptureConfiguration
import android.media.AudioRecord
import android.media.projection.MediaProjection
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.Process
import android.os.SystemClock
import androidx.annotation.RequiresApi
import com.ridecom.protocol.RideComProtocol
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Captures playback audio from other Android apps (Spotify, YouTube, Chrome, TikTok, etc.)
 * via Android 10+ AudioPlaybackCapture (MediaProjection).
 *
 * Captures at the hardware mixer's native 48,000 Hz Stereo PCM_16BIT (avoiding Samsung AudioFlinger
 * r_submix 16kHz FAST-mixer float corruption on Spotify AAudio!) and downconverts in-process via a
 * clean 3:1 anti-aliasing decimator to 16,000 Hz Mono.
 */
class SystemAudioSharer {
    private val mainHandler = Handler(Looper.getMainLooper())
    private val running = AtomicBoolean(false)

    // 16kHz mono output ring buffer: 6400 samples = 400ms capacity
    private val ringLock = Any()
    private val ring = ShortArray(6400)
    private var readPos = 0
    private var writePos = 0
    private var available = 0
    private var prebuffering = true
    private var consecutiveUnderruns = 0
    private var consecutiveSilentFrames = 0
    private var lastSample: Short = 0

    // 2nd-order Butterworth anti-aliasing Biquad LPF (fc=7.3kHz @ 48kHz) + 16kHz High-Shelf Air Enhancer
    private var bqZ1: Float = 0f
    private var bqZ2: Float = 0f
    private var prev16kSample: Float = 0f

    private var mediaProjection: MediaProjection? = null
    private var projectionCallback: MediaProjection.Callback? = null
    private var audioRecord: AudioRecord? = null
    private var captureThread: Thread? = null

    @Volatile var isSharing: Boolean = false
        private set
    @Volatile var isReceivingAudio: Boolean = false
        private set
    @Volatile var volume: Float = 0.85f

    private var currentDuckGain: Float = 1.0f
    private var lastSpeechMs: Long = 0L
    @Volatile private var lastActiveSignalMs: Long = 0L

    private data class CaptureSpec(
        val record: AudioRecord,
        val sampleRate: Int,
        val channels: Int
    )

    @RequiresApi(Build.VERSION_CODES.Q)
    @SuppressLint("MissingPermission")
    fun start(projection: MediaProjection, onProjectionStopped: (() -> Unit)? = null): Boolean {
        stop()

        return try {
            val cb = object : MediaProjection.Callback() {
                override fun onStop() {
                    if (isSharing) {
                        stop()
                        onProjectionStopped?.invoke()
                    }
                }
            }
            projection.registerCallback(cb, mainHandler)
            projectionCallback = cb

            val config = AudioPlaybackCaptureConfiguration.Builder(projection)
                .addMatchingUsage(AudioAttributes.USAGE_MEDIA)
                .addMatchingUsage(AudioAttributes.USAGE_GAME)
                .addMatchingUsage(AudioAttributes.USAGE_UNKNOWN)
                .build()

            val spec = createBestCaptureRecord(config)
            if (spec == null) {
                try { projection.unregisterCallback(cb) } catch (_: Throwable) {}
                projectionCallback = null
                projection.stop()
                return false
            }

            synchronized(ringLock) {
                readPos = 0
                writePos = 0
                available = 0
                prebuffering = true
                consecutiveUnderruns = 0
                consecutiveSilentFrames = 0
                lastSample = 0
                bqZ1 = 0f
                bqZ2 = 0f
                prev16kSample = 0f
            }

            mediaProjection = projection
            audioRecord = spec.record
            running.set(true)
            isSharing = true
            isReceivingAudio = false
            currentDuckGain = 1.0f
            lastSpeechMs = 0L
            lastActiveSignalMs = 0L

            spec.record.startRecording()

            captureThread = Thread({
                Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO)
                val decimation = (spec.sampleRate / RideComProtocol.SAMPLE_RATE).coerceAtLeast(1)
                val inFramesPer10Ms = (spec.sampleRate / 100) // e.g. 480 frames @ 48kHz, 160 @ 16kHz
                val rawChunk = ShortArray(inFramesPer10Ms * spec.channels)
                val downmixed = ShortArray(RideComProtocol.FRAME_SAMPLES / 2) // 160 samples (10ms @ 16kHz)
                var consecutiveErrors = 0

                while (running.get()) {
                    val readShorts = try {
                        spec.record.read(rawChunk, 0, rawChunk.size, AudioRecord.READ_BLOCKING)
                    } catch (_: Throwable) {
                        -1
                    }
                    if (readShorts > 0) {
                        consecutiveErrors = 0
                        val outCount = downconvertTo16kMono(
                            raw = rawChunk,
                            readShorts = readShorts,
                            channels = spec.channels,
                            decimation = decimation,
                            out16k = downmixed
                        )
                        if (outCount > 0) {
                            writeRing(downmixed, outCount)
                        }
                    } else {
                        consecutiveErrors++
                        if (consecutiveErrors > 40) break
                        try { Thread.sleep(10L) } catch (_: InterruptedException) { break }
                    }
                }
            }, "RideCom-SystemAudioCapture").apply { start() }

            true
        } catch (_: Throwable) {
            stop()
            false
        }
    }

    @RequiresApi(Build.VERSION_CODES.Q)
    @SuppressLint("MissingPermission")
    private fun createBestCaptureRecord(config: AudioPlaybackCaptureConfiguration): CaptureSpec? {
        // Prefer 48,000 Hz Stereo PCM_16BIT first to match Android/Samsung native AudioOut_1D (AAudio)
        // and AudioOut_D mixer threads 1:1 without triggering r_submix resampling corruption.
        val candidates = listOf(
            48000 to AudioFormat.CHANNEL_IN_STEREO,
            48000 to AudioFormat.CHANNEL_IN_MONO,
            16000 to AudioFormat.CHANNEL_IN_MONO
        )
        for ((rate, channelMask) in candidates) {
            val channels = if (channelMask == AudioFormat.CHANNEL_IN_STEREO) 2 else 1
            val minBuf = AudioRecord.getMinBufferSize(
                rate,
                channelMask,
                AudioFormat.ENCODING_PCM_16BIT
            ).coerceAtLeast(rate * channels * 2 / 5) // at least 200ms buffer

            val rec = try {
                val fmt = AudioFormat.Builder()
                    .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                    .setSampleRate(rate)
                    .setChannelMask(channelMask)
                    .build()
                AudioRecord.Builder()
                    .setAudioFormat(fmt)
                    .setBufferSizeInBytes(minBuf)
                    .setAudioPlaybackCaptureConfig(config)
                    .build()
            } catch (_: Throwable) {
                null
            }
            if (rec != null && rec.state == AudioRecord.STATE_INITIALIZED) {
                return CaptureSpec(rec, rate, channels)
            }
            try { rec?.release() } catch (_: Throwable) {}
        }
        return null
    }

    private fun downconvertTo16kMono(
        raw: ShortArray,
        readShorts: Int,
        channels: Int,
        decimation: Int,
        out16k: ShortArray
    ): Int {
        val totalFrames = readShorts / channels
        if (totalFrames <= 0) return 0

        if (decimation == 1 && channels == 1) {
            val n = minOf(totalFrames, out16k.size)
            System.arraycopy(raw, 0, out16k, 0, n)
            return n
        }

        // 2nd-order Butterworth anti-aliasing Biquad LPF (fs=48kHz, fc=7300Hz, Q=0.80)
        // Keeps passband 0-6.5kHz flat while rejecting >8kHz aliasing, followed by a
        // +3.2dB High-Shelf Treble Air Enhancer at 16kHz so shared music sounds crisp and open.
        var outIdx = 0
        var frameIdx = 0
        var z1 = bqZ1
        var z2 = bqZ2
        var prev16k = prev16kSample
        while (frameIdx + decimation <= totalFrames && outIdx < out16k.size) {
            var filtered = 0f
            for (d in 0 until decimation) {
                val base = (frameIdx + d) * channels
                // Equal-power stereo-to-mono sum (0.65f recovers -2.3dB of stereo side energy)
                val mono = if (channels == 2) {
                    (raw[base].toInt() + raw[base + 1].toInt()) * 0.65f
                } else {
                    raw[base].toFloat()
                }
                val y = 0.1399810f * mono + z1
                z1 = 0.2799620f * mono - (-0.7642278f) * y + z2
                z2 = 0.1399810f * mono - 0.3241517f * y
                filtered = y
            }
            // High-shelf treble presence enhancer (+3.2dB above 3.8kHz @ 16kHz)
            val highDiff = filtered - prev16k
            prev16k = filtered
            val crisp = filtered + 0.28f * highDiff
            out16k[outIdx++] = softLimitPcm16(crisp.toInt())
            frameIdx += decimation
        }
        bqZ1 = z1
        bqZ2 = z2
        prev16kSample = prev16k
        return outIdx
    }

    private fun writeRing(samples: ShortArray, count: Int) {
        var peak = 0
        for (i in 0 until count) {
            val a = kotlin.math.abs(samples[i].toInt())
            if (a > peak) peak = a
        }
        if (peak > 12) {
            lastActiveSignalMs = SystemClock.elapsedRealtime()
            isReceivingAudio = true
        }

        synchronized(ringLock) {
            // If buffer drifts beyond 240ms (3840 samples), trim gently to 100ms (1600 samples)
            if (available + count > 3840) {
                val drop = (available + count) - 1600
                val actualDrop = minOf(drop, available)
                readPos = (readPos + actualDrop) % ring.size
                available -= actualDrop
            }
            for (i in 0 until count) {
                if (available < ring.size) {
                    ring[writePos] = samples[i]
                    writePos = (writePos + 1) % ring.size
                    available++
                }
            }
            // Prebuffer 80ms (4 frames = 1280 samples) for rock-solid jitter immunity
            if (prebuffering && available >= RideComProtocol.FRAME_SAMPLES * 4) {
                prebuffering = false
                consecutiveUnderruns = 0
            }
        }
    }

    /**
     * Pulls the next continuous 20ms frame scaled by volume + smooth auto voice ducking.
     */
    fun nextFrame(speechActive: Boolean, nowMs: Long): ShortArray? {
        if (!isSharing) return null

        isReceivingAudio = (lastActiveSignalMs > 0L && (nowMs - lastActiveSignalMs) < 1500L)

        if (speechActive) {
            lastSpeechMs = nowMs
        }
        val shouldDuck = lastSpeechMs > 0L && (nowMs - lastSpeechMs) <= 650L

        val out = ShortArray(RideComProtocol.FRAME_SAMPLES)
        synchronized(ringLock) {
            if (prebuffering) {
                return null
            }
            if (available >= RideComProtocol.FRAME_SAMPLES) {
                consecutiveUnderruns = 0
                for (i in 0 until RideComProtocol.FRAME_SAMPLES) {
                    out[i] = ring[readPos]
                    readPos = (readPos + 1) % ring.size
                }
                available -= RideComProtocol.FRAME_SAMPLES
                lastSample = out[RideComProtocol.FRAME_SAMPLES - 1]
            } else if (available > 0) {
                consecutiveUnderruns = 0
                val toRead = available
                for (i in 0 until toRead) {
                    out[i] = ring[readPos]
                    readPos = (readPos + 1) % ring.size
                }
                available = 0
                var hold = out[toRead - 1].toFloat()
                for (i in toRead until RideComProtocol.FRAME_SAMPLES) {
                    hold *= 0.85f
                    out[i] = hold.toInt().toShort()
                }
                lastSample = out[RideComProtocol.FRAME_SAMPLES - 1]
            } else {
                consecutiveUnderruns++
                if (consecutiveUnderruns >= 5) {
                    prebuffering = true
                    return null
                }
                var hold = lastSample.toFloat()
                for (i in 0 until RideComProtocol.FRAME_SAMPLES) {
                    hold *= 0.80f
                    out[i] = hold.toInt().toShort()
                }
                lastSample = 0
            }
        }

        val targetDuck = if (shouldDuck) 0.25f else 1.0f
        val alpha = if (targetDuck < currentDuckGain) 0.35f else 0.06f
        currentDuckGain += (targetDuck - currentDuckGain) * alpha

        // Supports up to 150% (1.50f) boost with soft-knee limiting so quiet YouTube videos play loud & clear
        val gain = volume.coerceIn(0.05f, 1.50f) * currentDuckGain
        var peakAbs = 0
        for (i in out.indices) {
            val v = softLimitPcm16((out[i] * gain).toInt())
            out[i] = v
            val a = kotlin.math.abs(v.toInt())
            if (a > peakAbs) peakAbs = a
        }

        return if (peakAbs > 6) {
            consecutiveSilentFrames = 0
            out
        } else {
            consecutiveSilentFrames++
            if (consecutiveSilentFrames <= 25) out else null
        }
    }

    fun stop() {
        running.set(false)
        isSharing = false
        isReceivingAudio = false
        try { audioRecord?.stop() } catch (_: Throwable) {}
        captureThread?.interrupt()
        captureThread?.join(250)
        captureThread = null
        try { audioRecord?.release() } catch (_: Throwable) {}
        audioRecord = null
        val proj = mediaProjection
        val cb = projectionCallback
        mediaProjection = null
        projectionCallback = null
        if (proj != null) {
            if (cb != null) {
                try { proj.unregisterCallback(cb) } catch (_: Throwable) {}
            }
            try { proj.stop() } catch (_: Throwable) {}
        }
        synchronized(ringLock) {
            readPos = 0
            writePos = 0
            available = 0
            prebuffering = true
            consecutiveUnderruns = 0
            consecutiveSilentFrames = 0
            lastSample = 0
            bqZ1 = 0f
            bqZ2 = 0f
            prev16kSample = 0f
        }
        currentDuckGain = 1.0f
        lastSpeechMs = 0L
        lastActiveSignalMs = 0L
    }

    companion object {
        fun softLimitPcm16(sample: Int): Short {
            val clamped = when {
                sample > 28000 -> 28000 + ((sample - 28000) / 4)
                sample < -28000 -> -28000 + ((sample + 28000) / 4)
                else -> sample
            }
            return clamped.coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt()).toShort()
        }

        fun mixInto(target: ShortArray, music: ShortArray) {
            for (i in target.indices) {
                // Soft-knee saturating mixer prevents harsh clipping when voice + music peak together
                val sum = target[i].toInt() + music[i].toInt()
                target[i] = softLimitPcm16(sum)
            }
        }
    }
}
