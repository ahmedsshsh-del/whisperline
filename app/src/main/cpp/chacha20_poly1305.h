#pragma once

#include <cstddef>
#include <cstdint>

namespace whisperline {

constexpr size_t kAeadKeyBytes = 32;
constexpr size_t kAeadNonceBytes = 12;
constexpr size_t kAeadTagBytes = 16;

/**
 * RFC 8439 ChaCha20-Poly1305 AEAD encryption.
 * Zero heap allocations. [outCiphertextAndTag] must hold at least [plaintextLen + 16] bytes.
 * Returns total output bytes (plaintextLen + 16).
 */
size_t chacha20Poly1305Encrypt(
    const uint8_t key[kAeadKeyBytes],
    const uint8_t nonce[kAeadNonceBytes],
    const uint8_t* aad,
    size_t aadLen,
    const uint8_t* plaintext,
    size_t plaintextLen,
    uint8_t* outCiphertextAndTag
) noexcept;

/**
 * RFC 8439 ChaCha20-Poly1305 AEAD decryption with constant-time tag verification.
 * Zero heap allocations. [ciphertextAndTagLen] must be >= 16.
 * [outPlaintext] must hold at least [ciphertextAndTagLen - 16] bytes.
 * Returns true if authentication succeeds (and writes plaintextLen to *outPlaintextLen), false otherwise.
 */
bool chacha20Poly1305Decrypt(
    const uint8_t key[kAeadKeyBytes],
    const uint8_t nonce[kAeadNonceBytes],
    const uint8_t* aad,
    size_t aadLen,
    const uint8_t* ciphertextAndTag,
    size_t ciphertextAndTagLen,
    uint8_t* outPlaintext,
    size_t* outPlaintextLen
) noexcept;

} // namespace whisperline
