#include "opus_codec.h"

#include <algorithm>
#include <opus.h>

namespace whisperline {

OpusCodec::OpusCodec() = default;

OpusCodec::~OpusCodec() {
    destroy();
}

bool OpusCodec::init(bool inbandFec) {
    destroy();

    int err = OPUS_OK;
    encoder_ = opus_encoder_create(kSampleRate, kChannels, OPUS_APPLICATION_VOIP, &err);
    if (err != OPUS_OK || encoder_ == nullptr) {
        destroy();
        return false;
    }

    decoder_ = opus_decoder_create(kSampleRate, kChannels, &err);
    if (err != OPUS_OK || decoder_ == nullptr) {
        destroy();
        return false;
    }

    opus_encoder_ctl(encoder_, OPUS_SET_BITRATE(kDefaultBitrateBps));
    opus_encoder_ctl(encoder_, OPUS_SET_VBR(1));
    opus_encoder_ctl(encoder_, OPUS_SET_VBR_CONSTRAINT(1));
    opus_encoder_ctl(encoder_, OPUS_SET_COMPLEXITY(5));
    opus_encoder_ctl(encoder_, OPUS_SET_SIGNAL(OPUS_SIGNAL_VOICE));
    opus_encoder_ctl(encoder_, OPUS_SET_BANDWIDTH(OPUS_BANDWIDTH_WIDEBAND));
    opus_encoder_ctl(encoder_, OPUS_SET_DTX(1));
    opus_encoder_ctl(encoder_, OPUS_SET_INBAND_FEC(inbandFec ? 1 : 0));
    opus_encoder_ctl(encoder_, OPUS_SET_PACKET_LOSS_PERC(inbandFec ? 5 : 0));

    currentBitrateBps_.store(kDefaultBitrateBps, std::memory_order_relaxed);
    lastLossPerc_ = inbandFec ? 5 : 0;
    lastFecEnabled_ = inbandFec;
    return true;
}

void OpusCodec::destroy() {
    if (encoder_ != nullptr) {
        opus_encoder_destroy(encoder_);
        encoder_ = nullptr;
    }
    if (decoder_ != nullptr) {
        opus_decoder_destroy(decoder_);
        decoder_ = nullptr;
    }
}

void OpusCodec::updateNetworkConditions(int packetLossPercent, bool isRelay) {
    if (encoder_ == nullptr) return;

    const int clampedLoss = std::clamp(packetLossPercent, 0, 50);
    // Adaptive bitrate between 9 kbps (lossy/relay) and 16 kbps (clean direct link)
    int targetBps;
    if (isRelay) {
        targetBps = (clampedLoss >= 5) ? kMinBitrateBps : kDefaultBitrateBps; // 9 kbps : 12 kbps
    } else if (clampedLoss >= 10) {
        targetBps = kMinBitrateBps; // 9 kbps
    } else if (clampedLoss >= 4) {
        targetBps = kDefaultBitrateBps; // 12 kbps
    } else if (clampedLoss >= 1) {
        targetBps = 14000;
    } else {
        targetBps = kMaxBitrateBps; // 16 kbps wideband HD voice on clean direct link
    }

    if (targetBps != currentBitrateBps_.load(std::memory_order_relaxed)) {
        opus_encoder_ctl(encoder_, OPUS_SET_BITRATE(targetBps));
        currentBitrateBps_.store(targetBps, std::memory_order_relaxed);
    }

    // Keep FEC enabled on UDP; on TCP/WebSocket relay disable FEC only if loss is 0
    const bool enableFec = !isRelay || clampedLoss > 0;
    if (enableFec != lastFecEnabled_) {
        opus_encoder_ctl(encoder_, OPUS_SET_INBAND_FEC(enableFec ? 1 : 0));
        lastFecEnabled_ = enableFec;
    }

    const int effectiveLoss = enableFec ? std::max(clampedLoss, isRelay ? 2 : 5) : 0;
    if (effectiveLoss != lastLossPerc_) {
        opus_encoder_ctl(encoder_, OPUS_SET_PACKET_LOSS_PERC(effectiveLoss));
        lastLossPerc_ = effectiveLoss;
    }
}

int OpusCodec::encode(const int16_t* pcm, int frameSamples, uint8_t* outPacket, int maxOutBytes) {
    if (encoder_ == nullptr || pcm == nullptr || outPacket == nullptr) return -1;
    return opus_encode(encoder_, pcm, frameSamples, outPacket, maxOutBytes);
}

int OpusCodec::decode(const uint8_t* packet, int packetLen, int16_t* outPcm, int frameSamples, bool decodeFec) {
    if (decoder_ == nullptr || outPcm == nullptr) return -1;
    return opus_decode(decoder_, packet, packetLen, outPcm, frameSamples, decodeFec ? 1 : 0);
}

} // namespace whisperline
