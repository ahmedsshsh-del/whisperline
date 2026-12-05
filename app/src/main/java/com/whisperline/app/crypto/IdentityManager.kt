package com.whisperline.app.crypto

import android.content.Context
import android.content.SharedPreferences
import android.os.Build
import android.util.Base64
import android.util.Log
import androidx.security.crypto.EncryptedSharedPreferences
import androidx.security.crypto.MasterKey
import org.bouncycastle.crypto.params.Ed25519PrivateKeyParameters
import org.bouncycastle.crypto.params.X25519PrivateKeyParameters
import java.io.File
import java.math.BigInteger
import java.security.SecureRandom

/**
 * Manages the local device's long-term cryptographic identity and the single paired peer
 * using AndroidX [EncryptedSharedPreferences].
 *
 * Enforces WhisperLine's 2-users-only model by persisting at most one [PairedPeer].
 */
class IdentityManager(context: Context) {

    private val prefs: SharedPreferences

    init {
        val appContext = context.applicationContext
        prefs = try {
            createEncryptedPrefs(appContext)
        } catch (e: Exception) {
            Log.w(TAG, "EncryptedSharedPreferences corrupted; deleting and recreating", e)
            deleteCorruptedPrefs(appContext)
            createEncryptedPrefs(appContext)
        }

        ensureIdentityKeysInitialized()
    }

    private fun createEncryptedPrefs(appContext: Context): SharedPreferences {
        val masterKey = MasterKey.Builder(appContext)
            .setKeyScheme(MasterKey.KeyScheme.AES256_GCM)
            .build()

        return EncryptedSharedPreferences.create(
            appContext,
            PREFS_FILE_NAME,
            masterKey,
            EncryptedSharedPreferences.PrefKeyEncryptionScheme.AES256_SIV,
            EncryptedSharedPreferences.PrefValueEncryptionScheme.AES256_GCM
        )
    }

    private fun deleteCorruptedPrefs(appContext: Context) {
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                appContext.deleteSharedPreferences(PREFS_FILE_NAME)
            } else {
                appContext.getSharedPreferences(PREFS_FILE_NAME, Context.MODE_PRIVATE)
                    .edit()
                    .clear()
                    .commit()
            }
        } catch (_: Exception) {
        }
        try {
            val prefsFile = File(appContext.applicationInfo.dataDir, "shared_prefs/$PREFS_FILE_NAME.xml")
            if (prefsFile.exists()) {
                prefsFile.delete()
            }
        } catch (_: Exception) {
        }
    }

    /**
     * Human-readable label for this device, defaulting to [Build.MODEL].
     */
    var deviceLabel: String
        get() = prefs.getString(KEY_DEVICE_LABEL, null)?.takeIf { it.isNotBlank() } ?: Build.MODEL
        set(value) {
            prefs.edit().putString(KEY_DEVICE_LABEL, value.trim().take(32)).apply()
        }

    /**
     * Returns this device's 32-byte Ed25519 public key.
     */
    fun getMyEd25519PublicKey(): ByteArray = getRequiredBytes(KEY_ED25519_PUB)

    /**
     * Returns this device's 32-byte static X25519 public key.
     */
    fun getMyX25519PublicKey(): ByteArray = getRequiredBytes(KEY_X25519_PUB)

    /**
     * Encodes this device's public identity keys and [deviceLabel] into a `WL1:` QR payload.
     */
    fun getMyQrPayload(): String {
        return PairingPayload.encode(
            ed25519Pub = getMyEd25519PublicKey(),
            x25519Pub = getMyX25519PublicKey(),
            label = deviceLabel
        )
    }

    /**
     * Persists the single paired peer, replacing any previously paired peer.
     */
    fun savePairedPeer(peer: PairedPeer) {
        require(peer.ed25519Pub.size == KEY_SIZE) { "Invalid peer Ed25519 public key length" }
        require(peer.x25519Pub.size == KEY_SIZE) { "Invalid peer X25519 public key length" }

        prefs.edit()
            .putString(KEY_PEER_ED25519_PUB, encodeB64(peer.ed25519Pub))
            .putString(KEY_PEER_X25519_PUB, encodeB64(peer.x25519Pub))
            .putString(KEY_PEER_LABEL, peer.label)
            .putLong(KEY_PEER_PAIRED_AT, peer.pairedAt)
            .apply()
    }

    /**
     * Returns the currently paired peer, or `null` if no peer is paired.
     */
    fun getPairedPeer(): PairedPeer? {
        val edStr = prefs.getString(KEY_PEER_ED25519_PUB, null) ?: return null
        val xStr = prefs.getString(KEY_PEER_X25519_PUB, null) ?: return null
        val label = prefs.getString(KEY_PEER_LABEL, null) ?: "WhisperLine Peer"
        val pairedAt = prefs.getLong(KEY_PEER_PAIRED_AT, 0L)

        val edPub = decodeB64(edStr) ?: return null
        val xPub = decodeB64(xStr) ?: return null
        if (edPub.size != KEY_SIZE || xPub.size != KEY_SIZE) return null

        return PairedPeer(
            ed25519Pub = edPub,
            x25519Pub = xPub,
            label = label,
            pairedAt = pairedAt
        )
    }

    /**
     * Updates the stored paired peer's label (trimmed, max 32 chars, non-blank)
     * and returns the updated [PairedPeer], or `null` if no peer is paired or [newLabel] is blank.
     */
    fun updatePeerLabel(newLabel: String): PairedPeer? {
        val cleaned = newLabel.trim().take(32)
        if (cleaned.isEmpty()) return null
        val current = getPairedPeer() ?: return null
        val updated = current.copy(label = cleaned)
        prefs.edit().putString(KEY_PEER_LABEL, cleaned).apply()
        return updated
    }

    /**
     * Removes the currently paired peer.
     */
    fun clearPairedPeer() {
        prefs.edit()
            .remove(KEY_PEER_ED25519_PUB)
            .remove(KEY_PEER_X25519_PUB)
            .remove(KEY_PEER_LABEL)
            .remove(KEY_PEER_PAIRED_AT)
            .apply()
    }

    /**
     * Returns the configured optional UDP relay server address (`host:port`), or `null` if unset.
     */
    fun getRelayAddress(): String? =
        prefs.getString(KEY_RELAY_ADDRESS, null)?.trim()?.takeIf { it.isNotEmpty() }

    /**
     * Persists or clears the optional UDP relay server address (`host:port`).
     */
    fun setRelayAddress(address: String?) {
        val cleaned = address?.trim()?.takeIf { it.isNotEmpty() }
        prefs.edit().apply {
            if (cleaned == null) remove(KEY_RELAY_ADDRESS) else putString(KEY_RELAY_ADDRESS, cleaned)
        }.apply()
    }

    /**
     * Derives a 32-byte shared pairing secret from the static X25519 ECDH secret and
     * deterministically sorted Ed25519 public keys via HKDF-SHA256.
     */
    fun derivePairingSecret(peer: PairedPeer): ByteArray {
        val myX25519Priv = X25519PrivateKeyParameters(getRequiredBytes(KEY_X25519_PRIV), 0)
        val staticShared = CallCrypto.computeSharedSecret(myX25519Priv, peer.x25519Pub)

        val myEdPub = getMyEd25519PublicKey()
        val (firstEd, secondEd) = sortPair(myEdPub, peer.ed25519Pub)
        val salt = ByteArray(firstEd.size + secondEd.size).apply {
            System.arraycopy(firstEd, 0, this, 0, firstEd.size)
            System.arraycopy(secondEd, 0, this, firstEd.size, secondEd.size)
        }

        return CallCrypto.hkdfSha256(
            ikm = staticShared,
            salt = salt,
            info = PAIRING_INFO,
            length = KEY_SIZE
        )
    }

    /**
     * Computes a 12-digit formatted safety number (e.g., `"1234 5678 9012"`) from the SHA-256
     * digest of both peers' deterministically sorted public keys.
     */
    fun getSafetyNumber(peer: PairedPeer): String {
        val myComposite = getMyEd25519PublicKey() + getMyX25519PublicKey()
        val peerComposite = peer.ed25519Pub + peer.x25519Pub
        val (first, second) = sortPair(myComposite, peerComposite)

        val digest = CallCrypto.sha256(first + second)
        val digits = BigInteger(1, digest)
            .mod(TEN_POW_12)
            .toString()
            .padStart(12, '0')

        return "${digits.substring(0, 4)} ${digits.substring(4, 8)} ${digits.substring(8, 12)}"
    }

    /**
     * Signs [message] using this device's long-term Ed25519 private key.
     */
    fun signEd25519(message: ByteArray): ByteArray {
        return CallCrypto.signEd25519(getRequiredBytes(KEY_ED25519_PRIV), message)
    }

    private fun ensureIdentityKeysInitialized() {
        val hasEd = prefs.contains(KEY_ED25519_PRIV) && prefs.contains(KEY_ED25519_PUB)
        val hasX = prefs.contains(KEY_X25519_PRIV) && prefs.contains(KEY_X25519_PUB)
        if (hasEd && hasX) return

        val random = SecureRandom()
        val editor = prefs.edit()

        if (!hasEd) {
            val edPriv = Ed25519PrivateKeyParameters(random)
            val edPub = edPriv.generatePublicKey()
            editor.putString(KEY_ED25519_PRIV, encodeB64(edPriv.encoded))
            editor.putString(KEY_ED25519_PUB, encodeB64(edPub.encoded))
        }

        if (!hasX) {
            val xPriv = X25519PrivateKeyParameters(random)
            val xPub = xPriv.generatePublicKey()
            editor.putString(KEY_X25519_PRIV, encodeB64(xPriv.encoded))
            editor.putString(KEY_X25519_PUB, encodeB64(xPub.encoded))
        }

        if (!prefs.contains(KEY_DEVICE_LABEL)) {
            editor.putString(KEY_DEVICE_LABEL, Build.MODEL)
        }

        editor.apply()
    }

    private fun getRequiredBytes(key: String): ByteArray {
        val encoded = prefs.getString(key, null)
            ?: throw IllegalStateException("Missing identity key: $key")
        return decodeB64(encoded)
            ?: throw IllegalStateException("Corrupted identity key: $key")
    }

    private fun encodeB64(bytes: ByteArray): String =
        Base64.encodeToString(bytes, Base64.NO_WRAP)

    private fun decodeB64(value: String): ByteArray? =
        try {
            Base64.decode(value, Base64.NO_WRAP)
        } catch (_: IllegalArgumentException) {
            null
        }

    private fun sortPair(a: ByteArray, b: ByteArray): Pair<ByteArray, ByteArray> {
        return if (compareUnsigned(a, b) <= 0) a to b else b to a
    }

    private fun compareUnsigned(a: ByteArray, b: ByteArray): Int {
        val minLen = minOf(a.size, b.size)
        for (i in 0 until minLen) {
            val cmp = (a[i].toInt() and 0xFF) - (b[i].toInt() and 0xFF)
            if (cmp != 0) return cmp
        }
        return a.size - b.size
    }

    companion object {
        private const val TAG = "IdentityManager"
        private const val PREFS_FILE_NAME = "whisperline_identity"
        private const val KEY_SIZE = 32

        private const val KEY_ED25519_PRIV = "ed25519_priv"
        private const val KEY_ED25519_PUB = "ed25519_pub"
        private const val KEY_X25519_PRIV = "x25519_priv"
        private const val KEY_X25519_PUB = "x25519_pub"
        private const val KEY_DEVICE_LABEL = "device_label"

        private const val KEY_PEER_ED25519_PUB = "peer_ed25519_pub"
        private const val KEY_PEER_X25519_PUB = "peer_x25519_pub"
        private const val KEY_PEER_LABEL = "peer_label"
        private const val KEY_PEER_PAIRED_AT = "peer_paired_at"
        private const val KEY_RELAY_ADDRESS = "relay_address"

        private val PAIRING_INFO = "whisperline-pairing-v1".toByteArray(Charsets.UTF_8)
        private val TEN_POW_12 = BigInteger.TEN.pow(12)
    }
}
