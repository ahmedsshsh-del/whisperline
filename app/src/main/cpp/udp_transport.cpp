#include "udp_transport.h"

#include "chacha20_poly1305.h"
#include "opus_codec.h"

#include <android/log.h>
#include <arpa/inet.h>
#include <cerrno>
#include <chrono>
#include <cstring>
#include <fcntl.h>
#include <poll.h>
#include <sys/resource.h>
#include <sys/socket.h>
#include <unistd.h>

namespace whisperline {

namespace {
constexpr const char* kTag = "WhisperLine-Udp";

inline void writeBe16(uint8_t* p, uint16_t v) noexcept {
    p[0] = static_cast<uint8_t>((v >> 8) & 0xFFu);
    p[1] = static_cast<uint8_t>(v & 0xFFu);
}

inline void writeBe32(uint8_t* p, uint32_t v) noexcept {
    p[0] = static_cast<uint8_t>((v >> 24) & 0xFFu);
    p[1] = static_cast<uint8_t>((v >> 16) & 0xFFu);
    p[2] = static_cast<uint8_t>((v >> 8) & 0xFFu);
    p[3] = static_cast<uint8_t>(v & 0xFFu);
}

inline void writeBe64(uint8_t* p, uint64_t v) noexcept {
    for (int i = 0; i < 8; ++i) {
        p[i] = static_cast<uint8_t>((v >> (56 - i * 8)) & 0xFFu);
    }
}

inline uint16_t readBe16(const uint8_t* p) noexcept {
    return static_cast<uint16_t>((static_cast<uint16_t>(p[0]) << 8) | p[1]);
}

inline uint32_t readBe32(const uint8_t* p) noexcept {
    return (static_cast<uint32_t>(p[0]) << 24) |
           (static_cast<uint32_t>(p[1]) << 16) |
           (static_cast<uint32_t>(p[2]) << 8) |
           static_cast<uint32_t>(p[3]);
}

inline uint64_t readBe64(const uint8_t* p) noexcept {
    uint64_t v = 0;
    for (int i = 0; i < 8; ++i) {
        v = (v << 8) | static_cast<uint64_t>(p[i]);
    }
    return v;
}

bool setNonBlocking(int fd) noexcept {
    const int flags = fcntl(fd, F_GETFL, 0);
    if (flags < 0) return false;
    return fcntl(fd, F_SETFL, flags | O_NONBLOCK) == 0;
}

} // namespace

void MediaHeader::serialize(uint8_t out[kSize]) const noexcept {
    writeBe16(out + 0, seq);
    writeBe32(out + 2, timestamp);
    writeBe32(out + 6, ssrc);
    writeBe16(out + 10, flags);
}

bool MediaHeader::parse(const uint8_t* data, size_t len, MediaHeader& out) noexcept {
    if (data == nullptr || len < kSize) return false;
    const uint16_t flags = readBe16(data + 10);
    if ((flags & kFlagMagicMask) != kFlagMagic) return false;
    out.seq = readBe16(data + 0);
    out.timestamp = readBe32(data + 2);
    out.ssrc = readBe32(data + 6);
    out.flags = flags;
    return true;
}

UdpTransport::UdpTransport() = default;

UdpTransport::~UdpTransport() {
    stop();
}

void UdpTransport::setCallbacks(
    AudioCallback onAudio,
    RelaySendCallback onRelaySend,
    SignalingPacketCallback onSignaling
) {
    onAudio_ = std::move(onAudio);
    onRelaySend_ = std::move(onRelaySend);
    onSignaling_ = std::move(onSignaling);
}

int64_t UdpTransport::monotonicTimeUs() noexcept {
    const auto now = std::chrono::steady_clock::now().time_since_epoch();
    return std::chrono::duration_cast<std::chrono::microseconds>(now).count();
}

bool UdpTransport::detectSocketIsIpv6(int fd) noexcept {
    sockaddr_storage ss{};
    socklen_t ssLen = sizeof(ss);
    if (getsockname(fd, reinterpret_cast<sockaddr*>(&ss), &ssLen) == 0) {
        return ss.ss_family == AF_INET6;
    }
    return false;
}

void UdpTransport::applySocketDscp(int fd, bool isIpv6) noexcept {
    // Mark VoIP EF (Expedited Forwarding DSCP 46 -> TOS/TCLASS 0xB8) for Wi-Fi WMM priority
    int dscp = 0xB8;
    if (isIpv6) {
        setsockopt(fd, IPPROTO_IPV6, IPV6_TCLASS, &dscp, sizeof(dscp));
    } else {
        setsockopt(fd, IPPROTO_IP, IP_TOS, &dscp, sizeof(dscp));
    }
}

bool UdpTransport::buildSockAddr(
    const std::string& ip,
    int port,
    bool sockIsIpv6,
    sockaddr_storage* outStorage,
    socklen_t* outLen
) noexcept {
    if (outStorage == nullptr || outLen == nullptr) return false;
    std::memset(outStorage, 0, sizeof(*outStorage));
    *outLen = 0;

    if (ip.empty() || port <= 0 || port > 65535) return false;

    if (sockIsIpv6) {
        in_addr v4{};
        if (inet_pton(AF_INET, ip.c_str(), &v4) == 1) {
            auto* sin6 = reinterpret_cast<sockaddr_in6*>(outStorage);
            sin6->sin6_family = AF_INET6;
            sin6->sin6_port = htons(static_cast<uint16_t>(port));
            sin6->sin6_addr.s6_addr[10] = 0xFF;
            sin6->sin6_addr.s6_addr[11] = 0xFF;
            std::memcpy(&sin6->sin6_addr.s6_addr[12], &v4, 4);
            *outLen = sizeof(sockaddr_in6);
            return true;
        }
        in6_addr v6{};
        if (inet_pton(AF_INET6, ip.c_str(), &v6) == 1) {
            auto* sin6 = reinterpret_cast<sockaddr_in6*>(outStorage);
            sin6->sin6_family = AF_INET6;
            sin6->sin6_port = htons(static_cast<uint16_t>(port));
            sin6->sin6_addr = v6;
            *outLen = sizeof(sockaddr_in6);
            return true;
        }
        return false;
    }

    in_addr v4{};
    if (inet_pton(AF_INET, ip.c_str(), &v4) == 1) {
        auto* sin = reinterpret_cast<sockaddr_in*>(outStorage);
        sin->sin_family = AF_INET;
        sin->sin_port = htons(static_cast<uint16_t>(port));
        sin->sin_addr = v4;
        *outLen = sizeof(sockaddr_in);
        return true;
    }
    return false;
}

void UdpTransport::formatSenderAddr(
    const sockaddr_storage* sender,
    char* ipOut,
    size_t ipOutSize,
    int* portOut
) noexcept {
    if (ipOut != nullptr && ipOutSize > 0) ipOut[0] = '\0';
    if (portOut != nullptr) *portOut = 0;
    if (sender == nullptr || ipOut == nullptr || ipOutSize == 0) return;

    if (sender->ss_family == AF_INET) {
        const auto* sin = reinterpret_cast<const sockaddr_in*>(sender);
        inet_ntop(AF_INET, &sin->sin_addr, ipOut, static_cast<socklen_t>(ipOutSize));
        if (portOut != nullptr) *portOut = ntohs(sin->sin_port);
    } else if (sender->ss_family == AF_INET6) {
        const auto* sin6 = reinterpret_cast<const sockaddr_in6*>(sender);
        if (portOut != nullptr) *portOut = ntohs(sin6->sin6_port);
        if (IN6_IS_ADDR_V4MAPPED(&sin6->sin6_addr)) {
            in_addr v4{};
            std::memcpy(&v4, &sin6->sin6_addr.s6_addr[12], 4);
            inet_ntop(AF_INET, &v4, ipOut, static_cast<socklen_t>(ipOutSize));
        } else {
            inet_ntop(AF_INET6, &sin6->sin6_addr, ipOut, static_cast<socklen_t>(ipOutSize));
        }
    }
}

bool UdpTransport::start(const TransportConfig& config) {
    stop();

    encryptionEnabled_ = (config.txKey.size() == kAeadKeyBytes);
    if (encryptionEnabled_) {
        std::memcpy(txKey_, config.txKey.data(), kAeadKeyBytes);
        if (config.rxKey.size() == kAeadKeyBytes) {
            std::memcpy(rxKey_, config.rxKey.data(), kAeadKeyBytes);
        } else {
            std::memcpy(rxKey_, config.txKey.data(), kAeadKeyBytes);
        }
    }

    whisperLineFraming_ = (config.sessionId.size() == 8);
    if (whisperLineFraming_) {
        std::memcpy(sessionId_, config.sessionId.data(), 8);
    }

    localSsrc_ = static_cast<uint32_t>(monotonicTimeUs() & 0xFFFFFFFFu) ^ 0x574C4E31u;
    txSeq_.store(1, std::memory_order_relaxed);
    audioMediaSeq_.store(1, std::memory_order_relaxed);
    txTimestamp_.store(0, std::memory_order_relaxed);
    rttMs_.store(0, std::memory_order_relaxed);
    txPackets_.store(0, std::memory_order_relaxed);
    rxPackets_.store(0, std::memory_order_relaxed);
    txBytes_.store(0, std::memory_order_relaxed);
    rxBytes_.store(0, std::memory_order_relaxed);
    lastSendErrLogUs_.store(0, std::memory_order_relaxed);
    {
        std::lock_guard<std::mutex> lock(rxSeqMutex_);
        hasRxMediaSeq_ = false;
        lastRxMediaSeq16_ = 0;
        rxMediaSeqCycles_ = 0;
    }

    if (pipe(wakePipe_) != 0) {
        __android_log_print(ANDROID_LOG_ERROR, kTag, "pipe() failed: %d", errno);
        return false;
    }
    setNonBlocking(wakePipe_[0]);
    setNonBlocking(wakePipe_[1]);

    if (!config.useWebSocketRelay) {
        if (config.adoptedUdpFd >= 0) {
            setNonBlocking(config.adoptedUdpFd);
            const bool isIpv6 = detectSocketIsIpv6(config.adoptedUdpFd);
            applySocketDscp(config.adoptedUdpFd, isIpv6);
            {
                std::lock_guard<std::mutex> lock(endpointMutex_);
                sockIsIpv6_ = isIpv6;
            }
            sockFd_.store(config.adoptedUdpFd, std::memory_order_release);
            __android_log_print(
                ANDROID_LOG_INFO,
                kTag,
                "Adopted UDP fd=%d on start (ipv6=%d)",
                config.adoptedUdpFd,
                isIpv6 ? 1 : 0
            );
        } else {
            const int fd = socket(AF_INET, SOCK_DGRAM, 0);
            if (fd < 0) {
                __android_log_print(ANDROID_LOG_ERROR, kTag, "socket() failed: %d", errno);
                stop();
                return false;
            }
            int reuse = 1;
            setsockopt(fd, SOL_SOCKET, SO_REUSEADDR, &reuse, sizeof(reuse));
            int bufSize = 262144;
            setsockopt(fd, SOL_SOCKET, SO_RCVBUF, &bufSize, sizeof(bufSize));
            setsockopt(fd, SOL_SOCKET, SO_SNDBUF, &bufSize, sizeof(bufSize));

            sockaddr_in bindAddr{};
            bindAddr.sin_family = AF_INET;
            bindAddr.sin_addr.s_addr = INADDR_ANY;
            bindAddr.sin_port = htons(static_cast<uint16_t>(config.localPort > 0 ? config.localPort : 0));
            if (bind(fd, reinterpret_cast<sockaddr*>(&bindAddr), sizeof(bindAddr)) != 0) {
                __android_log_print(ANDROID_LOG_ERROR, kTag, "bind(port=%d) failed: %d", config.localPort, errno);
                close(fd);
                stop();
                return false;
            }
            setNonBlocking(fd);
            const bool isIpv6 = detectSocketIsIpv6(fd);
            applySocketDscp(fd, isIpv6);
            {
                std::lock_guard<std::mutex> lock(endpointMutex_);
                sockIsIpv6_ = isIpv6;
            }
            sockFd_.store(fd, std::memory_order_release);
        }
    } else {
        std::lock_guard<std::mutex> lock(endpointMutex_);
        sockIsIpv6_ = false;
    }

    updateRemoteEndpoint(config.remoteIp, config.remotePort, config.udpRelayPrefix, config.useWebSocketRelay);

    running_.store(true, std::memory_order_release);
    rxThread_ = std::thread(&UdpTransport::rxLoop, this);
    return true;
}

void UdpTransport::stop() {
    running_.store(false, std::memory_order_release);

    if (wakePipe_[1] >= 0) {
        const uint8_t b = 1;
        (void)write(wakePipe_[1], &b, 1);
    }

    if (rxThread_.joinable()) {
        rxThread_.join();
    }

    const int fd = sockFd_.exchange(-1, std::memory_order_acq_rel);
    if (fd >= 0) {
        close(fd);
    }
    if (wakePipe_[0] >= 0) {
        close(wakePipe_[0]);
        wakePipe_[0] = -1;
    }
    if (wakePipe_[1] >= 0) {
        close(wakePipe_[1]);
        wakePipe_[1] = -1;
    }

    std::memset(txKey_, 0, sizeof(txKey_));
    std::memset(rxKey_, 0, sizeof(rxKey_));
}

void UdpTransport::updateRemoteEndpoint(
    const std::string& remoteIp,
    int remotePort,
    const std::vector<uint8_t>& udpRelayPrefix,
    bool useWebSocketRelay,
    int adoptedUdpFd
) {
    {
        std::lock_guard<std::mutex> lock(endpointMutex_);
        udpRelayPrefix_ = udpRelayPrefix;
        hasUdpRelayPrefix_.store(!udpRelayPrefix_.empty(), std::memory_order_release);

        if (useWebSocketRelay) {
            const int prevFd = sockFd_.exchange(-1, std::memory_order_acq_rel);
            if (prevFd >= 0) {
                close(prevFd);
                __android_log_print(ANDROID_LOG_INFO, kTag, "Released adopted UDP fd=%d on switch to WebSocket relay", prevFd);
            }
            sockIsIpv6_ = false;
        } else if (adoptedUdpFd >= 0) {
            setNonBlocking(adoptedUdpFd);
            const bool isIpv6 = detectSocketIsIpv6(adoptedUdpFd);
            applySocketDscp(adoptedUdpFd, isIpv6);
            sockIsIpv6_ = isIpv6;
            const int prevFd = sockFd_.exchange(adoptedUdpFd, std::memory_order_acq_rel);
            if (prevFd >= 0 && prevFd != adoptedUdpFd) {
                close(prevFd);
            }
            __android_log_print(
                ANDROID_LOG_INFO,
                kTag,
                "Adopted UDP fd=%d mid-call for direct P2P upgrade (%s:%d, ipv6=%d)",
                adoptedUdpFd,
                remoteIp.c_str(),
                remotePort,
                isIpv6 ? 1 : 0
            );
        }

        if (!useWebSocketRelay && buildSockAddr(remoteIp, remotePort, sockIsIpv6_, &remoteAddr_, &remoteAddrLen_)) {
            hasRemoteAddr_ = true;
        } else {
            hasRemoteAddr_ = false;
            remoteAddrLen_ = 0;
        }

        useWebSocketRelay_.store(useWebSocketRelay, std::memory_order_release);
    }

    // Wake poll() thread immediately so it begins/stops polling the UDP socket
    if (wakePipe_[1] >= 0) {
        const uint8_t b = 1;
        (void)write(wakePipe_[1], &b, 1);
    }
}

bool UdpTransport::transmitWirePacket(const uint8_t* wlPacket, size_t wlLen) {
    if (wlPacket == nullptr || wlLen == 0) return false;

    if (useWebSocketRelay_.load(std::memory_order_acquire)) {
        if (onRelaySend_) {
            onRelaySend_(wlPacket, wlLen);
            txBytes_.fetch_add(wlLen + 24, std::memory_order_relaxed);
            return true;
        }
        return false;
    }

    const int fd = sockFd_.load(std::memory_order_acquire);
    if (fd < 0) return false;

    sockaddr_storage dst{};
    socklen_t dstLen = 0;
    uint8_t sendBuf[kMaxUdpPacketSize];
    const uint8_t* ptr = wlPacket;
    size_t sendLen = wlLen;

    {
        std::lock_guard<std::mutex> lock(endpointMutex_);
        if (!hasRemoteAddr_ || remoteAddrLen_ == 0) return false;
        dst = remoteAddr_;
        dstLen = remoteAddrLen_;
        if (!udpRelayPrefix_.empty()) {
            const size_t prefixLen = udpRelayPrefix_.size();
            if (prefixLen + wlLen > sizeof(sendBuf)) return false;
            std::memcpy(sendBuf, udpRelayPrefix_.data(), prefixLen);
            std::memcpy(sendBuf + prefixLen, wlPacket, wlLen);
            ptr = sendBuf;
            sendLen = prefixLen + wlLen;
        }
    }

    const ssize_t sent = sendto(
        fd,
        ptr,
        sendLen,
        MSG_DONTWAIT,
        reinterpret_cast<const sockaddr*>(&dst),
        dstLen
    );
    if (sent > 0) {
        txBytes_.fetch_add(static_cast<uint64_t>(sent), std::memory_order_relaxed);
        return true;
    }

    const int err = errno;
    const int64_t nowUs = monotonicTimeUs();
    int64_t prevLogUs = lastSendErrLogUs_.load(std::memory_order_relaxed);
    if (nowUs - prevLogUs >= 2000000 &&
        lastSendErrLogUs_.compare_exchange_strong(prevLogUs, nowUs, std::memory_order_relaxed)) {
        __android_log_print(
            ANDROID_LOG_WARN,
            kTag,
            "sendto(fd=%d, len=%zu, family=%d) failed: errno=%d (%s)",
            fd,
            sendLen,
            static_cast<int>(dst.ss_family),
            err,
            std::strerror(err)
        );
    }
    return false;
}

bool UdpTransport::sendAudioFrame(const uint8_t* opusData, size_t opusLen, bool fecEnabled) {
    if (!running_.load(std::memory_order_acquire) || opusData == nullptr || opusLen == 0) {
        return false;
    }

    const uint64_t seq64 = txSeq_.fetch_add(1, std::memory_order_relaxed);
    const uint64_t mediaSeq = audioMediaSeq_.fetch_add(1, std::memory_order_relaxed);
    const uint32_t ts = txTimestamp_.fetch_add(OpusCodec::kFrameSamples, std::memory_order_relaxed);

    MediaHeader mh;
    mh.seq = static_cast<uint16_t>(mediaSeq & 0xFFFFu);
    mh.timestamp = ts;
    mh.ssrc = localSsrc_;
    mh.flags = MediaHeader::kFlagMagic | MediaHeader::kFlagAudio | (fecEnabled ? MediaHeader::kFlagFec : 0u);

    uint8_t plainBuf[kMaxUdpPacketSize];
    if (MediaHeader::kSize + opusLen > sizeof(plainBuf) - 64) return false;
    mh.serialize(plainBuf);
    std::memcpy(plainBuf + MediaHeader::kSize, opusData, opusLen);
    const size_t plainLen = MediaHeader::kSize + opusLen;

    uint8_t wireBuf[kMaxUdpPacketSize];
    size_t wireLen = 0;

    if (whisperLineFraming_ && encryptionEnabled_) {
        // WhisperLine wire format: ["WL", 0x10, sessionId(8), seq64_BE(8)] + AEAD(plain)
        wireBuf[0] = kWlMagic0;
        wireBuf[1] = kWlMagic1;
        wireBuf[2] = kPktAudio;
        std::memcpy(wireBuf + 3, sessionId_, 8);
        writeBe64(wireBuf + 11, seq64);

        uint8_t nonce[kAeadNonceBytes]{};
        nonce[0] = kPktAudio;
        writeBe64(nonce + 4, seq64);

        const size_t ctLen = chacha20Poly1305Encrypt(
            txKey_,
            nonce,
            wireBuf,
            kWlSessionHeaderSize,
            plainBuf,
            plainLen,
            wireBuf + kWlSessionHeaderSize
        );
        wireLen = kWlSessionHeaderSize + ctLen;
    } else if (encryptionEnabled_) {
        // Standalone encrypted UDP: [MediaHeader(12)] + AEAD(opusData, aad=MediaHeader)
        std::memcpy(wireBuf, plainBuf, MediaHeader::kSize);
        uint8_t nonce[kAeadNonceBytes]{};
        nonce[0] = kPktAudio;
        writeBe64(nonce + 4, seq64);
        const size_t ctLen = chacha20Poly1305Encrypt(
            txKey_,
            nonce,
            wireBuf,
            MediaHeader::kSize,
            opusData,
            opusLen,
            wireBuf + MediaHeader::kSize
        );
        wireLen = MediaHeader::kSize + ctLen;
    } else {
        std::memcpy(wireBuf, plainBuf, plainLen);
        wireLen = plainLen;
    }

    const bool ok = transmitWirePacket(wireBuf, wireLen);
    if (ok) {
        txPackets_.fetch_add(1, std::memory_order_relaxed);
    }
    return ok;
}

void UdpTransport::sendControlMediaFrame(uint16_t flags, const uint8_t* extra, size_t extraLen) {
    if (!running_.load(std::memory_order_acquire)) return;

    const uint64_t seq64 = txSeq_.fetch_add(1, std::memory_order_relaxed);
    MediaHeader mh;
    mh.seq = 0; // Control frames do not advance audioMediaSeq_
    mh.timestamp = txTimestamp_.load(std::memory_order_relaxed);
    mh.ssrc = localSsrc_;
    mh.flags = MediaHeader::kFlagMagic | flags;

    uint8_t plainBuf[128];
    if (MediaHeader::kSize + extraLen > sizeof(plainBuf)) return;
    mh.serialize(plainBuf);
    if (extra != nullptr && extraLen > 0) {
        std::memcpy(plainBuf + MediaHeader::kSize, extra, extraLen);
    }
    const size_t plainLen = MediaHeader::kSize + extraLen;

    uint8_t wireBuf[256];
    size_t wireLen = 0;

    if (whisperLineFraming_ && encryptionEnabled_) {
        wireBuf[0] = kWlMagic0;
        wireBuf[1] = kWlMagic1;
        wireBuf[2] = kPktAudio;
        std::memcpy(wireBuf + 3, sessionId_, 8);
        writeBe64(wireBuf + 11, seq64);

        uint8_t nonce[kAeadNonceBytes]{};
        nonce[0] = kPktAudio;
        writeBe64(nonce + 4, seq64);

        const size_t ctLen = chacha20Poly1305Encrypt(
            txKey_,
            nonce,
            wireBuf,
            kWlSessionHeaderSize,
            plainBuf,
            plainLen,
            wireBuf + kWlSessionHeaderSize
        );
        wireLen = kWlSessionHeaderSize + ctLen;
    } else if (encryptionEnabled_) {
        std::memcpy(wireBuf, plainBuf, MediaHeader::kSize);
        uint8_t nonce[kAeadNonceBytes]{};
        nonce[0] = kPktAudio;
        writeBe64(nonce + 4, seq64);
        const size_t ctLen = chacha20Poly1305Encrypt(
            txKey_,
            nonce,
            wireBuf,
            MediaHeader::kSize,
            extra,
            extraLen,
            wireBuf + MediaHeader::kSize
        );
        wireLen = MediaHeader::kSize + ctLen;
    } else {
        std::memcpy(wireBuf, plainBuf, plainLen);
        wireLen = plainLen;
    }

    (void)transmitWirePacket(wireBuf, wireLen);
}

void UdpTransport::onRelayPacketReceived(const uint8_t* data, size_t len) {
    if (!running_.load(std::memory_order_acquire) || data == nullptr || len == 0) return;
    rxBytes_.fetch_add(len + 24, std::memory_order_relaxed);
    handleRawPacket(data, len, nullptr, monotonicTimeUs());
}

void UdpTransport::handleRawPacket(
    const uint8_t* data,
    size_t len,
    const sockaddr_storage* sender,
    int64_t nowUs
) {
    // WhisperLine framed packet ("WL" + type)
    if (len >= 3 && data[0] == kWlMagic0 && data[1] == kWlMagic1) {
        if (data[2] == kPktAudio && whisperLineFraming_ && encryptionEnabled_) {
            if (len < kWlSessionHeaderSize + kAeadTagBytes) return;
            if (std::memcmp(data + 3, sessionId_, 8) != 0) return;

            const uint64_t seq64 = readBe64(data + 11);
            uint8_t nonce[kAeadNonceBytes]{};
            nonce[0] = kPktAudio;
            writeBe64(nonce + 4, seq64);

            uint8_t plainBuf[kMaxUdpPacketSize];
            size_t plainLen = 0;
            if (!chacha20Poly1305Decrypt(
                    rxKey_,
                    nonce,
                    data,
                    kWlSessionHeaderSize,
                    data + kWlSessionHeaderSize,
                    len - kWlSessionHeaderSize,
                    plainBuf,
                    &plainLen)) {
                return;
            }
            handleMediaPayload(seq64, plainBuf, plainLen, nowUs);
            return;
        }

        // Non-audio WhisperLine packet (e.g. PKT_CONTROL HANGUP/KEEPALIVE) -> forward to Kotlin signaling
        if (sender != nullptr && onSignaling_) {
            char ipBuf[INET6_ADDRSTRLEN]{};
            int senderPort = 0;
            formatSenderAddr(sender, ipBuf, sizeof(ipBuf), &senderPort);
            onSignaling_(data, len, ipBuf, senderPort);
        }
        return;
    }

    // Standalone RTP-style media header packet (non-WhisperLine mode)
    MediaHeader mh;
    if (!whisperLineFraming_ && MediaHeader::parse(data, len, mh)) {
        if (encryptionEnabled_) {
            if (len < MediaHeader::kSize + kAeadTagBytes) return;
            uint8_t nonce[kAeadNonceBytes]{};
            nonce[0] = kPktAudio;
            writeBe64(nonce + 4, static_cast<uint64_t>(mh.seq));
            uint8_t plainBuf[kMaxUdpPacketSize];
            size_t plainLen = 0;
            if (!chacha20Poly1305Decrypt(
                    rxKey_,
                    nonce,
                    data,
                    MediaHeader::kSize,
                    data + MediaHeader::kSize,
                    len - MediaHeader::kSize,
                    plainBuf,
                    &plainLen)) {
                return;
            }
            if ((mh.flags & MediaHeader::kFlagAudio) != 0 && onAudio_) {
                rxPackets_.fetch_add(1, std::memory_order_relaxed);
                onAudio_(mh.seq, plainBuf, plainLen, nowUs);
            }
        } else {
            handleMediaPayload(mh.seq, data, len, nowUs);
        }
        return;
    }

    // Any other packet (STUN, DHT, WLOK) on adopted socket -> forward to Kotlin UdpSocketRouter
    if (sender != nullptr && onSignaling_) {
        char ipBuf[INET6_ADDRSTRLEN]{};
        int senderPort = 0;
        formatSenderAddr(sender, ipBuf, sizeof(ipBuf), &senderPort);
        onSignaling_(data, len, ipBuf, senderPort);
    }
}

void UdpTransport::handleMediaPayload(
    uint64_t outerSeq,
    const uint8_t* payload,
    size_t payloadLen,
    int64_t nowUs
) {
    MediaHeader mh;
    if (MediaHeader::parse(payload, payloadLen, mh)) {
        const uint8_t* body = payload + MediaHeader::kSize;
        const size_t bodyLen = payloadLen - MediaHeader::kSize;

        if ((mh.flags & MediaHeader::kFlagPing) != 0) {
            rxPackets_.fetch_add(1, std::memory_order_relaxed);
            // Echo timestamp back immediately as PONG for RTT measurement
            if (bodyLen >= 8) {
                sendControlMediaFrame(MediaHeader::kFlagPong, body, 8);
            }
            return;
        }
        if ((mh.flags & MediaHeader::kFlagPong) != 0) {
            rxPackets_.fetch_add(1, std::memory_order_relaxed);
            if (bodyLen >= 8) {
                const int64_t sentUs = static_cast<int64_t>(readBe64(body));
                const int64_t rttUs = nowUs - sentUs;
                if (rttUs >= 0 && rttUs < 10000000) {
                    const int sampleMs = static_cast<int>(rttUs / 1000);
                    const int prev = rttMs_.load(std::memory_order_relaxed);
                    const int smoothed = (prev == 0) ? sampleMs : ((prev * 3 + sampleMs) / 4);
                    rttMs_.store(smoothed, std::memory_order_relaxed);
                }
            }
            return;
        }
        if ((mh.flags & MediaHeader::kFlagKeepalive) != 0) {
            rxPackets_.fetch_add(1, std::memory_order_relaxed);
            return;
        }
        if ((mh.flags & MediaHeader::kFlagAudio) != 0 && bodyLen > 0 && onAudio_) {
            // Unwrap 16-bit audio media sequence number so control frames never cause jitter gaps
            uint64_t audioSeq = 0;
            {
                std::lock_guard<std::mutex> lock(rxSeqMutex_);
                if (!hasRxMediaSeq_) {
                    hasRxMediaSeq_ = true;
                    lastRxMediaSeq16_ = mh.seq;
                    rxMediaSeqCycles_ = 0;
                    audioSeq = static_cast<uint64_t>(mh.seq);
                } else {
                    const int16_t diff = static_cast<int16_t>(mh.seq - lastRxMediaSeq16_);
                    if (diff > 0) {
                        if (mh.seq < lastRxMediaSeq16_) {
                            rxMediaSeqCycles_ += 0x10000ULL;
                        }
                        lastRxMediaSeq16_ = mh.seq;
                        audioSeq = rxMediaSeqCycles_ + static_cast<uint64_t>(mh.seq);
                    } else {
                        uint64_t cycles = rxMediaSeqCycles_;
                        if (mh.seq > lastRxMediaSeq16_ && cycles >= 0x10000ULL) {
                            cycles -= 0x10000ULL;
                        }
                        audioSeq = cycles + static_cast<uint64_t>(mh.seq);
                    }
                }
            }
            rxPackets_.fetch_add(1, std::memory_order_relaxed);
            onAudio_(audioSeq, body, bodyLen, nowUs);
        }
        return;
    }

    // Backward-compatibility fallback: raw Opus payload without 12-byte MediaHeader
    if (payloadLen > 0 && onAudio_) {
        rxPackets_.fetch_add(1, std::memory_order_relaxed);
        onAudio_(outerSeq, payload, payloadLen, nowUs);
    }
}

void UdpTransport::rxLoop() {
    setpriority(PRIO_PROCESS, 0, -16); // High priority real-time network thread

    uint8_t rxBuf[kMaxUdpPacketSize];
    int64_t lastPingUs = monotonicTimeUs();
    int64_t lastKeepaliveUs = lastPingUs;

    while (running_.load(std::memory_order_acquire)) {
        struct pollfd fds[2];
        nfds_t nfds = 0;

        fds[nfds].fd = wakePipe_[0];
        fds[nfds].events = POLLIN;
        fds[nfds].revents = 0;
        ++nfds;

        const int fd = sockFd_.load(std::memory_order_acquire);
        if (fd >= 0) {
            fds[nfds].fd = fd;
            fds[nfds].events = POLLIN;
            fds[nfds].revents = 0;
            ++nfds;
        }

        const int ret = poll(fds, nfds, 250); // 250 ms timeout for periodic ping/keepalive
        if (!running_.load(std::memory_order_acquire)) break;

        if (ret > 0) {
            if (fds[0].revents & POLLIN) {
                uint8_t drain[16];
                (void)read(wakePipe_[0], drain, sizeof(drain));
                if (!running_.load(std::memory_order_acquire)) break;
            }
            if (nfds > 1 && (fds[1].revents & POLLIN)) {
                while (running_.load(std::memory_order_acquire)) {
                    sockaddr_storage sender{};
                    socklen_t senderLen = sizeof(sender);
                    const ssize_t n = recvfrom(
                        fd,
                        rxBuf,
                        sizeof(rxBuf),
                        MSG_DONTWAIT,
                        reinterpret_cast<sockaddr*>(&sender),
                        &senderLen
                    );
                    if (n <= 0) {
                        if (errno == EAGAIN || errno == EWOULDBLOCK) break;
                        break;
                    }
                    rxBytes_.fetch_add(static_cast<uint64_t>(n), std::memory_order_relaxed);
                    handleRawPacket(rxBuf, static_cast<size_t>(n), &sender, monotonicTimeUs());
                }
            }
        }

        const int64_t nowUs = monotonicTimeUs();
        // Send RTT ping every 2 seconds
        if (nowUs - lastPingUs >= 2000000) {
            lastPingUs = nowUs;
            uint8_t tsBytes[8];
            writeBe64(tsBytes, static_cast<uint64_t>(nowUs));
            sendControlMediaFrame(MediaHeader::kFlagPing, tsBytes, sizeof(tsBytes));
        }
        // Send NAT keepalive every 6 seconds
        if (nowUs - lastKeepaliveUs >= 6000000) {
            lastKeepaliveUs = nowUs;
            sendControlMediaFrame(MediaHeader::kFlagKeepalive, nullptr, 0);
        }
    }
}

} // namespace whisperline
