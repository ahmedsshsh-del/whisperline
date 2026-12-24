#include "voice_engine.h"

#include <android/log.h>
#include <chrono>
#include <cstring>
#include <sys/resource.h>

namespace whisperline {

namespace {
constexpr const char* kTag = "WhisperLine-NativeEngine";
}

VoiceEngine::VoiceEngine() = default;

VoiceEngine::~VoiceEngine() {
    stopCall();
}

void VoiceEngine::setTransportCallbacks(
    UdpTransport::RelaySendCallback onRelaySend,
    UdpTransport::SignalingPacketCallback onSignaling
) {
    std::lock_guard<std::mutex> lock(lifecycleMutex_);
    onRelaySend_ = std::move(onRelaySend);
    onSignaling_ = std::move(onSignaling);
}

bool VoiceEngine::startCall(const TransportConfig& config) {
    std::lock_guard<std::mutex> lock(lifecycleMutex_);
    if (running_.load(std::memory_order_acquire)) {
        return true;
    }

    const bool usingRelay = config.useWebSocketRelay || !config.udpRelayPrefix.empty();
    isRelay_.store(usingRelay, std::memory_order_relaxed);

    dsp_.reset();
    jitterBuffer_.reset();

    if (!codec_.init(/*inbandFec=*/!usingRelay)) {
        __android_log_print(ANDROID_LOG_ERROR, kTag, "Failed to initialize libopus codec");
        return false;
    }

    transport_.setCallbacks(
        [this](uint64_t seq, const uint8_t* opus, size_t len, int64_t arrivalUs) {
            jitterBuffer_.push(seq, opus, len, arrivalUs);
        },
        onRelaySend_,
        onSignaling_
    );

    if (!transport_.start(config)) {
        __android_log_print(ANDROID_LOG_ERROR, kTag, "Failed to start native UdpTransport");
        codec_.destroy();
        return false;
    }

    audioIO_.setMuted(muted_.load(std::memory_order_relaxed));
    if (!audioIO_.start()) {
        __android_log_print(ANDROID_LOG_ERROR, kTag, "Failed to start OboeAudioIO");
        transport_.stop();
        codec_.destroy();
        return false;
    }

    running_.store(true, std::memory_order_release);
    captureThread_ = std::thread(&VoiceEngine::captureWorkerLoop, this);
    playbackThread_ = std::thread(&VoiceEngine::playbackWorkerLoop, this);

    __android_log_print(
        ANDROID_LOG_INFO,
        kTag,
        "Native VoiceEngine started (48kHz 40ms Opus Wideband 12kbps DTX, RNNoise=%d, relay=%d, lowLat=%d)",
        dsp_.isNoiseSuppressionEnabled() ? 1 : 0,
        usingRelay ? 1 : 0,
        audioIO_.isLowLatency() ? 1 : 0
    );
    return true;
}

void VoiceEngine::updateRemoteEndpoint(
    const std::string& remoteIp,
    int remotePort,
    const std::vector<uint8_t>& udpRelayPrefix,
    bool useWebSocketRelay,
    int adoptedUdpFd
) {
    const bool usingRelay = useWebSocketRelay || !udpRelayPrefix.empty();
    isRelay_.store(usingRelay, std::memory_order_relaxed);
    transport_.updateRemoteEndpoint(remoteIp, remotePort, udpRelayPrefix, useWebSocketRelay, adoptedUdpFd);
}

void VoiceEngine::setMuted(bool muted) {
    muted_.store(muted, std::memory_order_relaxed);
    audioIO_.setMuted(muted);
}

void VoiceEngine::setNoiseSuppressionEnabled(bool enabled) {
    dsp_.setNoiseSuppressionEnabled(enabled);
}

void VoiceEngine::onRelayPacketReceived(const uint8_t* data, size_t len) {
    if (!running_.load(std::memory_order_acquire)) return;
    transport_.onRelayPacketReceived(data, len);
}

NativeCallStats VoiceEngine::getCallStats() const {
    NativeCallStats stats;
    const auto jb = jitterBuffer_.getStats();
    stats.rttMs = transport_.getRttMs();
    stats.jitterMs = jb.jitterMs;
    stats.packetLossPct = jb.packetLossPct;
    stats.bitrateKbps = codec_.currentBitrateKbps();
    stats.jitterDelayMs = jb.targetDelayMs;
    stats.packetsSent = transport_.getTxPackets();
    stats.packetsReceived = transport_.getRxPackets();
    stats.bytesSent = transport_.getTxBytes();
    stats.bytesReceived = transport_.getRxBytes();
    stats.lowLatencyAudio = audioIO_.isLowLatency();
    stats.noiseSuppressionEnabled = dsp_.isNoiseSuppressionEnabled();
    stats.usingRelay = transport_.isUsingRelay();
    return stats;
}

void VoiceEngine::stopCall() {
    std::lock_guard<std::mutex> lock(lifecycleMutex_);
    if (!running_.exchange(false, std::memory_order_acq_rel)) {
        audioIO_.stop();
        transport_.stop();
        codec_.destroy();
        return;
    }

    __android_log_print(ANDROID_LOG_INFO, kTag, "Stopping Native VoiceEngine...");

    // Stop audio I/O first so callbacks halt immediately
    audioIO_.stop();

    if (captureThread_.joinable()) {
        captureThread_.join();
    }
    if (playbackThread_.joinable()) {
        playbackThread_.join();
    }

    transport_.stop();
    jitterBuffer_.reset();
    dsp_.reset();
    codec_.destroy();

    __android_log_print(ANDROID_LOG_INFO, kTag, "Native VoiceEngine stopped cleanly");
}

void VoiceEngine::captureWorkerLoop() {
    setpriority(PRIO_PROCESS, 0, -16);

    int16_t pcmFrame[OpusCodec::kFrameSamples];
    uint8_t opusPacket[OpusCodec::kMaxPacketBytes];
    int framesSinceAdapt = 0;

    while (running_.load(std::memory_order_acquire)) {
        audioIO_.restartIfDisconnected();

        const uint32_t wakeSeq = audioIO_.captureWakeSeq();
        const size_t avail = audioIO_.captureRing().availableRead();
        if (avail < OpusCodec::kFrameSamples) {
            audioIO_.waitForCaptureData(wakeSeq, /*timeoutMs=*/20);
            continue;
        }

        // Backlog guard: if startup or CPU spike left > 3 frames (120 ms) queued,
        // discard older samples so we stay near real-time without dropping normal HAL callbacks
        if (avail > OpusCodec::kFrameSamples * 3) {
            audioIO_.captureRing().discard(avail - OpusCodec::kFrameSamples);
        }

        const size_t got = audioIO_.captureRing().read(pcmFrame, OpusCodec::kFrameSamples);
        if (got < OpusCodec::kFrameSamples) {
            continue;
        }

        if (muted_.load(std::memory_order_relaxed)) {
            continue;
        }

        // Run native 48 kHz DSP (HPF + 4x10ms RNNoise + VAD-gated AGC + soft limiter)
        dsp_.processCaptureFrame(pcmFrame, OpusCodec::kFrameSamples);

        // Periodically adapt Opus bitrate & expected packet loss % (~every 1 second: 25 x 40 ms)
        if (++framesSinceAdapt >= 25) {
            framesSinceAdapt = 0;
            const auto jbStats = jitterBuffer_.getStats();
            codec_.updateNetworkConditions(
                static_cast<int>(jbStats.packetLossPct + 0.5f),
                isRelay_.load(std::memory_order_relaxed)
            );
        }

        const int encodedBytes = codec_.encode(
            pcmFrame,
            OpusCodec::kFrameSamples,
            opusPacket,
            OpusCodec::kMaxPacketBytes
        );

        // Skip 1-2 byte Opus DTX silence/TOC-only packets to save bandwidth & battery
        if (encodedBytes > 2) {
            transport_.sendAudioFrame(
                opusPacket,
                static_cast<size_t>(encodedBytes),
                /*fecEnabled=*/!isRelay_.load(std::memory_order_relaxed)
            );
        }
    }
}

void VoiceEngine::playbackWorkerLoop() {
    setpriority(PRIO_PROCESS, 0, -16);

    uint8_t opusPacket[OpusCodec::kMaxPacketBytes];
    int16_t pcmFrame[OpusCodec::kMaxFrameSamples];

    while (running_.load(std::memory_order_acquire)) {
        // Keep at least 2 frames (80 ms = 3840 samples) or 2x output burst queued so Oboe callback never runs dry
        const size_t kTargetRingSamples = std::max<size_t>(
            OpusCodec::kFrameSamples * 2,
            static_cast<size_t>(audioIO_.outputFramesPerBurst()) * 2
        );
        const uint32_t wakeSeq = audioIO_.playbackWakeSeq();
        if (audioIO_.playbackRing().availableRead() >= kTargetRingSamples) {
            audioIO_.waitForPlaybackSpace(wakeSeq, /*timeoutMs=*/40);
            continue;
        }

        size_t pktLen = 0;
        const auto res = jitterBuffer_.pop(opusPacket, sizeof(opusPacket), &pktLen);

        int decodedSamples = 0;
        switch (res) {
            case JitterBuffer::PopResult::PACKET_OK:
                decodedSamples = codec_.decode(
                    opusPacket,
                    static_cast<int>(pktLen),
                    pcmFrame,
                    OpusCodec::kMaxFrameSamples,
                    /*decodeFec=*/false
                );
                break;

            case JitterBuffer::PopResult::USE_FEC:
                decodedSamples = codec_.decode(
                    opusPacket,
                    static_cast<int>(pktLen),
                    pcmFrame,
                    OpusCodec::kFrameSamples,
                    /*decodeFec=*/true
                );
                break;

            case JitterBuffer::PopResult::USE_PLC:
                decodedSamples = codec_.decode(
                    nullptr,
                    0,
                    pcmFrame,
                    OpusCodec::kFrameSamples,
                    /*decodeFec=*/false
                );
                break;

            case JitterBuffer::PopResult::SILENCE:
                std::memset(pcmFrame, 0, OpusCodec::kFrameSamples * sizeof(int16_t));
                decodedSamples = OpusCodec::kFrameSamples;
                break;

            case JitterBuffer::PopResult::WAIT_BUFFERING:
                audioIO_.waitForPlaybackSpace(wakeSeq, /*timeoutMs=*/5);
                continue;
        }

        if (decodedSamples > 0) {
            // Feed far-end playback reference to software NLMS AEC
            dsp_.feedPlaybackReference(pcmFrame, static_cast<size_t>(decodedSamples));
            audioIO_.playbackRing().write(pcmFrame, static_cast<size_t>(decodedSamples));
        }
    }
}

} // namespace whisperline
