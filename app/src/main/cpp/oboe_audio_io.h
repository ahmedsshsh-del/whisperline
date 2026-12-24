#pragma once

#include "spsc_ring_buffer.h"

#include <atomic>
#include <cstdint>
#include <memory>
#include <mutex>
#include <oboe/Oboe.h>

namespace whisperline {

/**
 * Full-duplex ultra-low-latency audio I/O backed by Google Oboe (AAudio on Android 8.1+,
 * OpenSL ES fallback on older Android).
 *
 * Real-time contract:
 *  - onAudioReady() NEVER allocates heap memory, NEVER locks a mutex, and NEVER calls JNI.
 *  - Audio samples cross between the Oboe callbacks and worker threads solely via lock-free
 *    SpscRingBuffer<int16_t, 16384> queues.
 *  - If the hardware refuses 48 kHz, a zero-allocation linear resampler inside the callback
 *    converts cleanly to/from 48 kHz mono PCM16.
 */
class OboeAudioIO {
public:
    static constexpr int32_t kTargetSampleRate = 48000;
    static constexpr int32_t kChannelCount = 1;
    static constexpr size_t kRingCapacity = 16384; // Power of 2 (~341 ms @ 48 kHz)

    OboeAudioIO();
    ~OboeAudioIO();

    OboeAudioIO(const OboeAudioIO&) = delete;
    OboeAudioIO& operator=(const OboeAudioIO&) = delete;

    bool start();
    void stop();

    /**
     * Checks if Oboe reported a stream disconnect (e.g. headset/Bluetooth switch) and
     * transparently reopens the affected stream(s). Must be called from a non-audio thread.
     */
    void restartIfDisconnected();

    /**
     * Observe sequence counter BEFORE checking ring buffer to avoid futex lost-wakeup races.
     */
    uint32_t captureWakeSeq() const noexcept {
        return captureWakeSeq_.load(std::memory_order_acquire);
    }

    uint32_t playbackWakeSeq() const noexcept {
        return playbackWakeSeq_.load(std::memory_order_acquire);
    }

    /**
     * Event-driven wait for capture audio (woken immediately by InputCallback via futex).
     * Never blocks longer than [timeoutMs].
     */
    void waitForCaptureData(uint32_t observedSeq, int timeoutMs) noexcept;

    /**
     * Event-driven wait for playback ring space (woken immediately by OutputCallback via futex).
     * Never blocks longer than [timeoutMs].
     */
    void waitForPlaybackSpace(uint32_t observedSeq, int timeoutMs) noexcept;

    /**
     * Wakes any sleeping capture/playback worker threads (used during shutdown).
     */
    void wakeWorkers() noexcept;

    SpscRingBuffer<int16_t, kRingCapacity>& captureRing() noexcept { return captureRing_; }
    SpscRingBuffer<int16_t, kRingCapacity>& playbackRing() noexcept { return playbackRing_; }

    void setMuted(bool muted) noexcept {
        muted_.store(muted, std::memory_order_relaxed);
    }

    bool isRunning() const noexcept {
        return running_.load(std::memory_order_acquire);
    }

    int32_t actualInputSampleRate() const noexcept {
        return inputSampleRate_.load(std::memory_order_relaxed);
    }

    int32_t actualOutputSampleRate() const noexcept {
        return outputSampleRate_.load(std::memory_order_relaxed);
    }

    int32_t outputFramesPerBurst() const noexcept {
        return outputFramesPerBurst_.load(std::memory_order_relaxed);
    }

    bool isLowLatency() const noexcept {
        return lowLatencyActive_.load(std::memory_order_relaxed);
    }

    uint64_t captureOverruns() const noexcept {
        return captureOverruns_.load(std::memory_order_relaxed);
    }

    uint64_t playbackUnderruns() const noexcept {
        return playbackUnderruns_.load(std::memory_order_relaxed);
    }

private:
    class InputCallback final : public oboe::AudioStreamDataCallback {
    public:
        explicit InputCallback(OboeAudioIO* owner) : owner_(owner) {}
        oboe::DataCallbackResult onAudioReady(
            oboe::AudioStream* stream,
            void* audioData,
            int32_t numFrames
        ) override;

    private:
        OboeAudioIO* owner_;
    };

    class OutputCallback final : public oboe::AudioStreamDataCallback {
    public:
        explicit OutputCallback(OboeAudioIO* owner) : owner_(owner) {}
        oboe::DataCallbackResult onAudioReady(
            oboe::AudioStream* stream,
            void* audioData,
            int32_t numFrames
        ) override;

    private:
        OboeAudioIO* owner_;
    };

    class ErrorCallback final : public oboe::AudioStreamErrorCallback {
    public:
        ErrorCallback(OboeAudioIO* owner, bool isInput) : owner_(owner), isInput_(isInput) {}
        void onErrorAfterClose(oboe::AudioStream* stream, oboe::Result error) override;

    private:
        OboeAudioIO* owner_;
        bool isInput_;
    };

    bool openInputStreamLocked();
    bool openOutputStreamLocked();
    void closeInputStreamLocked();
    void closeOutputStreamLocked();

    static void signalFutex(std::atomic<uint32_t>& seq, std::atomic<uint32_t>& waiters) noexcept;
    static void waitFutex(
        std::atomic<uint32_t>& seq,
        std::atomic<uint32_t>& waiters,
        uint32_t observedSeq,
        int timeoutMs
    ) noexcept;

    static constexpr size_t kMaxCallbackScratch = 4096;

    std::mutex streamMutex_;
    std::shared_ptr<oboe::AudioStream> inputStream_;
    std::shared_ptr<oboe::AudioStream> outputStream_;

    InputCallback inputCallback_;
    OutputCallback outputCallback_;
    ErrorCallback inputErrorCallback_;
    ErrorCallback outputErrorCallback_;

    SpscRingBuffer<int16_t, kRingCapacity> captureRing_;
    SpscRingBuffer<int16_t, kRingCapacity> playbackRing_;

    alignas(64) std::atomic<uint32_t> captureWakeSeq_{0};
    alignas(64) std::atomic<uint32_t> captureWaiters_{0};
    alignas(64) std::atomic<uint32_t> playbackWakeSeq_{0};
    alignas(64) std::atomic<uint32_t> playbackWaiters_{0};

    // Pre-allocated scratch buffers used strictly by their respective single audio callback thread
    int16_t inputResampleBuf_[kMaxCallbackScratch]{};
    int16_t outputResampleBuf_[kMaxCallbackScratch]{};
    double inResamplePhase_{0.0};
    double outResamplePhase_{0.0};
    int16_t inLastSample_{0};
    int16_t outLastSample_{0};
    int16_t outCurrSample_{0};
    bool outResamplePrimed_{false};

    std::atomic<bool> running_{false};
    std::atomic<bool> muted_{false};
    std::atomic<bool> inputNeedsRestart_{false};
    std::atomic<bool> outputNeedsRestart_{false};
    std::atomic<int32_t> inputSampleRate_{kTargetSampleRate};
    std::atomic<int32_t> outputSampleRate_{kTargetSampleRate};
    std::atomic<int32_t> outputFramesPerBurst_{480};
    std::atomic<bool> lowLatencyActive_{false};
    std::atomic<uint64_t> captureOverruns_{0};
    std::atomic<uint64_t> playbackUnderruns_{0};
};

} // namespace whisperline
