package com.whisperline.app.crypto

import android.util.Base64

/**
 * Represents a paired WhisperLine peer with their long-term identity and static key-agreement keys.
 *
 * @property ed25519Pub 32-byte Ed25519 public key used to verify DHT records and peer identity.
 * @property x25519Pub 32-byte static X25519 public key used to derive the shared pairing secret.
 * @property label Human-readable device label (up to 32 characters when encoded).
 * @property pairedAt Epoch timestamp in milliseconds when the pairing was saved.
 */
data class PairedPeer(
    val ed25519Pub: ByteArray,
    val x25519Pub: ByteArray,
    val label: String,
    val pairedAt: Long = System.currentTimeMillis()
) {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (javaClass != other?.javaClass) return false

        other as PairedPeer

        if (!ed25519Pub.contentEquals(other.ed25519Pub)) return false
        if (!x25519Pub.contentEquals(other.x25519Pub)) return false
        if (label != other.label) return false
        if (pairedAt != other.pairedAt) return false

        return true
    }

    override fun hashCode(): Int {
        var result = ed25519Pub.contentHashCode()
        result = 31 * result + x25519Pub.contentHashCode()
        result = 31 * result + label.hashCode()
        result = 31 * result + pairedAt.hashCode()
        return result
    }
}

/**
 * Encodes and decodes WhisperLine QR pairing payloads (`WL1:<base64url>`).
 */
object PairingPayload {
    private const val PREFIX = "WL1:"
    private const val KEY_SIZE = 32
    private const val MIN_PAYLOAD_BYTES = KEY_SIZE * 2
    private const val MAX_LABEL_CHARS = 32
    private const val BASE64_FLAGS = Base64.URL_SAFE or Base64.NO_WRAP or Base64.NO_PADDING

    /**
     * Encodes the local public keys and device label into a `WL1:` QR payload string.
     */
    fun encode(ed25519Pub: ByteArray, x25519Pub: ByteArray, label: String): String {
        require(ed25519Pub.size == KEY_SIZE) {
            "Expected 32-byte Ed25519 public key, got ${ed25519Pub.size}"
        }
        require(x25519Pub.size == KEY_SIZE) {
            "Expected 32-byte X25519 public key, got ${x25519Pub.size}"
        }

        val labelBytes = label.take(MAX_LABEL_CHARS).toByteArray(Charsets.UTF_8)
        val payload = ByteArray(MIN_PAYLOAD_BYTES + labelBytes.size)
        System.arraycopy(ed25519Pub, 0, payload, 0, KEY_SIZE)
        System.arraycopy(x25519Pub, 0, payload, KEY_SIZE, KEY_SIZE)
        System.arraycopy(labelBytes, 0, payload, MIN_PAYLOAD_BYTES, labelBytes.size)

        return PREFIX + Base64.encodeToString(payload, BASE64_FLAGS)
    }

    /**
     * Decodes a scanned `WL1:` QR payload string into a [PairedPeer], or returns `null` if invalid.
     */
    fun decode(qrText: String): PairedPeer? {
        val trimmed = qrText.trim()
        if (!trimmed.startsWith(PREFIX)) return null

        val encoded = trimmed.substring(PREFIX.length)
        if (encoded.isEmpty()) return null

        val bytes = try {
            Base64.decode(encoded, BASE64_FLAGS)
        } catch (_: IllegalArgumentException) {
            return null
        }

        if (bytes.size < MIN_PAYLOAD_BYTES) return null

        val ed25519Pub = bytes.copyOfRange(0, KEY_SIZE)
        val x25519Pub = bytes.copyOfRange(KEY_SIZE, MIN_PAYLOAD_BYTES)
        val label = String(bytes, MIN_PAYLOAD_BYTES, bytes.size - MIN_PAYLOAD_BYTES, Charsets.UTF_8)
            .ifBlank { "WhisperLine Peer" }

        return PairedPeer(
            ed25519Pub = ed25519Pub,
            x25519Pub = x25519Pub,
            label = label
        )
    }
}
