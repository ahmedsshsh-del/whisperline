#include "jitter_buffer.h"

#include <algorithm>
#include <cmath>
#include <cstring>

namespace whisperline {

JitterBuffer::JitterBuffer() {
    reset();
}

void JitterBuffer::reset() {
    std::lock_guard<std::mutex> lock(mutex_);
    for (auto& s : slots_) {
        s.occupied = false;
        s.seq = 0;
        s.len = 0;
    }
    playoutStarted_ = false;
    nextPlaySeq_ = 0;
    highestSeqSeen_ = 0;
    hasSeenPacket_ = false;
    targetFrames_ = kMinTargetFrames;
    consecutiveLost_ = 0;
    consecutiveGood_ = 0;
    lastArrivalUs_ = 0;
    lastSeq_ = 0;
    jitterUs_ = 0.0;
    totalReceived_ = 0;
    totalLost_ = 0;
    windowReceived_ = 0;
    windowLost_ = 0;
    smoothedLossPct_ = 0.0f;
}

size_t JitterBuffer::bufferedCountLocked() const noexcept {
    size_t count = 0;
    for (const auto& s : slots_) {
        if (s.occupied && (!playoutStarted_ || s.seq >= nextPlaySeq_)) {
            ++count;
        }
    }
    return count;
}

void JitterBuffer::adaptTargetLocked() noexcept {
    // Target delay = clamp(ceil((jitter_ms * 1.8 + 10) / 40), 2, 6) -> 80ms..240ms
    const double jitterMs = jitterUs_ / 1000.0;
    size_t desired = static_cast<size_t>(std::ceil((jitterMs * 1.8 + 10.0) / static_cast<double>(kFrameMs)));
    desired = std::clamp(desired, kMinTargetFrames, kMaxTargetFrames);

    if (desired > targetFrames_) {
        targetFrames_ = desired;
        consecutiveGood_ = 0;
    } else if (desired < targetFrames_ && consecutiveGood_ >= 25) {
        // Step down target delay after 25 consecutive clean frames (~1.0s)
        --targetFrames_;
        consecutiveGood_ = 0;
    }
}

void JitterBuffer::push(uint64_t seq, const uint8_t* payload, size_t payloadLen, int64_t arrivalTimeUs) {
    if (payload == nullptr || payloadLen == 0 || payloadLen > kMaxPayloadBytes) return;

    std::lock_guard<std::mutex> lock(mutex_);

    // Update RFC 3550 interarrival jitter estimate
    if (hasSeenPacket_ && seq > lastSeq_) {
        const int64_t expectedDeltaUs = static_cast<int64_t>(seq - lastSeq_) * static_cast<int64_t>(kFrameMs * 1000);
        const int64_t actualDeltaUs = arrivalTimeUs - lastArrivalUs_;
        const double transitDiff = std::abs(static_cast<double>(actualDeltaUs - expectedDeltaUs));
        if (transitDiff < 500000.0) { // Ignore DTX pauses > 500ms
            jitterUs_ += (transitDiff - jitterUs_) / 16.0;
        }
    }
    if (!hasSeenPacket_ || seq > lastSeq_) {
        lastSeq_ = seq;
        lastArrivalUs_ = arrivalTimeUs;
    }

    if (!hasSeenPacket_) {
        hasSeenPacket_ = true;
        highestSeqSeen_ = seq;
    } else if (seq > highestSeqSeen_) {
        highestSeqSeen_ = seq;
    }

    // Drop late packets behind playout cursor
    if (playoutStarted_ && seq < nextPlaySeq_) {
        return;
    }

    // Handle large forward jump (e.g., after DTX silence or network handoff)
    if (playoutStarted_ && seq > nextPlaySeq_ + kSlotCount - 2) {
        for (auto& s : slots_) {
            s.occupied = false;
        }
        nextPlaySeq_ = seq;
    }

    Slot& slot = slots_[seq & (kSlotCount - 1)];
    if (slot.occupied && slot.seq == seq) {
        return; // Duplicate
    }
    slot.occupied = true;
    slot.seq = seq;
    slot.len = static_cast<uint16_t>(payloadLen);
    std::memcpy(slot.data, payload, payloadLen);

    ++totalReceived_;
    ++windowReceived_;

    adaptTargetLocked();

    if (!playoutStarted_) {
        // Find minimum sequence currently buffered
        uint64_t minSeq = UINT64_MAX;
        size_t count = 0;
        for (const auto& s : slots_) {
            if (s.occupied) {
                ++count;
                if (s.seq < minSeq) minSeq = s.seq;
            }
        }
        if (count >= targetFrames_ && minSeq != UINT64_MAX) {
            playoutStarted_ = true;
            nextPlaySeq_ = minSeq;
        }
    }
}

JitterBuffer::PopResult JitterBuffer::pop(uint8_t* outPayload, size_t maxOutBytes, size_t* outLen) {
    if (outLen != nullptr) *outLen = 0;

    std::lock_guard<std::mutex> lock(mutex_);
    if (!playoutStarted_) {
        return PopResult::WAIT_BUFFERING;
    }

    // Purge any stale slots behind nextPlaySeq_
    for (auto& s : slots_) {
        if (s.occupied && s.seq < nextPlaySeq_) {
            s.occupied = false;
        }
    }

    // Drift & burst control: if buffered packets exceed target + 3 (e.g. TCP/WS burst),
    // advance playout cursor so latency never snowballs while tolerating normal Wi-Fi bursts
    size_t buffered = bufferedCountLocked();
    while (buffered > targetFrames_ + 3) {
        Slot& dropSlot = slots_[nextPlaySeq_ & (kSlotCount - 1)];
        if (dropSlot.occupied && dropSlot.seq == nextPlaySeq_) {
            dropSlot.occupied = false;
            --buffered;
        }
        ++nextPlaySeq_;
    }

    Slot& cur = slots_[nextPlaySeq_ & (kSlotCount - 1)];
    if (cur.occupied && cur.seq == nextPlaySeq_) {
        const size_t copyLen = cur.len < maxOutBytes ? cur.len : maxOutBytes;
        if (outPayload != nullptr && copyLen > 0) {
            std::memcpy(outPayload, cur.data, copyLen);
        }
        if (outLen != nullptr) *outLen = copyLen;
        cur.occupied = false;
        ++nextPlaySeq_;
        consecutiveLost_ = 0;
        ++consecutiveGood_;
        adaptTargetLocked();

        // Refresh rolling loss % every 25 frames (~1 sec)
        if (windowReceived_ + windowLost_ >= 25) {
            const float instLoss = (100.0f * static_cast<float>(windowLost_)) /
                                   static_cast<float>(windowReceived_ + windowLost_);
            smoothedLossPct_ = 0.6f * smoothedLossPct_ + 0.4f * instLoss;
            windowReceived_ = 0;
            windowLost_ = 0;
        }
        return PopResult::PACKET_OK;
    }

    // Missing packet at nextPlaySeq_: check if nextPlaySeq_ + 1 is available for Opus in-band FEC
    const uint64_t nextSeq = nextPlaySeq_ + 1;
    Slot& lookahead = slots_[nextSeq & (kSlotCount - 1)];
    if (lookahead.occupied && lookahead.seq == nextSeq) {
        const size_t copyLen = lookahead.len < maxOutBytes ? lookahead.len : maxOutBytes;
        if (outPayload != nullptr && copyLen > 0) {
            std::memcpy(outPayload, lookahead.data, copyLen);
        }
        if (outLen != nullptr) *outLen = copyLen;
        ++nextPlaySeq_;
        ++consecutiveLost_;
        consecutiveGood_ = 0;
        ++totalLost_;
        ++windowLost_;
        if (targetFrames_ < kMaxTargetFrames) {
            ++targetFrames_;
        }
        return PopResult::USE_FEC;
    }

    // No lookahead packet: use Opus PLC for up to 3 frames (120 ms), then re-enter buffering / silence
    const bool empty = (bufferedCountLocked() == 0);
    if (empty && consecutiveLost_ >= 3) {
        playoutStarted_ = false;
        consecutiveLost_ = 0;
        consecutiveGood_ = 0;
        return PopResult::SILENCE;
    }

    ++nextPlaySeq_;
    ++consecutiveLost_;
    consecutiveGood_ = 0;
    if (!empty) {
        ++totalLost_;
        ++windowLost_;
        if (targetFrames_ < kMaxTargetFrames) {
            ++targetFrames_;
        }
    }

    if (consecutiveLost_ <= 3) {
        return PopResult::USE_PLC;
    }
    return PopResult::SILENCE;
}

JitterBuffer::Stats JitterBuffer::getStats() const {
    std::lock_guard<std::mutex> lock(mutex_);
    Stats st;
    st.jitterMs = static_cast<float>(jitterUs_ / 1000.0);
    st.packetLossPct = smoothedLossPct_;
    st.targetDelayMs = static_cast<int>(targetFrames_ * kFrameMs);
    st.packetsReceived = totalReceived_;
    st.packetsLost = totalLost_;
    return st;
}

} // namespace whisperline
