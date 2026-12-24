#include "audio_dsp.h"

#include <algorithm>
#include <cmath>
#include <cstring>

extern "C" {
#include "rnnoise.h"
}

namespace whisperline {

namespace {
constexpr float kInvInt16 = 1.0f / 32768.0f;
constexpr float kInt16MaxF = 32767.0f;
constexpr float kInt16MinF = -32768.0f;
} // namespace

AudioDsp::AudioDsp() {
    rnnoise_ = rnnoise_create(nullptr);
    reset();
}

AudioDsp::~AudioDsp() {
    if (rnnoise_ != nullptr) {
        rnnoise_destroy(rnnoise_);
        rnnoise_ = nullptr;
    }
}

void AudioDsp::reset() {
    hpPrevIn_ = 0.0f;
    hpPrevOut_ = 0.0f;
    refWriteIdx_.store(0, std::memory_order_relaxed);
    refReadIdx_.store(0, std::memory_order_relaxed);
    std::memset(refRing_, 0, sizeof(refRing_));
    std::memset(aecWeights_, 0, sizeof(aecWeights_));
    std::memset(aecHistory_, 0, sizeof(aecHistory_));
    aecHistPos_ = 0;
    aecFarEnergy_ = 1e-4f;
    aecNearEnergy_ = 1e-4f;
    agcGain_ = 1.0f;
    agcRmsSmooth_ = 0.05f;
}

void AudioDsp::feedPlaybackReference(const int16_t* pcm, size_t samples) noexcept {
    if (pcm == nullptr || samples == 0) return;
    size_t w = refWriteIdx_.load(std::memory_order_relaxed);
    const size_t mask = kRefRingSize - 1;
    for (size_t i = 0; i < samples; ++i) {
        refRing_[(w + i) & mask] = static_cast<float>(pcm[i]) * kInvInt16;
    }
    refWriteIdx_.store(w + samples, std::memory_order_release);
}

void AudioDsp::processCaptureFrame(int16_t* pcm, size_t samples) noexcept {
    if (pcm == nullptr || samples == 0) return;

    // 1. High-pass filter (~80 Hz @ 48 kHz: alpha = 0.9896)
    constexpr float kHpAlpha = 0.9896f;
    float floatBuf[kFrameSamples];
    const size_t count = samples < kFrameSamples ? samples : kFrameSamples;

    for (size_t i = 0; i < count; ++i) {
        const float in = static_cast<float>(pcm[i]) * kInvInt16;
        const float out = kHpAlpha * (hpPrevOut_ + in - hpPrevIn_);
        hpPrevIn_ = in;
        hpPrevOut_ = out;
        floatBuf[i] = out;
    }

    // 2. Software decimated NLMS AEC bypassed: rely on Android VoiceCommunication HAL AEC
    //    to avoid subtracting an unaligned 12 kHz aliased estimate from 48 kHz speech.

    // 3. RNNoise neural noise suppression (48 kHz, run in 4 x 480-sample 10 ms subframes per 40 ms frame)
    float vadProb = 1.0f;
    if (rnnoise_ != nullptr && nsEnabled_.load(std::memory_order_relaxed) && count >= kRnnoiseFrameSamples) {
        float vadSum = 0.0f;
        size_t subframes = 0;
        constexpr size_t kMaxSubframes = kFrameSamples / kRnnoiseFrameSamples;
        for (size_t s = 0; s < kMaxSubframes; ++s) {
            const size_t offset = s * kRnnoiseFrameSamples;
            if (offset + kRnnoiseFrameSamples > count) break;
            for (size_t i = 0; i < kRnnoiseFrameSamples; ++i) {
                rnnoiseScratch_[i] = floatBuf[offset + i] * 32768.0f;
            }
            vadSum += rnnoise_process_frame(rnnoise_, rnnoiseScratch_, rnnoiseScratch_);
            ++subframes;
            for (size_t i = 0; i < kRnnoiseFrameSamples; ++i) {
                floatBuf[offset + i] = rnnoiseScratch_[i] * kInvInt16;
            }
        }
        if (subframes > 0) {
            vadProb = vadSum / static_cast<float>(subframes);
        }
    }

    // 4. Smooth AGC + soft limiter (only adapts gain up during speech to avoid pumping noise floor)
    float sumSq = 0.0f;
    for (size_t i = 0; i < count; ++i) {
        sumSq += floatBuf[i] * floatBuf[i];
    }
    const float rms = std::sqrt(sumSq / static_cast<float>(count) + 1e-9f);
    constexpr float kTargetRms = 0.14f;
    constexpr float kMinGain = 0.35f;
    constexpr float kMaxGain = 3.5f;

    if (rms > 0.008f && vadProb > 0.35f) {
        agcRmsSmooth_ = 0.90f * agcRmsSmooth_ + 0.10f * rms;
        const float desiredGain = std::clamp(kTargetRms / (agcRmsSmooth_ + 1e-4f), kMinGain, kMaxGain);
        const float coeff = (desiredGain < agcGain_) ? 0.25f : 0.04f; // Fast attack, smooth release
        agcGain_ += coeff * (desiredGain - agcGain_);
    } else if (rms > 0.5f) {
        // Immediate attenuation on loud spikes regardless of VAD
        agcGain_ = std::max(kMinGain, agcGain_ * 0.8f);
    }

    for (size_t i = 0; i < count; ++i) {
        float sample = floatBuf[i] * agcGain_;
        // Soft-knee limiter above 0.90 to prevent harsh digital clipping
        if (sample > 0.90f) {
            sample = 0.90f + 0.10f * std::tanh((sample - 0.90f) * 10.0f);
        } else if (sample < -0.90f) {
            sample = -0.90f + 0.10f * std::tanh((sample + 0.90f) * 10.0f);
        }
        const float scaled = std::clamp(sample * 32768.0f, kInt16MinF, kInt16MaxF);
        pcm[i] = static_cast<int16_t>(scaled);
    }
}

} // namespace whisperline
