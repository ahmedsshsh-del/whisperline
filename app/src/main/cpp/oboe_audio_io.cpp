#include "oboe_audio_io.h"

#include <android/log.h>
#include <algorithm>
#include <cmath>
#include <cstring>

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
        (outputStream_->getPerformanceMode() == oboe::PerformanceMode::LowLatency) ||
        (inputStream_->getPerformanceMode() == oboe::PerformanceMode::LowLatency);
    lowLatencyActive_.store(lowLat, std::memory_order_relaxed);

    __android_log_print(
        ANDROID_LOG_INFO,
        kTag,
        "Oboe started: in=%dHz (api=%d, share=%d, perf=%d) out=%dHz (api=%d, share=%d, perf=%d)",
        inputStream_->getSampleRate(),
        static_cast<int>(inputStream_->getAudioApi()),
        static_cast<int>(inputStream_->getSharingMode()),
        static_cast<int>(inputStream_->getPerformanceMode()),
        outputStream_->getSampleRate(),
        static_cast<int>(outputStream_->getAudioApi()),
        static_cast<int>(outputStream_->getSharingMode()),
        static_cast<int>(outputStream_->getPerformanceMode())
    );
    return true;
}

void OboeAudioIO::stop() {
    std::lock_guard<std::mutex> lock(streamMutex_);
    running_.store(false, std::memory_order_release);
    inputNeedsRestart_.store(false, std::memory_order_relaxed);
    outputNeedsRestart_.store(false, std::memory_order_relaxed);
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
    auto tryOpen = [&](oboe::SharingMode sharingMode, oboe::PerformanceMode perfMode) -> oboe::Result {
        oboe::AudioStreamBuilder builder;
        builder.setDirection(oboe::Direction::Input)
            ->setPerformanceMode(perfMode)
            ->setSharingMode(sharingMode)
            ->setFormat(oboe::AudioFormat::I16)
            ->setChannelCount(oboe::ChannelCount::Mono)
            ->setSampleRate(kTargetSampleRate)
            ->setInputPreset(oboe::InputPreset::VoiceCommunication)
            ->setUsage(oboe::Usage::VoiceCommunication)
            ->setContentType(oboe::ContentType::Speech)
            ->setDataCallback(&inputCallback_)
            ->setErrorCallback(&inputErrorCallback_);
        return builder.openStream(inputStream_);
    };

    oboe::Result res = tryOpen(oboe::SharingMode::Exclusive, oboe::PerformanceMode::LowLatency);
    if (res != oboe::Result::OK) {
        res = tryOpen(oboe::SharingMode::Shared, oboe::PerformanceMode::LowLatency);
    }
    if (res != oboe::Result::OK) {
        res = tryOpen(oboe::SharingMode::Shared, oboe::PerformanceMode::None);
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

    // Tune output buffer to 2x framesPerBurst for lowest glitch-free latency
    const int32_t burst = outputStream_->getFramesPerBurst();
    if (burst > 0) {
        outputStream_->setBufferSizeInFrames(burst * 2);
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
        // Zero-allocation linear resampler from 48000 Hz -> hwRate
        const double step = static_cast<double>(kTargetSampleRate) / static_cast<double>(hwRate);
        const size_t needed48k = std::min(
            kMaxCallbackScratch - 1,
            static_cast<size_t>(std::ceil(static_cast<double>(numFrames) * step)) + 2
        );
        const size_t got = owner_->playbackRing_.read(owner_->outputResampleBuf_, needed48k);
        if (got == 0) {
            std::memset(dst, 0, static_cast<size_t>(numFrames) * sizeof(int16_t));
            owner_->playbackUnderruns_.fetch_add(1, std::memory_order_relaxed);
            return oboe::DataCallbackResult::Continue;
        }

        double pos = 0.0;
        for (int32_t i = 0; i < numFrames; ++i) {
            const size_t idx = static_cast<size_t>(pos);
            if (idx >= got) {
                dst[i] = 0;
            } else {
                const double frac = pos - static_cast<double>(idx);
                const int16_t s0 = owner_->outputResampleBuf_[idx];
                const int16_t s1 = (idx + 1 < got) ? owner_->outputResampleBuf_[idx + 1] : s0;
                const double val = static_cast<double>(s0) + (static_cast<double>(s1) - static_cast<double>(s0)) * frac;
                dst[i] = static_cast<int16_t>(val);
            }
            pos += step;
        }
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
