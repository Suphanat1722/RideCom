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
import kotlin.math.cos
import kotlin.math.pow
import kotlin.math.sin
import kotlin.math.sqrt
import kotlin.math.tanh

/**
 * Captures playback audio from other Android apps (Spotify, YouTube, Chrome, TikTok, etc.)
 * via Android 10+ AudioPlaybackCapture (MediaProjection).
 *
 * Captures at the hardware mixer's native 48,000 Hz Stereo PCM_16BIT (avoiding Samsung AudioFlinger
 * r_submix 16kHz FAST-mixer float corruption on Spotify AAudio!), downconverts via 3:1 anti-aliasing
 * decimator to 16,000 Hz Mono, shapes with a 3-stage helmet clarity EQ (95Hz HPF + -2.5dB@270Hz +
 * +4.5dB@3.8kHz), and normalizes level via slow-RMS Auto-Leveler so shared music is loud & clear.
 */
class SystemAudioSharer {
    private class MusicBiquad {
        private var b0 = 1.0
        private var b1 = 0.0
        private var b2 = 0.0
        private var a1 = 0.0
        private var a2 = 0.0
        private var z1 = 0.0
        private var z2 = 0.0

        fun reset() {
            z1 = 0.0
            z2 = 0.0
        }

        fun setHighPass(fs: Double, fc: Double, q: Double) {
            val w0 = 2.0 * Math.PI * fc / fs
            val cosw = cos(w0)
            val alpha = sin(w0) / (2.0 * q)
            val a0 = 1.0 + alpha
            b0 = ((1.0 + cosw) * 0.5) / a0
            b1 = (-(1.0 + cosw)) / a0
            b2 = ((1.0 + cosw) * 0.5) / a0
            a1 = (-2.0 * cosw) / a0
            a2 = (1.0 - alpha) / a0
        }

        fun setLowPass(fs: Double, fc: Double, q: Double) {
            val w0 = 2.0 * Math.PI * fc / fs
            val cosw = cos(w0)
            val alpha = sin(w0) / (2.0 * q)
            val a0 = 1.0 + alpha
            b0 = ((1.0 - cosw) * 0.5) / a0
            b1 = (1.0 - cosw) / a0
            b2 = ((1.0 - cosw) * 0.5) / a0
            a1 = (-2.0 * cosw) / a0
            a2 = (1.0 - alpha) / a0
        }

        fun setPeakingEq(fs: Double, fc: Double, q: Double, gainDb: Double) {
            val a = 10.0.pow(gainDb / 40.0)
            val w0 = 2.0 * Math.PI * fc / fs
            val cosw = cos(w0)
            val alpha = sin(w0) / (2.0 * q)
            val a0 = 1.0 + alpha / a
            b0 = (1.0 + alpha * a) / a0
            b1 = (-2.0 * cosw) / a0
            b2 = (1.0 - alpha * a) / a0
            a1 = (-2.0 * cosw) / a0
            a2 = (1.0 - alpha / a) / a0
        }

        fun process(x: Float): Float {
            val input = x.toDouble()
            val out = b0 * input + z1
            z1 = b1 * input - a1 * out + z2
            z2 = b2 * input - a2 * out
            return out.toFloat()
        }
    }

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

    // 48kHz anti-aliasing LPF + 16kHz 3-stage helmet clarity EQ (sub-cut + anti-mud + 3.8kHz presence)
    private val aaLpf = MusicBiquad().apply { setLowPass(48000.0, 7600.0, 0.70710678) }
    private val subHpf = MusicBiquad().apply { setHighPass(16000.0, 95.0, 0.70710678) }
    private val deMudEq = MusicBiquad().apply { setPeakingEq(16000.0, 270.0, 0.90, -2.5) }
    private val presenceEq = MusicBiquad().apply { setPeakingEq(16000.0, 3800.0, 0.75, 4.5) }

    private var mediaProjection: MediaProjection? = null
    private var projectionCallback: MediaProjection.Callback? = null
    private var audioRecord: AudioRecord? = null
    private var captureThread: Thread? = null

    @Volatile var isSharing: Boolean = false
        private set
    @Volatile var isReceivingAudio: Boolean = false
        private set
    @Volatile var volume: Float = 1.0f

    private var smoothedRms: Float = 0.08f
    private var autoMakeupGain: Float = 1.0f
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
                aaLpf.reset()
                subHpf.reset()
                deMudEq.reset()
                presenceEq.reset()
            }

            mediaProjection = projection
            audioRecord = spec.record
            running.set(true)
            isSharing = true
            isReceivingAudio = false
            smoothedRms = 0.08f
            autoMakeupGain = 1.0f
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
            for (i in 0 until n) {
                var s = raw[i].toFloat()
                s = subHpf.process(s)
                s = deMudEq.process(s)
                s = presenceEq.process(s)
                out16k[i] = softLimitPcm16(s.toInt())
            }
            return n
        }

        // 48kHz anti-aliasing LPF (7.6kHz) during 3:1 decimation + 16kHz 3-stage Helmet Clarity EQ
        var outIdx = 0
        var frameIdx = 0
        while (frameIdx + decimation <= totalFrames && outIdx < out16k.size) {
            var decimated = 0f
            for (d in 0 until decimation) {
                val base = (frameIdx + d) * channels
                val mono = if (channels == 2) {
                    (raw[base].toInt() + raw[base + 1].toInt()) * 0.60f
                } else {
                    raw[base].toFloat()
                }
                decimated = aaLpf.process(mono)
            }
            var shaped = subHpf.process(decimated)
            shaped = deMudEq.process(shaped)
            shaped = presenceEq.process(shaped)
            out16k[outIdx++] = softLimitPcm16(shaped.toInt())
            frameIdx += decimation
        }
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
     * Pulls the next continuous 20ms frame scaled by slow-RMS Auto-Leveler + user Mix boost.
     * TX stream is never pre-ducked here so receiver applies single-point ducking cleanly.
     */
    fun nextFrame(nowMs: Long): ShortArray? {
        if (!isSharing) return null

        isReceivingAudio = (lastActiveSignalMs > 0L && (nowMs - lastActiveSignalMs) < 1500L)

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

        var sumSq = 0.0
        for (i in out.indices) {
            val s = out[i] / 32768.0
            sumSq += s * s
        }
        val frameRms = sqrt(sumSq / out.size).toFloat()
        if (frameRms > 0.004f) {
            smoothedRms = 0.90f * smoothedRms + 0.10f * frameRms
            val desiredMakeup = (0.135f / smoothedRms.coerceAtLeast(0.015f)).coerceIn(0.85f, 4.0f)
            val alpha = if (desiredMakeup < autoMakeupGain) 0.25f else 0.02f
            autoMakeupGain += (desiredMakeup - autoMakeupGain) * alpha
        }

        // Supports up to 200% (2.00f) boost + Auto-Leveler with smooth tanh comfort ceiling
        val gain = volume.coerceIn(0.05f, 2.00f) * autoMakeupGain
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
            aaLpf.reset()
            subHpf.reset()
            deMudEq.reset()
            presenceEq.reset()
        }
        smoothedRms = 0.08f
        autoMakeupGain = 1.0f
        lastActiveSignalMs = 0L
    }

    companion object {
        fun softLimitPcm16(sample: Int): Short {
            val absS = kotlin.math.abs(sample)
            if (absS <= 17000) return sample.toShort()
            val sign = if (sample >= 0) 1 else -1
            val excess = (absS - 17000).toDouble() / 5200.0
            val soft = 17000 + (5200.0 * tanh(excess)).toInt()
            return (sign * soft).coerceIn(-22200, 22200).toShort()
        }

        fun mixInto(target: ShortArray, music: ShortArray) {
            for (i in target.indices) {
                // Soft-knee saturating mixer prevents harsh clipping when voice + music peak together
                val sum = target[i].toInt() + music[i].toInt()
                val clamped = when {
                    sum > 23000 -> 23000 + ((sum - 23000) / 4)
                    sum < -23000 -> -23000 + ((sum + 23000) / 4)
                    else -> sum
                }
                target[i] = clamped.coerceIn(-27500, 27500).toShort()
            }
        }
    }
}
