#pragma once

#include <atomic>
#include <cstddef>
#include <cstdint>

struct DenoiseState;

namespace whisperline {

/**
 * Native 48 kHz voice capture DSP pipeline:
 *  1. 80 Hz 1st-order high-pass filter (removes DC/handling rumble)
 *  2. Lightweight time-domain NLMS Acoustic Echo Canceler (AEC) with double-talk detection
 *     (supplements Android hardware VoiceCommunication AEC on speakerphone)
 *  3. RNNoise neural noise suppressor (processes four 480-sample / 10 ms subframes per 40 ms frame)
 *  4. Smooth Automatic Gain Control (AGC) + soft-knee limiter
 */
class AudioDsp {
public:
    static constexpr int kSampleRate = 48000;
    static constexpr size_t kFrameSamples = 1920;       // 40 ms @ 48 kHz (4 x 480-sample RNNoise subframes)
    static constexpr size_t kRnnoiseFrameSamples = 480; // 10 ms @ 48 kHz

    AudioDsp();
    ~AudioDsp();

    AudioDsp(const AudioDsp&) = delete;
    AudioDsp& operator=(const AudioDsp&) = delete;

    void reset();

    void setNoiseSuppressionEnabled(bool enabled) noexcept {
        nsEnabled_.store(enabled, std::memory_order_relaxed);
    }

    bool isNoiseSuppressionEnabled() const noexcept {
        return nsEnabled_.load(std::memory_order_relaxed);
    }

    /**
     * Feeds a 40 ms far-end playback frame into the AEC reference history.
     * Called from the decode/playback worker thread (lock-free SPSC or single-slot atomic swap).
     */
    void feedPlaybackReference(const int16_t* pcm, size_t samples) noexcept;

    /**
     * Processes a 40 ms (1920-sample) near-end microphone frame in-place.
     * Called from the capture/encode worker thread.
     */
    void processCaptureFrame(int16_t* pcm, size_t samples) noexcept;

private:
    static constexpr size_t kAecTaps = 128;      // ~2.67 ms per decimated tap -> decimate 4x = ~10.7 ms tail
    static constexpr size_t kAecDecim = 4;       // 12 kHz sub-band NLMS for fast convergence & low CPU
    static constexpr size_t kRefRingSize = 4096; // Power of 2, ~85 ms of 48 kHz far-end reference

    DenoiseState* rnnoise_{nullptr};
    std::atomic<bool> nsEnabled_{true};

    // High-pass filter state
    float hpPrevIn_{0.0f};
    float hpPrevOut_{0.0f};

    // Far-end reference ring buffer (single-producer playback thread, single-consumer capture thread)
    alignas(64) std::atomic<size_t> refWriteIdx_{0};
    alignas(64) std::atomic<size_t> refReadIdx_{0};
    float refRing_[kRefRingSize]{};

    // NLMS AEC state at 12 kHz (decimated by 4)
    float aecWeights_[kAecTaps]{};
    float aecHistory_[kAecTaps]{};
    size_t aecHistPos_{0};
    float aecFarEnergy_{1e-4f};
    float aecNearEnergy_{1e-4f};

    // AGC state
    float agcGain_{1.0f};
    float agcRmsSmooth_{0.05f};
    float rnnoiseScratch_[kRnnoiseFrameSamples]{};
};

} // namespace whisperline
