package com.ridecom.service

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.media.projection.MediaProjectionManager
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.wifi.WifiManager
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import android.os.SystemClock
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import com.ridecom.audio.AudioCueMixer
import com.ridecom.audio.AudioEngine
import com.ridecom.audio.AudioRoute
import com.ridecom.audio.CueTone
import com.ridecom.audio.SystemAudioSharer
import com.ridecom.audio.VoxGate
import com.ridecom.audio.WindDsp
import com.ridecom.audio.WindMode
import com.ridecom.codec.OpusCodec
import com.ridecom.data.RideComPrefs
import com.ridecom.network.PeerDiscovery
import com.ridecom.network.UdpIntercomClient
import com.ridecom.protocol.JitterBuffer
import com.ridecom.protocol.JitterPreset
import com.ridecom.protocol.PopResult
import com.ridecom.protocol.RideComPacket
import com.ridecom.protocol.RideComProtocol
import com.ridecom.ui.MainActivity
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import java.util.Locale
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.TimeUnit

data class IntercomState(
    val active: Boolean = false,
    val peerConnected: Boolean = false,
    val peerName: String = "",
    val peerIp: String = "",
    val muted: Boolean = false,
    val pttMode: Boolean = false,
    val pttPressed: Boolean = false,
    val voxOpen: Boolean = false,
    val inputLevelDb: Float = -90f,
    val noiseFloorDb: Float = -52f,
    val effectiveGateDb: Float = -46f,
    val voxThresholdDb: Float = -46f,
    val windMode: WindMode = WindMode.CRUISE,
    val rttMs: Int = 0,
    val packetLossPct: Float = 0f,
    val bufferMs: Int = 60,
    val jitterPreset: JitterPreset = JitterPreset.AUTO,
    val bitrateKbps: Int = 24,
    val audioRoute: AudioRoute = AudioRoute.SPEAKER,
    val preferBluetooth: Boolean = true,
    val audioCuesEnabled: Boolean = true,
    val musicVolume: Float = 1.0f,
    val appAudioSharing: Boolean = false,
    val appAudioActiveSignal: Boolean = false,
    val remoteMusicPlaying: Boolean = false,
    val errorMessage: String? = null
)

class IntercomService : Service() {

    private lateinit var prefs: RideComPrefs
    private lateinit var systemAudioSharer: SystemAudioSharer

    private class MusicTxTask(val pcm: ShortArray?)

    private var wakeLock: PowerManager.WakeLock? = null
    private var wifiLock: WifiManager.WifiLock? = null
    private var multicastLock: WifiManager.MulticastLock? = null
    private var wifiNetworkCallback: ConnectivityManager.NetworkCallback? = null
    @Volatile
    private var activeWifiNetwork: Network? = null

    private val musicTxQueue = ArrayBlockingQueue<MusicTxTask>(16)
    private var musicTxThread: Thread? = null
    @Volatile
    private var musicTxRunning = false

    private var audioEngine: AudioEngine? = null
    private var udpClient: UdpIntercomClient? = null
    private var voiceCodec: OpusCodec? = null
    private var musicCodec: OpusCodec? = null
    private var windDsp: WindDsp? = null
    private val voiceJitterBuffer = JitterBuffer(JitterPreset.AUTO)
    private val musicJitterBuffer = JitterBuffer(JitterPreset.STABLE, isMusicStream = true)
    private val voxGate = VoxGate()
    private val cueMixer = AudioCueMixer()

    private val silenceFrame = ShortArray(RideComProtocol.FRAME_SAMPLES)
    private val musicDecodeBuf = ShortArray(RideComProtocol.FRAME_SAMPLES)
    private val voicePreRoll = Array(3) { ShortArray(RideComProtocol.FRAME_SAMPLES) }
    private var voicePreRollCount = 0
    private var voicePreRollWrite = 0
    private var wasTransmittingVoice = false
    private var consecutiveVoicePlc = 0
    private var consecutiveMusicPlc = 0
    private var wasPlayingRemoteVoice = false
    private var wasPlayingRemoteMusic = false
    private var rxMusicDuckGain = 1.0f
    @Volatile
    private var lastRemoteVoiceMs = 0L
    @Volatile
    private var lastRemoteMusicMs = 0L
    private var wasPeerConnected = false
    @Volatile
    private var lastNotifLabel = ""
    private var uiTickCounter = 0

    private var perfEncCount = 0
    private var perfEncTotalUs = 0L
    private var perfDecCount = 0
    private var perfDecTotalUs = 0L
    private var perfLastLogMs = 0L

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        instance = this
        prefs = RideComPrefs(this)
        systemAudioSharer = SystemAudioSharer()
        loadSavedSettings()
        createNotificationChannel()
    }

    private fun loadSavedSettings() {
        val vox = prefs.voxThresholdDb
        val preset = prefs.jitterPreset
        val wind = prefs.windMode
        val bitrate = prefs.bitrateKbps
        val cues = prefs.audioCuesEnabled
        val musicVol = prefs.musicVolume

        voxGate.thresholdDb = vox
        voiceJitterBuffer.setPreset(preset)
        musicJitterBuffer.setPreset(JitterPreset.STABLE)
        cueMixer.enabled = cues
        systemAudioSharer.volume = musicVol

        _state.update {
            it.copy(
                voxThresholdDb = vox,
                effectiveGateDb = voxGate.effectiveThresholdDb(wind),
                jitterPreset = preset,
                windMode = wind,
                bufferMs = preset.targetFrames * RideComProtocol.FRAME_MS,
                bitrateKbps = bitrate,
                audioCuesEnabled = cues,
                musicVolume = musicVol
            )
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_START -> {
                val targetIp = intent.getStringExtra(EXTRA_TARGET_IP)
                val deviceName = intent.getStringExtra(EXTRA_DEVICE_NAME) ?: prefs.deviceName
                val expectedPeerName = intent.getStringExtra(EXTRA_EXPECTED_PEER_NAME)
                startIntercom(targetIp, deviceName, expectedPeerName)
            }
            ACTION_STOP -> {
                stopIntercom()
                stopSelf()
            }
            ACTION_TOGGLE_MUTE -> {
                toggleMute()
            }
        }
        return START_NOT_STICKY
    }

    private fun pushUnpackedToBuffer(packet: RideComPacket, targetBuffer: JitterBuffer) {
        val frames = RideComProtocol.unpackFrames(packet.payload, packet.flags)
        for (i in frames.size - 1 downTo 0) {
            val frame = frames[i]
            if (frame.isEmpty()) continue
            val frameSeq = (packet.sequence - i) and 0xFFFF
            val frameFlags = if (i > 0) (packet.flags and RideComProtocol.FLAG_TALKSPURT_END.inv()) else packet.flags
            targetBuffer.push(frameSeq, frame, frameFlags)
        }
    }

    private fun enqueueMusicTx(task: MusicTxTask) {
        if (!musicTxRunning) return
        if (!musicTxQueue.offer(task)) {
            musicTxQueue.poll()
            musicTxQueue.offer(task)
        }
    }

    private fun startIntercom(targetIp: String?, deviceName: String, expectedPeerName: String? = null) {
        if (_state.value.active) return

        val hasMicPerm = ContextCompat.checkSelfPermission(
            this,
            Manifest.permission.RECORD_AUDIO
        ) == PackageManager.PERMISSION_GRANTED
        if (!hasMicPerm) {
            _state.update {
                it.copy(errorMessage = "Microphone permission is required. Please grant permission and try again.")
            }
            stopSelf()
            return
        }

        _state.update { it.copy(errorMessage = null) }

        val notification = buildNotification("Connecting...")
        lastNotifLabel = "Connecting..."
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                startForeground(
                    NOTIF_ID,
                    notification,
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
                )
            } else {
                startForeground(NOTIF_ID, notification)
            }
        } catch (t: Throwable) {
            Log.e("RideComService", "Failed to start foreground service", t)
            _state.update { it.copy(errorMessage = "Could not start background audio service: ${t.message}") }
            stopSelf()
            return
        }

        try {
            acquireLocks()

            val current = _state.value
            voxGate.reset()
            voxGate.thresholdDb = current.voxThresholdDb
            cueMixer.enabled = current.audioCuesEnabled
            cueMixer.clear()
            voiceJitterBuffer.reset()
            voiceJitterBuffer.setPreset(current.jitterPreset)
            musicJitterBuffer.reset()
            musicJitterBuffer.setPreset(JitterPreset.STABLE)
            voicePreRollCount = 0
            voicePreRollWrite = 0
            wasTransmittingVoice = false
            consecutiveVoicePlc = 0
            consecutiveMusicPlc = 0
            wasPlayingRemoteVoice = false
            wasPlayingRemoteMusic = false
            rxMusicDuckGain = 1.0f
            wasPeerConnected = false
            lastRemoteVoiceMs = 0L
            lastRemoteMusicMs = 0L

            val vCodec = OpusCodec(current.bitrateKbps * 1000, isMusic = false)
            voiceCodec = vCodec
            val mCodec = OpusCodec(44000, isMusic = true)
            musicCodec = mCodec
            val dsp = WindDsp(current.windMode)
            windDsp = dsp

            val client = UdpIntercomClient(localName = deviceName)
            udpClient = client
            activeWifiNetwork?.let { client.bindToNetwork(it) }

            musicTxQueue.clear()
            musicTxRunning = true
            musicTxThread = Thread({
                android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_AUDIO)
                var txMusicActive = false
                var lastMusicFrameMs = 0L
                while (musicTxRunning) {
                    val task = try {
                        musicTxQueue.poll(80, TimeUnit.MILLISECONDS)
                    } catch (_: InterruptedException) {
                        break
                    }
                    if (task == null) {
                        if (txMusicActive && (SystemClock.elapsedRealtime() - lastMusicFrameMs) >= 450L) {
                            txMusicActive = false
                            val encodedEnd = mCodec.encode(silenceFrame)
                            if (encodedEnd.isNotEmpty()) {
                                client.sendMusic(encodedEnd, RideComProtocol.FLAG_TALKSPURT_END, coalesce = false)
                            }
                        }
                        continue
                    }
                    val pcm = task.pcm
                    if (pcm != null) {
                        txMusicActive = true
                        lastMusicFrameMs = SystemClock.elapsedRealtime()
                        val encodedMusic = mCodec.encode(pcm)
                        if (encodedMusic.isNotEmpty()) {
                            client.sendMusic(encodedMusic, 0, coalesce = true)
                        }
                    } else if (txMusicActive) {
                        txMusicActive = false
                        val encodedEnd = mCodec.encode(silenceFrame)
                        if (encodedEnd.isNotEmpty()) {
                            client.sendMusic(encodedEnd, RideComProtocol.FLAG_TALKSPURT_END, coalesce = false)
                        }
                    }
                }
            }, "RideCom-MusicTx").apply { start() }

            val gatewayHint = PeerDiscovery.getDefaultGatewayIp(this)
            client.start(
                targetHost = targetIp,
                expectedPeerName = expectedPeerName,
                gatewayHintIp = gatewayHint,
                onAudioPacket = { packet ->
                    pushUnpackedToBuffer(packet, voiceJitterBuffer)
                },
                onMusicPacket = { packet ->
                    pushUnpackedToBuffer(packet, musicJitterBuffer)
                },
                onPeerUpdate = { connected, name, ip, rtt ->
                    if (connected) {
                        releaseMulticastLockOnly()
                    } else if (_state.value.active) {
                        acquireMulticastLockIfNeeded()
                    }
                    if (connected && !wasPeerConnected) {
                        wasPeerConnected = true
                        cueMixer.play(CueTone.CONNECTED)
                        if (ip.isNotBlank()) {
                            prefs.lastPeerIp = ip
                            if (name.isNotBlank()) prefs.lastPeerName = name
                        }
                    } else if (!connected && wasPeerConnected) {
                        wasPeerConnected = false
                        cueMixer.play(CueTone.DISCONNECTED)
                    }

                    _state.update {
                        it.copy(
                            peerConnected = connected,
                            peerName = name,
                            peerIp = ip,
                            rttMs = rtt,
                            packetLossPct = voiceJitterBuffer.packetLossPercent(),
                            bufferMs = voiceJitterBuffer.currentBufferMs()
                        )
                    }
                    val sharingSuffix = if (_state.value.appAudioSharing) " • Sharing Audio" else ""
                    val label = if (connected) {
                        "Connected: ${name.ifBlank { ip }}$sharingSuffix"
                    } else {
                        "Auto-Scanning Riders on UDP :50000...$sharingSuffix"
                    }
                    updateNotification(label)
                }
            )

            val engine = AudioEngine(this)
            engine.preferBluetooth = current.preferBluetooth
            engine.enableHardwareNs = (current.windMode == WindMode.OFF)
            audioEngine = engine

            engine.start(
                onCaptureFrame = { pcm ->
                    val s = _state.value
                    val nowMs = SystemClock.elapsedRealtime()
                    val remoteSpeaking = (nowMs - lastRemoteVoiceMs) < 550L

                    // 1. Run Native C++ Motorcycle Wind & Traffic Noise Suppressor DSP
                    dsp.processInPlace(pcm)
                    val filteredDb = dsp.lastFilteredDb
                    val floorDb = dsp.lastNoiseFloorDb
                    val speechConf = dsp.lastSpeechConfidence

                    // 2. Evaluate Harmonic-Aware Adaptive SNR VOX gate
                    val gateOpen = voxGate.processWithDsp(
                        filteredDb = filteredDb,
                        noiseFloorDb = floorDb,
                        windMode = s.windMode,
                        speechConfidence = speechConf,
                        remoteSpeaking = remoteSpeaking,
                        nowMs = nowMs
                    )
                    val shouldTxVoice = when {
                        s.muted -> false
                        s.pttMode -> s.pttPressed
                        else -> gateOpen
                    }

                    // 3. Transmit Voice Stream (PacketType.AUDIO) with 3-frame (60ms) Pre-Roll + progressive ramp
                    val txFlags = RideComProtocol.FLAG_VOICE_ACTIVE or
                        (if (s.pttMode && s.pttPressed) RideComProtocol.FLAG_PTT_ACTIVE else 0)
                    if (shouldTxVoice) {
                        if (!wasTransmittingVoice) {
                            wasTransmittingVoice = true
                            val prCount = voicePreRollCount
                            val startSlot = if (prCount == 3) voicePreRollWrite else 0
                            for (p in 0 until prCount) {
                                val prFrame = voicePreRoll[(startSlot + p) % 3].copyOf()
                                if (prCount == 3) {
                                    val gStart = when (p) {
                                        0 -> 0.30f
                                        1 -> 0.60f
                                        else -> 0.90f
                                    }
                                    val gEnd = when (p) {
                                        0 -> 0.60f
                                        1 -> 0.90f
                                        else -> 1.00f
                                    }
                                    val invLen = 1.0f / prFrame.size.toFloat()
                                    for (k in prFrame.indices) {
                                        val gain = gStart + (gEnd - gStart) * (k * invLen)
                                        prFrame[k] = (prFrame[k] * gain).toInt().coerceIn(-32768, 32767).toShort()
                                    }
                                } else if (p == 0) {
                                    AudioCueMixer.applyFade(prFrame, fadeIn = true)
                                }
                                val encPr = vCodec.encode(prFrame)
                                if (encPr.isNotEmpty()) {
                                    client.sendAudio(encPr, txFlags)
                                }
                            }
                            voicePreRollCount = 0
                            voicePreRollWrite = 0
                        }
                        val t0 = System.nanoTime()
                        val encodedVoice = vCodec.encode(pcm)
                        perfEncTotalUs += (System.nanoTime() - t0) / 1000L
                        perfEncCount++
                        if (encodedVoice.isNotEmpty()) {
                            client.sendAudio(encodedVoice, txFlags)
                        }
                    } else {
                        if (wasTransmittingVoice) {
                            wasTransmittingVoice = false
                            val encodedEnd = vCodec.encode(silenceFrame)
                            if (encodedEnd.isNotEmpty()) {
                                client.sendAudio(encodedEnd, RideComProtocol.FLAG_TALKSPURT_END)
                            }
                        }
                        System.arraycopy(pcm, 0, voicePreRoll[voicePreRollWrite], 0, RideComProtocol.FRAME_SAMPLES)
                        voicePreRollWrite = (voicePreRollWrite + 1) % 3
                        if (voicePreRollCount < 3) voicePreRollCount++
                    }

                    if (nowMs - perfLastLogMs >= 2000L) {
                        perfLastLogMs = nowMs
                        val encAvg = if (perfEncCount > 0) perfEncTotalUs / perfEncCount / 1000.0 else 0.0
                        val decAvg = if (perfDecCount > 0) perfDecTotalUs / perfDecCount / 1000.0 else 0.0
                        Log.d(
                            "RideComPerf",
                            String.format(
                                Locale.US,
                                "enc=%.2fms(%d) dec=%.2fms(%d) loss=%.1f%% buf=%dms",
                                encAvg, perfEncCount, decAvg, perfDecCount,
                                voiceJitterBuffer.packetLossPercent(), voiceJitterBuffer.currentBufferMs()
                            )
                        )
                        perfEncCount = 0; perfEncTotalUs = 0L
                        perfDecCount = 0; perfDecTotalUs = 0L
                    }

                    uiTickCounter++
                    if (uiTickCounter >= 3) {
                        uiTickCounter = 0
                        val effGate = voxGate.effectiveThresholdDb(s.windMode, floorDb, remoteSpeaking)
                        val remMusicActive = (nowMs - lastRemoteMusicMs) < 600L
                        _state.update {
                            it.copy(
                                inputLevelDb = voxGate.lastLevelDb,
                                noiseFloorDb = floorDb,
                                effectiveGateDb = effGate,
                                voxOpen = shouldTxVoice,
                                appAudioActiveSignal = systemAudioSharer.isReceivingAudio,
                                remoteMusicPlaying = remMusicActive
                            )
                        }
                    }
                },
                onNeedPlaybackFrame = { outPcm ->
                    // 1. Decode Remote Voice Stream
                    var hasRemoteVoice = false
                    when (val result = voiceJitterBuffer.pop()) {
                        is PopResult.Frame -> {
                            consecutiveVoicePlc = 0
                            try {
                                val t0 = System.nanoTime()
                                val n = vCodec.decode(result.payload, outPcm)
                                perfDecTotalUs += (System.nanoTime() - t0) / 1000L
                                perfDecCount++
                                if (n > 0) {
                                    hasRemoteVoice = true
                                    if ((result.flags and RideComProtocol.FLAG_VOICE_ACTIVE) != 0) {
                                        lastRemoteVoiceMs = SystemClock.elapsedRealtime()
                                    }
                                    if (!wasPlayingRemoteVoice) {
                                        AudioCueMixer.applyFade(outPcm, fadeIn = true)
                                    }
                                    if ((result.flags and RideComProtocol.FLAG_TALKSPURT_END) != 0) {
                                        AudioCueMixer.applyFade(outPcm, fadeIn = false)
                                    }
                                }
                            } catch (_: Throwable) {
                                outPcm.fill(0)
                            }
                        }
                        is PopResult.FecRecovery -> {
                            consecutiveVoicePlc = 0
                            try {
                                if (vCodec.decodeFec(result.nextPayload, outPcm) > 0) {
                                    hasRemoteVoice = true
                                    if (!wasPlayingRemoteVoice) {
                                        AudioCueMixer.applyFade(outPcm, fadeIn = true)
                                    }
                                }
                            } catch (_: Throwable) {
                                outPcm.fill(0)
                            }
                        }
                        is PopResult.Missing -> {
                            if (consecutiveVoicePlc < 3) {
                                consecutiveVoicePlc++
                                try {
                                    if (vCodec.decodePlc(outPcm) > 0) {
                                        hasRemoteVoice = true
                                        if (consecutiveVoicePlc >= 2) {
                                            AudioCueMixer.applyFade(outPcm, fadeIn = false)
                                        }
                                    }
                                } catch (_: Throwable) {
                                    outPcm.fill(0)
                                }
                            } else {
                                outPcm.fill(0)
                            }
                        }
                        is PopResult.Buffering -> {
                            consecutiveVoicePlc = 0
                            outPcm.fill(0)
                        }
                    }

                    if (!hasRemoteVoice) {
                        outPcm.fill(0)
                    } else {
                        applyRxComfortCeiling(outPcm)
                    }
                    wasPlayingRemoteVoice = hasRemoteVoice

                    // 2. Decode Remote Music Stream (PacketType.MUSIC) & mix with receiver-side Auto-Ducking
                    var hasRemoteMusic = false
                    when (val mRes = musicJitterBuffer.pop()) {
                        is PopResult.Frame -> {
                            consecutiveMusicPlc = 0
                            try {
                                if (mCodec.decode(mRes.payload, musicDecodeBuf) > 0) {
                                    hasRemoteMusic = true
                                    lastRemoteMusicMs = SystemClock.elapsedRealtime()
                                    if (!wasPlayingRemoteMusic) {
                                        AudioCueMixer.applyFade(musicDecodeBuf, fadeIn = true)
                                    }
                                    if ((mRes.flags and RideComProtocol.FLAG_TALKSPURT_END) != 0) {
                                        AudioCueMixer.applyFade(musicDecodeBuf, fadeIn = false)
                                    }
                                }
                            } catch (_: Throwable) {}
                        }
                        is PopResult.FecRecovery -> {
                            consecutiveMusicPlc = 0
                            try {
                                if (mCodec.decodeFec(mRes.nextPayload, musicDecodeBuf) > 0) {
                                    hasRemoteMusic = true
                                    lastRemoteMusicMs = SystemClock.elapsedRealtime()
                                    if (!wasPlayingRemoteMusic) {
                                        AudioCueMixer.applyFade(musicDecodeBuf, fadeIn = true)
                                    }
                                }
                            } catch (_: Throwable) {}
                        }
                        is PopResult.Missing -> {
                            if (consecutiveMusicPlc < 6) {
                                consecutiveMusicPlc++
                                try {
                                    if (mCodec.decodePlc(musicDecodeBuf) > 0) {
                                        hasRemoteMusic = true
                                        if (consecutiveMusicPlc >= 4) {
                                            val taper = when (consecutiveMusicPlc) {
                                                4 -> 0.78f
                                                5 -> 0.52f
                                                else -> 0.26f
                                            }
                                            for (i in musicDecodeBuf.indices) {
                                                musicDecodeBuf[i] = (musicDecodeBuf[i] * taper).toInt().toShort()
                                            }
                                            if (consecutiveMusicPlc >= 6) {
                                                AudioCueMixer.applyFade(musicDecodeBuf, fadeIn = false)
                                            }
                                        }
                                    }
                                } catch (_: Throwable) {}
                            }
                        }
                        is PopResult.Buffering -> {
                            consecutiveMusicPlc = 0
                        }
                    }
                    wasPlayingRemoteMusic = hasRemoteMusic

                    if (hasRemoteMusic) {
                        val prevDuck = rxMusicDuckGain
                        val targetDuck = if (hasRemoteVoice || wasTransmittingVoice) 0.38f else 1.0f
                        val alpha = if (targetDuck < rxMusicDuckGain) 0.35f else 0.06f
                        rxMusicDuckGain += (targetDuck - rxMusicDuckGain) * alpha
                        if (prevDuck < 0.999f || rxMusicDuckGain < 0.999f) {
                            val invLen = 1.0f / musicDecodeBuf.size.toFloat()
                            for (i in musicDecodeBuf.indices) {
                                val g = prevDuck + (rxMusicDuckGain - prevDuck) * (i * invLen)
                                musicDecodeBuf[i] = (musicDecodeBuf[i] * g).toInt().toShort()
                            }
                        }
                        SystemAudioSharer.mixInto(outPcm, musicDecodeBuf)
                    }

                    // 3. Mix in-helmet connection/mute chimes
                    cueMixer.mixInto(outPcm)
                },
                onRouteChanged = { route ->
                    _state.update { it.copy(audioRoute = route) }
                }
            )

            _state.update {
                it.copy(
                    active = true,
                    peerIp = targetIp ?: "",
                    peerConnected = false,
                    errorMessage = null
                )
            }
        } catch (t: Throwable) {
            Log.e("RideComService", "Failed to start intercom", t)
            val errMsg = t.message ?: "Failed to start audio/network engine"
            stopIntercom()
            _state.update { it.copy(errorMessage = errMsg) }
            stopSelf()
        }
    }

    private fun applyRxComfortCeiling(pcm: ShortArray) {
        // Ear-comfort safety limiter: transparent up to -5.2 dBFS (18000), smooth ceiling at -3.1 dBFS (22900)
        for (i in pcm.indices) {
            val s = pcm[i].toInt()
            val absS = kotlin.math.abs(s)
            if (absS > 18000) {
                val sign = if (s >= 0) 1 else -1
                val excess = (absS - 18000).toDouble() / 4900.0
                val soft = 18000 + (4900.0 * kotlin.math.tanh(excess)).toInt()
                pcm[i] = (sign * soft).coerceIn(-22900, 22900).toShort()
            }
        }
    }

    private fun stopIntercom() {
        musicTxRunning = false
        musicTxThread?.interrupt()
        try { musicTxThread?.join(200) } catch (_: Throwable) {}
        musicTxThread = null
        musicTxQueue.clear()
        systemAudioSharer.stop()
        cueMixer.clear()
        voxGate.reset()
        audioEngine?.stop(); audioEngine = null
        udpClient?.stop(); udpClient = null
        voiceCodec?.release(); voiceCodec = null
        musicCodec?.release(); musicCodec = null
        windDsp?.release(); windDsp = null
        voiceJitterBuffer.reset()
        musicJitterBuffer.reset()
        wasTransmittingVoice = false
        lastNotifLabel = ""
        releaseLocks()
        _state.update {
            it.copy(
                active = false,
                peerConnected = false,
                voxOpen = false,
                inputLevelDb = -90f,
                rttMs = 0,
                packetLossPct = 0f,
                appAudioSharing = false,
                appAudioActiveSignal = false,
                remoteMusicPlaying = false
            )
        }
    }

    fun toggleMute() {
        val nextMuted = !_state.value.muted
        cueMixer.play(if (nextMuted) CueTone.MUTE_ON else CueTone.MUTE_OFF)
        _state.update { it.copy(muted = nextMuted) }
    }

    fun setPttMode(enabled: Boolean) {
        _state.update { it.copy(pttMode = enabled, pttPressed = false) }
    }

    fun setPttPressed(pressed: Boolean) {
        _state.update { it.copy(pttPressed = pressed) }
    }

    fun setVoxThreshold(db: Float) {
        voxGate.thresholdDb = db
        prefs.voxThresholdDb = db
        val s = _state.value
        _state.update {
            it.copy(
                voxThresholdDb = db,
                effectiveGateDb = voxGate.effectiveThresholdDb(s.windMode, s.noiseFloorDb)
            )
        }
    }

    fun setWindMode(mode: WindMode) {
        windDsp?.setMode(mode)
        audioEngine?.setHardwareNoiseSuppressor(mode == WindMode.OFF)
        prefs.windMode = mode
        _state.update {
            it.copy(
                windMode = mode,
                effectiveGateDb = voxGate.effectiveThresholdDb(mode, it.noiseFloorDb)
            )
        }
    }

    fun setJitterPreset(preset: JitterPreset) {
        voiceJitterBuffer.setPreset(preset)
        prefs.jitterPreset = preset
        _state.update { it.copy(jitterPreset = preset, bufferMs = voiceJitterBuffer.currentBufferMs()) }
    }

    fun setBitrateKbps(kbps: Int) {
        voiceCodec?.setBitrate(kbps * 1000)
        prefs.bitrateKbps = kbps
        _state.update { it.copy(bitrateKbps = kbps) }
    }

    fun setAudioCuesEnabled(enabled: Boolean) {
        cueMixer.enabled = enabled
        prefs.audioCuesEnabled = enabled
        _state.update { it.copy(audioCuesEnabled = enabled) }
    }

    fun setMusicVolume(vol: Float) {
        val clamped = vol.coerceIn(0.05f, 2.00f)
        systemAudioSharer.volume = clamped
        prefs.musicVolume = clamped
        _state.update { it.copy(musicVolume = clamped) }
    }

    fun startAppAudioShare(resultCode: Int, data: Intent): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return false
        return try {
            val s = _state.value
            val statusLabel = if (s.peerConnected) {
                "Connected: ${s.peerName.ifBlank { s.peerIp }} • Sharing Audio"
            } else {
                "Auto-Scanning Riders... • Sharing Audio"
            }
            startForeground(
                NOTIF_ID,
                buildNotification(statusLabel),
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE or ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION
            )
            lastNotifLabel = statusLabel
            val mpm = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
            val projection = mpm.getMediaProjection(resultCode, data)
            if (projection == null) {
                stopAppAudioShare()
                return false
            }
            systemAudioSharer.volume = _state.value.musicVolume
            val ok = systemAudioSharer.start(
                projection = projection,
                onMusicFrame = { frame -> enqueueMusicTx(MusicTxTask(frame)) },
                onMusicStreamIdle = { enqueueMusicTx(MusicTxTask(null)) },
                onProjectionStopped = { stopAppAudioShare() }
            )
            if (!ok) {
                stopAppAudioShare()
                return false
            }
            _state.update { it.copy(appAudioSharing = true) }
            true
        } catch (_: Throwable) {
            stopAppAudioShare()
            false
        }
    }

    fun stopAppAudioShare() {
        systemAudioSharer.stop()
        enqueueMusicTx(MusicTxTask(null))
        _state.update { it.copy(appAudioSharing = false, appAudioActiveSignal = false) }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q && _state.value.active) {
            try {
                val s = _state.value
                val label = if (s.peerConnected) "Connected: ${s.peerName.ifBlank { s.peerIp }}" else "Auto-Scanning Riders on UDP :50000..."
                lastNotifLabel = label
                startForeground(
                    NOTIF_ID,
                    buildNotification(label),
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
                )
            } catch (_: Throwable) {}
        }
    }

    fun toggleAudioRoute() {
        val nextBt = !_state.value.preferBluetooth
        val route = audioEngine?.switchRoute(nextBt)
            ?: if (nextBt) AudioRoute.BLUETOOTH_HFP else AudioRoute.SPEAKER
        _state.update { it.copy(preferBluetooth = nextBt, audioRoute = route) }
    }

    @Suppress("DEPRECATION")
    private fun acquireLocks() {
        val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
        wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "RideCom::IntercomWakeLock")
            .apply {
                setReferenceCounted(false)
                acquire()
            }

        val wm = applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
        // Always use WIFI_MODE_FULL_HIGH_PERF: Android 10+ disables LOW_LATENCY the instant the screen turns off.
        wifiLock = wm.createWifiLock(WifiManager.WIFI_MODE_FULL_HIGH_PERF, "RideCom::HotspotKeepAliveWifiLock")
            .apply {
                setReferenceCounted(false)
                acquire()
            }
        acquireMulticastLockIfNeeded()

        // Passively observe Wi-Fi availability and bind RideCom's UDP socket to Wi-Fi without calling
        // requestNetwork (which can trigger Android to drop/re-associate the iPhone Hotspot link).
        try {
            val cm = getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
            activeWifiNetwork = cm.allNetworks.firstOrNull { net ->
                cm.getNetworkCapabilities(net)?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true
            }
            val req = NetworkRequest.Builder()
                .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
                .build()
            val cb = object : ConnectivityManager.NetworkCallback() {
                override fun onAvailable(network: Network) {
                    activeWifiNetwork = network
                    udpClient?.bindToNetwork(network)
                    val gw = PeerDiscovery.getDefaultGatewayIp(this@IntercomService)
                    if (!gw.isNullOrBlank()) udpClient?.updateGatewayHint(gw)
                }

                override fun onLost(network: Network) {
                    if (activeWifiNetwork == network) {
                        activeWifiNetwork = null
                        udpClient?.bindToNetwork(null)
                    }
                }
            }
            wifiNetworkCallback = cb
            cm.registerNetworkCallback(req, cb)
        } catch (_: Throwable) {}
    }

    private fun acquireMulticastLockIfNeeded() {
        try {
            if (multicastLock?.isHeld == true) return
            val wm = applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
            val lock = multicastLock ?: wm.createMulticastLock("RideCom::IntercomBroadcastLock").apply {
                setReferenceCounted(false)
            }
            lock.acquire()
            multicastLock = lock
        } catch (_: Throwable) {}
    }

    private fun releaseMulticastLockOnly() {
        try {
            if (multicastLock?.isHeld == true) {
                multicastLock?.release()
            }
        } catch (_: Throwable) {}
        multicastLock = null
    }

    private fun releaseLocks() {
        wifiNetworkCallback?.let { cb ->
            try {
                val cm = getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
                cm.unregisterNetworkCallback(cb)
            } catch (_: Throwable) {}
        }
        wifiNetworkCallback = null
        activeWifiNetwork = null
        try { if (multicastLock?.isHeld == true) multicastLock?.release() } catch (_: Throwable) {}
        try { if (wakeLock?.isHeld == true) wakeLock?.release() } catch (_: Throwable) {}
        try { if (wifiLock?.isHeld == true) wifiLock?.release() } catch (_: Throwable) {}
        multicastLock = null
        wakeLock = null
        wifiLock = null
    }

    private fun createNotificationChannel() {
        val channel = NotificationChannel(
            CHANNEL_ID,
            "RideCom Active Intercom",
            NotificationManager.IMPORTANCE_LOW
        ).apply {
            description = "Keeps RideCom audio active while screen is locked"
        }
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(channel)
    }

    private fun buildNotification(statusText: String): Notification {
        val openIntent = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val muteIntent = PendingIntent.getService(
            this,
            1,
            Intent(this, IntercomService::class.java).apply { action = ACTION_TOGGLE_MUTE },
            PendingIntent.FLAG_IMMUTABLE
        )
        val stopIntent = PendingIntent.getService(
            this,
            2,
            Intent(this, IntercomService::class.java).apply { action = ACTION_STOP },
            PendingIntent.FLAG_IMMUTABLE
        )

        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle("RideCom Intercom")
            .setContentText(statusText)
            .setSmallIcon(android.R.drawable.ic_btn_speak_now)
            .setOngoing(true)
            .setContentIntent(openIntent)
            .addAction(android.R.drawable.ic_lock_silent_mode, "Mute", muteIntent)
            .addAction(android.R.drawable.ic_menu_close_clear_cancel, "End", stopIntent)
            .build()
    }

    private fun updateNotification(statusText: String) {
        if (statusText == lastNotifLabel) return
        lastNotifLabel = statusText
        val nm = getSystemService(NotificationManager::class.java)
        nm.notify(NOTIF_ID, buildNotification(statusText))
    }

    override fun onDestroy() {
        stopIntercom()
        instance = null
        super.onDestroy()
    }

    companion object {
        const val ACTION_START = "com.ridecom.START"
        const val ACTION_STOP = "com.ridecom.STOP"
        const val ACTION_TOGGLE_MUTE = "com.ridecom.TOGGLE_MUTE"
        const val EXTRA_TARGET_IP = "target_ip"
        const val EXTRA_DEVICE_NAME = "device_name"
        const val EXTRA_EXPECTED_PEER_NAME = "expected_peer_name"

        private const val CHANNEL_ID = "ridecom_intercom_channel"
        private const val NOTIF_ID = 1001

        @Volatile
        var instance: IntercomService? = null
            private set

        private val _state = MutableStateFlow(IntercomState())
        val state: StateFlow<IntercomState> = _state.asStateFlow()

        fun hydratePrefs(prefs: RideComPrefs) {
            if (_state.value.active) return
            _state.update {
                it.copy(
                    voxThresholdDb = prefs.voxThresholdDb,
                    jitterPreset = prefs.jitterPreset,
                    windMode = prefs.windMode,
                    bufferMs = prefs.jitterPreset.targetFrames * RideComProtocol.FRAME_MS,
                    bitrateKbps = prefs.bitrateKbps,
                    audioCuesEnabled = prefs.audioCuesEnabled,
                    musicVolume = prefs.musicVolume
                )
            }
        }

        fun start(context: Context, targetIp: String?, deviceName: String, expectedPeerName: String? = null) {
            val intent = Intent(context, IntercomService::class.java).apply {
                action = ACTION_START
                putExtra(EXTRA_TARGET_IP, targetIp)
                putExtra(EXTRA_DEVICE_NAME, deviceName)
                if (!expectedPeerName.isNullOrBlank()) {
                    putExtra(EXTRA_EXPECTED_PEER_NAME, expectedPeerName)
                }
            }
            context.startForegroundService(intent)
        }

        fun stop(context: Context) {
            val intent = Intent(context, IntercomService::class.java).apply {
                action = ACTION_STOP
            }
            context.startService(intent)
        }

        fun updateJitterPreset(prefs: RideComPrefs, preset: JitterPreset) {
            val activeSvc = instance
            if (activeSvc != null) {
                activeSvc.setJitterPreset(preset)
            } else {
                prefs.jitterPreset = preset
                _state.update { it.copy(jitterPreset = preset, bufferMs = preset.targetFrames * RideComProtocol.FRAME_MS) }
            }
        }

        fun updateBitrateKbps(prefs: RideComPrefs, kbps: Int) {
            val activeSvc = instance
            if (activeSvc != null) {
                activeSvc.setBitrateKbps(kbps)
            } else {
                prefs.bitrateKbps = kbps
                _state.update { it.copy(bitrateKbps = kbps) }
            }
        }

        fun updateAudioCues(prefs: RideComPrefs, enabled: Boolean) {
            val activeSvc = instance
            if (activeSvc != null) {
                activeSvc.setAudioCuesEnabled(enabled)
            } else {
                prefs.audioCuesEnabled = enabled
                _state.update { it.copy(audioCuesEnabled = enabled) }
            }
        }
    }
}
