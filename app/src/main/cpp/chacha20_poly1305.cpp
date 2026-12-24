#include "chacha20_poly1305.h"

#include <cstring>

namespace whisperline {
namespace {

inline uint32_t load32Le(const uint8_t* p) noexcept {
    return static_cast<uint32_t>(p[0]) |
           (static_cast<uint32_t>(p[1]) << 8) |
           (static_cast<uint32_t>(p[2]) << 16) |
           (static_cast<uint32_t>(p[3]) << 24);
}

inline void store32Le(uint8_t* p, uint32_t v) noexcept {
    p[0] = static_cast<uint8_t>(v & 0xFFu);
    p[1] = static_cast<uint8_t>((v >> 8) & 0xFFu);
    p[2] = static_cast<uint8_t>((v >> 16) & 0xFFu);
    p[3] = static_cast<uint8_t>((v >> 24) & 0xFFu);
}

inline void store64Le(uint8_t* p, uint64_t v) noexcept {
    for (int i = 0; i < 8; ++i) {
        p[i] = static_cast<uint8_t>((v >> (8 * i)) & 0xFFu);
    }
}

inline uint32_t rotl32(uint32_t x, int n) noexcept {
    return (x << n) | (x >> (32 - n));
}

inline void quarterRound(uint32_t& a, uint32_t& b, uint32_t& c, uint32_t& d) noexcept {
    a += b; d ^= a; d = rotl32(d, 16);
    c += d; b ^= c; b = rotl32(b, 12);
    a += b; d ^= a; d = rotl32(d, 8);
    c += d; b ^= c; b = rotl32(b, 7);
}

void chacha20Block(
    const uint8_t key[32],
    uint32_t counter,
    const uint8_t nonce[12],
    uint8_t out[64]
) noexcept {
    uint32_t state[16];
    state[0] = 0x61707865u;
    state[1] = 0x3320646eu;
    state[2] = 0x79622d32u;
    state[3] = 0x6b206574u;
    for (int i = 0; i < 8; ++i) {
        state[4 + i] = load32Le(key + i * 4);
    }
    state[12] = counter;
    state[13] = load32Le(nonce + 0);
    state[14] = load32Le(nonce + 4);
    state[15] = load32Le(nonce + 8);

    uint32_t x[16];
    std::memcpy(x, state, sizeof(x));

    for (int i = 0; i < 10; ++i) {
        quarterRound(x[0], x[4], x[8], x[12]);
        quarterRound(x[1], x[5], x[9], x[13]);
        quarterRound(x[2], x[6], x[10], x[14]);
        quarterRound(x[3], x[7], x[11], x[15]);
        quarterRound(x[0], x[5], x[10], x[15]);
        quarterRound(x[1], x[6], x[11], x[12]);
        quarterRound(x[2], x[7], x[8], x[13]);
        quarterRound(x[3], x[4], x[9], x[14]);
    }

    for (int i = 0; i < 16; ++i) {
        store32Le(out + i * 4, x[i] + state[i]);
    }
}

void chacha20Xor(
    const uint8_t key[32],
    uint32_t initialCounter,
    const uint8_t nonce[12],
    const uint8_t* in,
    size_t len,
    uint8_t* out
) noexcept {
    uint8_t block[64];
    uint32_t counter = initialCounter;
    size_t offset = 0;
    while (offset < len) {
        chacha20Block(key, counter++, nonce, block);
        const size_t chunk = (len - offset) < 64 ? (len - offset) : 64;
        for (size_t i = 0; i < chunk; ++i) {
            out[offset + i] = in[offset + i] ^ block[i];
        }
        offset += chunk;
    }
    std::memset(block, 0, sizeof(block));
}

// Poly1305 (Donna 26-bit limb implementation, RFC 8439 compliant)
struct Poly1305State {
    uint32_t r[5]{};
    uint32_t h[5]{};
    uint32_t pad[4]{};
    uint8_t buf[16]{};
    size_t leftover{0};
};

void poly1305Init(Poly1305State& st, const uint8_t key[32]) noexcept {
    st.r[0] = (load32Le(key + 0)) & 0x03ffffffu;
    st.r[1] = (load32Le(key + 3) >> 2) & 0x03ffff03u;
    st.r[2] = (load32Le(key + 6) >> 4) & 0x03ffc0ffu;
    st.r[3] = (load32Le(key + 9) >> 6) & 0x03f03fffu;
    st.r[4] = (load32Le(key + 12) >> 8) & 0x000fffffu;

    st.h[0] = st.h[1] = st.h[2] = st.h[3] = st.h[4] = 0;
    st.pad[0] = load32Le(key + 16);
    st.pad[1] = load32Le(key + 20);
    st.pad[2] = load32Le(key + 24);
    st.pad[3] = load32Le(key + 28);
    st.leftover = 0;
}

void poly1305Blocks(Poly1305State& st, const uint8_t* m, size_t bytes, bool isFinal) noexcept {
    const uint32_t hibit = isFinal ? 0u : (1u << 24);
    const uint32_t r0 = st.r[0], r1 = st.r[1], r2 = st.r[2], r3 = st.r[3], r4 = st.r[4];
    const uint32_t s1 = r1 * 5u, s2 = r2 * 5u, s3 = r3 * 5u, s4 = r4 * 5u;
    uint32_t h0 = st.h[0], h1 = st.h[1], h2 = st.h[2], h3 = st.h[3], h4 = st.h[4];

    while (bytes >= 16) {
        h0 += (load32Le(m + 0)) & 0x03ffffffu;
        h1 += (load32Le(m + 3) >> 2) & 0x03ffffffu;
        h2 += (load32Le(m + 6) >> 4) & 0x03ffffffu;
        h3 += (load32Le(m + 9) >> 6) & 0x03ffffffu;
        h4 += (load32Le(m + 12) >> 8) | hibit;

        const uint64_t d0 = static_cast<uint64_t>(h0) * r0 + static_cast<uint64_t>(h1) * s4 +
                            static_cast<uint64_t>(h2) * s3 + static_cast<uint64_t>(h3) * s2 +
                            static_cast<uint64_t>(h4) * s1;
        uint64_t d1 = static_cast<uint64_t>(h0) * r1 + static_cast<uint64_t>(h1) * r0 +
                      static_cast<uint64_t>(h2) * s4 + static_cast<uint64_t>(h3) * s3 +
                      static_cast<uint64_t>(h4) * s2;
        uint64_t d2 = static_cast<uint64_t>(h0) * r2 + static_cast<uint64_t>(h1) * r1 +
                      static_cast<uint64_t>(h2) * r0 + static_cast<uint64_t>(h3) * s4 +
                      static_cast<uint64_t>(h4) * s3;
        uint64_t d3 = static_cast<uint64_t>(h0) * r3 + static_cast<uint64_t>(h1) * r2 +
                      static_cast<uint64_t>(h2) * r1 + static_cast<uint64_t>(h3) * r0 +
                      static_cast<uint64_t>(h4) * s4;
        uint64_t d4 = static_cast<uint64_t>(h0) * r4 + static_cast<uint64_t>(h1) * r3 +
                      static_cast<uint64_t>(h2) * r2 + static_cast<uint64_t>(h3) * r1 +
                      static_cast<uint64_t>(h4) * r0;

        uint32_t c = static_cast<uint32_t>(d0 >> 26); h0 = static_cast<uint32_t>(d0) & 0x03ffffffu;
        d1 += c; c = static_cast<uint32_t>(d1 >> 26); h1 = static_cast<uint32_t>(d1) & 0x03ffffffu;
        d2 += c; c = static_cast<uint32_t>(d2 >> 26); h2 = static_cast<uint32_t>(d2) & 0x03ffffffu;
        d3 += c; c = static_cast<uint32_t>(d3 >> 26); h3 = static_cast<uint32_t>(d3) & 0x03ffffffu;
        d4 += c; c = static_cast<uint32_t>(d4 >> 26); h4 = static_cast<uint32_t>(d4) & 0x03ffffffu;
        h0 += c * 5u; c = h0 >> 26; h0 &= 0x03ffffffu;
        h1 += c;

        m += 16;
        bytes -= 16;
    }

    st.h[0] = h0; st.h[1] = h1; st.h[2] = h2; st.h[3] = h3; st.h[4] = h4;
}

void poly1305Update(Poly1305State& st, const uint8_t* m, size_t bytes) noexcept {
    if (st.leftover > 0) {
        size_t want = 16 - st.leftover;
        if (want > bytes) want = bytes;
        std::memcpy(st.buf + st.leftover, m, want);
        bytes -= want;
        m += want;
        st.leftover += want;
        if (st.leftover < 16) return;
        poly1305Blocks(st, st.buf, 16, false);
        st.leftover = 0;
    }
    if (bytes >= 16) {
        const size_t full = bytes & ~static_cast<size_t>(15);
        poly1305Blocks(st, m, full, false);
        m += full;
        bytes -= full;
    }
    if (bytes > 0) {
        std::memcpy(st.buf, m, bytes);
        st.leftover = bytes;
    }
}

void poly1305Pad16(Poly1305State& st, size_t len) noexcept {
    static const uint8_t kZeros[16] = {0};
    const size_t rem = len & 15u;
    if (rem != 0) {
        poly1305Update(st, kZeros, 16 - rem);
    }
}

void poly1305Finish(Poly1305State& st, uint8_t mac[16]) noexcept {
    if (st.leftover > 0) {
        st.buf[st.leftover] = 1;
        for (size_t i = st.leftover + 1; i < 16; ++i) {
            st.buf[i] = 0;
        }
        poly1305Blocks(st, st.buf, 16, true);
    }

    uint32_t h0 = st.h[0], h1 = st.h[1], h2 = st.h[2], h3 = st.h[3], h4 = st.h[4];
    uint32_t c = h1 >> 26; h1 &= 0x03ffffffu;
    h2 += c; c = h2 >> 26; h2 &= 0x03ffffffu;
    h3 += c; c = h3 >> 26; h3 &= 0x03ffffffu;
    h4 += c; c = h4 >> 26; h4 &= 0x03ffffffu;
    h0 += c * 5u; c = h0 >> 26; h0 &= 0x03ffffffu;
    h1 += c;

    uint32_t g0 = h0 + 5u; c = g0 >> 26; g0 &= 0x03ffffffu;
    uint32_t g1 = h1 + c;  c = g1 >> 26; g1 &= 0x03ffffffu;
    uint32_t g2 = h2 + c;  c = g2 >> 26; g2 &= 0x03ffffffu;
    uint32_t g3 = h3 + c;  c = g3 >> 26; g3 &= 0x03ffffffu;
    uint32_t g4 = h4 + c - (1u << 26);

    uint32_t mask = (g4 >> 31) - 1u;
    g0 &= mask; g1 &= mask; g2 &= mask; g3 &= mask; g4 &= mask;
    mask = ~mask;
    h0 = (h0 & mask) | g0;
    h1 = (h1 & mask) | g1;
    h2 = (h2 & mask) | g2;
    h3 = (h3 & mask) | g3;
    h4 = (h4 & mask) | g4;

    h0 = (h0) | (h1 << 26);
    h1 = (h1 >> 6) | (h2 << 20);
    h2 = (h2 >> 12) | (h3 << 14);
    h3 = (h3 >> 18) | (h4 << 8);

    uint64_t f = static_cast<uint64_t>(h0) + st.pad[0]; h0 = static_cast<uint32_t>(f);
    f = static_cast<uint64_t>(h1) + st.pad[1] + (f >> 32); h1 = static_cast<uint32_t>(f);
    f = static_cast<uint64_t>(h2) + st.pad[2] + (f >> 32); h2 = static_cast<uint32_t>(f);
    f = static_cast<uint64_t>(h3) + st.pad[3] + (f >> 32); h3 = static_cast<uint32_t>(f);

    store32Le(mac + 0, h0);
    store32Le(mac + 4, h1);
    store32Le(mac + 8, h2);
    store32Le(mac + 12, h3);
    std::memset(&st, 0, sizeof(st));
}

void computeTag(
    const uint8_t key[32],
    const uint8_t nonce[12],
    const uint8_t* aad,
    size_t aadLen,
    const uint8_t* ciphertext,
    size_t ciphertextLen,
    uint8_t outTag[16]
) noexcept {
    uint8_t polyKeyBlock[64];
    chacha20Block(key, 0u, nonce, polyKeyBlock);

    Poly1305State st;
    poly1305Init(st, polyKeyBlock);
    std::memset(polyKeyBlock, 0, sizeof(polyKeyBlock));

    if (aadLen > 0 && aad != nullptr) {
        poly1305Update(st, aad, aadLen);
        poly1305Pad16(st, aadLen);
    }
    if (ciphertextLen > 0 && ciphertext != nullptr) {
        poly1305Update(st, ciphertext, ciphertextLen);
        poly1305Pad16(st, ciphertextLen);
    }

    uint8_t lens[16];
    store64Le(lens + 0, static_cast<uint64_t>(aadLen));
    store64Le(lens + 8, static_cast<uint64_t>(ciphertextLen));
    poly1305Update(st, lens, 16);
    poly1305Finish(st, outTag);
}

bool constantTimeEq16(const uint8_t a[16], const uint8_t b[16]) noexcept {
    uint8_t diff = 0;
    for (int i = 0; i < 16; ++i) {
        diff |= static_cast<uint8_t>(a[i] ^ b[i]);
    }
    return diff == 0;
}

} // namespace

size_t chacha20Poly1305Encrypt(
    const uint8_t key[kAeadKeyBytes],
    const uint8_t nonce[kAeadNonceBytes],
    const uint8_t* aad,
    size_t aadLen,
    const uint8_t* plaintext,
    size_t plaintextLen,
    uint8_t* outCiphertextAndTag
) noexcept {
    if (plaintextLen > 0) {
        chacha20Xor(key, 1u, nonce, plaintext, plaintextLen, outCiphertextAndTag);
    }
    computeTag(key, nonce, aad, aadLen, outCiphertextAndTag, plaintextLen, outCiphertextAndTag + plaintextLen);
    return plaintextLen + kAeadTagBytes;
}

bool chacha20Poly1305Decrypt(
    const uint8_t key[kAeadKeyBytes],
    const uint8_t nonce[kAeadNonceBytes],
    const uint8_t* aad,
    size_t aadLen,
    const uint8_t* ciphertextAndTag,
    size_t ciphertextAndTagLen,
    uint8_t* outPlaintext,
    size_t* outPlaintextLen
) noexcept {
    if (ciphertextAndTagLen < kAeadTagBytes) {
        return false;
    }
    const size_t ctLen = ciphertextAndTagLen - kAeadTagBytes;
    uint8_t expectedTag[kAeadTagBytes];
    computeTag(key, nonce, aad, aadLen, ciphertextAndTag, ctLen, expectedTag);
    if (!constantTimeEq16(expectedTag, ciphertextAndTag + ctLen)) {
        return false;
    }
    if (ctLen > 0) {
        chacha20Xor(key, 1u, nonce, ciphertextAndTag, ctLen, outPlaintext);
    }
    if (outPlaintextLen != nullptr) {
        *outPlaintextLen = ctLen;
    }
    return true;
}

} // namespace whisperline
