import AVFoundation
import Foundation

private struct MusicBiquad {
    var b0: Double = 1.0, b1: Double = 0.0, b2: Double = 0.0
    var a1: Double = 0.0, a2: Double = 0.0
    var z1: Double = 0.0, z2: Double = 0.0

    mutating func reset() {
        z1 = 0.0
        z2 = 0.0
    }

    mutating func setHighPass(fs: Double, fc: Double, q: Double) {
        let w0 = 2.0 * Double.pi * fc / fs
        let cosw = cos(w0)
        let alpha = sin(w0) / (2.0 * q)
        let a0 = 1.0 + alpha
        b0 = ((1.0 + cosw) * 0.5) / a0
        b1 = (-(1.0 + cosw)) / a0
        b2 = ((1.0 + cosw) * 0.5) / a0
        a1 = (-2.0 * cosw) / a0
        a2 = (1.0 - alpha) / a0
    }

    mutating func setPeakingEq(fs: Double, fc: Double, q: Double, gainDb: Double) {
        let a = pow(10.0, gainDb / 40.0)
        let w0 = 2.0 * Double.pi * fc / fs
        let cosw = cos(w0)
        let alpha = sin(w0) / (2.0 * q)
        let a0 = 1.0 + alpha / a
        b0 = (1.0 + alpha * a) / a0
        b1 = (-2.0 * cosw) / a0
        b2 = (1.0 - alpha * a) / a0
        a1 = (-2.0 * cosw) / a0
        a2 = (1.0 - alpha / a) / a0
    }

    @inline(__always)
    mutating func process(_ x: Float) -> Float {
        let input = Double(x)
        let out = b0 * input + z1
        z1 = b1 * input - a1 * out + z2
        z2 = b2 * input - a2 * out
        return Float(out)
    }
}

/// Decodes local audio files (MP3, M4A, WAV, AAC) into 16kHz Mono Float32 20ms frames
/// using native AVAudioFile + AVAudioConverter on a background decode queue, pushing into a 64-frame
/// (1.28s) ring buffer so the CoreAudio render callback stays lock-light and disk-I/O-free.
final class MusicSharer {
    private static let ringCapacity = 64

    private let lock = NSLock()
    private let decodeQueue = DispatchQueue(label: "com.ridecom.music.filedecode", qos: .userInitiated)
    private let canonicalFormat: AVAudioFormat

    private var audioFile: AVAudioFile?
    private var converter: AVAudioConverter?
    private var accumulator: [Float] = []
    private var subHpf = MusicBiquad()
    private var deMudEq = MusicBiquad()
    private var presenceEq = MusicBiquad()
    private var smoothedRms: Float = 0.08
    private var autoMakeupGain: Float = 1.0
    private var appliedGain: Float = 1.0
    private var securityScopedUrl: URL?

    private var frameRing: [([Float], Float)?] = Array(repeating: nil, count: ringCapacity)
    private var ringRead: Int = 0
    private var ringWrite: Int = 0
    private var ringCount: Int = 0
    private var refillScheduled: Bool = false
    private var generation: UInt64 = 0

    private(set) var isLoaded: Bool = false
    private(set) var isPlaying: Bool = false
    private(set) var trackTitle: String = ""
    var volume: Float = 1.0

    init() {
        self.canonicalFormat = AVAudioFormat(
            standardFormatWithSampleRate: RideComProtocol.sampleRate,
            channels: RideComProtocol.channels
        )!
        subHpf.setHighPass(fs: 16000.0, fc: 90.0, q: 0.70710678)
        deMudEq.setPeakingEq(fs: 16000.0, fc: 260.0, q: 0.90, gainDb: -2.2)
        presenceEq.setPeakingEq(fs: 16000.0, fc: 3300.0, q: 0.80, gainDb: 2.4)
    }

    func loadAndPlay(url: URL, customTitle: String? = nil) throws {
        stop()

        let accessed = url.startAccessingSecurityScopedResource()
        if accessed {
            securityScopedUrl = url
        }

        let file = try AVAudioFile(forReading: url)
        guard let conv = AVAudioConverter(from: file.processingFormat, to: canonicalFormat) else {
            if accessed { url.stopAccessingSecurityScopedResource() }
            securityScopedUrl = nil
            throw NSError(domain: "RideCom.MusicSharer", code: -1, userInfo: [NSLocalizedDescriptionKey: "Unsupported audio format"])
        }

        lock.lock()
        audioFile = file
        converter = conv
        accumulator.removeAll(keepingCapacity: true)
        let fallbackTitle = url.deletingPathExtension().lastPathComponent
        trackTitle = (customTitle?.isEmpty == false) ? customTitle! : fallbackTitle
        isLoaded = true
        isPlaying = true
        subHpf.reset()
        deMudEq.reset()
        presenceEq.reset()
        smoothedRms = 0.08
        autoMakeupGain = 1.0
        appliedGain = min(max(volume, 0.05), 2.00)
        frameRing = Array(repeating: nil, count: Self.ringCapacity)
        ringRead = 0
        ringWrite = 0
        ringCount = 0
        refillScheduled = false
        generation &+= 1
        let activeGen = generation
        // Pre-decode 16 frames (320ms) synchronously on setup, then fill the rest asynchronously
        decodeFramesUnlocked(upTo: 16)
        scheduleRefillUnlocked(generation: activeGen)
        lock.unlock()
    }

    func togglePlayPause() -> Bool {
        lock.lock()
        defer { lock.unlock() }
        guard isLoaded else { return false }
        isPlaying.toggle()
        if isPlaying && ringCount < 40 {
            scheduleRefillUnlocked(generation: generation)
        }
        return isPlaying
    }

    func stop() {
        lock.lock()
        generation &+= 1
        audioFile = nil
        converter = nil
        accumulator.removeAll(keepingCapacity: false)
        frameRing = Array(repeating: nil, count: Self.ringCapacity)
        ringRead = 0
        ringWrite = 0
        ringCount = 0
        refillScheduled = false
        isLoaded = false
        isPlaying = false
        trackTitle = ""
        subHpf.reset()
        deMudEq.reset()
        presenceEq.reset()
        smoothedRms = 0.08
        autoMakeupGain = 1.0
        appliedGain = min(max(volume, 0.05), 2.00)
        let url = securityScopedUrl
        securityScopedUrl = nil
        lock.unlock()

        url?.stopAccessingSecurityScopedResource()
    }

    /// Pops the next pre-decoded 20ms music frame shaped with clarity EQ + slow-RMS Auto-Leveler.
    /// Disk I/O runs asynchronously on decodeQueue so CoreAudio playback stays dropout-free.
    func nextFrame() -> [Float]? {
        lock.lock()
        guard isPlaying else {
            lock.unlock()
            return nil
        }
        if ringCount == 0 {
            decodeFramesUnlocked(upTo: 4)
        }
        guard ringCount > 0, var popped = frameRing[ringRead] else {
            lock.unlock()
            return nil
        }
        frameRing[ringRead] = nil
        ringRead = (ringRead + 1) % Self.ringCapacity
        ringCount -= 1
        if ringCount < 40 {
            scheduleRefillUnlocked(generation: generation)
        }
        let startGain = appliedGain
        let endGain = min(max(volume, 0.05), 2.00) * popped.1
        appliedGain = endGain
        lock.unlock()

        let invLen: Float = 1.0 / Float(popped.0.count)
        for i in 0..<popped.0.count {
            let g = startGain + (endGain - startGain) * (Float(i) * invLen)
            popped.0[i] = Self.softLimitMusic(popped.0[i] * g)
        }
        return popped.0
    }

    private func scheduleRefillUnlocked(generation activeGen: UInt64) {
        guard !refillScheduled, isLoaded, ringCount < Self.ringCapacity else { return }
        refillScheduled = true
        decodeQueue.async { [weak self] in
            guard let self = self else { return }
            self.lock.lock()
            defer { self.lock.unlock() }
            self.refillScheduled = false
            guard self.generation == activeGen, self.isLoaded else { return }
            self.decodeFramesUnlocked(upTo: Self.ringCapacity)
        }
    }

    private func decodeFramesUnlocked(upTo targetCount: Int) {
        while ringCount < targetCount {
            guard let item = decodeOneFrameUnlocked() else { break }
            frameRing[ringWrite] = item
            ringWrite = (ringWrite + 1) % Self.ringCapacity
            ringCount += 1
        }
    }

    private func decodeOneFrameUnlocked() -> ([Float], Float)? {
        guard let file = audioFile, let conv = converter else { return nil }

        let frameLen = RideComProtocol.frameSamples
        var safety = 0
        while accumulator.count < frameLen && safety < 4 {
            safety += 1
            let readCap: AVAudioFrameCount = 2048
            guard let inBuf = AVAudioPCMBuffer(pcmFormat: file.processingFormat, frameCapacity: readCap) else { break }
            do {
                try file.read(into: inBuf, frameCount: readCap)
            } catch {
                break
            }

            if inBuf.frameLength == 0 {
                // Loop song seamlessly
                file.framePosition = 0
                continue
            }

            let ratio = canonicalFormat.sampleRate / file.processingFormat.sampleRate
            let outCap = AVAudioFrameCount(ceil(Double(inBuf.frameLength) * ratio)) + 32
            guard let outBuf = AVAudioPCMBuffer(pcmFormat: canonicalFormat, frameCapacity: outCap) else { break }

            var error: NSError?
            var consumed = false
            conv.convert(to: outBuf, error: &error) { _, outStatus in
                if consumed {
                    outStatus.pointee = .noDataNow
                    return nil
                }
                consumed = true
                outStatus.pointee = .haveData
                return inBuf
            }

            if error == nil, let ch = outBuf.floatChannelData?[0], outBuf.frameLength > 0 {
                accumulator.append(contentsOf: UnsafeBufferPointer(start: ch, count: Int(outBuf.frameLength)))
            }
        }

        guard accumulator.count >= frameLen else { return nil }

        var eqOut = [Float](repeating: 0, count: frameLen)
        var sumSq: Double = 0.0
        for i in 0..<frameLen {
            var s = subHpf.process(accumulator[i])
            s = deMudEq.process(s)
            s = presenceEq.process(s)
            eqOut[i] = s
            sumSq += Double(s) * Double(s)
        }
        accumulator.removeFirst(frameLen)

        let frameRms = Float(sqrt(sumSq / Double(frameLen)))
        if frameRms > 0.012 {
            smoothedRms = 0.90 * smoothedRms + 0.10 * frameRms
            let desiredMakeup = min(max(0.125 / max(smoothedRms, 0.040), 0.80), 2.20)
            let alpha: Float = (desiredMakeup < autoMakeupGain) ? 0.12 : 0.015
            autoMakeupGain += (desiredMakeup - autoMakeupGain) * alpha
        }

        return (eqOut, autoMakeupGain)
    }

    @inline(__always)
    static func softLimitMusic(_ x: Float) -> Float {
        let absX = abs(x)
        if absX <= 0.67 { return x }
        let sign: Float = x >= 0 ? 1.0 : -1.0
        let excess = (absX - 0.67) / 0.16
        return sign * (0.67 + 0.16 * tanh(excess))
    }

    @inline(__always)
    static func softLimit(_ x: Float) -> Float {
        let clamped: Float
        if x > 0.81 {
            clamped = 0.81 + (x - 0.81) * 0.25
        } else if x < -0.81 {
            clamped = -0.81 + (x + 0.81) * 0.25
        } else {
            clamped = x
        }
        return max(-0.93, min(0.93, clamped))
    }

    static func mix(_ music: [Float], into buffer: AVAudioPCMBuffer) {
        guard let dst = buffer.floatChannelData?[0] else { return }
        let count = min(Int(buffer.frameLength), music.count)
        for i in 0..<count {
            dst[i] = softLimit(dst[i] + music[i])
        }
    }
}
