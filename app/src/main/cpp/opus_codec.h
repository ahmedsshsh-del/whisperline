#pragma once

#include <atomic>
#include <cstddef>
#include <cstdint>

struct OpusEncoder;
struct OpusDecoder;

namespace whisperline {

/**
 * Native libopus VOIP codec wrapper:
 *  - 48,000 Hz, Mono, 20 ms frames (960 samples)
 *  - OPUS_APPLICATION_VOIP, OPUS_SIGNAL_VOICE
 *  - In-band FEC enabled, DTX enabled, dynamic expected packet loss %, adaptive bitrate (16–32 kbps)
 *  - Supports normal decode, in-band FEC recovery, and Packet Loss Concealment (PLC)
 */
class OpusCodec {
public:
    static constexpr int kSampleRate = 48000;
    static constexpr int kChannels = 1;
    static constexpr int kFrameDurationMs = 20;
    static constexpr int kFrameSamples = (kSampleRate * kFrameDurationMs) / 1000; // 960
    static constexpr int kMaxPacketBytes = 1275;
    static constexpr int kMinBitrateBps = 16000;
    static constexpr int kDefaultBitrateBps = 24000;
    static constexpr int kMaxBitrateBps = 32000;

    OpusCodec();
    ~OpusCodec();

    OpusCodec(const OpusCodec&) = delete;
    OpusCodec& operator=(const OpusCodec&) = delete;

    bool init(bool inbandFec = true);
    void destroy();

    /**
     * Dynamically tunes bitrate (16–32 kbps) and expected packet loss % based on live network stats.
     */
    void updateNetworkConditions(int packetLossPercent, bool isRelay);

    /**
     * Encodes 960 PCM16 samples into [outPacket].
     * Returns encoded byte count (> 0), 1-2 for DTX comfort/silence frames, or < 0 on error.
     */
    int encode(const int16_t* pcm, int frameSamples, uint8_t* outPacket, int maxOutBytes);

    /**
     * Decodes a received Opus packet into [outPcm] (up to [maxSamples]).
     * Pass [packet == nullptr] for Packet Loss Concealment (PLC).
     * Pass [decodeFec == true] with the NEXT packet to recover a lost frame via in-band FEC.
     */
    int decode(const uint8_t* packet, int packetLen, int16_t* outPcm, int frameSamples, bool decodeFec);

    int currentBitrateKbps() const noexcept {
        return currentBitrateBps_.load(std::memory_order_relaxed) / 1000;
    }

private:
    OpusEncoder* encoder_{nullptr};
    OpusDecoder* decoder_{nullptr};
    std::atomic<int> currentBitrateBps_{kDefaultBitrateBps};
    int lastLossPerc_{5};
    bool lastFecEnabled_{true};
};

} // namespace whisperline
