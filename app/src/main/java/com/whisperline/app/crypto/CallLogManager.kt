package com.whisperline.app.crypto

import android.content.Context
import android.content.SharedPreferences
import android.os.Build
import android.util.Log
import androidx.security.crypto.EncryptedSharedPreferences
import androidx.security.crypto.MasterKey
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.Locale

data class CallLogEntry(
    val timestampMs: Long,
    val partnerName: String,
    val durationSec: Long,
    val bytesTx: Long,
    val bytesRx: Long,
    val isOutgoing: Boolean,
    val viaRelay: Boolean
) {
    val totalBytes: Long get() = bytesTx + bytesRx
}

data class CallUsageSummary(
    val totalDurationSec: Long,
    val totalBytes: Long,
    val entries: List<CallLogEntry>
)

object UsageFormatter {
    fun formatDuration(totalSec: Long): String {
        val safe = totalSec.coerceAtLeast(0L)
        val hours = safe / 3600L
        val mins = (safe % 3600L) / 60L
        val secs = safe % 60L
        return when {
            hours > 0L -> String.format(Locale.US, "%dh %02dm %02ds", hours, mins, secs)
            mins > 0L -> String.format(Locale.US, "%dm %02ds", mins, secs)
            else -> "${secs}s"
        }
    }

    fun formatBytes(bytes: Long): String {
        val safe = bytes.coerceAtLeast(0L)
        return when {
            safe < 1024L -> "$safe B"
            safe < 1024L * 1024L -> String.format(Locale.US, "%.1f KB", safe / 1024.0)
            else -> String.format(Locale.US, "%.2f MB", safe / (1024.0 * 1024.0))
        }
    }
}

/**
 * Persists encrypted call duration and data consumption logs using AndroidX [EncryptedSharedPreferences].
 */
class CallLogManager(context: Context) {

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

    @Synchronized
    fun recordCall(entry: CallLogEntry): CallUsageSummary {
        val currentTotalDuration = prefs.getLong(KEY_TOTAL_DURATION_SEC, 0L).coerceAtLeast(0L)
        val currentTotalBytes = prefs.getLong(KEY_TOTAL_BYTES, 0L).coerceAtLeast(0L)
        val newTotalDuration = currentTotalDuration + entry.durationSec.coerceAtLeast(0L)
        val newTotalBytes = currentTotalBytes + entry.totalBytes.coerceAtLeast(0L)

        val updatedEntries = buildList {
            add(entry)
            addAll(readEntries())
        }.take(MAX_ENTRIES)

        val jsonArray = JSONArray()
        for (item in updatedEntries) {
            jsonArray.put(
                JSONObject().apply {
                    put("ts", item.timestampMs)
                    put("partner", item.partnerName)
                    put("dur", item.durationSec)
                    put("tx", item.bytesTx)
                    put("rx", item.bytesRx)
                    put("out", item.isOutgoing)
                    put("relay", item.viaRelay)
                }
            )
        }

        prefs.edit()
            .putLong(KEY_TOTAL_DURATION_SEC, newTotalDuration)
            .putLong(KEY_TOTAL_BYTES, newTotalBytes)
            .putString(KEY_ENTRIES_JSON, jsonArray.toString())
            .apply()

        return CallUsageSummary(
            totalDurationSec = newTotalDuration,
            totalBytes = newTotalBytes,
            entries = updatedEntries
        )
    }

    @Synchronized
    fun getSummary(): CallUsageSummary {
        val totalDuration = prefs.getLong(KEY_TOTAL_DURATION_SEC, 0L).coerceAtLeast(0L)
        val totalBytes = prefs.getLong(KEY_TOTAL_BYTES, 0L).coerceAtLeast(0L)
        return CallUsageSummary(
            totalDurationSec = totalDuration,
            totalBytes = totalBytes,
            entries = readEntries()
        )
    }

    @Synchronized
    fun clearLog(): CallUsageSummary {
        prefs.edit()
            .putLong(KEY_TOTAL_DURATION_SEC, 0L)
            .putLong(KEY_TOTAL_BYTES, 0L)
            .putString(KEY_ENTRIES_JSON, "[]")
            .apply()
        return CallUsageSummary(
            totalDurationSec = 0L,
            totalBytes = 0L,
            entries = emptyList()
        )
    }

    private fun readEntries(): List<CallLogEntry> {
        val raw = prefs.getString(KEY_ENTRIES_JSON, null) ?: return emptyList()
        return try {
            val array = JSONArray(raw)
            buildList(array.length()) {
                for (i in 0 until array.length()) {
                    val obj = array.optJSONObject(i) ?: continue
                    add(
                        CallLogEntry(
                            timestampMs = obj.optLong("ts", 0L),
                            partnerName = obj.optString("partner", "Paired Partner"),
                            durationSec = obj.optLong("dur", 0L).coerceAtLeast(0L),
                            bytesTx = obj.optLong("tx", 0L).coerceAtLeast(0L),
                            bytesRx = obj.optLong("rx", 0L).coerceAtLeast(0L),
                            isOutgoing = obj.optBoolean("out", false),
                            viaRelay = obj.optBoolean("relay", false)
                        )
                    )
                }
            }
        } catch (e: Exception) {
            Log.w(TAG, "Failed to parse call log JSON; returning empty list", e)
            emptyList()
        }
    }

    companion object {
        private const val TAG = "CallLogManager"
        private const val PREFS_FILE_NAME = "whisperline_call_log"
        private const val KEY_TOTAL_DURATION_SEC = "total_duration_sec"
        private const val KEY_TOTAL_BYTES = "total_bytes"
        private const val KEY_ENTRIES_JSON = "call_log_entries_json"
        private const val MAX_ENTRIES = 100
    }
}
