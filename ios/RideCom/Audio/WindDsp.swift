import AVFoundation
import Foundation

enum WindMode: Int, CaseIterable, Identifiable {
    case off = 0
    case cruise = 1
    case highway = 2

    var id: Int { rawValue }

    var label: String {
        switch self {
        case .off: return "Off (City / Raw)"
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

/// Motorcycle Wind-Noise Killer DSP @ 16 kHz Mono (20ms = 320 samples/frame).
/// Exact Swift equivalent of native C++ `MotorcycleWindDsp` (`wind_dsp.h`):
///  1. 4th-order Butterworth HPF (-24 dB/oct) removes <240-310Hz wind rumble BEFORE NR.
///  2. 256-pt STFT Overlap-Add Wiener Spectral Denoiser with guaranteed minimum gain floor
///     (-12dB Cruise / -18dB Highway) + temporal gain smoothing (zero musical artifacts).
///  3. Highway vocal presence boost (+3.5dB @ 1600Hz) + 4.2kHz wind-whistle LPF.
///  4. Dynamic speech-band (300-3400Hz) noise-floor tracker for Adaptive SNR VOX.
final class WindDsp {
    private static let sampleRate: Double = 16000.0
    private static let fftSize: Int = 256
    private static let halfBins: Int = 129
    private static let hopSize: Int = 128

    private let lock = NSLock()
    private var mode: WindMode = .off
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

    private var noisePsd = [Float](repeating: 1e-6, count: 129)
    private var prevGain = [Float](repeating: 1.0, count: 129)
    private var fftRe = [Float](repeating: 0, count: 256)
    private var fftIm = [Float](repeating: 0, count: 256)
    private var initHops: Int = 0
    private var hopSpeechDetected: Bool = false

    private(set) var lastFilteredDb: Float = -90.0
    private(set) var lastNoiseFloorDb: Float = -58.0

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

        if mode == .off {
            var sumSq: Double = 0.0
            for i in 0..<count {
                let v = Double(pcm[i])
                sumSq += v * v
            }
            let rms = sqrt(sumSq / Double(count))
            lastFilteredDb = rms > 1e-6 ? Float(20.0 * log10(rms)) : -90.0
            lastNoiseFloorDb = min(max(min(lastNoiseFloorDb + 0.02, lastFilteredDb), -75.0), -34.0)
            return
        }

        let n = min(count, 320)
        var frameHasSpeech = false
        for i in 0..<n {
            var x = pcm[i]
            x = hpf2.process(hpf1.process(x))
            x = presence.process(x)
            if mode == .highway {
                x = lpf.process(x)
            }
            inRing[Self.hopSize + inFill] = x
            inFill += 1
            if inFill == Self.hopSize {
                processStftHopUnlocked()
                if hopSpeechDetected { frameHasSpeech = true }
                for j in 0..<Self.hopSize {
                    inRing[j] = inRing[j + Self.hopSize]
                }
                inFill = 0
            }
        }

        var sumSq: Double = 0.0
        let makeupGain: Float = frameHasSpeech ? 1.35 : 1.05
        for i in 0..<n {
            var y: Float = 0.0
            if outAvail > 0 {
                y = outRing[outRead] * makeupGain
                outRead = (outRead + 1) % outRing.count
                outAvail -= 1
            }
            let absY = abs(y)
            if absY > 0.82 {
                let sign: Float = y >= 0 ? 1.0 : -1.0
                let excess = (absY - 0.82) / 0.17
                y = sign * (0.82 + 0.17 * tanh(excess))
            }
            sumSq += Double(y) * Double(y)
            pcm[i] = max(-1.0, min(1.0, y))
        }

        let rms = sqrt(sumSq / Double(n))
        let frameDb: Float = rms > 1e-6 ? Float(20.0 * log10(rms)) : -90.0

        if frameDb < lastNoiseFloorDb {
            lastNoiseFloorDb = lastNoiseFloorDb * 0.88 + frameDb * 0.12
        } else if !frameHasSpeech {
            lastNoiseFloorDb = lastNoiseFloorDb * 0.97 + frameDb * 0.03
        }
        lastNoiseFloorDb = min(max(lastNoiseFloorDb, -75.0), -40.0)
        lastFilteredDb = frameHasSpeech ? min(0.0, frameDb + 4.5) : frameDb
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
        for i in 0..<noisePsd.count {
            noisePsd[i] = 1e-6
            prevGain[i] = 1.0
        }
        initHops = 0
        hopSpeechDetected = false
        lastNoiseFloorDb = -58.0
        lastFilteredDb = -90.0
    }

    private func configureFiltersUnlocked() {
        let q1 = 0.541196100146197
        let q2 = 1.3065629648763766
        if mode == .cruise {
            hpf1.setHighPass(fs: Self.sampleRate, fc: 230.0, q: q1)
            hpf2.setHighPass(fs: Self.sampleRate, fc: 230.0, q: q2)
            presence.setPeakingEq(fs: Self.sampleRate, fc: 1650.0, q: 0.9, gainDb: 2.5)
        } else if mode == .highway {
            hpf1.setHighPass(fs: Self.sampleRate, fc: 290.0, q: q1)
            hpf2.setHighPass(fs: Self.sampleRate, fc: 290.0, q: q2)
            presence.setPeakingEq(fs: Self.sampleRate, fc: 1650.0, q: 0.9, gainDb: 4.0)
            lpf.setLowPass(fs: Self.sampleRate, fc: 4400.0, q: 0.70710678)
        }
    }

    private func processStftHopUnlocked() {
        for i in 0..<Self.fftSize {
            fftRe[i] = inRing[i] * window[i]
            fftIm[i] = 0.0
        }

        fftRadix2(inverse: false)

        let minGain: Float = (mode == .highway) ? 0.22 : 0.34
        let overSub: Float = (mode == .highway) ? 1.45 : 1.05

        var speechPower: Float = 0.0
        var noisePower: Float = 0.0
        var harmonicPeakBins = 0
        var maxBinSnr: Float = 0.0
        for k in 6...42 {
            let p = fftRe[k] * fftRe[k] + fftIm[k] * fftIm[k]
            let nPsd = max(noisePsd[k], 1e-8)
            let binSnr = p / nPsd
            speechPower += p
            noisePower += nPsd
            if binSnr > 2.1 && p > 1e-6 {
                harmonicPeakBins += 1
            }
            if binSnr > maxBinSnr {
                maxBinSnr = binSnr
            }
        }
        let globalSnr = speechPower / max(noisePower, 1e-8)
        let likelySpeech = (initHops >= 4) &&
            (globalSnr > 1.55 || harmonicPeakBins >= 3 || (harmonicPeakBins >= 2 && maxBinSnr > 3.8))
        hopSpeechDetected = likelySpeech

        for k in 0..<Self.halfBins {
            let psd = fftRe[k] * fftRe[k] + fftIm[k] * fftIm[k]
            let binSnr = psd / max(noisePsd[k], 1e-8)

            if initHops == 0 {
                noisePsd[k] = min(max(psd, 1e-7), 1e-2)
            } else if initHops < 4 {
                let capped = min(psd, noisePsd[k] * 3.0 + 1e-5)
                noisePsd[k] = 0.70 * noisePsd[k] + 0.30 * max(capped, 1e-7)
            } else {
                if psd < noisePsd[k] {
                    noisePsd[k] = 0.85 * noisePsd[k] + 0.15 * psd
                } else if !likelySpeech && binSnr < 1.75 {
                    noisePsd[k] = 0.965 * noisePsd[k] + 0.035 * psd
                } else {
                    noisePsd[k] = 0.998 * noisePsd[k] + 0.002 * psd
                }
            }

            var binOverSub: Float = (k <= 4) ? (overSub * 1.5) : overSub
            if k >= 6 && k <= 46 && binSnr > 1.8 {
                binOverSub *= 0.65
            }

            let cleanEst = max(0.0, psd - binOverSub * noisePsd[k])
            var gain: Float = (psd > 1e-9) ? sqrt(cleanEst / psd) : minGain
            gain = min(max(gain, minGain), 1.0)

            if likelySpeech && k >= 6 && k <= 44 && binSnr > 2.0 {
                gain = min(1.25, gain * 1.22)
            }

            let alpha: Float = (gain > prevGain[k]) ? 0.55 : 0.30
            gain = (1.0 - alpha) * prevGain[k] + alpha * gain
            prevGain[k] = gain

            fftRe[k] *= gain
            fftIm[k] *= gain
            if k > 0 && k < Self.fftSize / 2 {
                fftRe[Self.fftSize - k] = fftRe[k]
                fftIm[Self.fftSize - k] = -fftIm[k]
            }
        }
        if initHops < 4 {
            initHops += 1
        }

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
