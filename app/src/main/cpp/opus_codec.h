#pragma once

#include <atomic>
#include <cstddef>
#include <cstdint>

struct OpusEncoder;
struct OpusDecoder;

namespace whisperline {

/**
 * Native libopus VOIP codec wrapper:
 *  - 48,000 Hz, Mono, 40 ms frames (1920 samples)
 *  - OPUS_APPLICATION_VOIP, OPUS_SIGNAL_VOICE, OPUS_BANDWIDTH_WIDEBAND
 *  - In-band FEC enabled, DTX enabled, dynamic expected packet loss %, adaptive bitrate (9–16 kbps)
 *  - Supports normal decode, in-band FEC recovery, and Packet Loss Concealment (PLC)
 */
class OpusCodec {
public:
    static constexpr int kSampleRate = 48000;
    static constexpr int kChannels = 1;
    static constexpr int kFrameDurationMs = 40;
    static constexpr int kFrameSamples = (kSampleRate * kFrameDurationMs) / 1000; // 1920
    static constexpr int kMaxFrameSamples = 2880; // Up to 60 ms @ 48 kHz for decoder safety
    static constexpr int kMaxPacketBytes = 1275;
    static constexpr int kMinBitrateBps = 9000;
    static constexpr int kDefaultBitrateBps = 12000;
    static constexpr int kMaxBitrateBps = 16000;

    OpusCodec();
    ~OpusCodec();

    OpusCodec(const OpusCodec&) = delete;
    OpusCodec& operator=(const OpusCodec&) = delete;

    bool init(bool inbandFec = true);
    void destroy();

    /**
     * Dynamically tunes bitrate (9–16 kbps) and expected packet loss % based on live network stats.
     */
    void updateNetworkConditions(int packetLossPercent, bool isRelay);

    /**
     * Encodes 1920 PCM16 samples (40 ms) into [outPacket].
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
