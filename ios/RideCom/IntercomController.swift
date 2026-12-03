import AVFoundation
import Foundation
import UIKit

@MainActor
final class IntercomController: ObservableObject {
    @Published var active = false
    @Published var peerConnected = false
    @Published var peerName = ""
    @Published var peerIp = ""
    @Published var muted = false
    @Published var pttMode = false
    @Published var pttPressed = false
    @Published var voxOpen = false
    @Published var inputLevelDb: Float = -90.0
    @Published var noiseFloorDb: Float = -52.0
    @Published var effectiveGateDb: Float = -46.0
    @Published var voxThresholdDb: Float = -46.0 {
        didSet {
            voxGate.thresholdDb = voxThresholdDb
            effectiveGateDb = voxGate.effectiveThresholdDb(windMode: windMode, noiseFloorDb: noiseFloorDb)
            UserDefaults.standard.set(voxThresholdDb, forKey: "ridecom_vox_db_v2")
        }
    }
    @Published var windMode: WindMode = .cruise {
        didSet {
            windDsp.setMode(windMode)
            audioEngine.setHardwareVoiceProcessing(windMode == .off)
            stateLock.lock()
            txWindMode = windMode
            stateLock.unlock()
            effectiveGateDb = voxGate.effectiveThresholdDb(windMode: windMode, noiseFloorDb: noiseFloorDb)
            UserDefaults.standard.set(windMode.rawValue, forKey: "ridecom_wind_mode")
        }
    }
    @Published var rttMs = 0
    @Published var packetLossPct: Float = 0.0
    @Published var bufferMs = 60
    @Published var jitterPreset: JitterPreset = .auto {
        didSet {
            voiceJitterBuffer.setPreset(jitterPreset)
            bufferMs = voiceJitterBuffer.currentBufferMs()
            UserDefaults.standard.set(jitterPreset.rawValue, forKey: "ridecom_jitter_preset")
        }
    }
    @Published var bitrateKbps: Int = 24 {
        didSet {
            voiceCodec?.setBitrate(bitrateKbps * 1000)
            UserDefaults.standard.set(bitrateKbps, forKey: "ridecom_bitrate_kbps")
        }
    }
    @Published var audioRoute: AudioRouteKind = .speaker
    @Published var preferBluetooth = true
    @Published var audioCuesEnabled: Bool = true {
        didSet {
            cueMixer.enabled = audioCuesEnabled
            UserDefaults.standard.set(audioCuesEnabled, forKey: "ridecom_audio_cues")
        }
    }
    @Published var deviceName: String = UIDevice.current.name {
        didSet { UserDefaults.standard.set(deviceName, forKey: "ridecom_device_name") }
    }
    @Published var lastPeerIp: String = ""
    @Published var lastPeerName: String = ""
    @Published var localIp: String? = PeerDiscovery.getLocalWifiIp()
    @Published var errorMessage: String?

    @Published var musicLoaded = false
    @Published var musicPlaying = false
    @Published var musicTrackTitle = ""
    @Published var remoteMusicPlaying = false
    @Published var musicVolume: Float = 1.0 {
        didSet {
            musicSharer.volume = musicVolume
            UserDefaults.standard.set(musicVolume, forKey: "ridecom_music_vol_v3")
        }
    }

    let discovery = PeerDiscovery()

    private let audioEngine = AudioEngine()
    private let voiceJitterBuffer = JitterBuffer()
    private let musicJitterBuffer = JitterBuffer(preset: .stable, isMusicStream: true)
    private let voxGate = VoxGate()
    private let windDsp = WindDsp(initialMode: .cruise)
    private let cueMixer = AudioCueMixer()
    private let musicSharer = MusicSharer()
    private var voiceCodec: OpusCodec?
    private var musicCodec: OpusCodec?
    private var udpManager: UdpIntercomManager?
    private var playbackOutBuffer: AVAudioPCMBuffer?
    private var playbackSilenceBuffer: AVAudioPCMBuffer?
    private var playbackVoiceScratch = [Float](repeating: 0, count: RideComProtocol.frameSamples)
    private var playbackMusicScratch = [Float](repeating: 0, count: RideComProtocol.frameSamples)
    private let voiceTxQueue = DispatchQueue(label: "com.ridecom.voice.tx", qos: .userInteractive)
    private let musicTxQueue = DispatchQueue(label: "com.ridecom.music.tx", qos: .userInteractive)

    private let stateLock = NSLock()
    private var txMuted = false
    private var pendingVoiceFrames = 0
    private var txSyntheticMs: Double = 0
    private var txPttMode = false
    private var txPttPressed = false
    private var txWindMode: WindMode = .cruise
    private var txLocalVoiceActive = false
    private var localSpeakingForDuck = false
    private var voicePreRoll = [[Float]](repeating: [Float](repeating: 0, count: RideComProtocol.frameSamples), count: 3)
    private var voicePreRollCount = 0
    private var voicePreRollWrite = 0
    private var wasTransmittingVoice = false
    private var wasTransmittingMusic = false
    private var consecutiveVoicePlc = 0
    private var consecutiveMusicPlc = 0
    private var wasPeerConnected = false
    private var wasPlayingRemoteVoice = false
    private var wasPlayingRemoteMusic = false
    private var rxMusicDuckGain: Float = 1.0
    private var localMusicDuckGain: Float = 1.0
    private var lastRemoteVoiceMs: Double = 0
    private var lastRemoteMusicMs: Double = 0
    private var uiTick = 0

    init() {
        let ud = UserDefaults.standard
        if let savedName = ud.string(forKey: "ridecom_device_name"), !savedName.isEmpty {
            deviceName = savedName
        }
        lastPeerIp = ud.string(forKey: "ridecom_last_ip") ?? ""
        lastPeerName = ud.string(forKey: "ridecom_last_peer_name") ?? ""

        if ud.object(forKey: "ridecom_vox_db_v2") != nil {
            voxThresholdDb = ud.float(forKey: "ridecom_vox_db_v2")
        }
        if ud.object(forKey: "ridecom_wind_mode") != nil,
           let mode = WindMode(rawValue: ud.integer(forKey: "ridecom_wind_mode")) {
            windMode = mode
        }
        if let savedPreset = ud.string(forKey: "ridecom_jitter_preset"),
           let preset = JitterPreset(rawValue: savedPreset) {
            jitterPreset = preset
        }
        if ud.object(forKey: "ridecom_bitrate_kbps") != nil {
            let savedBr = ud.integer(forKey: "ridecom_bitrate_kbps")
            if [16, 24, 32].contains(savedBr) {
                bitrateKbps = savedBr
            }
        }
        if ud.object(forKey: "ridecom_audio_cues") != nil {
            audioCuesEnabled = ud.bool(forKey: "ridecom_audio_cues")
        }
        if ud.object(forKey: "ridecom_music_vol_v3") != nil {
            musicVolume = ud.float(forKey: "ridecom_music_vol_v3")
        }

        voxGate.thresholdDb = voxThresholdDb
        windDsp.setMode(windMode)
        txWindMode = windMode
        effectiveGateDb = voxGate.effectiveThresholdDb(windMode: windMode, noiseFloorDb: noiseFloorDb)
        voiceJitterBuffer.setPreset(jitterPreset)
        musicJitterBuffer.setPreset(.stable)
        bufferMs = voiceJitterBuffer.currentBufferMs()
        cueMixer.enabled = audioCuesEnabled
        musicSharer.volume = musicVolume

        discovery.start(deviceName: deviceName)
    }

    func refreshNetwork() {
        localIp = PeerDiscovery.getLocalWifiIp()
        if !active {
            discovery.start(deviceName: deviceName)
        }
    }

    private nonisolated func pushUnpacked(packet: RideComPacket, to targetBuffer: JitterBuffer) {
        let frames = RideComProtocol.unpackFrames(payload: packet.payload, flags: packet.flags)
        for i in stride(from: frames.count - 1, through: 0, by: -1) {
            let frame = frames[i]
            if frame.isEmpty { continue }
            let frameSeq = packet.sequence &- UInt16(truncatingIfNeeded: i)
            let frameFlags = i > 0 ? (packet.flags & ~RideComProtocol.flagTalkspurtEnd) : packet.flags
            targetBuffer.push(seq: frameSeq, payload: frame, flags: frameFlags)
        }
    }

    func start(targetIp: String?, expectedPeerName: String? = nil) {
        guard !active else { return }
        errorMessage = nil

        if let ip = targetIp, !ip.isEmpty {
            lastPeerIp = ip
            UserDefaults.standard.set(ip, forKey: "ridecom_last_ip")
        }

        do {
            let vCodec = try OpusCodec(bitrateBps: bitrateKbps * 1000, isMusic: false)
            let mCodec = try OpusCodec(bitrateBps: 44000, isMusic: true)
            voiceCodec = vCodec
            musicCodec = mCodec
            let frameCap = AVAudioFrameCount(RideComProtocol.frameSamples)
            let preOut = AVAudioPCMBuffer(pcmFormat: vCodec.format, frameCapacity: frameCap)!
            preOut.frameLength = frameCap
            playbackOutBuffer = preOut
            playbackSilenceBuffer = vCodec.makeSilenceBuffer()

            voiceJitterBuffer.reset()
            voiceJitterBuffer.setPreset(jitterPreset)
            musicJitterBuffer.reset()
            musicJitterBuffer.setPreset(.stable)
            voxGate.reset()
            voxGate.thresholdDb = voxThresholdDb
            windDsp.setMode(windMode)
            cueMixer.enabled = audioCuesEnabled
            cueMixer.clear()

            stateLock.lock()
            txMuted = muted
            txPttMode = pttMode
            txPttPressed = pttPressed
            txWindMode = windMode
            txLocalVoiceActive = false
            localSpeakingForDuck = false
            voicePreRollCount = 0
            voicePreRollWrite = 0
            wasTransmittingVoice = false
            wasTransmittingMusic = false
            pendingVoiceFrames = 0
            txSyntheticMs = 0
            consecutiveVoicePlc = 0
            consecutiveMusicPlc = 0
            wasPeerConnected = false
            wasPlayingRemoteVoice = false
            wasPlayingRemoteMusic = false
            rxMusicDuckGain = 1.0
            localMusicDuckGain = 1.0
            lastRemoteVoiceMs = 0
            lastRemoteMusicMs = 0
            stateLock.unlock()

            let udp = UdpIntercomManager(localName: deviceName)
            udpManager = udp

            try udp.start(
                targetHost: targetIp,
                expectedPeerName: expectedPeerName,
                onAudioPacket: { [weak self] packet in
                    guard let self = self else { return }
                    self.pushUnpacked(packet: packet, to: self.voiceJitterBuffer)
                },
                onMusicPacket: { [weak self] packet in
                    guard let self = self else { return }
                    self.pushUnpacked(packet: packet, to: self.musicJitterBuffer)
                },
                onPeerUpdate: { [weak self] connected, name, ip, rtt in
                    guard let self = self else { return }
                    self.stateLock.lock()
                    let prevConn = self.wasPeerConnected
                    if connected && !prevConn {
                        self.wasPeerConnected = true
                        self.cueMixer.play(.connected)
                    } else if !connected && prevConn {
                        self.wasPeerConnected = false
                        self.cueMixer.play(.disconnected)
                    }
                    self.stateLock.unlock()

                    let loss = self.voiceJitterBuffer.packetLossPercent()
                    let buf = self.voiceJitterBuffer.currentBufferMs()
                    Task { @MainActor in
                        self.peerConnected = connected
                        self.peerName = name
                        self.peerIp = ip
                        self.rttMs = rtt
                        self.packetLossPct = loss
                        self.bufferMs = buf
                        if connected && !ip.isEmpty {
                            self.lastPeerIp = ip
                            UserDefaults.standard.set(ip, forKey: "ridecom_last_ip")
                            if !name.isEmpty {
                                self.lastPeerName = name
                                UserDefaults.standard.set(name, forKey: "ridecom_last_peer_name")
                            }
                        }
                    }
                }
            )

            try audioEngine.start(
                preferBluetooth: preferBluetooth,
                enableHardwareVp: windMode == .off,
                onCaptureFrame: { [weak self] pcmBuffer in
                    self?.handleCapture(pcmBuffer)
                },
                onNeedPlaybackFrame: { [weak self] in
                    self?.providePlaybackBuffer() ?? vCodec.makeSilenceBuffer()
                },
                onRouteChanged: { [weak self] route in
                    Task { @MainActor in
                        self?.audioRoute = route
                    }
                }
            )

            peerIp = targetIp ?? ""
            peerConnected = false
            active = true
            discovery.stop()
        } catch {
            stop()
            errorMessage = error.localizedDescription
        }
    }

    func stop() {
        musicSharer.stop()
        cueMixer.clear()
        voxGate.reset()
        audioEngine.stop()
        udpManager?.stop()
        udpManager = nil
        voiceCodec = nil
        musicCodec = nil
        playbackOutBuffer = nil
        playbackSilenceBuffer = nil
        voiceJitterBuffer.reset()
        musicJitterBuffer.reset()

        stateLock.lock()
        txLocalVoiceActive = false
        localSpeakingForDuck = false
        wasTransmittingVoice = false
        wasTransmittingMusic = false
        pendingVoiceFrames = 0
        txSyntheticMs = 0
        consecutiveVoicePlc = 0
        consecutiveMusicPlc = 0
        stateLock.unlock()

        active = false
        peerConnected = false
        voxOpen = false
        inputLevelDb = -90.0
        rttMs = 0
        packetLossPct = 0.0
        musicLoaded = false
        musicPlaying = false
        musicTrackTitle = ""
        remoteMusicPlaying = false
        discovery.start(deviceName: deviceName)
    }

    func toggleMute() {
        muted.toggle()
        cueMixer.play(muted ? .muteOn : .muteOff)
        syncTxFlags()
    }

    func setPttMode(_ enabled: Bool) {
        pttMode = enabled
        pttPressed = false
        syncTxFlags()
    }

    func setPttPressed(_ pressed: Bool) {
        pttPressed = pressed
        syncTxFlags()
    }

    func toggleAudioRoute() {
        preferBluetooth.toggle()
        audioEngine.switchRoute(preferBluetooth: preferBluetooth)
    }

    func loadMusic(url: URL, customTitle: String? = nil) {
        do {
            try musicSharer.loadAndPlay(url: url, customTitle: customTitle)
            musicLoaded = musicSharer.isLoaded
            musicPlaying = musicSharer.isPlaying
            musicTrackTitle = musicSharer.trackTitle
            errorMessage = nil
        } catch {
            errorMessage = error.localizedDescription
        }
    }

    func toggleMusicPlayPause() {
        musicPlaying = musicSharer.togglePlayPause()
    }

    func stopMusic() {
        musicSharer.stop()
        musicLoaded = false
        musicPlaying = false
        musicTrackTitle = ""
    }

    private func syncTxFlags() {
        stateLock.lock()
        txMuted = muted
        txPttMode = pttMode
        txPttPressed = pttPressed
        txWindMode = windMode
        stateLock.unlock()
    }

    private func handleCapture(_ buffer: AVAudioPCMBuffer) {
        guard let ch = buffer.floatChannelData?[0] else { return }
        let n = min(Int(buffer.frameLength), RideComProtocol.frameSamples)
        guard n == RideComProtocol.frameSamples else { return }

        stateLock.lock()
        if pendingVoiceFrames >= 32 {
            stateLock.unlock()
            return
        }
        pendingVoiceFrames += 1
        stateLock.unlock()

        let captured = Array(UnsafeBufferPointer(start: ch, count: RideComProtocol.frameSamples))
        voiceTxQueue.async { [weak self] in
            self?.processCapturedVoiceFrame(captured)
        }
    }

    private func processCapturedVoiceFrame(_ samples: [Float]) {
        defer {
            stateLock.lock()
            if pendingVoiceFrames > 0 { pendingVoiceFrames -= 1 }
            stateLock.unlock()
        }

        var working = samples
        let wallNowMs = ProcessInfo.processInfo.systemUptime * 1000.0
        stateLock.lock()
        let isMuted = txMuted
        let isPttMode = txPttMode
        let isPttHeld = txPttPressed
        let activeWindMode = txWindMode
        let peerSpeaking = (wallNowMs - lastRemoteVoiceMs) < 550.0
        let prevTxVoice = wasTransmittingVoice
        let remMusicActive = (wallNowMs - lastRemoteMusicMs) < 600.0
        if txSyntheticMs <= 0 || abs(wallNowMs - txSyntheticMs) > 600.0 {
            txSyntheticMs = wallNowMs
        } else {
            txSyntheticMs += Double(RideComProtocol.frameMs)
        }
        let frameNowMs = txSyntheticMs
        stateLock.unlock()

        // 1. Run Motorcycle Wind & Traffic Noise Suppressor DSP
        windDsp.processInPlace(&working)
        let filteredDb = windDsp.lastFilteredDb
        let floorDb = windDsp.lastNoiseFloorDb
        let speechConf = windDsp.lastSpeechConfidence

        // 2. Evaluate Harmonic-Aware Adaptive SNR VOX gate
        let gateOpen = voxGate.processWithDsp(
            filteredDb: filteredDb,
            noiseFloorDb: floorDb,
            windMode: activeWindMode,
            speechConfidence: speechConf,
            remoteSpeaking: peerSpeaking,
            nowMs: frameNowMs
        )

        let shouldTxVoice: Bool
        if isMuted {
            shouldTxVoice = false
        } else if isPttMode {
            shouldTxVoice = isPttHeld
        } else {
            shouldTxVoice = gateOpen
        }

        let speakingForDuck = shouldTxVoice && filteredDb >= max(floorDb + 3.0, -45.0)
        stateLock.lock()
        txLocalVoiceActive = shouldTxVoice
        localSpeakingForDuck = speakingForDuck
        stateLock.unlock()

        // 3. Transmit Voice Stream (PacketType.audio) on dedicated voiceTxQueue
        if let vCodec = voiceCodec {
            var flags: UInt8 = RideComProtocol.flagVoiceActive
            if isPttMode && isPttHeld {
                flags |= RideComProtocol.flagPttActive
            }
            if shouldTxVoice {
                if !prevTxVoice {
                    stateLock.lock()
                    wasTransmittingVoice = true
                    let prCount = voicePreRollCount
                    let startSlot = (prCount == 3) ? voicePreRollWrite : 0
                    var prFrames: [[Float]] = []
                    for p in 0..<prCount {
                        var pr = voicePreRoll[(startSlot + p) % 3]
                        if prCount == 3 {
                            let gStart: Float = (p == 0) ? 0.30 : ((p == 1) ? 0.60 : 0.90)
                            let gEnd: Float = (p == 0) ? 0.60 : ((p == 1) ? 0.90 : 1.00)
                            let invLen: Float = 1.0 / Float(pr.count)
                            for k in 0..<pr.count {
                                pr[k] *= gStart + (gEnd - gStart) * (Float(k) * invLen)
                            }
                        } else if p == 0 {
                            AudioCueMixer.applyFade(&pr, fadeIn: true)
                        }
                        prFrames.append(pr)
                    }
                    voicePreRollCount = 0
                    voicePreRollWrite = 0
                    stateLock.unlock()

                    for pr in prFrames {
                        if let opusPr = vCodec.encode(samples: pr) {
                            udpManager?.sendAudio(opusPayload: opusPr, flags: flags)
                        }
                    }
                }
                if let opus = vCodec.encode(samples: working) {
                    udpManager?.sendAudio(opusPayload: opus, flags: flags)
                }
            } else {
                if prevTxVoice {
                    stateLock.lock()
                    wasTransmittingVoice = false
                    stateLock.unlock()

                    if let opus = vCodec.encodeSilence() {
                        udpManager?.sendAudio(opusPayload: opus, flags: RideComProtocol.flagTalkspurtEnd)
                    }
                }
                stateLock.lock()
                for i in 0..<RideComProtocol.frameSamples {
                    voicePreRoll[voicePreRollWrite][i] = working[i]
                }
                voicePreRollWrite = (voicePreRollWrite + 1) % 3
                if voicePreRollCount < 3 { voicePreRollCount += 1 }
                stateLock.unlock()
            }
        }

        uiTick += 1
        if uiTick >= 3 {
            uiTick = 0
            let effGate = voxGate.effectiveThresholdDb(
                windMode: activeWindMode,
                noiseFloorDb: floorDb,
                remoteSpeaking: peerSpeaking
            )
            Task { @MainActor [weak self] in
                self?.inputLevelDb = filteredDb
                self?.noiseFloorDb = floorDb
                self?.effectiveGateDb = effGate
                self?.voxOpen = shouldTxVoice
                self?.remoteMusicPlaying = remMusicActive
            }
        }
    }

    private func providePlaybackBuffer() -> AVAudioPCMBuffer {
        guard let vCodec = voiceCodec, let outBuf = playbackOutBuffer else {
            if let sil = playbackSilenceBuffer { return sil }
            let fmt = AVAudioFormat(standardFormatWithSampleRate: RideComProtocol.sampleRate, channels: RideComProtocol.channels)!
            let buf = AVAudioPCMBuffer(pcmFormat: fmt, frameCapacity: AVAudioFrameCount(RideComProtocol.frameSamples))!
            buf.frameLength = AVAudioFrameCount(RideComProtocol.frameSamples)
            return buf
        }

        outBuf.frameLength = AVAudioFrameCount(RideComProtocol.frameSamples)
        if let dst = outBuf.floatChannelData?[0] {
            dst.update(repeating: 0, count: RideComProtocol.frameSamples)
        }

        // 1. Decode Remote Voice Stream (zero-allocation pre-sized scratch on CoreAudio RT thread)
        var hasRemoteVoice = false
        for i in 0..<RideComProtocol.frameSamples { playbackVoiceScratch[i] = 0 }
        switch voiceJitterBuffer.pop() {
        case let .frame(payload, flags):
            consecutiveVoicePlc = 0
            if vCodec.decode(payload, into: &playbackVoiceScratch) {
                hasRemoteVoice = true
                if (flags & RideComProtocol.flagVoiceActive) != 0 {
                    stateLock.lock()
                    lastRemoteVoiceMs = ProcessInfo.processInfo.systemUptime * 1000.0
                    stateLock.unlock()
                }
                if !wasPlayingRemoteVoice {
                    AudioCueMixer.applyFade(&playbackVoiceScratch, fadeIn: true)
                }
                if (flags & RideComProtocol.flagTalkspurtEnd) != 0 {
                    AudioCueMixer.applyFade(&playbackVoiceScratch, fadeIn: false)
                }
            }
        case let .fecRecovery(nextPayload):
            consecutiveVoicePlc = 0
            if vCodec.decodeFec(nextPayload, into: &playbackVoiceScratch) {
                hasRemoteVoice = true
                if !wasPlayingRemoteVoice {
                    AudioCueMixer.applyFade(&playbackVoiceScratch, fadeIn: true)
                }
            }
        case .missing:
            if consecutiveVoicePlc < 4 {
                consecutiveVoicePlc += 1
                if vCodec.decodePlc(into: &playbackVoiceScratch) {
                    hasRemoteVoice = true
                    if consecutiveVoicePlc == 3 {
                        for i in 0..<RideComProtocol.frameSamples {
                            playbackVoiceScratch[i] *= 0.80
                        }
                    } else if consecutiveVoicePlc >= 4 {
                        for i in 0..<RideComProtocol.frameSamples {
                            playbackVoiceScratch[i] *= 0.55
                        }
                        AudioCueMixer.applyFade(&playbackVoiceScratch, fadeIn: false)
                    }
                }
            }
        case .buffering:
            consecutiveVoicePlc = 0
        }
        wasPlayingRemoteVoice = hasRemoteVoice
        if hasRemoteVoice, let dst = outBuf.floatChannelData?[0] {
            for i in 0..<RideComProtocol.frameSamples {
                var y = playbackVoiceScratch[i]
                let absY = abs(y)
                if absY > 0.55 {
                    let sign: Float = y >= 0 ? 1.0 : -1.0
                    let excess = (absY - 0.55) / 0.15
                    y = sign * (0.55 + 0.15 * tanh(excess))
                }
                dst[i] = y
            }
        }

        // 2. Decode Remote Music Stream (PacketType.music) with Smooth Fade & Auto-Ducking
        var hasRemoteMusic = false
        for i in 0..<RideComProtocol.frameSamples { playbackMusicScratch[i] = 0 }
        if let mCodec = musicCodec {
            switch musicJitterBuffer.pop() {
            case let .frame(payload, flags):
                consecutiveMusicPlc = 0
                if mCodec.decode(payload, into: &playbackMusicScratch) {
                    if !wasPlayingRemoteMusic {
                        AudioCueMixer.applyFade(&playbackMusicScratch, fadeIn: true)
                    }
                    if (flags & RideComProtocol.flagTalkspurtEnd) != 0 {
                        AudioCueMixer.applyFade(&playbackMusicScratch, fadeIn: false)
                    }
                    hasRemoteMusic = true
                    stateLock.lock()
                    lastRemoteMusicMs = ProcessInfo.processInfo.systemUptime * 1000.0
                    stateLock.unlock()
                }
            case let .fecRecovery(nextPayload):
                consecutiveMusicPlc = 0
                if mCodec.decodeFec(nextPayload, into: &playbackMusicScratch) {
                    if !wasPlayingRemoteMusic {
                        AudioCueMixer.applyFade(&playbackMusicScratch, fadeIn: true)
                    }
                    hasRemoteMusic = true
                    stateLock.lock()
                    lastRemoteMusicMs = ProcessInfo.processInfo.systemUptime * 1000.0
                    stateLock.unlock()
                }
            case .missing:
                if consecutiveMusicPlc < 6 {
                    consecutiveMusicPlc += 1
                    if mCodec.decodePlc(into: &playbackMusicScratch) {
                        if consecutiveMusicPlc >= 4 {
                            let taper: Float = consecutiveMusicPlc == 4 ? 0.78 : (consecutiveMusicPlc == 5 ? 0.52 : 0.26)
                            for i in 0..<RideComProtocol.frameSamples {
                                playbackMusicScratch[i] *= taper
                            }
                            if consecutiveMusicPlc >= 6 {
                                AudioCueMixer.applyFade(&playbackMusicScratch, fadeIn: false)
                            }
                        }
                        hasRemoteMusic = true
                    }
                }
            case .buffering:
                consecutiveMusicPlc = 0
            }
        }
        wasPlayingRemoteMusic = hasRemoteMusic

        // 3. Pull Local RideDJ music on exact 20ms render clock (zero underruns):
        // Transmit full-level audio to partner and apply smooth ducking ONLY to local helmet playback.
        let nowMs = ProcessInfo.processInfo.systemUptime * 1000.0
        stateLock.lock()
        let duckForLocal = localSpeakingForDuck || ((nowMs - lastRemoteVoiceMs) < 550.0)
        let voiceCoalesce = txLocalVoiceActive
        let prevTxMusic = wasTransmittingMusic
        stateLock.unlock()

        if hasRemoteMusic {
            let prevDuck = rxMusicDuckGain
            let targetDuck: Float = (hasRemoteVoice || voiceCoalesce) ? 0.38 : 1.0
            let alpha: Float = targetDuck < rxMusicDuckGain ? 0.35 : 0.06
            rxMusicDuckGain += (targetDuck - rxMusicDuckGain) * alpha
            if prevDuck < 0.999 || rxMusicDuckGain < 0.999 {
                let invLen: Float = 1.0 / Float(RideComProtocol.frameSamples)
                for i in 0..<RideComProtocol.frameSamples {
                    playbackMusicScratch[i] *= prevDuck + (rxMusicDuckGain - prevDuck) * (Float(i) * invLen)
                }
            }
            MusicSharer.mix(playbackMusicScratch, into: outBuf)
        }

        if let localMusic = musicSharer.nextFrame() {
            let prevLocalDuck = localMusicDuckGain
            let targetLocalDuck: Float = duckForLocal ? 0.38 : 1.0
            let localAlpha: Float = targetLocalDuck < localMusicDuckGain ? 0.35 : 0.06
            localMusicDuckGain += (targetLocalDuck - localMusicDuckGain) * localAlpha
            var localMonitor = localMusic
            if prevLocalDuck < 0.999 || localMusicDuckGain < 0.999 {
                let invLen: Float = 1.0 / Float(localMonitor.count)
                for i in 0..<localMonitor.count {
                    localMonitor[i] *= prevLocalDuck + (localMusicDuckGain - prevLocalDuck) * (Float(i) * invLen)
                }
            }
            MusicSharer.mix(localMonitor, into: outBuf)
            stateLock.lock()
            wasTransmittingMusic = true
            stateLock.unlock()

            let mCodec = musicCodec
            let udp = udpManager
            musicTxQueue.async {
                if let opus = mCodec?.encode(samples: localMusic) {
                    udp?.sendMusic(opusPayload: opus, flags: 0, coalesce: true)
                }
            }
        } else if prevTxMusic {
            stateLock.lock()
            wasTransmittingMusic = false
            stateLock.unlock()

            let mCodec = musicCodec
            let udp = udpManager
            musicTxQueue.async {
                if let opus = mCodec?.encodeSilence() {
                    udp?.sendMusic(opusPayload: opus, flags: RideComProtocol.flagTalkspurtEnd, coalesce: false)
                }
            }
        }

        // 4. Mix in-helmet status chimes
        cueMixer.mixInto(outBuf)

        return outBuf
    }
}
