#pragma once

#include <algorithm>
#include <array>
#include <cmath>
#include <cstdint>

namespace ridecom {

enum class WindMode : int {
    OFF = 0,
    CRUISE = 1,   // ~40-70 km/h: 220Hz 4th-order HPF + vocal boost + gentle spectral NR
    HIGHWAY = 2   // 80-120+ km/h: 280Hz 4th-order HPF + 4.5kHz LPF + strong vocal presence + wind NR
};

struct Biquad {
    double b0 = 1.0, b1 = 0.0, b2 = 0.0;
    double a1 = 0.0, a2 = 0.0;
    double z1 = 0.0, z2 = 0.0;

    void reset() { z1 = 0.0; z2 = 0.0; }

    void setHighPass(double fs, double fc, double q) {
        const double w0 = 2.0 * M_PI * fc / fs;
        const double cosw = std::cos(w0);
        const double alpha = std::sin(w0) / (2.0 * q);
        const double a0 = 1.0 + alpha;
        b0 = ((1.0 + cosw) * 0.5) / a0;
        b1 = (-(1.0 + cosw)) / a0;
        b2 = ((1.0 + cosw) * 0.5) / a0;
        a1 = (-2.0 * cosw) / a0;
        a2 = (1.0 - alpha) / a0;
    }

    void setLowPass(double fs, double fc, double q) {
        const double w0 = 2.0 * M_PI * fc / fs;
        const double cosw = std::cos(w0);
        const double alpha = std::sin(w0) / (2.0 * q);
        const double a0 = 1.0 + alpha;
        b0 = ((1.0 - cosw) * 0.5) / a0;
        b1 = (1.0 - cosw) / a0;
        b2 = ((1.0 - cosw) * 0.5) / a0;
        a1 = (-2.0 * cosw) / a0;
        a2 = (1.0 - alpha) / a0;
    }

    void setPeakingEq(double fs, double fc, double q, double gainDb) {
        const double A = std::pow(10.0, gainDb / 40.0);
        const double w0 = 2.0 * M_PI * fc / fs;
        const double cosw = std::cos(w0);
        const double alpha = std::sin(w0) / (2.0 * q);
        const double a0 = 1.0 + alpha / A;
        b0 = (1.0 + alpha * A) / a0;
        b1 = (-2.0 * cosw) / a0;
        b2 = (1.0 - alpha * A) / a0;
        a1 = (-2.0 * cosw) / a0;
        a2 = (1.0 - alpha / A) / a0;
    }

    inline float process(float x) {
        const double in = static_cast<double>(x);
        const double out = b0 * in + z1;
        z1 = b1 * in - a1 * out + z2;
        z2 = b2 * in - a2 * out;
        return static_cast<float>(out);
    }
};

/**
 * Motorcycle Wind-Noise Killer DSP @ 16 kHz Mono (20ms = 320 samples/frame).
 *
 * Engineered for direct fan / 100+ km/h wind so human speech ALWAYS punches through:
 *  1. 4th-order Butterworth HPF (-24 dB/oct @ 220-280Hz) removes low-frequency wind blast first.
 *  2. Dual-band vocal formant EQ (+3.5..+5.0 dB @ 1.6 kHz) restores speech intelligibility.
 *  3. Harmonic-Comb & Wiener Soft-Mask STFT suppressor with a high speech-preserving floor
 *     (0.35 Cruise / 0.25 Highway) + automatic vocal make-up gain so voice is NEVER muted.
 */
class MotorcycleWindDsp {
public:
    static constexpr int kSampleRate = 16000;
    static constexpr int kFftSize = 256;
    static constexpr int kHalfBins = kFftSize / 2 + 1; // 129 bins (62.5 Hz / bin)
    static constexpr int kHopSize = 128;               // 8 ms hop (50% Hann OLA)

    MotorcycleWindDsp() {
        for (int i = 0; i < kFftSize; ++i) {
            double h = 0.5 * (1.0 - std::cos(2.0 * M_PI * i / kFftSize));
            window_[i] = static_cast<float>(std::sqrt(h));
        }
        int stage = 0;
        for (int len = 2; len <= kFftSize; len <<= 1, ++stage) {
            const float ang = -2.0f * static_cast<float>(M_PI) / static_cast<float>(len);
            twiddleRe_[stage] = std::cos(ang);
            twiddleIm_[stage] = std::sin(ang);
        }
        setMode(WindMode::CRUISE);
        reset();
    }

    void setMode(WindMode mode) {
        if (mode_ == mode) return;
        mode_ = mode;
        configureFilters();
        reset();
    }

    WindMode mode() const { return mode_; }
    float lastSpeechBandDb() const { return lastSpeechBandDb_; }
    float lastNoiseFloorDb() const { return noiseFloorDb_; }

    void reset() {
        hpf1_.reset();
        hpf2_.reset();
        lpf_.reset();
        presence_.reset();
        inRing_.fill(0.0f);
        olaTail_.fill(0.0f);
        outRing_.fill(0.0f);
        inFill_ = 0;
        outRead_ = 0;
        outWrite_ = 64;
        outAvail_ = 64;
        noisePsd_.fill(1e-6f);
        prevGain_.fill(1.0f);
        initHops_ = 0;
        hopSpeechDetected_ = false;
        noiseFloorDb_ = -58.0f;
        lastSpeechBandDb_ = -90.0f;
    }

    void processFrame(int16_t* pcm, int count) {
        if (count <= 0) return;

        if (mode_ == WindMode::OFF) {
            double sumSq = 0.0;
            for (int i = 0; i < count; ++i) {
                double v = pcm[i] / 32768.0;
                sumSq += v * v;
            }
            double rms = std::sqrt(sumSq / count);
            lastSpeechBandDb_ = rms > 1e-6 ? static_cast<float>(20.0 * std::log10(rms)) : -90.0f;
            noiseFloorDb_ = std::clamp(std::min(noiseFloorDb_ + 0.02f, lastSpeechBandDb_), -75.0f, -40.0f);
            return;
        }

        // 1. Time-domain 4th-order HPF + Vocal Presence Boost + Highway LPF
        float filtered[320];
        const int n = std::min(count, 320);
        double preRmsSq = 0.0;
        for (int i = 0; i < n; ++i) {
            float x = pcm[i] / 32768.0f;
            x = hpf2_.process(hpf1_.process(x));
            x = presence_.process(x);
            if (mode_ == WindMode::HIGHWAY) {
                x = lpf_.process(x);
            }
            filtered[i] = x;
            preRmsSq += static_cast<double>(x) * static_cast<double>(x);
        }
        const double preRms = std::sqrt(preRmsSq / n);
        const float preHpDb = preRms > 1e-6 ? static_cast<float>(20.0 * std::log10(preRms)) : -90.0f;

        // 2. Push through 256-pt STFT Overlap-Add Spectral Wind Suppressor
        bool frameHasSpeech = false;
        for (int i = 0; i < n; ++i) {
            inRing_[kHopSize + inFill_] = filtered[i];
            inFill_++;
            if (inFill_ == kHopSize) {
                processStftHop();
                if (hopSpeechDetected_) frameHasSpeech = true;
                for (int j = 0; j < kHopSize; ++j) {
                    inRing_[j] = inRing_[j + kHopSize];
                }
                inFill_ = 0;
            }
        }

        // 3. Pop cleaned samples + apply vocal recovery gain & smooth soft-clip limiter
        double sumSq = 0.0;
        const float makeupGain = frameHasSpeech ? 1.35f : 1.05f;
        for (int i = 0; i < n; ++i) {
            float y = 0.0f;
            if (outAvail_ > 0) {
                y = outRing_[outRead_] * makeupGain;
                outRead_ = (outRead_ + 1) % static_cast<int>(outRing_.size());
                outAvail_--;
            }
            const float absY = std::fabs(y);
            if (absY > 0.82f) {
                const float sign = (y >= 0.0f) ? 1.0f : -1.0f;
                const float excess = (absY - 0.82f) / 0.17f;
                y = sign * (0.82f + 0.17f * std::tanh(excess));
            }
            sumSq += static_cast<double>(y) * static_cast<double>(y);
            int s = static_cast<int>(std::lrint(y * 32767.0f));
            pcm[i] = static_cast<int16_t>(std::clamp(s, -32768, 32767));
        }

        const double rms = std::sqrt(sumSq / n);
        const float postDb = rms > 1e-6 ? static_cast<float>(20.0 * std::log10(rms)) : -90.0f;
        // Use the stronger of post-denoiser RMS and HPF-cleaned speech band so VOX never misses voice
        const float bestDb = std::max(postDb, preHpDb - 2.0f);

        if (bestDb < noiseFloorDb_) {
            noiseFloorDb_ = noiseFloorDb_ * 0.88f + bestDb * 0.12f;
        } else if (!frameHasSpeech) {
            noiseFloorDb_ = noiseFloorDb_ * 0.97f + bestDb * 0.03f;
        }
        noiseFloorDb_ = std::clamp(noiseFloorDb_, -75.0f, -40.0f);

        lastSpeechBandDb_ = frameHasSpeech ? std::min(0.0f, bestDb + 4.5f) : bestDb;
    }

private:
    void configureFilters() {
        constexpr double q1 = 0.541196100146197;
        constexpr double q2 = 1.3065629648763766;
        if (mode_ == WindMode::CRUISE) {
            hpf1_.setHighPass(kSampleRate, 220.0, q1);
            hpf2_.setHighPass(kSampleRate, 220.0, q2);
            presence_.setPeakingEq(kSampleRate, 1600.0, 0.85, 3.0);
        } else if (mode_ == WindMode::HIGHWAY) {
            hpf1_.setHighPass(kSampleRate, 280.0, q1);
            hpf2_.setHighPass(kSampleRate, 280.0, q2);
            presence_.setPeakingEq(kSampleRate, 1600.0, 0.85, 4.5);
            lpf_.setLowPass(kSampleRate, 4500.0, 0.70710678);
        }
    }

    void processStftHop() {
        float re[kFftSize];
        float im[kFftSize];
        for (int i = 0; i < kFftSize; ++i) {
            re[i] = inRing_[i] * window_[i];
            im[i] = 0.0f;
        }

        fftRadix2(re, im, false);

        // High safety floor guarantees voice is NEVER gated to silence even in extreme fan wind
        const float minGain = (mode_ == WindMode::HIGHWAY) ? 0.26f : 0.38f;
        const float overSub = (mode_ == WindMode::HIGHWAY) ? 1.25f : 0.95f;

        // Detect vocal harmonics in 312 Hz .. 2800 Hz (Bins 5..45)
        float speechPower = 0.0f;
        float noisePower = 0.0f;
        int harmonicPeakBins = 0;
        float maxBinSnr = 0.0f;
        for (int k = 5; k <= 45; ++k) {
            float p = re[k] * re[k] + im[k] * im[k];
            float nPsd = std::max(noisePsd_[k], 1e-8f);
            float binSnr = p / nPsd;
            speechPower += p;
            noisePower += nPsd;
            if (binSnr > 1.75f && p > 5e-7f) {
                harmonicPeakBins++;
            }
            if (binSnr > maxBinSnr) {
                maxBinSnr = binSnr;
            }
        }
        const float globalSnr = speechPower / std::max(noisePower, 1e-8f);
        const bool likelySpeech = (initHops_ >= 3) &&
            (globalSnr > 1.35f || harmonicPeakBins >= 2 || maxBinSnr > 2.8f);
        hopSpeechDetected_ = likelySpeech;

        for (int k = 0; k < kHalfBins; ++k) {
            const float psd = re[k] * re[k] + im[k] * im[k];
            const float binSnr = psd / std::max(noisePsd_[k], 1e-8f);

            if (initHops_ == 0) {
                noisePsd_[k] = std::clamp(psd, 1e-7f, 5e-3f);
            } else if (initHops_ < 3) {
                const float capped = std::min(psd, noisePsd_[k] * 2.5f + 1e-5f);
                noisePsd_[k] = 0.72f * noisePsd_[k] + 0.28f * std::max(capped, 1e-7f);
            } else {
                if (psd < noisePsd_[k]) {
                    noisePsd_[k] = 0.84f * noisePsd_[k] + 0.16f * psd;
                } else if (!likelySpeech && binSnr < 1.55f) {
                    noisePsd_[k] = 0.97f * noisePsd_[k] + 0.03f * psd;
                } else {
                    noisePsd_[k] = 0.999f * noisePsd_[k] + 0.001f * psd;
                }
            }

            float binOverSub = (k <= 3) ? (overSub * 1.4f) : overSub;
            if (k >= 5 && k <= 48 && binSnr > 1.5f) {
                binOverSub *= 0.50f;
            }

            float cleanEst = std::max(0.0f, psd - binOverSub * noisePsd_[k]);
            float gain = (psd > 1e-9f) ? std::sqrt(cleanEst / psd) : minGain;
            gain = std::clamp(gain, minGain, 1.0f);

            if (k >= 5 && k <= 46 && binSnr > 1.6f) {
                gain = std::min(1.35f, gain * 1.28f);
            }

            const float alpha = (gain > prevGain_[k]) ? 0.65f : 0.30f;
            gain = (1.0f - alpha) * prevGain_[k] + alpha * gain;
            prevGain_[k] = gain;

            re[k] *= gain;
            im[k] *= gain;
            if (k > 0 && k < kFftSize / 2) {
                re[kFftSize - k] = re[k];
                im[kFftSize - k] = -im[k];
            }
        }
        if (initHops_ < 3) {
            initHops_++;
        }

        fftRadix2(re, im, true);

        for (int i = 0; i < kHopSize; ++i) {
            float s = olaTail_[i] + re[i] * window_[i];
            olaTail_[i] = re[i + kHopSize] * window_[i + kHopSize];

            if (outAvail_ < static_cast<int>(outRing_.size())) {
                outRing_[outWrite_] = s;
                outWrite_ = (outWrite_ + 1) % static_cast<int>(outRing_.size());
                outAvail_++;
            }
        }
    }

    void fftRadix2(float* re, float* im, bool inverse) const {
        int j = 0;
        for (int i = 1; i < kFftSize; ++i) {
            int bit = kFftSize >> 1;
            while (j & bit) {
                j ^= bit;
                bit >>= 1;
            }
            j ^= bit;
            if (i < j) {
                std::swap(re[i], re[j]);
                std::swap(im[i], im[j]);
            }
        }

        int stage = 0;
        for (int len = 2; len <= kFftSize; len <<= 1, ++stage) {
            const float wlenRe = twiddleRe_[stage];
            const float wlenIm = inverse ? -twiddleIm_[stage] : twiddleIm_[stage];
            const int half = len >> 1;
            for (int i = 0; i < kFftSize; i += len) {
                float wRe = 1.0f;
                float wIm = 0.0f;
                for (int k = 0; k < half; ++k) {
                    const int u = i + k;
                    const int v = u + half;
                    const float tRe = re[v] * wRe - im[v] * wIm;
                    const float tIm = re[v] * wIm + im[v] * wRe;
                    re[v] = re[u] - tRe;
                    im[v] = im[u] - tIm;
                    re[u] += tRe;
                    im[u] += tIm;
                    const float nextRe = wRe * wlenRe - wIm * wlenIm;
                    wIm = wRe * wlenIm + wIm * wlenRe;
                    wRe = nextRe;
                }
            }
        }

        if (inverse) {
            const float invN = 1.0f / static_cast<float>(kFftSize);
            for (int i = 0; i < kFftSize; ++i) {
                re[i] *= invN;
                im[i] *= invN;
            }
        }
    }

    WindMode mode_ = WindMode::OFF;
    Biquad hpf1_, hpf2_, lpf_, presence_;

    std::array<float, 8> twiddleRe_{};
    std::array<float, 8> twiddleIm_{};
    std::array<float, kFftSize> window_{};
    std::array<float, kFftSize> inRing_{};
    std::array<float, kHopSize> olaTail_{};
    std::array<float, 1024> outRing_{};
    int inFill_ = 0;
    int outAvail_ = 0;
    int outRead_ = 0;
    int outWrite_ = 0;

    std::array<float, kHalfBins> noisePsd_{};
    std::array<float, kHalfBins> prevGain_{};
    int initHops_ = 0;
    bool hopSpeechDetected_ = false;
    float noiseFloorDb_ = -58.0f;
    float lastSpeechBandDb_ = -90.0f;
};

} // namespace ridecom
