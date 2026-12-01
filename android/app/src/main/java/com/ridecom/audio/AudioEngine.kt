package com.ridecom.audio

import android.annotation.SuppressLint
import android.content.Context
import android.media.AudioAttributes
import android.media.AudioDeviceCallback
import android.media.AudioDeviceInfo
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.AudioTrack
import android.media.MediaRecorder
import android.media.audiofx.AcousticEchoCanceler
import android.media.audiofx.AutomaticGainControl
import android.media.audiofx.NoiseSuppressor
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.Process
import com.ridecom.protocol.RideComProtocol
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

enum class AudioRoute(val label: String) {
    BLUETOOTH_HFP("Bluetooth Helmet"),
    WIRED_HEADSET("Wired Headset"),
    SPEAKER("Phone Speaker"),
    EARPIECE("Earpiece")
}

class AudioEngine(private val context: Context) {
    private val audioManager = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
    private val running = AtomicBoolean(false)

    private var audioRecord: AudioRecord? = null
    private var audioTrack: AudioTrack? = null
    private var aec: AcousticEchoCanceler? = null
    private var ns: NoiseSuppressor? = null
    private var agc: AutomaticGainControl? = null

    private var captureThread: Thread? = null
    private var txWorkerThread: Thread? = null
    private var playbackThread: Thread? = null
    private val txQueue = ArrayBlockingQueue<ShortArray>(8)
    private var deviceCallback: AudioDeviceCallback? = null
    private var routeChangeListener: ((AudioRoute) -> Unit)? = null

    @Volatile
    var currentRoute: AudioRoute = AudioRoute.SPEAKER
        private set

    @Volatile
    var preferBluetooth: Boolean = true

    @Volatile
    var enableHardwareNs: Boolean = false

    @SuppressLint("MissingPermission")
    fun start(
        onCaptureFrame: (ShortArray) -> Unit,
        onNeedPlaybackFrame: (ShortArray) -> Unit,
        onRouteChanged: (AudioRoute) -> Unit
    ) {
        if (!running.compareAndSet(false, true)) return

        routeChangeListener = onRouteChanged
        configureAudioRouting(preferBluetooth)
        onRouteChanged(currentRoute)
        registerDeviceCallback()

        val frameBytes = RideComProtocol.FRAME_SAMPLES * 2
        val minRecBuf = AudioRecord.getMinBufferSize(
            RideComProtocol.SAMPLE_RATE,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT
        ).coerceAtLeast(frameBytes * 6)

        val record = createBestAudioRecord(minRecBuf)
        if (record.state != AudioRecord.STATE_INITIALIZED) {
            record.release()
            stop()
            throw IllegalStateException("AudioRecord failed to initialize (check microphone permission)")
        }
        audioRecord = record

        val sessionId = record.audioSessionId
        try {
            if (AcousticEchoCanceler.isAvailable()) {
                aec = AcousticEchoCanceler.create(sessionId)?.apply { enabled = true }
            }
        } catch (_: Throwable) {}
        try {
            if (NoiseSuppressor.isAvailable()) {
                ns = NoiseSuppressor.create(sessionId)?.apply { enabled = enableHardwareNs }
            }
        } catch (_: Throwable) {}
        try {
            if (AutomaticGainControl.isAvailable()) {
                // Always keep OEM AGC disabled so street/red-light noise is never pumped up during silence
                agc = AutomaticGainControl.create(sessionId)?.apply { enabled = false }
            }
        } catch (_: Throwable) {}

        val minPlayBuf = AudioTrack.getMinBufferSize(
            RideComProtocol.SAMPLE_RATE,
            AudioFormat.CHANNEL_OUT_MONO,
            AudioFormat.ENCODING_PCM_16BIT
        ).coerceAtLeast(frameBytes * 4)

        val track = AudioTrack.Builder()
            .setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_VOICE_COMMUNICATION)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                    .build()
            )
            .setAudioFormat(
                AudioFormat.Builder()
                    .setSampleRate(RideComProtocol.SAMPLE_RATE)
                    .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                    .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                    .build()
            )
            .setBufferSizeInBytes(minPlayBuf)
            .setTransferMode(AudioTrack.MODE_STREAM)
            .setPerformanceMode(AudioTrack.PERFORMANCE_MODE_LOW_LATENCY)
            .build()
        if (track.state != AudioTrack.STATE_INITIALIZED) {
            track.release()
            stop()
            throw IllegalStateException("AudioTrack failed to initialize")
        }
        audioTrack = track

        record.startRecording()
        track.play()
        txQueue.clear()

        captureThread = Thread({
            Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO)
            val pcm = ShortArray(RideComProtocol.FRAME_SAMPLES)
            var consecutiveErrors = 0
            while (running.get()) {
                val read = try {
                    record.read(pcm, 0, pcm.size, AudioRecord.READ_BLOCKING)
                } catch (_: Throwable) {
                    -1
                }
                if (read == pcm.size) {
                    consecutiveErrors = 0
                    val copy = pcm.copyOf()
                    if (!txQueue.offer(copy)) {
                        txQueue.poll()
                        txQueue.offer(copy)
                    }
                } else if (read in 1 until pcm.size) {
                    consecutiveErrors = 0
                    pcm.fill(0, read, pcm.size)
                    val copy = pcm.copyOf()
                    if (!txQueue.offer(copy)) {
                        txQueue.poll()
                        txQueue.offer(copy)
                    }
                } else {
                    // Prevent 100% CPU spin if mic is temporarily preempted by a phone call or BT SCO switch
                    consecutiveErrors++
                    try {
                        if (consecutiveErrors == 15 && running.get()) {
                            try { record.stop() } catch (_: Throwable) {}
                            try { record.startRecording() } catch (_: Throwable) {}
                        }
                        Thread.sleep(20L)
                    } catch (_: InterruptedException) {
                        break
                    }
                }
            }
        }, "RideCom-AudioCapture").apply { start() }

        txWorkerThread = Thread({
            Process.setThreadPriority(Process.THREAD_PRIORITY_AUDIO)
            while (running.get()) {
                val frame = try {
                    txQueue.poll(100, TimeUnit.MILLISECONDS)
                } catch (_: InterruptedException) {
                    break
                } ?: continue
                onCaptureFrame(frame)
            }
        }, "RideCom-TxWorker").apply { start() }

        playbackThread = Thread({
            Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO)
            val pcm = ShortArray(RideComProtocol.FRAME_SAMPLES)
            var consecutiveErrors = 0
            while (running.get()) {
                onNeedPlaybackFrame(pcm)
                val written = try {
                    track.write(pcm, 0, pcm.size, AudioTrack.WRITE_BLOCKING)
                } catch (_: Throwable) {
                    -1
                }
                if (written > 0) {
                    consecutiveErrors = 0
                } else {
                    consecutiveErrors++
                    try {
                        if (consecutiveErrors == 15 && running.get()) {
                            try { track.pause() } catch (_: Throwable) {}
                            try { track.flush() } catch (_: Throwable) {}
                            try { track.play() } catch (_: Throwable) {}
                        }
                        Thread.sleep(20L)
                    } catch (_: InterruptedException) {
                        break
                    }
                }
            }
        }, "RideCom-AudioPlayback").apply { start() }
    }

    @SuppressLint("MissingPermission")
    private fun createBestAudioRecord(bufferSizeBytes: Int): AudioRecord {
        // Always use VOICE_COMMUNICATION (or MIC fallback) while in MODE_IN_COMMUNICATION
        // because Samsung Exynos HAL mutes VOICE_RECOGNITION during communication mode.
        val first = try {
            AudioRecord(
                MediaRecorder.AudioSource.VOICE_COMMUNICATION,
                RideComProtocol.SAMPLE_RATE,
                AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT,
                bufferSizeBytes
            )
        } catch (_: Throwable) {
            null
        }
        if (first != null && first.state == AudioRecord.STATE_INITIALIZED) {
            return first
        }
        try { first?.release() } catch (_: Throwable) {}

        return AudioRecord(
            MediaRecorder.AudioSource.MIC,
            RideComProtocol.SAMPLE_RATE,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT,
            bufferSizeBytes
        )
    }

    fun setHardwareNoiseSuppressor(enabled: Boolean) {
        enableHardwareNs = enabled
        try { ns?.enabled = enabled } catch (_: Throwable) {}
        try { agc?.enabled = false } catch (_: Throwable) {}
    }

    fun switchRoute(useBluetooth: Boolean): AudioRoute {
        preferBluetooth = useBluetooth
        configureAudioRouting(useBluetooth)
        routeChangeListener?.invoke(currentRoute)
        return currentRoute
    }

    private fun isRelevantRouteDevice(devices: Array<out AudioDeviceInfo>?): Boolean {
        if (devices.isNullOrEmpty()) return false
        return devices.any {
            it.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO ||
                it.type == AudioDeviceInfo.TYPE_BLE_HEADSET ||
                it.type == AudioDeviceInfo.TYPE_WIRED_HEADSET ||
                it.type == AudioDeviceInfo.TYPE_WIRED_HEADPHONES ||
                it.type == AudioDeviceInfo.TYPE_USB_HEADSET
        }
    }

    private fun registerDeviceCallback() {
        val cb = object : AudioDeviceCallback() {
            override fun onAudioDevicesAdded(addedDevices: Array<out AudioDeviceInfo>?) {
                if (running.get() && isRelevantRouteDevice(addedDevices) && configureAudioRouting(preferBluetooth)) {
                    routeChangeListener?.invoke(currentRoute)
                }
            }

            override fun onAudioDevicesRemoved(removedDevices: Array<out AudioDeviceInfo>?) {
                if (running.get() && isRelevantRouteDevice(removedDevices) && configureAudioRouting(preferBluetooth)) {
                    routeChangeListener?.invoke(currentRoute)
                }
            }
        }
        deviceCallback = cb
        audioManager.registerAudioDeviceCallback(cb, Handler(Looper.getMainLooper()))
    }

    @Suppress("DEPRECATION")
    private fun configureAudioRouting(useBluetooth: Boolean): Boolean {
        val prevRoute = currentRoute
        try {
            if (audioManager.mode != AudioManager.MODE_IN_COMMUNICATION) {
                audioManager.mode = AudioManager.MODE_IN_COMMUNICATION
            }

            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                val devices = audioManager.availableCommunicationDevices
                val btDevice = if (useBluetooth) {
                    devices.firstOrNull {
                        it.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO ||
                            it.type == AudioDeviceInfo.TYPE_BLE_HEADSET
                    }
                } else null

                val wiredDevice = devices.firstOrNull {
                    it.type == AudioDeviceInfo.TYPE_WIRED_HEADSET ||
                        it.type == AudioDeviceInfo.TYPE_USB_HEADSET
                }

                val speakerDevice = devices.firstOrNull {
                    it.type == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER
                }

                val targetDevice = btDevice ?: wiredDevice ?: speakerDevice
                val targetRoute = when {
                    btDevice != null -> AudioRoute.BLUETOOTH_HFP
                    wiredDevice != null -> AudioRoute.WIRED_HEADSET
                    speakerDevice != null -> AudioRoute.SPEAKER
                    else -> AudioRoute.EARPIECE
                }

                val activeDevice = audioManager.communicationDevice
                if (targetDevice != null) {
                    if (activeDevice?.id != targetDevice.id) {
                        audioManager.setCommunicationDevice(targetDevice)
                    }
                } else if (activeDevice != null) {
                    audioManager.clearCommunicationDevice()
                }
                currentRoute = targetRoute
                return currentRoute != prevRoute
            } else {
                val hasBt = useBluetooth && audioManager.isBluetoothScoAvailableOffCall
                if (hasBt) {
                    if (currentRoute != AudioRoute.BLUETOOTH_HFP || !audioManager.isBluetoothScoOn) {
                        audioManager.isSpeakerphoneOn = false
                        audioManager.startBluetoothSco()
                        audioManager.isBluetoothScoOn = true
                    }
                    currentRoute = AudioRoute.BLUETOOTH_HFP
                } else {
                    if (currentRoute != AudioRoute.SPEAKER || !audioManager.isSpeakerphoneOn) {
                        audioManager.stopBluetoothSco()
                        audioManager.isBluetoothScoOn = false
                        audioManager.isSpeakerphoneOn = true
                    }
                    currentRoute = AudioRoute.SPEAKER
                }
                return currentRoute != prevRoute
            }
        } catch (_: Throwable) {
            return false
        }
    }

    @Suppress("DEPRECATION")
    fun stop() {
        if (!running.compareAndSet(true, false)) return

        deviceCallback?.let {
            try { audioManager.unregisterAudioDeviceCallback(it) } catch (_: Throwable) {}
        }
        deviceCallback = null
        routeChangeListener = null

        try { audioRecord?.stop() } catch (_: Throwable) {}
        try { audioTrack?.stop() } catch (_: Throwable) {}

        captureThread?.interrupt()
        txWorkerThread?.interrupt()
        playbackThread?.interrupt()

        captureThread?.join(250)
        txWorkerThread?.join(200)
        playbackThread?.join(250)
        captureThread = null
        txWorkerThread = null
        playbackThread = null
        txQueue.clear()

        try { aec?.release() } catch (_: Throwable) {}; aec = null
        try { ns?.release() } catch (_: Throwable) {}; ns = null
        try { agc?.release() } catch (_: Throwable) {}; agc = null

        try { audioRecord?.release() } catch (_: Throwable) {}; audioRecord = null
        try { audioTrack?.release() } catch (_: Throwable) {}; audioTrack = null

        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                audioManager.clearCommunicationDevice()
            } else {
                audioManager.stopBluetoothSco()
                audioManager.isBluetoothScoOn = false
                audioManager.isSpeakerphoneOn = false
            }
            audioManager.mode = AudioManager.MODE_NORMAL
        } catch (_: Throwable) {}
    }
}
