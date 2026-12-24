#pragma once

#include <cstddef>
#include <cstdint>
#include <mutex>

namespace whisperline {

/**
 * Adaptive Jitter Buffer (80 ms minimum up to 240 ms maximum, 40 ms Opus frames).
 * Zero per-packet heap allocation (fixed slot table).
 * Reorders out-of-order packets, computes RFC 3550 interarrival jitter and packet loss %,
 * drives Opus in-band FEC / PLC on missing packets, and smoothly accelerates/decelerates
 * playout when buffer depth drifts.
 */
class JitterBuffer {
public:
    static constexpr size_t kFrameMs = 40;
    static constexpr size_t kMinTargetFrames = 2;  // 80 ms floor (enables In-Band FEC & absorbs bursts)
    static constexpr size_t kMaxTargetFrames = 6;  // 240 ms max cap
    static constexpr size_t kSlotCount = 32;       // Power of 2, 1280 ms span
    static constexpr size_t kMaxPayloadBytes = 1275;

    enum class PopResult {
        WAIT_BUFFERING, // Not enough packets yet to start playout
        PACKET_OK,      // Normal packet popped for playout
        USE_FEC,        // Missing current seq, but next seq is present for Opus in-band FEC
        USE_PLC,        // Missing packet, invoke Opus PLC
        SILENCE         // Extended loss / DTX silence
    };

    struct Stats {
        float jitterMs{0.0f};
        float packetLossPct{0.0f};
        int targetDelayMs{80};
        uint64_t packetsReceived{0};
        uint64_t packetsLost{0};
    };

    JitterBuffer();

    void reset();

    /**
     * Inserts a received Opus packet into the jitter buffer.
     * @param seq Monotonic packet sequence number (64-bit unwrapped).
     * @param payload Opus frame bytes.
     * @param payloadLen Byte length of Opus frame.
     * @param arrivalTimeUs Monotonic arrival timestamp in microseconds.
     */
    void push(uint64_t seq, const uint8_t* payload, size_t payloadLen, int64_t arrivalTimeUs);

    /**
     * Pops the next frame for playout (or signals FEC / PLC / SILENCE / WAIT_BUFFERING).
     * If returning PACKET_OK or USE_FEC, copies the packet into [outPayload] and sets [*outLen].
     */
    PopResult pop(uint8_t* outPayload, size_t maxOutBytes, size_t* outLen);

    Stats getStats() const;

private:
    struct Slot {
        bool occupied{false};
        uint64_t seq{0};
        uint16_t len{0};
        uint8_t data[kMaxPayloadBytes]{};
    };

    size_t bufferedCountLocked() const noexcept;
    void adaptTargetLocked() noexcept;

    mutable std::mutex mutex_;
    Slot slots_[kSlotCount]{};

    bool playoutStarted_{false};
    uint64_t nextPlaySeq_{0};
    uint64_t highestSeqSeen_{0};
    bool hasSeenPacket_{false};

    size_t targetFrames_{kMinTargetFrames};
    int consecutiveLost_{0};
    int consecutiveGood_{0};

    // RFC 3550 jitter estimation
    int64_t lastArrivalUs_{0};
    uint64_t lastSeq_{0};
    double jitterUs_{0.0};

    // Loss statistics (rolling window + totals)
    uint64_t totalReceived_{0};
    uint64_t totalLost_{0};
    uint32_t windowReceived_{0};
    uint32_t windowLost_{0};
    float smoothedLossPct_{0.0f};
};

} // namespace whisperline
