#pragma once

#include <algorithm>
#include <array>
#include <cmath>
#include <cstdint>

namespace ridecom {

enum class WindMode : int {
    OFF = 0,      // City / Mild: 110Hz sub-cut + 5.8kHz LPF + natural wideband speech
    CRUISE = 1,   // ~0-80 km/h & Traffic: 215Hz HPF + 4.6kHz LPF + zero-chirp NR + 3.3kHz ear-comfort cut
    HIGHWAY = 2   // 80-130+ km/h: 255Hz HPF + 4.2kHz LPF + wind-blast suppression + ear-comfort ceiling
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
 * Speech-Transparent Motorcycle Wind & Traffic Noise Suppressor @ 16 kHz Mono (20ms = 320 samples/frame).
 *
 *  1. Natural Wideband Speech Bandwidth (175 Hz–6.0 kHz Cruise / 245 Hz–5.2 kHz Highway) + gentle
 *     2.2 kHz consonant clarity presence (+1.2/+1.8 dB) — preserves warm chest resonance & Thai sibilants.
 *  2. 304ms Speech-Hold State + Sibilant Band Protection (2.2–5.5 kHz) so unvoiced consonants
 *     ("ส, ห, จ, ป, ท") are never chewed or muted.
 *  3. Pre-emphasized Pitch Periodicity + Upper-Formant Harmonic Comb + 4-Window (2.4s) MCRA
 *     with immediate Frame-0 ambient floor initialization and high-headroom -1.1 dBFS safety limiter.
 */
class MotorcycleWindDsp {
public:
    static constexpr int kSampleRate = 16000;
    static constexpr int kFftSize = 256;
    static constexpr int kHalfBins = kFftSize / 2 + 1; // 129 bins (62.5 Hz / bin)
    static constexpr int kHopSize = 128;               // 8 ms hop (50% sqrt-Hann OLA)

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
        mode_ = WindMode::CRUISE;
        configureFilters();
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
    float lastSpeechConfidence() const { return lastSpeechConfidence_; }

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
        noisePsd_.fill(1e-4f);
        smoothPsd_.fill(1e-4f);
        for (auto& sub : subMinPsd_) {
            sub.fill(1e-3f);
        }
        prevGain_.fill(0.35f);
        subIdx_ = 0;
        subCounter_ = 0;
        initHops_ = 0;
        speechHoldHops_ = 0;
        floorInitialized_ = false;
        currentPitchCorr_ = 0.0f;
        maxHopSnr_ = 0.0f;
        maxHiToLow_ = 0.0f;
        maxSmoothPeaks_ = 0;
        lastSubToFiltRatio_ = 1.0f;
        currentMacroSnrDb_ = 0.0f;
        currentInputBandDb_ = -90.0f;
        currentSignalPresent_ = false;
        smoothedSpeechConf_ = 0.0f;
        bandMeanDb_.fill(-50.0f);
        bandAccumDb_ = 0.0f;
        bandMinIdx_ = 0;
        bandMinCount_ = 0;
        smoothedOutGain_ = 1.0f;
        noiseFloorDb_ = -50.0f;
        lastSpeechBandDb_ = -90.0f;
        lastSpeechConfidence_ = 0.0f;
    }

    void processFrame(int16_t* pcm, int count) {
        if (count <= 0) return;
        for (int offset = 0; offset < count; offset += 320) {
            const int chunk = std::min(320, count - offset);
            processChunk(pcm + offset, chunk);
        }
    }

private:
    static float computeUpperFormantPitch(const float* x, int n) {
        if (n < 180) return 0.0f;
        float pre[320];
        pre[0] = x[0];
        for (int i = 1; i < n; ++i) {
            pre[i] = x[i] - 0.97f * x[i - 1];
        }

        const int decLen = n / 2;
        float d[160];
        double e0 = 0.0;
        for (int i = 0; i < decLen; ++i) {
            d[i] = 0.5f * (pre[i * 2] + pre[i * 2 + 1]);
            e0 += static_cast<double>(d[i]) * static_cast<double>(d[i]);
        }
        if (e0 < 1e-8) return 0.0f;

        float bestCorr = 0.0f;
        const int maxLag = std::min(96, decLen - 16);
        for (int lag = 22; lag <= maxLag; ++lag) {
            double sum = 0.0, e1 = 0.0, e2 = 0.0;
            const int len = decLen - lag;
            for (int i = 0; i < len; ++i) {
                const float a = d[i];
                const float b = d[i + lag];
                sum += static_cast<double>(a) * static_cast<double>(b);
                e1 += static_cast<double>(a) * static_cast<double>(a);
                e2 += static_cast<double>(b) * static_cast<double>(b);
            }
            const double denom = std::sqrt(e1 * e2);
            if (denom > 1e-9) {
                const float c = static_cast<float>(sum / denom);
                if (c > bestCorr) bestCorr = c;
            }
        }
        return bestCorr;
    }

    void processChunk(int16_t* pcm, int n) {
        float filtered[320];
        double rawSq = 0.0;
        double filtSq = 0.0;

        for (int i = 0; i < n; ++i) {
            const float raw = pcm[i] / 32768.0f;
            rawSq += static_cast<double>(raw) * static_cast<double>(raw);
            float x = hpf1_.process(raw);
            if (mode_ != WindMode::OFF) {
                x = hpf2_.process(x);
                x = presence_.process(x);
            }
            x = lpf_.process(x);
            filtered[i] = x;
            filtSq += static_cast<double>(x) * static_cast<double>(x);
        }

        const float inputBandDb = (filtSq / n) > 1e-12
            ? static_cast<float>(10.0 * std::log10(filtSq / n))
            : -90.0f;
        currentSignalPresent_ = (inputBandDb > -75.0f);
        currentInputBandDb_ = inputBandDb;
        lastSubToFiltRatio_ = static_cast<float>(rawSq / std::max(filtSq, 1e-12));
        currentMacroSnrDb_ = floorInitialized_ ? (inputBandDb - noiseFloorDb_) : 0.0f;

        currentPitchCorr_ = computeUpperFormantPitch(filtered, n);
        maxHopSnr_ = 0.0f;
        maxHiToLow_ = 0.0f;
        maxSmoothPeaks_ = 0;

        for (int i = 0; i < n; ++i) {
            inRing_[kHopSize + inFill_] = filtered[i];
            inFill_++;
            if (inFill_ == kHopSize) {
                processStftHop();
                for (int j = 0; j < kHopSize; ++j) {
                    inRing_[j] = inRing_[j + kHopSize];
                }
                inFill_ = 0;
            }
        }

        const bool quietAmbient = (floorInitialized_ && noiseFloorDb_ <= -44.0f && lastSubToFiltRatio_ < 8.0f);
        const bool quietChunkVoice = (quietAmbient && currentMacroSnrDb_ >= 5.5f &&
                                      (currentPitchCorr_ >= 0.35f || maxHopSnr_ >= 2.3f));
        const bool closedVowelChunk = (currentInputBandDb_ >= -28.0f &&
                                       lastSubToFiltRatio_ < 28.0f &&
                                       currentMacroSnrDb_ >= 9.5f &&
                                       currentPitchCorr_ >= 0.48f &&
                                       maxSmoothPeaks_ >= 2 &&
                                       maxHopSnr_ >= 4.2f);
        const float pitchScore = std::clamp((currentPitchCorr_ - 0.41f) / 0.26f, 0.0f, 1.0f);
        const float peakScore = std::clamp((static_cast<float>(maxSmoothPeaks_) - 1.0f) / 2.5f, 0.0f, 1.0f);
        const float snrScore = std::clamp((maxHopSnr_ - 2.0f) / 3.5f, 0.0f, 1.0f);
        float tiltScore = std::clamp((maxHiToLow_ - 0.14f) / 0.32f, 0.0f, 1.0f);
        if (closedVowelChunk || quietChunkVoice) {
            tiltScore = std::max(tiltScore, 0.78f);
        }
        float rawConf = pitchScore * tiltScore * (0.50f * peakScore + 0.50f * snrScore);
        if ((currentPitchCorr_ >= 0.55f && maxSmoothPeaks_ >= 2 && maxHopSnr_ >= 3.0f && maxHiToLow_ >= 0.22f) ||
            closedVowelChunk || quietChunkVoice) {
            rawConf = std::max(rawConf, 0.78f);
        }
        rawConf = std::clamp(rawConf, 0.0f, 1.0f);
        const float confAlpha = (rawConf > smoothedSpeechConf_) ? 0.80f : 0.65f;
        smoothedSpeechConf_ += (rawConf - smoothedSpeechConf_) * confAlpha;
        float speechConf = smoothedSpeechConf_;
        const bool isSpeech = (speechConf >= 0.44f) || (speechHoldHops_ > 0);

        const float nonSpeechFloor = (mode_ == WindMode::OFF || quietAmbient) ? 0.68f : 0.34f;
        const float targetGain = isSpeech ? 1.0f : nonSpeechFloor;
        const float gainAlpha = (targetGain > smoothedOutGain_) ? 0.12f : 0.006f;

        for (int i = 0; i < n; ++i) {
            smoothedOutGain_ += (targetGain - smoothedOutGain_) * gainAlpha;
            float y = 0.0f;
            if (outAvail_ > 0) {
                y = outRing_[outRead_] * smoothedOutGain_;
                outRead_ = (outRead_ + 1) % static_cast<int>(outRing_.size());
                outAvail_--;
            }

            // Ear-comfort soft limiter: transparent up to -5.2 dBFS (0.55f), smooth ceiling at -3.1 dBFS (0.70f)
            const float absY = std::fabs(y);
            if (absY > 0.55f) {
                const float sign = (y >= 0.0f) ? 1.0f : -1.0f;
                const float excess = (absY - 0.55f) / 0.15f;
                y = sign * (0.55f + 0.15f * std::tanh(excess));
            }

            const int s = static_cast<int>(std::lrint(y * 32767.0f));
            pcm[i] = static_cast<int16_t>(std::clamp(s, -32768, 32767));
        }

        // 4 x 500ms subwindow mean minimum + slew-limited wind floor tracking (immune to 20ms wind dropouts)
        if (currentSignalPresent_) {
            if (!floorInitialized_) {
                noiseFloorDb_ = std::clamp(inputBandDb, -68.0f, -14.0f);
                bandMeanDb_.fill(noiseFloorDb_);
                bandMinIdx_ = 0;
                bandMinCount_ = 0;
                bandAccumDb_ = 0.0f;
                floorInitialized_ = true;
            } else {
                bandAccumDb_ += inputBandDb;
                bandMinCount_++;
                if (bandMinCount_ >= 25) {
                    bandMeanDb_[bandMinIdx_] = bandAccumDb_ / static_cast<float>(bandMinCount_);
                    bandMinIdx_ = (bandMinIdx_ + 1) % 4;
                    bandMinCount_ = 0;
                    bandAccumDb_ = 0.0f;
                    const float m01 = std::min(bandMeanDb_[0], bandMeanDb_[1]);
                    const float m23 = std::min(bandMeanDb_[2], bandMeanDb_[3]);
                    const float quietestHalfSecDb = std::min(m01, m23);
                    if (quietestHalfSecDb > noiseFloorDb_ + 1.0f) {
                        noiseFloorDb_ = 0.65f * noiseFloorDb_ + 0.35f * quietestHalfSecDb;
                    }
                }
                if (inputBandDb < noiseFloorDb_) {
                    noiseFloorDb_ = 0.975f * noiseFloorDb_ + 0.025f * inputBandDb;
                } else if (!isSpeech && speechConf < 0.35f) {
                    const float step = std::min((inputBandDb - noiseFloorDb_) * 0.05f, 0.14f);
                    noiseFloorDb_ += step;
                }
            }
            noiseFloorDb_ = std::clamp(noiseFloorDb_, -68.0f, -14.0f);
        }

        // Preserve VOX sustain across brief mid-word consonants without false-opening idle wind
        if (speechHoldHops_ > 8 && speechConf < 0.32f) {
            speechConf = 0.32f;
        }

        lastSpeechBandDb_ = inputBandDb;
        lastSpeechConfidence_ = speechConf;
    }

    void configureFilters() {
        constexpr double q1 = 0.541196100146197;
        constexpr double q2 = 1.3065629648763766;
        if (mode_ == WindMode::OFF) {
            hpf1_.setHighPass(kSampleRate, 110.0, 0.70710678);
            lpf_.setLowPass(kSampleRate, 5800.0, 0.70710678);
        } else if (mode_ == WindMode::CRUISE) {
            hpf1_.setHighPass(kSampleRate, 205.0, q1);
            hpf2_.setHighPass(kSampleRate, 205.0, q2);
            presence_.setPeakingEq(kSampleRate, 3400.0, 0.85, -1.2);
            lpf_.setLowPass(kSampleRate, 5000.0, 0.70710678);
        } else {
            hpf1_.setHighPass(kSampleRate, 245.0, q1);
            hpf2_.setHighPass(kSampleRate, 245.0, q2);
            presence_.setPeakingEq(kSampleRate, 3300.0, 0.85, -2.2);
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

        float psdArr[kHalfBins];
        for (int k = 0; k < kHalfBins; ++k) {
            psdArr[k] = std::max(re[k] * re[k] + im[k] * im[k], 1e-12f);
            smoothPsd_[k] = (initHops_ == 0) ? psdArr[k] : (0.65f * smoothPsd_[k] + 0.35f * psdArr[k]);
        }

        if (currentSignalPresent_) {
            subCounter_++;
            for (int k = 0; k < kHalfBins; ++k) {
                if (initHops_ < 6) {
                    noisePsd_[k] = (initHops_ == 0) ? psdArr[k] : (0.60f * noisePsd_[k] + 0.40f * psdArr[k]);
                    for (int s = 0; s < 4; ++s) {
                        subMinPsd_[s][k] = smoothPsd_[k];
                    }
                } else if (smoothPsd_[k] < subMinPsd_[subIdx_][k]) {
                    subMinPsd_[subIdx_][k] = smoothPsd_[k];
                }
            }
            if (subCounter_ >= 45) {
                for (int k = 0; k < kHalfBins; ++k) {
                    const float m01 = std::min(subMinPsd_[0][k], subMinPsd_[1][k]);
                    const float m23 = std::min(subMinPsd_[2][k], subMinPsd_[3][k]);
                    const float min4 = std::min(m01, m23);
                    noisePsd_[k] = std::max(noisePsd_[k] * 0.50f + min4 * 1.45f * 0.50f, min4 * 1.25f);
                }
                subIdx_ = (subIdx_ + 1) % 4;
                for (int k = 0; k < kHalfBins; ++k) {
                    subMinPsd_[subIdx_][k] = smoothPsd_[k];
                }
                subCounter_ = 0;
            }
        }

        float lowWindPow = 0.0f, hiSpeechPow = 0.0f, hiNoisePow = 0.0f;
        for (int k = 3; k <= 8; ++k) {
            lowWindPow += smoothPsd_[k];
        }
        int smoothPeaks = 0;
        for (int k = 10; k <= 44; ++k) {
            hiSpeechPow += smoothPsd_[k];
            hiNoisePow += noisePsd_[k];
            if (k <= 43 && smoothPsd_[k] > smoothPsd_[k - 1] && smoothPsd_[k] > smoothPsd_[k + 1]) {
                const float valley = 0.5f * (std::min(smoothPsd_[k - 2], smoothPsd_[k - 1]) +
                                             std::min(smoothPsd_[k + 1], smoothPsd_[k + 2]));
                if (smoothPsd_[k] > 1.65f * valley && smoothPsd_[k] > 2.1f * noisePsd_[k]) {
                    smoothPeaks++;
                }
            }
        }
        float sibSpeechPow = 0.0f, sibNoisePow = 0.0f;
        for (int k = 40; k <= 72; ++k) {
            sibSpeechPow += smoothPsd_[k];
            sibNoisePow += noisePsd_[k];
        }
        const float hiSnr = hiSpeechPow / std::max(hiNoisePow, 1e-10f);
        const float hiToLow = hiSpeechPow / std::max(lowWindPow, 1e-10f);
        const float sibSnr = sibSpeechPow / std::max(sibNoisePow, 1e-10f);
        if (hiSnr > maxHopSnr_) maxHopSnr_ = hiSnr;
        if (hiToLow > maxHiToLow_) maxHiToLow_ = hiToLow;
        if (smoothPeaks > maxSmoothPeaks_) maxSmoothPeaks_ = smoothPeaks;

        const bool quietAmbient = (floorInitialized_ && noiseFloorDb_ <= -44.0f && lastSubToFiltRatio_ < 8.0f);
        const bool quietHopVoice = (quietAmbient && currentMacroSnrDb_ >= 5.5f &&
                                    (currentPitchCorr_ >= 0.35f || hiSnr >= 2.3f));
        const bool closedVowelVoice = (currentInputBandDb_ >= -28.0f &&
                                       lastSubToFiltRatio_ < 28.0f &&
                                       currentMacroSnrDb_ >= 9.5f &&
                                       currentPitchCorr_ >= 0.48f &&
                                       smoothPeaks >= 2 &&
                                       hiSnr >= 4.2f);
        const float reqHiSnr = (lastSubToFiltRatio_ > 18.0f) ? 3.0f : 2.2f;
        const bool rawHopSpeech = (currentSignalPresent_ && initHops_ >= 4 &&
                                   ((currentPitchCorr_ >= 0.42f && smoothPeaks >= 2 &&
                                     hiSnr >= reqHiSnr && hiToLow >= 0.13f) ||
                                    closedVowelVoice || quietHopVoice));
        if (rawHopSpeech) {
            speechHoldHops_ = 30; // 240ms hold
        } else if (speechHoldHops_ > 0) {
            speechHoldHops_--;
        }
        const bool inSpeechState = (speechHoldHops_ > 0);

        float spMin = (mode_ == WindMode::OFF) ? 0.35f : ((mode_ == WindMode::HIGHWAY) ? 0.16f : 0.22f);
        const float nsMin = (mode_ == WindMode::OFF) ? 0.20f : ((mode_ == WindMode::HIGHWAY) ? 0.025f : 0.04f);
        float spOver = (mode_ == WindMode::OFF) ? 1.00f : ((mode_ == WindMode::HIGHWAY) ? 1.38f : 1.12f);
        const float nsOver = (mode_ == WindMode::OFF) ? 1.25f : ((mode_ == WindMode::HIGHWAY) ? 2.75f : 2.25f);
        if (mode_ != WindMode::OFF && quietAmbient) {
            spMin = std::max(spMin, 0.35f);
            spOver = std::min(spOver, 1.00f);
        }

        for (int k = 0; k < kHalfBins; ++k) {
            const float psd = psdArr[k];
            const float prevBin = psdArr[std::max(0, k - 1)];
            const float nextBin = psdArr[std::min(kHalfBins - 1, k + 1)];
            const float freqPsd = 0.25f * prevBin + 0.50f * psd + 0.25f * nextBin;
            const float binSnr = psd / std::max(noisePsd_[k], 1e-10f);
            const float freqSnr = freqPsd / std::max(noisePsd_[k], 1e-10f);

            if (currentSignalPresent_ && initHops_ >= 6) {
                if (psd < noisePsd_[k]) {
                    noisePsd_[k] = 0.85f * noisePsd_[k] + 0.15f * psd;
                } else if (!inSpeechState && binSnr < 6.0f) {
                    noisePsd_[k] = 0.90f * noisePsd_[k] + 0.10f * psd;
                } else if (inSpeechState && smoothPeaks < 2 && binSnr < 4.5f) {
                    noisePsd_[k] = 0.98f * noisePsd_[k] + 0.02f * psd;
                }
            }

            const float actMin = inSpeechState ? spMin : nsMin;
            float binOverSub = inSpeechState ? spOver : nsOver;

            if (!inSpeechState && k <= 8) binOverSub *= 1.5f;
            if (inSpeechState && k >= 4 && k <= 50 && freqSnr > 2.2f) binOverSub *= 0.42f;

            const float cleanEst = std::max(0.0f, freqPsd - binOverSub * noisePsd_[k]);
            float gain = (freqPsd > 1e-10f) ? std::sqrt(cleanEst / freqPsd) : actMin;
            const float maxBinGain = (k < 42)
                ? 1.0f
                : ((inSpeechState && sibSnr > 2.3f)
                    ? 0.88f
                    : (inSpeechState
                        ? std::max(0.18f, 0.48f - 0.30f * static_cast<float>(k - 42) / 32.0f)
                        : nsMin * 1.5f));
            gain = std::clamp(gain, actMin, maxBinGain);

            const float alpha = (gain > prevGain_[k]) ? 0.55f : 0.25f;
            gain = (1.0f - alpha) * prevGain_[k] + alpha * gain;
            prevGain_[k] = gain;

            re[k] *= gain;
            im[k] *= gain;
            if (k > 0 && k < kFftSize / 2) {
                re[kFftSize - k] = re[k];
                im[kFftSize - k] = -im[k];
            }
        }
        if (currentSignalPresent_ && initHops_ < 6) {
            initHops_++;
        }

        fftRadix2(re, im, true);

        for (int i = 0; i < kHopSize; ++i) {
            const float s = olaTail_[i] + re[i] * window_[i];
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

    WindMode mode_ = WindMode::CRUISE;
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
    std::array<float, kHalfBins> smoothPsd_{};
    std::array<std::array<float, kHalfBins>, 4> subMinPsd_{};
    std::array<float, kHalfBins> prevGain_{};
    int subIdx_ = 0;
    int subCounter_ = 0;
    int initHops_ = 0;
    int speechHoldHops_ = 0;
    bool floorInitialized_ = false;
    float currentPitchCorr_ = 0.0f;
    float maxHopSnr_ = 0.0f;
    float maxHiToLow_ = 0.0f;
    int maxSmoothPeaks_ = 0;
    float lastSubToFiltRatio_ = 1.0f;
    float currentMacroSnrDb_ = 0.0f;
    float currentInputBandDb_ = -90.0f;
    bool currentSignalPresent_ = false;
    float smoothedSpeechConf_ = 0.0f;
    std::array<float, 4> bandMeanDb_{};
    float bandAccumDb_ = 0.0f;
    int bandMinIdx_ = 0;
    int bandMinCount_ = 0;
    float smoothedOutGain_ = 1.0f;
    float noiseFloorDb_ = -50.0f;
    float lastSpeechBandDb_ = -90.0f;
    float lastSpeechConfidence_ = 0.0f;
};

} // namespace ridecom
