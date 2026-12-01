import AVFoundation
import Foundation

enum AudioRouteKind: String {
    case bluetoothHfp = "BT HFP"
    case wiredHeadset = "Wired"
    case speaker = "Speaker"
    case receiver = "Receiver"
}

/// Real-time full-duplex iOS AudioEngine using hardware-clock pull-driven AVAudioSourceNode
/// (eliminates AVAudioPlayerNode + DispatchSourceTimer silent stalls with VoiceProcessingIO).
final class AudioEngine {
    private struct CaptureBiquad {
        var b0: Float = 1
        var b1: Float = 0
        var b2: Float = 0
        var a1: Float = 0
        var a2: Float = 0
        var z1: Float = 0
        var z2: Float = 0

        mutating func configureLowPass(sampleRate: Double, cutoffHz: Double, q: Double) {
            let safeRate = max(sampleRate, 8000.0)
            let clampedCutoff = min(cutoffHz, safeRate * 0.45)
            let w0 = 2.0 * Double.pi * clampedCutoff / safeRate
            let cosW0 = cos(w0)
            let alpha = sin(w0) / (2.0 * q)
            let a0 = 1.0 + alpha
            b0 = Float(((1.0 - cosW0) * 0.5) / a0)
            b1 = Float((1.0 - cosW0) / a0)
            b2 = b0
            a1 = Float((-2.0 * cosW0) / a0)
            a2 = Float((1.0 - alpha) / a0)
            z1 = 0
            z2 = 0
        }

        mutating func reset() {
            z1 = 0
            z2 = 0
        }

        mutating func process(_ x: Float) -> Float {
            let y = b0 * x + z1
            z1 = b1 * x - a1 * y + z2
            z2 = b2 * x - a2 * y
            return y
        }
    }

    private let engine = AVAudioEngine()
    private let canonicalFormat: AVAudioFormat
    private let captureFrameBuffer: AVAudioPCMBuffer

    private var sourceNode: AVAudioSourceNode?
    private var sinkNode: AVAudioSinkNode?
    private let captureLock = NSLock()
    private var captureAccum: [Float] = [Float](repeating: 0, count: 4096)
    private var captureAccumCount: Int = 0
    private var captureNeedsAntiAlias: Bool = false
    private var captureAaStage1 = CaptureBiquad()
    private var captureAaStage2 = CaptureBiquad()
    private var captureResampleStep: Double = 1.0
    private var captureResampleCountdown: Double = 1.0
    private var capturePrevFiltered: Float = 0.0

    // Render-thread ring buffer for exact 20ms frame pulling
    private let renderLock = NSLock()
    private var renderFrame: [Float] = Array(repeating: 0, count: RideComProtocol.frameSamples)
    private var renderOffset: Int = RideComProtocol.frameSamples

    private var isRunning = false
    private var wasInterrupted = false
    private var recoveryWorkItem: DispatchWorkItem?
    private var activeInputSampleRate: Double = 0
    private var activeInputChannels: AVAudioChannelCount = 0
    private(set) var preferBluetooth = true
    private(set) var enableHardwareVp = false
    private(set) var currentRoute: AudioRouteKind = .speaker

    private var onCaptureFrame: ((AVAudioPCMBuffer) -> Void)?
    private var onNeedPlaybackFrame: (() -> AVAudioPCMBuffer)?
    private var onRouteChanged: ((AudioRouteKind) -> Void)?

    init() {
        let fmt = AVAudioFormat(
            standardFormatWithSampleRate: RideComProtocol.sampleRate,
            channels: RideComProtocol.channels
        )!
        self.canonicalFormat = fmt
        let frameCap = AVAudioFrameCount(RideComProtocol.frameSamples)
        self.captureFrameBuffer = AVAudioPCMBuffer(pcmFormat: fmt, frameCapacity: frameCap)!
        self.captureFrameBuffer.frameLength = frameCap
    }

    func start(
        preferBluetooth: Bool,
        enableHardwareVp: Bool = false,
        onCaptureFrame: @escaping (AVAudioPCMBuffer) -> Void,
        onNeedPlaybackFrame: @escaping () -> AVAudioPCMBuffer,
        onRouteChanged: @escaping (AudioRouteKind) -> Void
    ) throws {
        guard !isRunning else { return }
        self.preferBluetooth = preferBluetooth
        self.enableHardwareVp = enableHardwareVp
        self.onCaptureFrame = onCaptureFrame
        self.onNeedPlaybackFrame = onNeedPlaybackFrame
        self.onRouteChanged = onRouteChanged

        captureLock.lock()
        captureAccumCount = 0
        captureResampleCountdown = 1.0
        capturePrevFiltered = 0.0
        captureAaStage1.reset()
        captureAaStage2.reset()
        captureLock.unlock()

        renderLock.lock()
        renderOffset = RideComProtocol.frameSamples
        renderLock.unlock()

        try configureSession(preferBluetooth: preferBluetooth)
        registerNotifications()
        try startEngineGraph()

        isRunning = true
        updateRouteState()
    }

    func setHardwareVoiceProcessing(_ enabled: Bool) {
        guard enableHardwareVp != enabled else { return }
        enableHardwareVp = enabled
        guard isRunning else { return }
        let outputs = AVAudioSession.sharedInstance().currentRoute.outputs
        let isSpeaker = outputs.contains(where: { $0.portType == .builtInSpeaker })
        // Keep VoiceProcessingIO enabled on built-in speaker for hardware AEC,
        // but disable it on headsets when WindDsp is active so speech isn't double-suppressed.
        let targetVp = enabled || isSpeaker
        if engine.inputNode.isVoiceProcessingEnabled != targetVp {
            stopAndDetachEngineGraph()
            try? startEngineGraph()
        }
    }

    private func stopAndDetachEngineGraph(resetEngine: Bool = false) {
        engine.inputNode.removeTap(onBus: 0)
        engine.stop()
        if let src = sourceNode {
            engine.detach(src)
            sourceNode = nil
        }
        if let sink = sinkNode {
            engine.detach(sink)
            sinkNode = nil
        }
        if resetEngine {
            engine.reset()
        }
        activeInputSampleRate = 0
        activeInputChannels = 0
    }

    func switchRoute(preferBluetooth: Bool) {
        self.preferBluetooth = preferBluetooth
        do {
            try configureSession(preferBluetooth: preferBluetooth)
            if isRunning {
                let hwFmt = engine.inputNode.outputFormat(forBus: 0)
                if !engine.isRunning || hwFmt.sampleRate != activeInputSampleRate || hwFmt.channelCount != activeInputChannels {
                    stopAndDetachEngineGraph()
                    try? startEngineGraph()
                }
            }
            updateRouteState()
        } catch {
            // Keep running on current route
        }
    }

    func stop() {
        guard isRunning else { return }
        isRunning = false
        wasInterrupted = false
        recoveryWorkItem?.cancel()
        recoveryWorkItem = nil

        NotificationCenter.default.removeObserver(self)

        stopAndDetachEngineGraph(resetEngine: true)

        captureLock.lock()
        captureAccumCount = 0
        captureResampleCountdown = 1.0
        capturePrevFiltered = 0.0
        captureAaStage1.reset()
        captureAaStage2.reset()
        captureLock.unlock()

        try? AVAudioSession.sharedInstance().setActive(false, options: .notifyOthersOnDeactivation)
    }

    private func configureSession(preferBluetooth: Bool) throws {
        let session = AVAudioSession.sharedInstance()
        var options: AVAudioSession.CategoryOptions = [.defaultToSpeaker, .mixWithOthers]
        if preferBluetooth {
            options.insert(.allowBluetooth)
        }
        try session.setCategory(.playAndRecord, mode: .voiceChat, options: options)
        try? session.setPreferredSampleRate(RideComProtocol.sampleRate)
        try? session.setPreferredIOBufferDuration(Double(RideComProtocol.frameMs) / 1000.0)
        try session.setActive(true)

        if !preferBluetooth {
            try? session.overrideOutputAudioPort(.speaker)
        } else {
            try? session.overrideOutputAudioPort(.none)
        }
    }

    private func startEngineGraph() throws {
        let inputNode = engine.inputNode
        let outputs = AVAudioSession.sharedInstance().currentRoute.outputs
        let isSpeaker = outputs.contains(where: { $0.portType == .builtInSpeaker })
        // Only enable Apple VoiceProcessingIO when WindDsp is OFF or when on Built-In Speaker (for AEC)
        try? inputNode.setVoiceProcessingEnabled(enableHardwareVp || isSpeaker)

        if let existing = sourceNode {
            engine.detach(existing)
            sourceNode = nil
        }

        let src = AVAudioSourceNode(format: canonicalFormat) { [weak self] _, _, frameCount, audioBufferList -> OSStatus in
            guard let self = self else { return noErr }
            let abl = UnsafeMutableAudioBufferListPointer(audioBufferList)
            let count = Int(frameCount)
            guard let firstBuf = abl.first,
                  let outPtr = firstBuf.mData?.assumingMemoryBound(to: Float.self) else {
                return noErr
            }
            self.fillRenderBuffer(outPtr, count: count)
            return noErr
        }

        sourceNode = src
        engine.attach(src)
        engine.connect(src, to: engine.mainMixerNode, format: canonicalFormat)
        engine.connect(engine.mainMixerNode, to: engine.outputNode, format: nil)
        engine.mainMixerNode.outputVolume = 1.0

        let hwFormat = inputNode.outputFormat(forBus: 0)
        guard hwFormat.sampleRate > 0, hwFormat.channelCount > 0 else {
            throw NSError(domain: "RideCom.AudioEngine", code: -2, userInfo: [NSLocalizedDescriptionKey: "Audio input route is temporarily unavailable"])
        }
        activeInputSampleRate = hwFormat.sampleRate
        activeInputChannels = hwFormat.channelCount

        if let existingSink = sinkNode {
            engine.detach(existingSink)
            sinkNode = nil
        }

        let sinkFormat = AVAudioFormat(
            standardFormatWithSampleRate: hwFormat.sampleRate,
            channels: hwFormat.channelCount
        ) ?? hwFormat

        captureLock.lock()
        captureNeedsAntiAlias = sinkFormat.sampleRate > 16500.0
        if captureNeedsAntiAlias {
            // 4th-order Butterworth LPF (7 kHz cutoff) for artifact-free 16 kHz resampling
            captureAaStage1.configureLowPass(sampleRate: sinkFormat.sampleRate, cutoffHz: 7000.0, q: 0.54119610)
            captureAaStage2.configureLowPass(sampleRate: sinkFormat.sampleRate, cutoffHz: 7000.0, q: 1.30656296)
        } else {
            captureAaStage1.reset()
            captureAaStage2.reset()
        }
        captureResampleStep = sinkFormat.sampleRate / canonicalFormat.sampleRate
        captureResampleCountdown = 1.0
        capturePrevFiltered = 0.0
        captureAccumCount = 0
        captureLock.unlock()

        inputNode.removeTap(onBus: 0)
        let sink = AVAudioSinkNode { [weak self] _, frameCount, inputData -> OSStatus in
            self?.handleSinkAudio(frameCount: frameCount, audioBufferList: inputData)
            return noErr
        }
        sinkNode = sink
        engine.attach(sink)
        engine.connect(inputNode, to: sink, format: sinkFormat)

        engine.prepare()
        try engine.start()
    }

    private func fillRenderBuffer(_ outPtr: UnsafeMutablePointer<Float>, count: Int) {
        renderLock.lock()
        defer { renderLock.unlock() }

        var written = 0
        while written < count {
            if renderOffset >= RideComProtocol.frameSamples {
                if let provider = onNeedPlaybackFrame {
                    let pcmBuf = provider()
                    let frameLen = min(Int(pcmBuf.frameLength), RideComProtocol.frameSamples)
                    if let src = pcmBuf.floatChannelData?[0] {
                        for i in 0..<frameLen {
                            renderFrame[i] = src[i]
                        }
                        if frameLen < RideComProtocol.frameSamples {
                            for i in frameLen..<RideComProtocol.frameSamples {
                                renderFrame[i] = 0
                            }
                        }
                    } else {
                        for i in 0..<RideComProtocol.frameSamples { renderFrame[i] = 0 }
                    }
                } else {
                    for i in 0..<RideComProtocol.frameSamples { renderFrame[i] = 0 }
                }
                renderOffset = 0
            }

            let avail = RideComProtocol.frameSamples - renderOffset
            let toCopy = min(avail, count - written)
            for i in 0..<toCopy {
                outPtr[written + i] = renderFrame[renderOffset + i]
            }
            renderOffset += toCopy
            written += toCopy
        }
    }

    private func handleSinkAudio(frameCount: AVAudioFrameCount, audioBufferList: UnsafePointer<AudioBufferList>) {
        let count = Int(frameCount)
        guard count > 0 else { return }

        let abl = UnsafeMutableAudioBufferListPointer(UnsafeMutablePointer(mutating: audioBufferList))
        let chCount = abl.count
        guard chCount > 0, let ch0Ptr = abl[0].mData?.assumingMemoryBound(to: Float.self) else { return }

        captureLock.lock()
        guard sinkNode != nil else {
            captureLock.unlock()
            return
        }
        let useAA = captureNeedsAntiAlias
        let step = captureResampleStep
        let frameLen = RideComProtocol.frameSamples
        let invCh: Float = chCount > 1 ? (1.0 / Float(chCount)) : 1.0

        for i in 0..<count {
            var sample = ch0Ptr[i]
            if chCount > 1 {
                var sum = sample
                var validCh = 1
                for ch in 1..<chCount {
                    if let ptr = abl[ch].mData?.assumingMemoryBound(to: Float.self) {
                        sum += ptr[i]
                        validCh += 1
                    }
                }
                sample = (validCh == chCount) ? (sum * invCh) : (sum / Float(validCh))
            }
            if !sample.isFinite { sample = 0 }
            let filtered = useAA ? captureAaStage2.process(captureAaStage1.process(sample)) : sample

            captureResampleCountdown -= 1.0
            while captureResampleCountdown <= 0.0 {
                let alpha = Float(max(0.0, min(1.0, 1.0 + captureResampleCountdown)))
                let outSample = capturePrevFiltered + alpha * (filtered - capturePrevFiltered)
                if captureAccumCount < captureAccum.count {
                    captureAccum[captureAccumCount] = outSample
                    captureAccumCount += 1
                }
                if captureAccumCount >= frameLen {
                    captureFrameBuffer.frameLength = AVAudioFrameCount(frameLen)
                    if let dst = captureFrameBuffer.floatChannelData?[0] {
                        captureAccum.withUnsafeBufferPointer { src in
                            dst.update(from: src.baseAddress!, count: frameLen)
                        }
                    }
                    let rem = captureAccumCount - frameLen
                    if rem > 0 {
                        for j in 0..<rem {
                            captureAccum[j] = captureAccum[frameLen + j]
                        }
                    }
                    captureAccumCount = rem
                    captureLock.unlock()
                    onCaptureFrame?(captureFrameBuffer)
                    captureLock.lock()
                    guard sinkNode != nil else {
                        captureLock.unlock()
                        return
                    }
                }
                captureResampleCountdown += step
            }
            capturePrevFiltered = filtered
        }
        captureLock.unlock()
    }

    private func registerNotifications() {
        let nc = NotificationCenter.default
        nc.addObserver(
            self,
            selector: #selector(handleInterruption(_:)),
            name: AVAudioSession.interruptionNotification,
            object: AVAudioSession.sharedInstance()
        )
        nc.addObserver(
            self,
            selector: #selector(handleRouteChange(_:)),
            name: AVAudioSession.routeChangeNotification,
            object: AVAudioSession.sharedInstance()
        )
        nc.addObserver(
            self,
            selector: #selector(handleMediaServicesReset(_:)),
            name: AVAudioSession.mediaServicesWereResetNotification,
            object: AVAudioSession.sharedInstance()
        )
    }

    @objc private func handleInterruption(_ notification: Notification) {
        guard let info = notification.userInfo,
              let typeVal = info[AVAudioSessionInterruptionTypeKey] as? UInt,
              let type = AVAudioSession.InterruptionType(rawValue: typeVal) else { return }

        DispatchQueue.main.async { [weak self] in
            guard let self = self, self.isRunning else { return }
            switch type {
            case .began:
                self.wasInterrupted = true
                self.recoveryWorkItem?.cancel()
                self.recoveryWorkItem = nil
                self.engine.pause()
            case .ended:
                self.wasInterrupted = false
                // CallKit / Siri often holds the audio session for 250-600ms after ending on lock screen.
                // Retry with progressive backoff until AVAudioEngine is cleanly running again.
                self.scheduleAudioRecovery(delays: [0.3, 1.0, 2.5], fullReset: false)
            @unknown default:
                break
            }
        }
    }

    @objc private func handleMediaServicesReset(_ notification: Notification) {
        DispatchQueue.main.async { [weak self] in
            guard let self = self, self.isRunning else { return }
            self.scheduleAudioRecovery(delays: [0.25, 1.0, 2.5], fullReset: true)
        }
    }

    private func scheduleAudioRecovery(delays: [TimeInterval], fullReset: Bool, index: Int = 0) {
        recoveryWorkItem?.cancel()
        guard index < delays.count else { return }
        let work = DispatchWorkItem { [weak self] in
            guard let self = self, self.isRunning, !self.wasInterrupted else { return }
            do {
                if fullReset {
                    self.stopAndDetachEngineGraph(resetEngine: true)
                }
                try self.configureSession(preferBluetooth: self.preferBluetooth)
                if !self.engine.isRunning {
                    self.stopAndDetachEngineGraph()
                    try self.startEngineGraph()
                }
                self.updateRouteState()
            } catch {
                self.scheduleAudioRecovery(delays: delays, fullReset: fullReset, index: index + 1)
            }
        }
        recoveryWorkItem = work
        DispatchQueue.main.asyncAfter(deadline: .now() + delays[index], execute: work)
    }

    @objc private func handleRouteChange(_ notification: Notification) {
        guard isRunning else { return }
        updateRouteState()

        guard let info = notification.userInfo,
              let reasonVal = info[AVAudioSessionRouteChangeReasonKey] as? UInt,
              let reason = AVAudioSession.RouteChangeReason(rawValue: reasonVal),
              reason == .newDeviceAvailable || reason == .oldDeviceUnavailable || reason == .override || reason == .categoryChange else {
            return
        }

        DispatchQueue.main.async { [weak self] in
            guard let self = self, self.isRunning else { return }
            let hwFmt = self.engine.inputNode.outputFormat(forBus: 0)
            let formatChanged = hwFmt.sampleRate != self.activeInputSampleRate || hwFmt.channelCount != self.activeInputChannels
            if reason == .newDeviceAvailable || reason == .oldDeviceUnavailable || !self.engine.isRunning || formatChanged {
                self.stopAndDetachEngineGraph()
                try? self.startEngineGraph()
            }
            self.updateRouteState()
        }
    }

    private func updateRouteState() {
        let outputs = AVAudioSession.sharedInstance().currentRoute.outputs
        let route: AudioRouteKind
        if outputs.contains(where: { $0.portType == .bluetoothHFP || $0.portType == .bluetoothLE || $0.portType == .bluetoothA2DP }) {
            route = .bluetoothHfp
        } else if outputs.contains(where: { $0.portType == .headphones || $0.portType == .usbAudio }) {
            route = .wiredHeadset
        } else if outputs.contains(where: { $0.portType == .builtInSpeaker }) {
            route = .speaker
        } else {
            route = .receiver
        }
        currentRoute = route
        onRouteChanged?(route)
    }
}
