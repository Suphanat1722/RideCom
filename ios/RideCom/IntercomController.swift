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
    @Published var noiseFloorDb: Float = -58.0
    @Published var effectiveGateDb: Float = -54.0
    @Published var voxThresholdDb: Float = -54.0 {
        didSet {
            voxGate.thresholdDb = voxThresholdDb
            effectiveGateDb = voxGate.effectiveThresholdDb(windMode: windMode, noiseFloorDb: noiseFloorDb)
            UserDefaults.standard.set(voxThresholdDb, forKey: "ridecom_vox_db")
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
    @Published var musicVolume: Float = 0.85 {
        didSet {
            musicSharer.volume = musicVolume
            UserDefaults.standard.set(musicVolume, forKey: "ridecom_music_vol_v2")
        }
    }

    let discovery = PeerDiscovery()

    private let audioEngine = AudioEngine()
    private let voiceJitterBuffer = JitterBuffer()
    private let musicJitterBuffer = JitterBuffer()
    private let voxGate = VoxGate()
    private let windDsp = WindDsp(initialMode: .cruise)
    private let cueMixer = AudioCueMixer()
    private let musicSharer = MusicSharer()
    private var voiceCodec: OpusCodec?
    private var musicCodec: OpusCodec?
    private var udpManager: UdpIntercomManager?

    private let stateLock = NSLock()
    private var txMuted = false
    private var txPttMode = false
    private var txPttPressed = false
    private var txWindMode: WindMode = .cruise
    private var wasTransmittingVoice = false
    private var wasTransmittingMusic = false
    private var consecutiveVoicePlc = 0
    private var consecutiveMusicPlc = 0
    private var wasPeerConnected = false
    private var wasPlayingRemoteVoice = false
    private var wasPlayingRemoteMusic = false
    private var rxMusicDuckGain: Float = 1.0
    private var lastRemoteVoiceMs: Double = 0
    private var lastRemoteMusicMs: Double = 0
    private var localMusicQueue: [[Float]] = []
    private var uiTick = 0

    init() {
        let ud = UserDefaults.standard
        if let savedName = ud.string(forKey: "ridecom_device_name"), !savedName.isEmpty {
            deviceName = savedName
        }
        lastPeerIp = ud.string(forKey: "ridecom_last_ip") ?? ""
        lastPeerName = ud.string(forKey: "ridecom_last_peer_name") ?? ""

        if ud.object(forKey: "ridecom_vox_db") != nil {
            voxThresholdDb = ud.float(forKey: "ridecom_vox_db")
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
        if ud.object(forKey: "ridecom_music_vol_v2") != nil {
            musicVolume = ud.float(forKey: "ridecom_music_vol_v2")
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
        discovery.start(deviceName: deviceName)
    }

    private nonisolated func pushUnpacked(packet: RideComPacket, to targetBuffer: JitterBuffer) {
        let (primary, redundantPrev) = RideComProtocol.unpackDualFrame(payload: packet.payload, flags: packet.flags)
        if let prev = redundantPrev, !prev.isEmpty {
            let prevSeq = packet.sequence &- 1
            let prevFlags = packet.flags & ~RideComProtocol.flagTalkspurtEnd
            targetBuffer.push(seq: prevSeq, payload: prev, flags: prevFlags)
        }
        if !primary.isEmpty {
            targetBuffer.push(seq: packet.sequence, payload: primary, flags: packet.flags)
        }
    }

    func start(targetIp: String?) {
        guard !active else { return }
        errorMessage = nil

        if let ip = targetIp, !ip.isEmpty {
            lastPeerIp = ip
            UserDefaults.standard.set(ip, forKey: "ridecom_last_ip")
        }

        do {
            let vCodec = try OpusCodec(bitrateBps: bitrateKbps * 1000, isMusic: false)
            let mCodec = try OpusCodec(bitrateBps: 40000, isMusic: true)
            voiceCodec = vCodec
            musicCodec = mCodec

            voiceJitterBuffer.reset()
            voiceJitterBuffer.setPreset(jitterPreset)
            musicJitterBuffer.reset()
            musicJitterBuffer.setPreset(.stable)
            voxGate.thresholdDb = voxThresholdDb
            windDsp.setMode(windMode)
            cueMixer.enabled = audioCuesEnabled
            cueMixer.clear()

            stateLock.lock()
            txMuted = muted
            txPttMode = pttMode
            txPttPressed = pttPressed
            txWindMode = windMode
            wasTransmittingVoice = false
            wasTransmittingMusic = false
            consecutiveVoicePlc = 0
            consecutiveMusicPlc = 0
            wasPeerConnected = false
            wasPlayingRemoteVoice = false
            wasPlayingRemoteMusic = false
            rxMusicDuckGain = 1.0
            lastRemoteVoiceMs = 0
            lastRemoteMusicMs = 0
            localMusicQueue.removeAll()
            stateLock.unlock()

            let udp = UdpIntercomManager(localName: deviceName)
            udpManager = udp

            try udp.start(
                targetHost: targetIp,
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
        } catch {
            stop()
            errorMessage = error.localizedDescription
        }
    }

    func stop() {
        musicSharer.stop()
        cueMixer.clear()
        audioEngine.stop()
        udpManager?.stop()
        udpManager = nil
        voiceCodec = nil
        musicCodec = nil
        voiceJitterBuffer.reset()
        musicJitterBuffer.reset()

        stateLock.lock()
        wasTransmittingVoice = false
        wasTransmittingMusic = false
        consecutiveVoicePlc = 0
        consecutiveMusicPlc = 0
        localMusicQueue.removeAll()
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
        stateLock.lock()
        localMusicQueue.removeAll()
        stateLock.unlock()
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
        let nowMs = ProcessInfo.processInfo.systemUptime * 1000.0
        stateLock.lock()
        let isMuted = txMuted
        let isPttMode = txPttMode
        let isPttHeld = txPttPressed
        let activeWindMode = txWindMode
        let peerSpeaking = (nowMs - lastRemoteVoiceMs) < 550.0
        let prevTxVoice = wasTransmittingVoice
        let prevTxMusic = wasTransmittingMusic
        let remMusicActive = (nowMs - lastRemoteMusicMs) < 600.0
        stateLock.unlock()

        // 1. Run Motorcycle Wind-Noise Killer DSP
        windDsp.processInPlace(buffer)
        let filteredDb = windDsp.lastFilteredDb
        let floorDb = windDsp.lastNoiseFloorDb

        // 2. Evaluate Adaptive SNR VOX gate
        let gateOpen = voxGate.processWithDsp(
            filteredDb: filteredDb,
            noiseFloorDb: floorDb,
            windMode: activeWindMode,
            nowMs: nowMs
        )

        let shouldTxVoice: Bool
        if isMuted {
            shouldTxVoice = false
        } else if isPttMode {
            shouldTxVoice = isPttHeld
        } else {
            shouldTxVoice = gateOpen
        }

        // 3. Transmit Voice Stream (PacketType.audio)
        if let vCodec = voiceCodec {
            if shouldTxVoice {
                stateLock.lock()
                wasTransmittingVoice = true
                stateLock.unlock()

                if let opus = vCodec.encode(buffer) {
                    var flags: UInt8 = RideComProtocol.flagVoiceActive
                    if isPttMode && isPttHeld {
                        flags |= RideComProtocol.flagPttActive
                    }
                    udpManager?.sendAudio(opusPayload: opus, flags: flags)
                }
            } else if prevTxVoice {
                stateLock.lock()
                wasTransmittingVoice = false
                stateLock.unlock()

                let silence = vCodec.makeSilenceBuffer()
                if let opus = vCodec.encode(silence) {
                    udpManager?.sendAudio(opusPayload: opus, flags: RideComProtocol.flagTalkspurtEnd)
                }
            }
        }

        // 4. Transmit Music Stream (PacketType.music)
        let localSpeakingForDuck = shouldTxVoice && filteredDb >= max(floorDb + 3.0, -45.0)
        let musicFrame = musicSharer.nextFrame(voiceActive: localSpeakingForDuck || peerSpeaking)
        if let m = musicFrame {
            stateLock.lock()
            if localMusicQueue.count >= 6 { localMusicQueue.removeFirst() }
            localMusicQueue.append(m)
            wasTransmittingMusic = true
            stateLock.unlock()

            if let mCodec = musicCodec {
                let mbuf = mCodec.makeSilenceBuffer()
                MusicSharer.mix(m, into: mbuf)
                if let opus = mCodec.encode(mbuf) {
                    udpManager?.sendMusic(opusPayload: opus, flags: 0)
                }
            }
        } else if prevTxMusic {
            stateLock.lock()
            wasTransmittingMusic = false
            stateLock.unlock()

            if let mCodec = musicCodec {
                let silence = mCodec.makeSilenceBuffer()
                if let opus = mCodec.encode(silence) {
                    udpManager?.sendMusic(opusPayload: opus, flags: RideComProtocol.flagTalkspurtEnd)
                }
            }
        }

        uiTick += 1
        if uiTick >= 3 {
            uiTick = 0
            let effGate = voxGate.effectiveThresholdDb(windMode: activeWindMode, noiseFloorDb: floorDb)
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
        guard let vCodec = voiceCodec else {
            let fmt = AVAudioFormat(standardFormatWithSampleRate: RideComProtocol.sampleRate, channels: RideComProtocol.channels)!
            let buf = AVAudioPCMBuffer(pcmFormat: fmt, frameCapacity: AVAudioFrameCount(RideComProtocol.frameSamples))!
            buf.frameLength = AVAudioFrameCount(RideComProtocol.frameSamples)
            return buf
        }

        let outBuf = AVAudioPCMBuffer(
            pcmFormat: vCodec.format,
            frameCapacity: AVAudioFrameCount(RideComProtocol.frameSamples)
        )!
        outBuf.frameLength = AVAudioFrameCount(RideComProtocol.frameSamples)
        if let dst = outBuf.floatChannelData?[0] {
            dst.initialize(repeating: 0, count: RideComProtocol.frameSamples)
        }

        // 1. Decode Remote Voice Stream
        var hasRemoteVoice = false
        switch voiceJitterBuffer.pop() {
        case let .frame(payload, flags):
            consecutiveVoicePlc = 0
            if let decoded = vCodec.decode(payload), let src = decoded.floatChannelData?[0], let dst = outBuf.floatChannelData?[0] {
                hasRemoteVoice = true
                if (flags & RideComProtocol.flagVoiceActive) != 0 {
                    stateLock.lock()
                    lastRemoteVoiceMs = ProcessInfo.processInfo.systemUptime * 1000.0
                    stateLock.unlock()
                }
                for i in 0..<RideComProtocol.frameSamples { dst[i] = src[i] }
                if !wasPlayingRemoteVoice {
                    AudioCueMixer.applyFade(outBuf, fadeIn: true)
                }
                if (flags & RideComProtocol.flagTalkspurtEnd) != 0 {
                    AudioCueMixer.applyFade(outBuf, fadeIn: false)
                }
            }
        case let .fecRecovery(nextPayload):
            consecutiveVoicePlc = 0
            if let decoded = vCodec.decodeFec(nextPayload), let src = decoded.floatChannelData?[0], let dst = outBuf.floatChannelData?[0] {
                hasRemoteVoice = true
                for i in 0..<RideComProtocol.frameSamples { dst[i] = src[i] }
                if !wasPlayingRemoteVoice {
                    AudioCueMixer.applyFade(outBuf, fadeIn: true)
                }
            }
        case .missing:
            if consecutiveVoicePlc < 3 {
                consecutiveVoicePlc += 1
                if let decoded = vCodec.decodePlc(), let src = decoded.floatChannelData?[0], let dst = outBuf.floatChannelData?[0] {
                    hasRemoteVoice = true
                    for i in 0..<RideComProtocol.frameSamples { dst[i] = src[i] }
                    if consecutiveVoicePlc >= 2 {
                        AudioCueMixer.applyFade(outBuf, fadeIn: false)
                    }
                }
            }
        case .buffering:
            consecutiveVoicePlc = 0
        }
        wasPlayingRemoteVoice = hasRemoteVoice

        // 2. Decode Remote Music Stream (PacketType.music) with Smooth Fade & Auto-Ducking
        var hasRemoteMusic = false
        var remoteMusicSamples = [Float](repeating: 0, count: RideComProtocol.frameSamples)
        if let mCodec = musicCodec {
            switch musicJitterBuffer.pop() {
            case let .frame(payload, flags):
                consecutiveMusicPlc = 0
                if let decoded = mCodec.decode(payload) {
                    if !wasPlayingRemoteMusic {
                        AudioCueMixer.applyFade(decoded, fadeIn: true)
                    }
                    if (flags & RideComProtocol.flagTalkspurtEnd) != 0 {
                        AudioCueMixer.applyFade(decoded, fadeIn: false)
                    }
                    if let src = decoded.floatChannelData?[0] {
                        hasRemoteMusic = true
                        stateLock.lock()
                        lastRemoteMusicMs = ProcessInfo.processInfo.systemUptime * 1000.0
                        stateLock.unlock()
                        for i in 0..<RideComProtocol.frameSamples { remoteMusicSamples[i] = src[i] }
                    }
                }
            case let .fecRecovery(nextPayload):
                consecutiveMusicPlc = 0
                if let decoded = mCodec.decodeFec(nextPayload) {
                    if !wasPlayingRemoteMusic {
                        AudioCueMixer.applyFade(decoded, fadeIn: true)
                    }
                    if let src = decoded.floatChannelData?[0] {
                        hasRemoteMusic = true
                        stateLock.lock()
                        lastRemoteMusicMs = ProcessInfo.processInfo.systemUptime * 1000.0
                        stateLock.unlock()
                        for i in 0..<RideComProtocol.frameSamples { remoteMusicSamples[i] = src[i] }
                    }
                }
            case .missing:
                if consecutiveMusicPlc < 3 {
                    consecutiveMusicPlc += 1
                    if let decoded = mCodec.decodePlc() {
                        if consecutiveMusicPlc >= 2 {
                            AudioCueMixer.applyFade(decoded, fadeIn: false)
                        }
                        if let src = decoded.floatChannelData?[0] {
                            hasRemoteMusic = true
                            for i in 0..<RideComProtocol.frameSamples { remoteMusicSamples[i] = src[i] }
                        }
                    }
                }
            case .buffering:
                consecutiveMusicPlc = 0
            }
        }
        wasPlayingRemoteMusic = hasRemoteMusic

        if hasRemoteMusic {
            let targetDuck: Float = hasRemoteVoice ? 0.30 : 1.0
            let alpha: Float = targetDuck < rxMusicDuckGain ? 0.35 : 0.06
            rxMusicDuckGain += (targetDuck - rxMusicDuckGain) * alpha
            for i in 0..<RideComProtocol.frameSamples {
                remoteMusicSamples[i] *= rxMusicDuckGain
            }
            MusicSharer.mix(remoteMusicSamples, into: outBuf)
        }

        // 3. Mix local RideDJ music & status chimes
        stateLock.lock()
        let localMusic = localMusicQueue.isEmpty ? nil : localMusicQueue.removeFirst()
        stateLock.unlock()

        if let m = localMusic {
            MusicSharer.mix(m, into: outBuf)
        }
        cueMixer.mixInto(outBuf)

        return outBuf
    }
}
