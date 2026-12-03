package com.whisperline.app.crypto

import org.bouncycastle.crypto.InvalidCipherTextException
import org.bouncycastle.crypto.digests.SHA256Digest
import org.bouncycastle.crypto.generators.HKDFBytesGenerator
import org.bouncycastle.crypto.modes.ChaCha20Poly1305
import org.bouncycastle.crypto.params.AEADParameters
import org.bouncycastle.crypto.params.Ed25519PrivateKeyParameters
import org.bouncycastle.crypto.params.Ed25519PublicKeyParameters
import org.bouncycastle.crypto.params.HKDFParameters
import org.bouncycastle.crypto.params.KeyParameter
import org.bouncycastle.crypto.params.X25519PrivateKeyParameters
import org.bouncycastle.crypto.params.X25519PublicKeyParameters
import org.bouncycastle.crypto.signers.Ed25519Signer
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.MessageDigest
import java.security.SecureRandom

/**
 * Derived per-call symmetric keys and session identifier.
 *
 * @property txKey 32-byte ChaCha20-Poly1305 key for outgoing packets.
 * @property rxKey 32-byte ChaCha20-Poly1305 key for incoming packets.
 * @property sessionId 8-byte unique call session identifier.
 */
data class SessionKeys(
    val txKey: ByteArray,
    val rxKey: ByteArray,
    val sessionId: ByteArray
) {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (javaClass != other?.javaClass) return false

        other as SessionKeys

        if (!txKey.contentEquals(other.txKey)) return false
        if (!rxKey.contentEquals(other.rxKey)) return false
        if (!sessionId.contentEquals(other.sessionId)) return false

        return true
    }

    override fun hashCode(): Int {
        var result = txKey.contentHashCode()
        result = 31 * result + rxKey.contentHashCode()
        result = 31 * result + sessionId.contentHashCode()
        return result
    }
}

/**
 * Cryptographic primitives for WhisperLine signaling, DHT record signing, and call media encryption.
 */
object CallCrypto {
    private const val KEY_SIZE = 32
    private const val NONCE_SIZE = 12
    private const val TAG_BITS = 128
    private const val TAG_BYTES = 16
    private const val SESSION_ID_SIZE = 8
    private const val ED25519_SIG_SIZE = 64

    private val SESSION_INFO = "whisperline-session-v1".toByteArray(Charsets.UTF_8)
    private val secureRandom = SecureRandom()

    /**
     * Encrypts [plaintext] using ChaCha20-Poly1305 AEAD with a 32-byte [key32], 12-byte [nonce12],
     * and optional associated data [aad]. Returns ciphertext with appended 16-byte Poly1305 tag.
     */
    fun aeadEncrypt(
        key32: ByteArray,
        nonce12: ByteArray,
        plaintext: ByteArray,
        aad: ByteArray = ByteArray(0)
    ): ByteArray {
        require(key32.size == KEY_SIZE) { "Expected 32-byte key, got ${key32.size}" }
        require(nonce12.size == NONCE_SIZE) { "Expected 12-byte nonce, got ${nonce12.size}" }

        val cipher = ChaCha20Poly1305()
        cipher.init(true, AEADParameters(KeyParameter(key32), TAG_BITS, nonce12, aad))

        val output = ByteArray(cipher.getOutputSize(plaintext.size))
        val processed = cipher.processBytes(plaintext, 0, plaintext.size, output, 0)
        val finalLen = cipher.doFinal(output, processed)
        val total = processed + finalLen
        return if (total == output.size) output else output.copyOf(total)
    }

    /**
     * Decrypts [ciphertext] (including 16-byte Poly1305 tag) using ChaCha20-Poly1305 AEAD.
     * Returns `null` if authentication fails or the input is malformed.
     */
    fun aeadDecrypt(
        key32: ByteArray,
        nonce12: ByteArray,
        ciphertext: ByteArray,
        aad: ByteArray = ByteArray(0)
    ): ByteArray? {
        require(key32.size == KEY_SIZE) { "Expected 32-byte key, got ${key32.size}" }
        require(nonce12.size == NONCE_SIZE) { "Expected 12-byte nonce, got ${nonce12.size}" }
        if (ciphertext.size < TAG_BYTES) return null

        return try {
            val cipher = ChaCha20Poly1305()
            cipher.init(false, AEADParameters(KeyParameter(key32), TAG_BITS, nonce12, aad))

            val output = ByteArray(cipher.getOutputSize(ciphertext.size))
            val processed = cipher.processBytes(ciphertext, 0, ciphertext.size, output, 0)
            val finalLen = cipher.doFinal(output, processed)
            val total = processed + finalLen
            if (total == output.size) output else output.copyOf(total)
        } catch (_: InvalidCipherTextException) {
            null
        }
    }

    /**
     * Derives [length] bytes using HKDF-SHA256 from [ikm], [salt], and [info].
     */
    fun hkdfSha256(
        ikm: ByteArray,
        salt: ByteArray,
        info: ByteArray,
        length: Int
    ): ByteArray {
        require(length > 0) { "HKDF output length must be positive" }
        val hkdf = HKDFBytesGenerator(SHA256Digest())
        hkdf.init(HKDFParameters(ikm, salt, info))
        val okm = ByteArray(length)
        hkdf.generateBytes(okm, 0, length)
        return okm
    }

    /**
     * Generates an ephemeral X25519 key pair, returning the private key parameters and 32-byte public key.
     */
    fun generateEphemeralKeyPair(): Pair<X25519PrivateKeyParameters, ByteArray> {
        val priv = X25519PrivateKeyParameters(secureRandom)
        val pubBytes = priv.generatePublicKey().encoded
        return priv to pubBytes
    }

    /**
     * Computes a 32-byte X25519 shared secret from [priv] and [peerPubBytes].
     */
    fun computeSharedSecret(priv: X25519PrivateKeyParameters, peerPubBytes: ByteArray): ByteArray {
        require(peerPubBytes.size == KEY_SIZE) {
            "Expected 32-byte X25519 public key, got ${peerPubBytes.size}"
        }
        val peerPub = X25519PublicKeyParameters(peerPubBytes, 0)
        val secret = ByteArray(KEY_SIZE)
        priv.generateSecret(peerPub, secret, 0)
        require(secret.any { it != 0.toByte() }) {
            "Invalid X25519 shared secret (all-zero output)"
        }
        return secret
    }

    /**
     * Derives distinct 32-byte `c2s` and `s2c` keys and an 8-byte `sessionId` from [ephemeralShared]
     * and [pairingSecret], assigning `txKey`/`rxKey` according to [isInitiator].
     */
    fun deriveSessionKeys(
        ephemeralShared: ByteArray,
        pairingSecret: ByteArray,
        isInitiator: Boolean
    ): SessionKeys {
        val okm = hkdfSha256(
            ikm = ephemeralShared,
            salt = pairingSecret,
            info = SESSION_INFO,
            length = KEY_SIZE * 2 + SESSION_ID_SIZE
        )

        val c2sKey = okm.copyOfRange(0, KEY_SIZE)
        val s2cKey = okm.copyOfRange(KEY_SIZE, KEY_SIZE * 2)
        val sessionId = okm.copyOfRange(KEY_SIZE * 2, KEY_SIZE * 2 + SESSION_ID_SIZE)

        return if (isInitiator) {
            SessionKeys(txKey = c2sKey, rxKey = s2cKey, sessionId = sessionId)
        } else {
            SessionKeys(txKey = s2cKey, rxKey = c2sKey, sessionId = sessionId)
        }
    }

    /**
     * Builds a 12-byte ChaCha20-Poly1305 nonce: `[directionByte, 0, 0, 0, seq (8 bytes big-endian)]`.
     */
    fun buildNonce(directionByte: Byte, seq: Long): ByteArray {
        val buffer = ByteBuffer.allocate(NONCE_SIZE).order(ByteOrder.BIG_ENDIAN)
        buffer.put(directionByte)
        buffer.put(0)
        buffer.put(0)
        buffer.put(0)
        buffer.putLong(seq)
        return buffer.array()
    }

    /**
     * Signs [message] using a 32-byte Ed25519 private key [privKeyBytes].
     */
    fun signEd25519(privKeyBytes: ByteArray, message: ByteArray): ByteArray {
        require(privKeyBytes.size == KEY_SIZE) {
            "Expected 32-byte Ed25519 private key, got ${privKeyBytes.size}"
        }
        val priv = Ed25519PrivateKeyParameters(privKeyBytes, 0)
        val signer = Ed25519Signer()
        signer.init(true, priv)
        signer.update(message, 0, message.size)
        return signer.generateSignature()
    }

    /**
     * Verifies a 64-byte Ed25519 [signature] over [message] using [pubKeyBytes].
     */
    fun verifyEd25519(pubKeyBytes: ByteArray, message: ByteArray, signature: ByteArray): Boolean {
        if (pubKeyBytes.size != KEY_SIZE || signature.size != ED25519_SIG_SIZE) return false
        return try {
            val pub = Ed25519PublicKeyParameters(pubKeyBytes, 0)
            val verifier = Ed25519Signer()
            verifier.init(false, pub)
            verifier.update(message, 0, message.size)
            verifier.verifySignature(signature)
        } catch (_: RuntimeException) {
            false
        }
    }

    /**
     * Computes the 20-byte SHA-1 digest of [data] (used for Mainline DHT BEP-44 target IDs).
     */
    fun sha1(data: ByteArray): ByteArray {
        return MessageDigest.getInstance("SHA-1").digest(data)
    }

    /**
     * Computes the 32-byte SHA-256 digest of [data].
     */
    fun sha256(data: ByteArray): ByteArray {
        return MessageDigest.getInstance("SHA-256").digest(data)
    }
}
