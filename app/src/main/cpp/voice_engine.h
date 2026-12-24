#pragma once

#include "audio_dsp.h"
#include "jitter_buffer.h"
#include "oboe_audio_io.h"
#include "opus_codec.h"
#include "udp_transport.h"

#include <atomic>
#include <cstdint>
#include <mutex>
#include <string>
#include <thread>
#include <vector>

namespace whisperline {

struct NativeCallStats {
    int rttMs{0};
    float jitterMs{0.0f};
    float packetLossPct{0.0f};
    int bitrateKbps{24};
    int jitterDelayMs{40};
    uint64_t packetsSent{0};
    uint64_t packetsReceived{0};
    uint64_t bytesSent{0};
    uint64_t bytesReceived{0};
    bool lowLatencyAudio{false};
    bool noiseSuppressionEnabled{true};
    bool usingRelay{false};
};

/**
 * Top-level Native C++ VoIP Engine orchestrator.
 * Owns OboeAudioIO, AudioDsp (HPF + NLMS AEC + RNNoise + AGC), OpusCodec (48 kHz 20 ms VOIP),
 * Adaptive JitterBuffer (40-160 ms), and non-blocking UdpTransport (poll()).
 */
class VoiceEngine {
public:
    VoiceEngine();
    ~VoiceEngine();

    VoiceEngine(const VoiceEngine&) = delete;
    VoiceEngine& operator=(const VoiceEngine&) = delete;

    void setTransportCallbacks(
        UdpTransport::RelaySendCallback onRelaySend,
        UdpTransport::SignalingPacketCallback onSignaling
    );

    bool startCall(const TransportConfig& config);
    void updateRemoteEndpoint(
        const std::string& remoteIp,
        int remotePort,
        const std::vector<uint8_t>& udpRelayPrefix,
        bool useWebSocketRelay,
        int adoptedUdpFd = -1
    );
    void setMuted(bool muted);
    void setNoiseSuppressionEnabled(bool enabled);
    void onRelayPacketReceived(const uint8_t* data, size_t len);
    NativeCallStats getCallStats() const;
    void stopCall();

private:
    void captureWorkerLoop();
    void playbackWorkerLoop();

    mutable std::mutex lifecycleMutex_;
    std::atomic<bool> running_{false};
    std::atomic<bool> muted_{false};
    std::atomic<bool> isRelay_{false};

    OboeAudioIO audioIO_;
    AudioDsp dsp_;
    OpusCodec codec_;
    JitterBuffer jitterBuffer_;
    UdpTransport transport_;

    UdpTransport::RelaySendCallback onRelaySend_;
    UdpTransport::SignalingPacketCallback onSignaling_;

    std::thread captureThread_;
    std::thread playbackThread_;
};

} // namespace whisperline
