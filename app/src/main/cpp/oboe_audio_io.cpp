#include "oboe_audio_io.h"
#include "opus_codec.h"

#include <android/log.h>
#include <algorithm>
#include <cmath>
#include <cstring>
#include <ctime>
#include <linux/futex.h>
#include <sys/syscall.h>
#include <unistd.h>

namespace whisperline {

namespace {
constexpr const char* kTag = "WhisperLine-Oboe";
}

OboeAudioIO::OboeAudioIO()
    : inputCallback_(this),
      outputCallback_(this),
      inputErrorCallback_(this, true),
      outputErrorCallback_(this, false) {}

OboeAudioIO::~OboeAudioIO() {
    stop();
}

void OboeAudioIO::signalFutex(std::atomic<uint32_t>& seq, std::atomic<uint32_t>& waiters) noexcept {
    seq.fetch_add(1, std::memory_order_release);
    if (waiters.load(std::memory_order_acquire) > 0) {
        syscall(SYS_futex, reinterpret_cast<uint32_t*>(&seq), FUTEX_WAKE_PRIVATE, 1, nullptr, nullptr, 0);
    }
}

void OboeAudioIO::waitFutex(
    std::atomic<uint32_t>& seq,
    std::atomic<uint32_t>& waiters,
    uint32_t observedSeq,
    int timeoutMs
) noexcept {
    if (seq.load(std::memory_order_acquire) != observedSeq) {
        return;
    }
    struct timespec ts{};
    ts.tv_sec = timeoutMs / 1000;
    ts.tv_nsec = (timeoutMs % 1000) * 1000000L;
    waiters.fetch_add(1, std::memory_order_acq_rel);
    if (seq.load(std::memory_order_acquire) == observedSeq) {
        syscall(SYS_futex, reinterpret_cast<uint32_t*>(&seq), FUTEX_WAIT_PRIVATE, observedSeq, &ts, nullptr, 0);
    }
    waiters.fetch_sub(1, std::memory_order_acq_rel);
}

void OboeAudioIO::waitForCaptureData(uint32_t observedSeq, int timeoutMs) noexcept {
    waitFutex(captureWakeSeq_, captureWaiters_, observedSeq, timeoutMs);
}

void OboeAudioIO::waitForPlaybackSpace(uint32_t observedSeq, int timeoutMs) noexcept {
    waitFutex(playbackWakeSeq_, playbackWaiters_, observedSeq, timeoutMs);
}

void OboeAudioIO::wakeWorkers() noexcept {
    captureWakeSeq_.fetch_add(1, std::memory_order_release);
    playbackWakeSeq_.fetch_add(1, std::memory_order_release);
    syscall(SYS_futex, reinterpret_cast<uint32_t*>(&captureWakeSeq_), FUTEX_WAKE_PRIVATE, INT32_MAX, nullptr, nullptr, 0);
    syscall(SYS_futex, reinterpret_cast<uint32_t*>(&playbackWakeSeq_), FUTEX_WAKE_PRIVATE, INT32_MAX, nullptr, nullptr, 0);
}

bool OboeAudioIO::start() {
    std::lock_guard<std::mutex> lock(streamMutex_);
    if (running_.load(std::memory_order_acquire)) {
        return true;
    }

    captureRing_.reset();
    playbackRing_.reset();
    inResamplePhase_ = 0.0;
    outResamplePhase_ = 0.0;
    inLastSample_ = 0;
    outLastSample_ = 0;
    outCurrSample_ = 0;
    outResamplePrimed_ = false;
    inputNeedsRestart_.store(false, std::memory_order_relaxed);
    outputNeedsRestart_.store(false, std::memory_order_relaxed);
    captureOverruns_.store(0, std::memory_order_relaxed);
    playbackUnderruns_.store(0, std::memory_order_relaxed);

    if (!openOutputStreamLocked()) {
        __android_log_print(ANDROID_LOG_ERROR, kTag, "Failed to open Oboe output stream");
        return false;
    }

    if (!openInputStreamLocked()) {
        __android_log_print(ANDROID_LOG_ERROR, kTag, "Failed to open Oboe input stream");
        closeOutputStreamLocked();
        return false;
    }

    running_.store(true, std::memory_order_release);

    const oboe::Result outRes = outputStream_->requestStart();
    const oboe::Result inRes = inputStream_->requestStart();
    if (outRes != oboe::Result::OK || inRes != oboe::Result::OK) {
        __android_log_print(
            ANDROID_LOG_ERROR,
            kTag,
            "Failed to start Oboe streams (out=%s, in=%s)",
            oboe::convertToText(outRes),
            oboe::convertToText(inRes)
        );
        running_.store(false, std::memory_order_release);
        closeInputStreamLocked();
        closeOutputStreamLocked();
        return false;
    }

    const bool lowLat =
        (outputStream_->getPerformanceMode() == oboe::PerformanceMode::LowLatency) &&
        (inputStream_->getPerformanceMode() == oboe::PerformanceMode::LowLatency);
    lowLatencyActive_.store(lowLat, std::memory_order_relaxed);

    __android_log_print(
        ANDROID_LOG_INFO,
        kTag,
        "Oboe started: in=%dHz (api=%d, share=%d, perf=%d, burst=%d) out=%dHz (api=%d, share=%d, perf=%d, burst=%d, buf=%d)",
        inputStream_->getSampleRate(),
        static_cast<int>(inputStream_->getAudioApi()),
        static_cast<int>(inputStream_->getSharingMode()),
        static_cast<int>(inputStream_->getPerformanceMode()),
        inputStream_->getFramesPerBurst(),
        outputStream_->getSampleRate(),
        static_cast<int>(outputStream_->getAudioApi()),
        static_cast<int>(outputStream_->getSharingMode()),
        static_cast<int>(outputStream_->getPerformanceMode()),
        outputStream_->getFramesPerBurst(),
        outputStream_->getBufferSizeInFrames()
    );
    return true;
}

void OboeAudioIO::stop() {
    std::lock_guard<std::mutex> lock(streamMutex_);
    running_.store(false, std::memory_order_release);
    inputNeedsRestart_.store(false, std::memory_order_relaxed);
    outputNeedsRestart_.store(false, std::memory_order_relaxed);
    wakeWorkers();
    closeInputStreamLocked();
    closeOutputStreamLocked();
    captureRing_.reset();
    playbackRing_.reset();
}

void OboeAudioIO::restartIfDisconnected() {
    if (!running_.load(std::memory_order_acquire)) return;
    const bool restartIn = inputNeedsRestart_.exchange(false, std::memory_order_acq_rel);
    const bool restartOut = outputNeedsRestart_.exchange(false, std::memory_order_acq_rel);
    if (!restartIn && !restartOut) return;

    std::lock_guard<std::mutex> lock(streamMutex_);
    if (!running_.load(std::memory_order_acquire)) return;

    if (restartOut) {
        __android_log_print(ANDROID_LOG_INFO, kTag, "Reopening Oboe output stream after route change");
        closeOutputStreamLocked();
        if (openOutputStreamLocked()) {
            outputStream_->requestStart();
        }
    }
    if (restartIn) {
        __android_log_print(ANDROID_LOG_INFO, kTag, "Reopening Oboe input stream after route change");
        closeInputStreamLocked();
        if (openInputStreamLocked()) {
            inputStream_->requestStart();
        }
    }
}

bool OboeAudioIO::openInputStreamLocked() {
    auto tryOpen = [&](oboe::InputPreset preset, oboe::SharingMode sharingMode, oboe::PerformanceMode perfMode) -> oboe::Result {
        oboe::AudioStreamBuilder builder;
        builder.setDirection(oboe::Direction::Input)
            ->setPerformanceMode(perfMode)
            ->setSharingMode(sharingMode)
            ->setFormat(oboe::AudioFormat::I16)
            ->setChannelCount(oboe::ChannelCount::Mono)
            ->setSampleRate(kTargetSampleRate)
            ->setInputPreset(preset)
            ->setUsage(oboe::Usage::VoiceCommunication)
            ->setContentType(oboe::ContentType::Speech)
            ->setDataCallback(&inputCallback_)
            ->setErrorCallback(&inputErrorCallback_);
        return builder.openStream(inputStream_);
    };

    // Always prefer InputPreset::VoiceCommunication so Android hardware AEC/NS stays active
    oboe::Result res = tryOpen(
        oboe::InputPreset::VoiceCommunication,
        oboe::SharingMode::Exclusive,
        oboe::PerformanceMode::LowLatency
    );
    if (res != oboe::Result::OK) {
        res = tryOpen(
            oboe::InputPreset::VoiceCommunication,
            oboe::SharingMode::Shared,
            oboe::PerformanceMode::LowLatency
        );
    }
    if (res != oboe::Result::OK) {
        res = tryOpen(
            oboe::InputPreset::VoiceCommunication,
            oboe::SharingMode::Shared,
            oboe::PerformanceMode::None
        );
    }
    if (res != oboe::Result::OK || !inputStream_) {
        __android_log_print(ANDROID_LOG_ERROR, kTag, "openInputStream failed: %s", oboe::convertToText(res));
        return false;
    }

    inputSampleRate_.store(inputStream_->getSampleRate(), std::memory_order_relaxed);
    return true;
}

bool OboeAudioIO::openOutputStreamLocked() {
    auto tryOpen = [&](oboe::SharingMode sharingMode, oboe::PerformanceMode perfMode) -> oboe::Result {
        oboe::AudioStreamBuilder builder;
        builder.setDirection(oboe::Direction::Output)
            ->setPerformanceMode(perfMode)
            ->setSharingMode(sharingMode)
            ->setFormat(oboe::AudioFormat::I16)
            ->setChannelCount(oboe::ChannelCount::Mono)
            ->setSampleRate(kTargetSampleRate)
            ->setUsage(oboe::Usage::VoiceCommunication)
            ->setContentType(oboe::ContentType::Speech)
            ->setDataCallback(&outputCallback_)
            ->setErrorCallback(&outputErrorCallback_);
        return builder.openStream(outputStream_);
    };

    oboe::Result res = tryOpen(oboe::SharingMode::Exclusive, oboe::PerformanceMode::LowLatency);
    if (res != oboe::Result::OK) {
        res = tryOpen(oboe::SharingMode::Shared, oboe::PerformanceMode::LowLatency);
    }
    if (res != oboe::Result::OK) {
        res = tryOpen(oboe::SharingMode::Shared, oboe::PerformanceMode::None);
    }
    if (res != oboe::Result::OK || !outputStream_) {
        __android_log_print(ANDROID_LOG_ERROR, kTag, "openOutputStream failed: %s", oboe::convertToText(res));
        return false;
    }

    // Keep output HAL buffer at 2 bursts (never 1 burst, which causes constant glitches)
    const int32_t burst = outputStream_->getFramesPerBurst();
    const int32_t capacity = outputStream_->getBufferCapacityInFrames();
    if (burst > 0) {
        const int32_t targetBuf = (capacity > 0) ? std::min(burst * 2, capacity) : (burst * 2);
        outputStream_->setBufferSizeInFrames(targetBuf);
        outputFramesPerBurst_.store(burst, std::memory_order_relaxed);
    }

    outputSampleRate_.store(outputStream_->getSampleRate(), std::memory_order_relaxed);
    return true;
}

void OboeAudioIO::closeInputStreamLocked() {
    if (inputStream_) {
        inputStream_->requestStop();
        inputStream_->close();
        inputStream_.reset();
    }
}

void OboeAudioIO::closeOutputStreamLocked() {
    if (outputStream_) {
        outputStream_->requestStop();
        outputStream_->close();
        outputStream_.reset();
    }
}

// ============================================================================
// REAL-TIME AUDIO CALLBACKS — ZERO ALLOCATIONS, ZERO LOCKS, ZERO JNI
// ============================================================================

oboe::DataCallbackResult OboeAudioIO::InputCallback::onAudioReady(
    oboe::AudioStream* /*stream*/,
    void* audioData,
    int32_t numFrames
) {
    if (numFrames <= 0 || audioData == nullptr) {
        return oboe::DataCallbackResult::Continue;
    }

    const auto* src = static_cast<const int16_t*>(audioData);
    const bool isMuted = owner_->muted_.load(std::memory_order_relaxed);
    const int32_t hwRate = owner_->inputSampleRate_.load(std::memory_order_relaxed);

    if (hwRate == kTargetSampleRate) {
        if (isMuted) {
            const size_t count = static_cast<size_t>(numFrames) < kMaxCallbackScratch
                                     ? static_cast<size_t>(numFrames)
                                     : kMaxCallbackScratch;
            std::memset(owner_->inputResampleBuf_, 0, count * sizeof(int16_t));
            const size_t written = owner_->captureRing_.write(owner_->inputResampleBuf_, count);
            if (written < count) {
                owner_->captureOverruns_.fetch_add(1, std::memory_order_relaxed);
            }
        } else {
            const size_t count = static_cast<size_t>(numFrames);
            const size_t written = owner_->captureRing_.write(src, count);
            if (written < count) {
                owner_->captureOverruns_.fetch_add(1, std::memory_order_relaxed);
            }
        }
    } else {
        // Zero-allocation linear resampler from hwRate -> 48000 Hz
        const double step = static_cast<double>(hwRate) / static_cast<double>(kTargetSampleRate);
        double pos = owner_->inResamplePhase_;
        size_t outCount = 0;

        while (pos < static_cast<double>(numFrames) && outCount < kMaxCallbackScratch) {
            if (isMuted) {
                owner_->inputResampleBuf_[outCount++] = 0;
            } else {
                const int32_t idx = static_cast<int32_t>(pos);
                const double frac = pos - static_cast<double>(idx);
                const int16_t s0 = (idx == 0 && pos < 1.0 && idx < numFrames) ? src[0] : src[idx];
                const int16_t s1 = (idx + 1 < numFrames) ? src[idx + 1] : src[numFrames - 1];
                const double val = static_cast<double>(s0) + (static_cast<double>(s1) - static_cast<double>(s0)) * frac;
                owner_->inputResampleBuf_[outCount++] = static_cast<int16_t>(val);
            }
            pos += step;
        }
        owner_->inResamplePhase_ = pos - static_cast<double>(numFrames);
        owner_->inLastSample_ = src[numFrames - 1];

        if (outCount > 0) {
            const size_t written = owner_->captureRing_.write(owner_->inputResampleBuf_, outCount);
            if (written < outCount) {
                owner_->captureOverruns_.fetch_add(1, std::memory_order_relaxed);
            }
        }
    }

    // Wake capture worker immediately when at least one 40 ms (1920-sample) frame is ready
    if (owner_->captureRing_.availableRead() >= static_cast<size_t>(OpusCodec::kFrameSamples)) {
        signalFutex(owner_->captureWakeSeq_, owner_->captureWaiters_);
    }

    return oboe::DataCallbackResult::Continue;
}

oboe::DataCallbackResult OboeAudioIO::OutputCallback::onAudioReady(
    oboe::AudioStream* /*stream*/,
    void* audioData,
    int32_t numFrames
) {
    if (numFrames <= 0 || audioData == nullptr) {
        return oboe::DataCallbackResult::Continue;
    }

    auto* dst = static_cast<int16_t*>(audioData);
    const int32_t hwRate = owner_->outputSampleRate_.load(std::memory_order_relaxed);

    if (hwRate == kTargetSampleRate) {
        const size_t want = static_cast<size_t>(numFrames);
        const size_t got = owner_->playbackRing_.read(dst, want);
        if (got < want) {
            std::memset(dst + got, 0, (want - got) * sizeof(int16_t));
            if (got == 0) {
                owner_->playbackUnderruns_.fetch_add(1, std::memory_order_relaxed);
            }
        }
    } else {
        // Zero-allocation phase-continuous linear resampler from 48000 Hz -> hwRate
        if (!owner_->outResamplePrimed_) {
            int16_t firstSample = 0;
            if (owner_->playbackRing_.read(&firstSample, 1) == 0) {
                std::memset(dst, 0, static_cast<size_t>(numFrames) * sizeof(int16_t));
                owner_->playbackUnderruns_.fetch_add(1, std::memory_order_relaxed);
                signalFutex(owner_->playbackWakeSeq_, owner_->playbackWaiters_);
                return oboe::DataCallbackResult::Continue;
            }
            owner_->outLastSample_ = firstSample;
            owner_->outCurrSample_ = firstSample;
            owner_->outResamplePhase_ = 0.0;
            owner_->outResamplePrimed_ = true;
        }

        const double step = static_cast<double>(kTargetSampleRate) / static_cast<double>(hwRate);
        const double startPos = owner_->outResamplePhase_;
        const double endPos = startPos + static_cast<double>(numFrames) * step;
        const size_t advanceCount = std::min(
            kMaxCallbackScratch - 2,
            static_cast<size_t>(std::floor(endPos))
        );

        owner_->outputResampleBuf_[0] = owner_->outLastSample_;
        owner_->outputResampleBuf_[1] = owner_->outCurrSample_;
        const size_t got = (advanceCount > 0)
                               ? owner_->playbackRing_.read(owner_->outputResampleBuf_ + 2, advanceCount)
                               : 0;
        const size_t totalBuf = 2 + got;

        double pos = startPos;
        for (int32_t i = 0; i < numFrames; ++i) {
            const size_t idx = static_cast<size_t>(pos);
            if (idx + 1 >= totalBuf) {
                dst[i] = 0;
            } else {
                const double frac = pos - static_cast<double>(idx);
                const int16_t s0 = owner_->outputResampleBuf_[idx];
                const int16_t s1 = owner_->outputResampleBuf_[idx + 1];
                const double val = static_cast<double>(s0) + (static_cast<double>(s1) - static_cast<double>(s0)) * frac;
                dst[i] = static_cast<int16_t>(val);
            }
            pos += step;
        }

        if (got == advanceCount) {
            owner_->outLastSample_ = owner_->outputResampleBuf_[advanceCount];
            owner_->outCurrSample_ = owner_->outputResampleBuf_[advanceCount + 1];
            owner_->outResamplePhase_ = endPos - static_cast<double>(advanceCount);
        } else {
            owner_->outLastSample_ = owner_->outputResampleBuf_[totalBuf - 1];
            owner_->outCurrSample_ = 0;
            owner_->outResamplePhase_ = 0.0;
            owner_->outResamplePrimed_ = false;
            owner_->playbackUnderruns_.fetch_add(1, std::memory_order_relaxed);
        }
    }

    // Wake playback decoder whenever playbackRing drops below target cushion (>= 3840 samples / 80 ms)
    const size_t wakeThreshold = std::max<size_t>(
        static_cast<size_t>(OpusCodec::kFrameSamples * 2),
        static_cast<size_t>(owner_->outputFramesPerBurst_.load(std::memory_order_relaxed)) * 2
    );
    if (owner_->playbackRing_.availableRead() < wakeThreshold) {
        signalFutex(owner_->playbackWakeSeq_, owner_->playbackWaiters_);
    }

    return oboe::DataCallbackResult::Continue;
}

void OboeAudioIO::ErrorCallback::onErrorAfterClose(
    oboe::AudioStream* /*stream*/,
    oboe::Result error
) {
    if (error == oboe::Result::ErrorDisconnected && owner_->running_.load(std::memory_order_acquire)) {
        if (isInput_) {
            owner_->inputNeedsRestart_.store(true, std::memory_order_release);
        } else {
            owner_->outputNeedsRestart_.store(true, std::memory_order_release);
        }
    }
}

} // namespace whisperline
