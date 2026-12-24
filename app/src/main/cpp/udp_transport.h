#pragma once

#include <atomic>
#include <cstddef>
#include <cstdint>
#include <functional>
#include <mutex>
#include <netinet/in.h>
#include <string>
#include <thread>
#include <vector>

namespace whisperline {

/**
 * Lightweight 12-byte RTP-style media header carried inside every media packet:
 *   - uint16_t seq       : 16-bit wrapping sequence number
 *   - uint32_t timestamp : 48 kHz media timestamp (+960 per 20 ms frame)
 *   - uint32_t ssrc      : Synchronization source identifier
 *   - uint16_t flags     : Bitmask (AUDIO / KEEPALIVE / FEC / PING / PONG)
 */
struct MediaHeader {
    uint16_t seq{0};
    uint32_t timestamp{0};
    uint32_t ssrc{0};
    uint16_t flags{0};

    static constexpr size_t kSize = 12;
    static constexpr uint16_t kFlagMagicMask = 0xFF00u;
    static constexpr uint16_t kFlagMagic = 0x5700u; // 'W' marker for native V2 framing
    static constexpr uint16_t kFlagAudio = 0x0001u;
    static constexpr uint16_t kFlagKeepalive = 0x0002u;
    static constexpr uint16_t kFlagFec = 0x0004u;
    static constexpr uint16_t kFlagPing = 0x0008u;
    static constexpr uint16_t kFlagPong = 0x0010u;

    void serialize(uint8_t out[kSize]) const noexcept;
    static bool parse(const uint8_t* data, size_t len, MediaHeader& out) noexcept;
};

struct TransportConfig {
    std::string remoteIp;
    int remotePort{0};
    int localPort{0};

    // Optional ChaCha20-Poly1305 AEAD keys (32 bytes each).
    // If txKey is 32 bytes and rxKey is empty, txKey is used symmetrically for both directions.
    std::vector<uint8_t> txKey;
    std::vector<uint8_t> rxKey;

    // Optional 8-byte WhisperLine sessionId. When present, packets use WhisperLine's
    // 19-byte outer header ("WL" + 0x10 + sessionId[8] + seq64[8]) for full wire compatibility.
    std::vector<uint8_t> sessionId;

    // Optional 24-byte UDP relay prefix ("WLFW" + roomToken[16] + mySlot[4]).
    std::vector<uint8_t> udpRelayPrefix;

    // Optional already-bound UDP socket FD (dup'd from UdpSocketRouter) to reuse the NAT pinhole.
    int adoptedUdpFd{-1};

    // True when running over WebSocket relay (Kotlin OkHttp) instead of direct/UDP-relay socket.
    bool useWebSocketRelay{false};
};

/**
 * High-priority native non-blocking UDP transport using poll().
 * Handles:
 *  - WhisperLine AEAD (ChaCha20-Poly1305) encryption/decryption
 *  - 12-byte RTP-style media header framing
 *  - Periodic NAT keepalives (every 5 s) and RTT ping/pong measurement (every 2 s)
 *  - Mid-call remote endpoint / relay switching
 *  - Cold-path forwarding of non-audio signaling packets (PKT_CONTROL, STUN, DHT) when
 *    sharing the NAT-punched UDP socket FD with UdpSocketRouter
 *  - Seamless WebSocket relay fallback via binary callbacks
 */
class UdpTransport {
public:
    using AudioCallback = std::function<void(uint64_t seq, const uint8_t* opus, size_t len, int64_t arrivalUs)>;
    using RelaySendCallback = std::function<void(const uint8_t* packet, size_t len)>;
    using SignalingPacketCallback = std::function<void(const uint8_t* data, size_t len, const char* senderIp, int senderPort)>;

    UdpTransport();
    ~UdpTransport();

    UdpTransport(const UdpTransport&) = delete;
    UdpTransport& operator=(const UdpTransport&) = delete;

    void setCallbacks(
        AudioCallback onAudio,
        RelaySendCallback onRelaySend,
        SignalingPacketCallback onSignaling
    );

    bool start(const TransportConfig& config);
    void stop();

    void updateRemoteEndpoint(
        const std::string& remoteIp,
        int remotePort,
        const std::vector<uint8_t>& udpRelayPrefix,
        bool useWebSocketRelay,
        int adoptedUdpFd = -1
    );

    /**
     * Encrypts (if keys set), frames with the 12-byte MediaHeader, and transmits an Opus frame.
     */
    bool sendAudioFrame(const uint8_t* opusData, size_t opusLen, bool fecEnabled);

    /**
     * Injects a raw WhisperLine packet received over Kotlin's WebSocket relay into the native
     * decrypt + jitter buffer pipeline.
     */
    void onRelayPacketReceived(const uint8_t* data, size_t len);

    int getRttMs() const noexcept { return rttMs_.load(std::memory_order_relaxed); }
    uint64_t getTxPackets() const noexcept { return txPackets_.load(std::memory_order_relaxed); }
    uint64_t getRxPackets() const noexcept { return rxPackets_.load(std::memory_order_relaxed); }
    uint64_t getTxBytes() const noexcept { return txBytes_.load(std::memory_order_relaxed); }
    uint64_t getRxBytes() const noexcept { return rxBytes_.load(std::memory_order_relaxed); }
    bool isUsingRelay() const noexcept { return useWebSocketRelay_.load(std::memory_order_relaxed) || hasUdpRelayPrefix_.load(std::memory_order_relaxed); }

private:
    static constexpr uint8_t kWlMagic0 = 'W';
    static constexpr uint8_t kWlMagic1 = 'L';
    static constexpr uint8_t kPktAudio = 0x10;
    static constexpr size_t kWlSessionHeaderSize = 19; // "WL" + 0x10 + sessionId(8) + seq64(8)
    static constexpr size_t kMaxUdpPacketSize = 2048;

    void rxLoop();
    void handleRawPacket(const uint8_t* data, size_t len, const sockaddr_storage* sender, int64_t nowUs);
    void handleMediaPayload(uint64_t outerSeq, const uint8_t* payload, size_t payloadLen, int64_t nowUs);
    void sendControlMediaFrame(uint16_t flags, const uint8_t* extra, size_t extraLen);
    bool transmitWirePacket(const uint8_t* wlPacket, size_t wlLen);
    static bool buildSockAddr(
        const std::string& ip,
        int port,
        bool sockIsIpv6,
        sockaddr_storage* outStorage,
        socklen_t* outLen
    ) noexcept;
    static void formatSenderAddr(
        const sockaddr_storage* sender,
        char* ipOut,
        size_t ipOutSize,
        int* portOut
    ) noexcept;
    static bool detectSocketIsIpv6(int fd) noexcept;
    static void applySocketDscp(int fd, bool isIpv6) noexcept;
    static int64_t monotonicTimeUs() noexcept;

    std::atomic<bool> running_{false};
    std::atomic<int> sockFd_{-1};
    int wakePipe_[2]{-1, -1};
    std::thread rxThread_;

    mutable std::mutex endpointMutex_;
    bool sockIsIpv6_{false};
    sockaddr_storage remoteAddr_{};
    socklen_t remoteAddrLen_{0};
    bool hasRemoteAddr_{false};
    std::vector<uint8_t> udpRelayPrefix_;
    std::atomic<bool> hasUdpRelayPrefix_{false};
    std::atomic<bool> useWebSocketRelay_{false};

    // Crypto / session config (immutable during active call)
    bool encryptionEnabled_{false};
    bool whisperLineFraming_{false};
    uint8_t txKey_[32]{};
    uint8_t rxKey_[32]{};
    uint8_t sessionId_[8]{};
    uint32_t localSsrc_{0};

    std::atomic<uint64_t> txSeq_{1};
    std::atomic<uint64_t> audioMediaSeq_{1};
    std::atomic<uint32_t> txTimestamp_{0};
    std::atomic<int> rttMs_{0};
    std::atomic<uint64_t> txPackets_{0};
    std::atomic<uint64_t> rxPackets_{0};
    std::atomic<uint64_t> txBytes_{0};
    std::atomic<uint64_t> rxBytes_{0};
    std::atomic<int64_t> lastSendErrLogUs_{0};

    std::mutex rxSeqMutex_;
    bool hasRxMediaSeq_{false};
    uint16_t lastRxMediaSeq16_{0};
    uint64_t rxMediaSeqCycles_{0};

    AudioCallback onAudio_;
    RelaySendCallback onRelaySend_;
    SignalingPacketCallback onSignaling_;
};

} // namespace whisperline
