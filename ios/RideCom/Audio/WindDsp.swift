import AVFoundation
import Foundation

enum WindMode: Int, CaseIterable, Identifiable {
    case off = 0
    case cruise = 1
    case highway = 2

    var id: Int { rawValue }

    var label: String {
        switch self {
        case .off: return "Off (City / Mild)"
        case .cruise: return "Cruise (~60 km/h)"
        case .highway: return "Highway (100+ km/h)"
        }
    }

    var shortLabel: String {
        switch self {
        case .off: return "Off"
        case .cruise: return "Cruise 60"
        case .highway: return "Highway 100+"
        }
    }
}

private struct BiquadFilter {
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

    mutating func setLowPass(fs: Double, fc: Double, q: Double) {
        let w0 = 2.0 * Double.pi * fc / fs
        let cosw = cos(w0)
        let alpha = sin(w0) / (2.0 * q)
        let a0 = 1.0 + alpha
        b0 = ((1.0 - cosw) * 0.5) / a0
        b1 = (1.0 - cosw) / a0
        b2 = ((1.0 - cosw) * 0.5) / a0
        a1 = (-2.0 * cosw) / a0
        a2 = (1.0 - alpha) / a0
    }

    mutating func setPeakingEq(fs: Double, fc: Double, q: Double, gainDb: Double) {
        let A = pow(10.0, gainDb / 40.0)
        let w0 = 2.0 * Double.pi * fc / fs
        let cosw = cos(w0)
        let alpha = sin(w0) / (2.0 * q)
        let a0 = 1.0 + alpha / A
        b0 = (1.0 + alpha * A) / a0
        b1 = (-2.0 * cosw) / a0
        b2 = (1.0 - alpha * A) / a0
        a1 = (-2.0 * cosw) / a0
        a2 = (1.0 - alpha / A) / a0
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

/// Speech-Transparent Motorcycle Wind & Traffic Noise Suppressor @ 16 kHz Mono (20ms = 320 samples/frame).
/// Exact Swift equivalent of native C++ `MotorcycleWindDsp` (`wind_dsp.h`).
final class WindDsp {
    private static let sampleRate: Double = 16000.0
    private static let fftSize: Int = 256
    private static let halfBins: Int = 129
    private static let hopSize: Int = 128

    private let lock = NSLock()
    private var mode: WindMode = .cruise
    private var hpf1 = BiquadFilter()
    private var hpf2 = BiquadFilter()
    private var lpf = BiquadFilter()
    private var presence = BiquadFilter()

    private var twiddleRe = [Float](repeating: 0, count: 8)
    private var twiddleIm = [Float](repeating: 0, count: 8)
    private var window = [Float](repeating: 0, count: 256)
    private var inRing = [Float](repeating: 0, count: 256)
    private var olaTail = [Float](repeating: 0, count: 128)
    private var outRing = [Float](repeating: 0, count: 1024)
    private var inFill: Int = 0
    private var outAvail: Int = 0
    private var outRead: Int = 0
    private var outWrite: Int = 0

    private var noisePsd = [Float](repeating: 1e-4, count: 129)
    private var smoothPsd = [Float](repeating: 1e-4, count: 129)
    private var subMinPsd = [[Float]](repeating: [Float](repeating: 1e-3, count: 129), count: 4)
    private var prevGain = [Float](repeating: 0.35, count: 129)
    private var fftRe = [Float](repeating: 0, count: 256)
    private var fftIm = [Float](repeating: 0, count: 256)

    private var subIdx: Int = 0
    private var subCounter: Int = 0
    private var initHops: Int = 0
    private var speechHoldHops: Int = 0
    private var floorInitialized: Bool = false
    private var currentPitchCorr: Float = 0.0
    private var maxHopSnr: Float = 0.0
    private var maxHiToLow: Float = 0.0
    private var maxSmoothPeaks: Int = 0
    private var lastSubToFiltRatio: Float = 1.0
    private var currentMacroSnrDb: Float = 0.0
    private var currentInputBandDb: Float = -90.0
    private var currentSignalPresent: Bool = false
    private var smoothedSpeechConf: Float = 0.0
    private var bandMeanDb = [Float](repeating: -50.0, count: 4)
    private var bandAccumDb: Float = 0.0
    private var bandMinIdx: Int = 0
    private var bandMinCount: Int = 0
    private var smoothedOutGain: Float = 1.0

    private(set) var lastFilteredDb: Float = -90.0
    private(set) var lastNoiseFloorDb: Float = -50.0
    private(set) var lastSpeechConfidence: Float = 0.0

    init(initialMode: WindMode = .cruise) {
        for i in 0..<Self.fftSize {
            let h = 0.5 * (1.0 - cos(2.0 * Double.pi * Double(i) / Double(Self.fftSize)))
            window[i] = Float(sqrt(h))
        }
        var stage = 0
        var len = 2
        while len <= Self.fftSize {
            let ang = -2.0 * Float.pi / Float(len)
            twiddleRe[stage] = cos(ang)
            twiddleIm[stage] = sin(ang)
            len <<= 1
            stage += 1
        }
        self.mode = initialMode
        configureFiltersUnlocked()
        resetUnlocked()
    }

    func setMode(_ newMode: WindMode) {
        lock.lock()
        defer { lock.unlock() }
        guard mode != newMode else { return }
        mode = newMode
        configureFiltersUnlocked()
        resetUnlocked()
    }

    func processInPlace(_ buffer: AVAudioPCMBuffer) {
        lock.lock()
        defer { lock.unlock() }

        guard let pcm = buffer.floatChannelData?[0] else { return }
        let count = Int(buffer.frameLength)
        guard count > 0 else { return }

        var offset = 0
        while offset < count {
            let chunk = min(320, count - offset)
            processChunkUnlocked(pcm.advanced(by: offset), count: chunk)
            offset += 320
        }
    }

    func processInPlace(_ samples: inout [Float]) {
        lock.lock()
        defer { lock.unlock() }

        let count = samples.count
        guard count > 0 else { return }

        samples.withUnsafeMutableBufferPointer { buf in
            guard let base = buf.baseAddress else { return }
            var offset = 0
            while offset < count {
                let chunk = min(320, count - offset)
                processChunkUnlocked(base.advanced(by: offset), count: chunk)
                offset += 320
            }
        }
    }

    private static func computeUpperFormantPitch(_ x: [Float], count n: Int) -> Float {
        guard n >= 180 else { return 0.0 }
        var pre = [Float](repeating: 0, count: n)
        pre[0] = x[0]
        for i in 1..<n {
            pre[i] = x[i] - 0.97 * x[i - 1]
        }

        let decLen = n / 2
        var d = [Float](repeating: 0, count: decLen)
        var e0: Double = 0.0
        for i in 0..<decLen {
            let v = 0.5 * (pre[i * 2] + pre[i * 2 + 1])
            d[i] = v
            e0 += Double(v) * Double(v)
        }
        guard e0 >= 1e-8 else { return 0.0 }

        var bestCorr: Float = 0.0
        let maxLag = min(96, decLen - 16)
        if maxLag >= 22 {
            for lag in 22...maxLag {
                var sum: Double = 0.0
                var e1: Double = 0.0
                var e2: Double = 0.0
                let len = decLen - lag
                for i in 0..<len {
                    let a = Double(d[i])
                    let b = Double(d[i + lag])
                    sum += a * b
                    e1 += a * a
                    e2 += b * b
                }
                let denom = sqrt(e1 * e2)
                if denom > 1e-9 {
                    let c = Float(sum / denom)
                    if c > bestCorr { bestCorr = c }
                }
            }
        }
        return bestCorr
    }

    private func processChunkUnlocked(_ pcm: UnsafeMutablePointer<Float>, count n: Int) {
        var filtered = [Float](repeating: 0, count: n)
        var rawSq: Double = 0.0
        var filtSq: Double = 0.0

        for i in 0..<n {
            let raw = pcm[i]
            rawSq += Double(raw) * Double(raw)
            var x = hpf1.process(raw)
            if mode != .off {
                x = hpf2.process(x)
                x = presence.process(x)
            }
            x = lpf.process(x)
            filtered[i] = x
            filtSq += Double(x) * Double(x)
        }

        let inputBandDb: Float = (filtSq / Double(n)) > 1e-12
            ? Float(10.0 * log10(filtSq / Double(n)))
            : -90.0
        currentSignalPresent = (inputBandDb > -75.0)
        currentInputBandDb = inputBandDb
        lastSubToFiltRatio = Float(rawSq / Swift.max(filtSq, 1e-12))
        currentMacroSnrDb = floorInitialized ? (inputBandDb - lastNoiseFloorDb) : 0.0

        currentPitchCorr = Self.computeUpperFormantPitch(filtered, count: n)
        maxHopSnr = 0.0
        maxHiToLow = 0.0
        maxSmoothPeaks = 0

        for i in 0..<n {
            inRing[Self.hopSize + inFill] = filtered[i]
            inFill += 1
            if inFill == Self.hopSize {
                processStftHopUnlocked()
                for j in 0..<Self.hopSize {
                    inRing[j] = inRing[j + Self.hopSize]
                }
                inFill = 0
            }
        }

        let quietAmbient = (floorInitialized && lastNoiseFloorDb <= -44.0 && lastSubToFiltRatio < 8.0)
        let quietChunkVoice = (quietAmbient && currentMacroSnrDb >= 5.5 &&
                               (currentPitchCorr >= 0.35 || maxHopSnr >= 2.3))
        let closedVowelChunk = (currentInputBandDb >= -28.0 &&
                                lastSubToFiltRatio < 28.0 &&
                                currentMacroSnrDb >= 9.5 &&
                                currentPitchCorr >= 0.48 &&
                                maxSmoothPeaks >= 2 &&
                                maxHopSnr >= 4.2)
        let pitchScore = min(max((currentPitchCorr - 0.41) / 0.26, 0.0), 1.0)
        let peakScore = min(max((Float(maxSmoothPeaks) - 1.0) / 2.5, 0.0), 1.0)
        let snrScore = min(max((maxHopSnr - 2.0) / 3.5, 0.0), 1.0)
        var tiltScore = min(max((maxHiToLow - 0.14) / 0.32, 0.0), 1.0)
        if closedVowelChunk || quietChunkVoice {
            tiltScore = max(tiltScore, 0.78)
        }
        var rawConf = pitchScore * tiltScore * (0.50 * peakScore + 0.50 * snrScore)
        if (currentPitchCorr >= 0.55 && maxSmoothPeaks >= 2 && maxHopSnr >= 3.0 && maxHiToLow >= 0.22) ||
            closedVowelChunk || quietChunkVoice {
            rawConf = max(rawConf, 0.78)
        }
        rawConf = min(max(rawConf, 0.0), 1.0)
        let confAlpha: Float = (rawConf > smoothedSpeechConf) ? 0.80 : 0.65
        smoothedSpeechConf += (rawConf - smoothedSpeechConf) * confAlpha
        var speechConf = smoothedSpeechConf
        let isSpeech = (speechConf >= 0.44) || (speechHoldHops > 0)

        let nonSpeechFloor: Float = (mode == .off || quietAmbient) ? 0.68 : 0.34
        let targetGain: Float = isSpeech ? 1.0 : nonSpeechFloor
        let gainAlpha: Float = (targetGain > smoothedOutGain) ? 0.12 : 0.006

        for i in 0..<n {
            smoothedOutGain += (targetGain - smoothedOutGain) * gainAlpha
            var y: Float = 0.0
            if outAvail > 0 {
                y = outRing[outRead] * smoothedOutGain
                outRead = (outRead + 1) % outRing.count
                outAvail -= 1
            }

            // Ear-comfort soft limiter: transparent up to -5.2 dBFS (0.55), smooth ceiling at -3.1 dBFS (0.70)
            let absY = abs(y)
            if absY > 0.55 {
                let sign: Float = y >= 0 ? 1.0 : -1.0
                let excess = (absY - 0.55) / 0.15
                y = sign * (0.55 + 0.15 * tanh(excess))
            }
            pcm[i] = max(-1.0, min(1.0, y))
        }

        // 4 x 500ms subwindow mean minimum + slew-limited wind floor tracking
        if currentSignalPresent {
            if !floorInitialized {
                lastNoiseFloorDb = min(max(inputBandDb, -68.0), -14.0)
                for b in 0..<4 { bandMeanDb[b] = lastNoiseFloorDb }
                bandMinIdx = 0
                bandMinCount = 0
                bandAccumDb = 0.0
                floorInitialized = true
            } else {
                bandAccumDb += inputBandDb
                bandMinCount += 1
                if bandMinCount >= 25 {
                    bandMeanDb[bandMinIdx] = bandAccumDb / Float(bandMinCount)
                    bandMinIdx = (bandMinIdx + 1) % 4
                    bandMinCount = 0
                    bandAccumDb = 0.0
                    let m01 = min(bandMeanDb[0], bandMeanDb[1])
                    let m23 = min(bandMeanDb[2], bandMeanDb[3])
                    let quietestHalfSecDb = min(m01, m23)
                    if quietestHalfSecDb > lastNoiseFloorDb + 1.0 {
                        lastNoiseFloorDb = 0.65 * lastNoiseFloorDb + 0.35 * quietestHalfSecDb
                    }
                }
                if inputBandDb < lastNoiseFloorDb {
                    lastNoiseFloorDb = 0.975 * lastNoiseFloorDb + 0.025 * inputBandDb
                } else if !isSpeech && speechConf < 0.35 {
                    let step = min((inputBandDb - lastNoiseFloorDb) * 0.05, 0.14)
                    lastNoiseFloorDb += step
                }
            }
            lastNoiseFloorDb = min(max(lastNoiseFloorDb, -68.0), -14.0)
        }

        if speechHoldHops > 8 && speechConf < 0.32 {
            speechConf = 0.32
        }

        lastFilteredDb = inputBandDb
        lastSpeechConfidence = speechConf
    }

    private func resetUnlocked() {
        hpf1.reset()
        hpf2.reset()
        lpf.reset()
        presence.reset()
        for i in 0..<inRing.count { inRing[i] = 0 }
        for i in 0..<olaTail.count { olaTail[i] = 0 }
        for i in 0..<outRing.count { outRing[i] = 0 }
        inFill = 0
        outRead = 0
        outWrite = 64
        outAvail = 64
        for i in 0..<Self.halfBins {
            noisePsd[i] = 1e-4
            smoothPsd[i] = 1e-4
            prevGain[i] = 0.35
            for s in 0..<4 { subMinPsd[s][i] = 1e-3 }
        }
        subIdx = 0
        subCounter = 0
        initHops = 0
        speechHoldHops = 0
        floorInitialized = false
        currentPitchCorr = 0.0
        maxHopSnr = 0.0
        maxHiToLow = 0.0
        maxSmoothPeaks = 0
        lastSubToFiltRatio = 1.0
        currentMacroSnrDb = 0.0
        currentInputBandDb = -90.0
        currentSignalPresent = false
        smoothedSpeechConf = 0.0
        for b in 0..<4 { bandMeanDb[b] = -50.0 }
        bandAccumDb = 0.0
        bandMinIdx = 0
        bandMinCount = 0
        smoothedOutGain = 1.0
        lastNoiseFloorDb = -50.0
        lastFilteredDb = -90.0
        lastSpeechConfidence = 0.0
    }

    private func configureFiltersUnlocked() {
        let q1 = 0.541196100146197
        let q2 = 1.3065629648763766
        if mode == .off {
            hpf1.setHighPass(fs: Self.sampleRate, fc: 110.0, q: 0.70710678)
            lpf.setLowPass(fs: Self.sampleRate, fc: 5800.0, q: 0.70710678)
        } else if mode == .cruise {
            hpf1.setHighPass(fs: Self.sampleRate, fc: 205.0, q: q1)
            hpf2.setHighPass(fs: Self.sampleRate, fc: 205.0, q: q2)
            presence.setPeakingEq(fs: Self.sampleRate, fc: 3400.0, q: 0.85, gainDb: -1.2)
            lpf.setLowPass(fs: Self.sampleRate, fc: 5000.0, q: 0.70710678)
        } else {
            hpf1.setHighPass(fs: Self.sampleRate, fc: 245.0, q: q1)
            hpf2.setHighPass(fs: Self.sampleRate, fc: 245.0, q: q2)
            presence.setPeakingEq(fs: Self.sampleRate, fc: 3300.0, q: 0.85, gainDb: -2.2)
            lpf.setLowPass(fs: Self.sampleRate, fc: 4500.0, q: 0.70710678)
        }
    }

    private func processStftHopUnlocked() {
        for i in 0..<Self.fftSize {
            fftRe[i] = inRing[i] * window[i]
            fftIm[i] = 0.0
        }

        fftRadix2(inverse: false)

        var psdArr = [Float](repeating: 0, count: Self.halfBins)
        for k in 0..<Self.halfBins {
            let p = max(fftRe[k] * fftRe[k] + fftIm[k] * fftIm[k], 1e-12)
            psdArr[k] = p
            smoothPsd[k] = (initHops == 0) ? p : (0.65 * smoothPsd[k] + 0.35 * p)
        }

        if currentSignalPresent {
            subCounter += 1
            for k in 0..<Self.halfBins {
                if initHops < 6 {
                    noisePsd[k] = (initHops == 0) ? psdArr[k] : (0.60 * noisePsd[k] + 0.40 * psdArr[k])
                    for s in 0..<4 { subMinPsd[s][k] = smoothPsd[k] }
                } else if smoothPsd[k] < subMinPsd[subIdx][k] {
                    subMinPsd[subIdx][k] = smoothPsd[k]
                }
            }
            if subCounter >= 45 {
                for k in 0..<Self.halfBins {
                    let min4 = min(min(subMinPsd[0][k], subMinPsd[1][k]), min(subMinPsd[2][k], subMinPsd[3][k]))
                    noisePsd[k] = max(noisePsd[k] * 0.50 + min4 * 1.45 * 0.50, min4 * 1.25)
                }
                subIdx = (subIdx + 1) % 4
                for k in 0..<Self.halfBins { subMinPsd[subIdx][k] = smoothPsd[k] }
                subCounter = 0
            }
        }

        var lowWindPow: Float = 0.0
        var hiSpeechPow: Float = 0.0
        var hiNoisePow: Float = 0.0
        for k in 3...8 { lowWindPow += smoothPsd[k] }
        var smoothPeaks = 0
        for k in 10...44 {
            hiSpeechPow += smoothPsd[k]
            hiNoisePow += noisePsd[k]
            if k <= 43 && smoothPsd[k] > smoothPsd[k - 1] && smoothPsd[k] > smoothPsd[k + 1] {
                let valley = 0.5 * (min(smoothPsd[k - 2], smoothPsd[k - 1]) + min(smoothPsd[k + 1], smoothPsd[k + 2]))
                if smoothPsd[k] > 1.65 * valley && smoothPsd[k] > 2.1 * noisePsd[k] {
                    smoothPeaks += 1
                }
            }
        }
        var sibSpeechPow: Float = 0.0
        var sibNoisePow: Float = 0.0
        for k in 40...72 {
            sibSpeechPow += smoothPsd[k]
            sibNoisePow += noisePsd[k]
        }
        let hiSnr = hiSpeechPow / max(hiNoisePow, 1e-10)
        let hiToLow = hiSpeechPow / max(lowWindPow, 1e-10)
        let sibSnr = sibSpeechPow / max(sibNoisePow, 1e-10)
        if hiSnr > maxHopSnr { maxHopSnr = hiSnr }
        if hiToLow > maxHiToLow { maxHiToLow = hiToLow }
        if smoothPeaks > maxSmoothPeaks { maxSmoothPeaks = smoothPeaks }

        let quietAmbient = (floorInitialized && lastNoiseFloorDb <= -44.0 && lastSubToFiltRatio < 8.0)
        let quietHopVoice = (quietAmbient && currentMacroSnrDb >= 5.5 &&
                             (currentPitchCorr >= 0.35 || hiSnr >= 2.3))
        let closedVowelVoice = (currentInputBandDb >= -28.0 &&
                                lastSubToFiltRatio < 28.0 &&
                                currentMacroSnrDb >= 9.5 &&
                                currentPitchCorr >= 0.48 &&
                                smoothPeaks >= 2 &&
                                hiSnr >= 4.2)
        let reqHiSnr: Float = (lastSubToFiltRatio > 18.0) ? 3.0 : 2.2
        let rawHopSpeech = (currentSignalPresent && initHops >= 4 &&
                            ((currentPitchCorr >= 0.42 && smoothPeaks >= 2 &&
                              hiSnr >= reqHiSnr && hiToLow >= 0.13) ||
                             closedVowelVoice || quietHopVoice))
        if rawHopSpeech {
            speechHoldHops = 30
        } else if speechHoldHops > 0 {
            speechHoldHops -= 1
        }
        let inSpeechState = speechHoldHops > 0

        var spMin: Float = (mode == .off) ? 0.35 : ((mode == .highway) ? 0.16 : 0.22)
        let nsMin: Float = (mode == .off) ? 0.20 : ((mode == .highway) ? 0.025 : 0.04)
        var spOver: Float = (mode == .off) ? 1.00 : ((mode == .highway) ? 1.38 : 1.12)
        let nsOver: Float = (mode == .off) ? 1.25 : ((mode == .highway) ? 2.75 : 2.25)
        if mode != .off && quietAmbient {
            spMin = Swift.max(spMin, 0.35)
            spOver = Swift.min(spOver, 1.00)
        }

        for k in 0..<Self.halfBins {
            let psd = psdArr[k]
            let prevBin = psdArr[Swift.max(0, k - 1)]
            let nextBin = psdArr[min(Self.halfBins - 1, k + 1)]
            let freqPsd = 0.25 * prevBin + 0.50 * psd + 0.25 * nextBin
            let binSnr = psd / max(noisePsd[k], 1e-10)
            let freqSnr = freqPsd / max(noisePsd[k], 1e-10)

            if currentSignalPresent && initHops >= 6 {
                if psd < noisePsd[k] {
                    noisePsd[k] = 0.85 * noisePsd[k] + 0.15 * psd
                } else if !inSpeechState && binSnr < 6.0 {
                    noisePsd[k] = 0.90 * noisePsd[k] + 0.10 * psd
                } else if inSpeechState && smoothPeaks < 2 && binSnr < 4.5 {
                    noisePsd[k] = 0.98 * noisePsd[k] + 0.02 * psd
                }
            }

            let actMin: Float = inSpeechState ? spMin : nsMin
            var binOverSub: Float = inSpeechState ? spOver : nsOver

            if !inSpeechState && k <= 8 { binOverSub *= 1.5 }
            if inSpeechState && k >= 4 && k <= 50 && freqSnr > 2.2 { binOverSub *= 0.42 }

            let cleanEst = max(0.0, freqPsd - binOverSub * noisePsd[k])
            var gain: Float = (freqPsd > 1e-10) ? sqrt(cleanEst / freqPsd) : actMin
            let maxBinGain: Float
            if k < 42 {
                maxBinGain = 1.0
            } else if inSpeechState && sibSnr > 2.3 {
                maxBinGain = 0.88
            } else if inSpeechState {
                maxBinGain = Swift.max(0.18, 0.48 - 0.30 * Float(k - 42) / 32.0)
            } else {
                maxBinGain = nsMin * 1.5
            }
            gain = min(max(gain, actMin), maxBinGain)

            let alpha: Float = (gain > prevGain[k]) ? 0.55 : 0.25
            gain = (1.0 - alpha) * prevGain[k] + alpha * gain
            prevGain[k] = gain

            fftRe[k] *= gain
            fftIm[k] *= gain
            if k > 0 && k < Self.fftSize / 2 {
                fftRe[Self.fftSize - k] = fftRe[k]
                fftIm[Self.fftSize - k] = -fftIm[k]
            }
        }
        if currentSignalPresent && initHops < 6 { initHops += 1 }

        fftRadix2(inverse: true)

        for i in 0..<Self.hopSize {
            let s = olaTail[i] + fftRe[i] * window[i]
            olaTail[i] = fftRe[i + Self.hopSize] * window[i + Self.hopSize]
            if outAvail < outRing.count {
                outRing[outWrite] = s
                outWrite = (outWrite + 1) % outRing.count
                outAvail += 1
            }
        }
    }

    private func fftRadix2(inverse: Bool) {
        var j = 0
        for i in 1..<Self.fftSize {
            var bit = Self.fftSize >> 1
            while (j & bit) != 0 {
                j ^= bit
                bit >>= 1
            }
            j ^= bit
            if i < j {
                fftRe.swapAt(i, j)
                fftIm.swapAt(i, j)
            }
        }

        var stage = 0
        var len = 2
        while len <= Self.fftSize {
            let wlenRe = twiddleRe[stage]
            let wlenIm = inverse ? -twiddleIm[stage] : twiddleIm[stage]
            let half = len >> 1
            var i = 0
            while i < Self.fftSize {
                var wRe: Float = 1.0
                var wIm: Float = 0.0
                for k in 0..<half {
                    let u = i + k
                    let v = u + half
                    let tRe = fftRe[v] * wRe - fftIm[v] * wIm
                    let tIm = fftRe[v] * wIm + fftIm[v] * wRe
                    fftRe[v] = fftRe[u] - tRe
                    fftIm[v] = fftIm[u] - tIm
                    fftRe[u] += tRe
                    fftIm[u] += tIm
                    let nextRe = wRe * wlenRe - wIm * wlenIm
                    wIm = wRe * wlenIm + wIm * wlenRe
                    wRe = nextRe
                }
                i += len
            }
            len <<= 1
            stage += 1
        }

        if inverse {
            let invN: Float = 1.0 / Float(Self.fftSize)
            for i in 0..<Self.fftSize {
                fftRe[i] *= invN
                fftIm[i] *= invN
            }
        }
    }
}
