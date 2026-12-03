package com.whisperline.app.audio

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioManager
import android.media.MediaPlayer
import android.media.RingtoneManager
import android.media.ToneGenerator
import android.os.Build
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import android.util.Log
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/**
 * Plays looping incoming call ringtones (respecting device ringer mode) and
 * subtle outgoing ringback tones during call setup.
 */
class RingtonePlayer(private val context: Context) {

    private val audioManager = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val lock = Any()

    private var mediaPlayer: MediaPlayer? = null
    private var toneGenerator: ToneGenerator? = null
    private var ringbackJob: Job? = null

    private val vibrator: Vibrator? by lazy {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            val vm = context.getSystemService(Context.VIBRATOR_MANAGER_SERVICE) as? VibratorManager
            vm?.defaultVibrator
        } else {
            @Suppress("DEPRECATION")
            context.getSystemService(Context.VIBRATOR_SERVICE) as? Vibrator
        }
    }

    fun startIncomingRingtone() {
        stopAll()

        val mode = audioManager.ringerMode
        if (mode == AudioManager.RINGER_MODE_SILENT) {
            Log.d(TAG, "startIncomingRingtone: ringerMode is SILENT, skipping ringtone")
            return
        }

        if (mode == AudioManager.RINGER_MODE_VIBRATE || mode == AudioManager.RINGER_MODE_NORMAL) {
            startVibration()
        }

        if (mode != AudioManager.RINGER_MODE_NORMAL) {
            return
        }

        val uri = RingtoneManager.getDefaultUri(RingtoneManager.TYPE_RINGTONE)
            ?: RingtoneManager.getDefaultUri(RingtoneManager.TYPE_NOTIFICATION)
            ?: return

        synchronized(lock) {
            try {
                val player = MediaPlayer().apply {
                    setAudioAttributes(
                        AudioAttributes.Builder()
                            .setUsage(AudioAttributes.USAGE_NOTIFICATION_RINGTONE)
                            .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                            .build()
                    )
                    setDataSource(context, uri)
                    isLooping = true
                    prepare()
                    start()
                }
                mediaPlayer = player
                Log.d(TAG, "startIncomingRingtone: playing $uri")
            } catch (e: Exception) {
                Log.w(TAG, "startIncomingRingtone: failed to play ringtone", e)
                mediaPlayer = null
            }
        }
    }

    fun startOutgoingRingback() {
        stopAll()

        ringbackJob = scope.launch {
            var tg: ToneGenerator? = null
            try {
                tg = ToneGenerator(AudioManager.STREAM_VOICE_CALL, 55)
                synchronized(lock) {
                    toneGenerator = tg
                }
                Log.d(TAG, "startOutgoingRingback: started ringback loop")
                while (isActive) {
                    tg.startTone(ToneGenerator.TONE_SUP_RINGTONE, 1500)
                    delay(1500L)
                    try {
                        tg.stopTone()
                    } catch (_: Exception) {
                    }
                    delay(2500L)
                }
            } catch (_: CancellationException) {
                // Normal cancellation when call is answered or ended
            } catch (e: Exception) {
                Log.w(TAG, "startOutgoingRingback: failed to play ringback tone", e)
            } finally {
                synchronized(lock) {
                    try {
                        tg?.stopTone()
                    } catch (_: Exception) {
                    }
                    try {
                        tg?.release()
                    } catch (_: Exception) {
                    }
                    if (toneGenerator === tg) {
                        toneGenerator = null
                    }
                }
            }
        }
    }

    fun stopAll() {
        ringbackJob?.cancel()
        ringbackJob = null

        synchronized(lock) {
            mediaPlayer?.let { player ->
                try {
                    if (player.isPlaying) {
                        player.stop()
                    }
                } catch (_: Exception) {
                }
                try {
                    player.release()
                } catch (_: Exception) {
                }
            }
            mediaPlayer = null

            toneGenerator?.let { tg ->
                try {
                    tg.stopTone()
                } catch (_: Exception) {
                }
                try {
                    tg.release()
                } catch (_: Exception) {
                }
            }
            toneGenerator = null
        }

        try {
            vibrator?.cancel()
        } catch (_: Exception) {
        }
    }

    private fun startVibration() {
        try {
            val vib = vibrator ?: return
            if (!vib.hasVibrator()) return
            val pattern = longArrayOf(0L, 800L, 1000L)
            vib.vibrate(VibrationEffect.createWaveform(pattern, 0))
        } catch (e: Exception) {
            Log.w(TAG, "startVibration: unable to vibrate", e)
        }
    }

    companion object {
        private const val TAG = "RingtonePlayer"
    }
}
