package com.whisperline.app.audio

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.media.MediaPlayer
import android.media.RingtoneManager
import android.media.ToneGenerator
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import android.util.Log
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.util.concurrent.atomic.AtomicLong

/**
 * Plays looping incoming call ringtones (respecting device ringer mode) and
 * subtle outgoing ringback tones during call setup.
 */
class RingtonePlayer(private val context: Context) {

    private val audioManager = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
    private val mainHandler = Handler(Looper.getMainLooper())
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val lock = Any()
    private val ringbackLock = Any()
    private val generation = AtomicLong(0L)

    private var mediaPlayer: MediaPlayer? = null
    private var audioFocusRequest: AudioFocusRequest? = null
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
        val gen = generation.incrementAndGet()
        if (Looper.myLooper() != Looper.getMainLooper()) {
            Log.d(TAG, "startIncomingRingtone: dispatching to Main looper")
            mainHandler.post { startIncomingRingtoneInternal(gen) }
            return
        }
        startIncomingRingtoneInternal(gen)
    }

    private fun startIncomingRingtoneInternal(expectedGen: Long) {
        if (generation.get() != expectedGen) return
        stopPlaybackInternal()
        if (generation.get() != expectedGen) return

        val mode = audioManager.ringerMode
        if (mode == AudioManager.RINGER_MODE_SILENT) {
            Log.d(TAG, "startIncomingRingtone: ringerMode is SILENT, skipping ringtone")
            return
        }

        if (mode == AudioManager.RINGER_MODE_VIBRATE || mode == AudioManager.RINGER_MODE_NORMAL) {
            if (generation.get() != expectedGen) return
            startVibration()
        }

        if (mode != AudioManager.RINGER_MODE_NORMAL) {
            Log.d(TAG, "startIncomingRingtone: ringerMode=$mode (not NORMAL), skipping audio")
            return
        }

        val uri = RingtoneManager.getDefaultUri(RingtoneManager.TYPE_RINGTONE)
            ?: RingtoneManager.getDefaultUri(RingtoneManager.TYPE_NOTIFICATION)
        if (uri == null) {
            Log.w(TAG, "startIncomingRingtone: no default ringtone or notification URI available")
            return
        }

        val ringtoneAttrs = AudioAttributes.Builder()
            .setUsage(AudioAttributes.USAGE_NOTIFICATION_RINGTONE)
            .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
            .build()

        synchronized(lock) {
            if (generation.get() != expectedGen) return
            try {
                val focusReq = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT)
                    .setAudioAttributes(ringtoneAttrs)
                    .setOnAudioFocusChangeListener { change ->
                        Log.d(TAG, "startIncomingRingtone: audio focus changed ($change)")
                    }
                    .build()
                val focusResult = audioManager.requestAudioFocus(focusReq)
                if (focusResult == AudioManager.AUDIOFOCUS_REQUEST_GRANTED) {
                    audioFocusRequest = focusReq
                    Log.d(TAG, "startIncomingRingtone: audio focus granted (AUDIOFOCUS_GAIN_TRANSIENT)")
                } else {
                    Log.w(TAG, "startIncomingRingtone: audio focus not granted (result=$focusResult)")
                }
            } catch (e: Exception) {
                Log.w(TAG, "startIncomingRingtone: failed to request audio focus", e)
            }

            if (generation.get() != expectedGen) {
                abandonIncomingAudioFocusLocked()
                return
            }

            try {
                val player = MediaPlayer().apply {
                    setAudioAttributes(ringtoneAttrs)
                    setDataSource(context, uri)
                    isLooping = true
                    setOnErrorListener { _, what, extra ->
                        Log.w(TAG, "startIncomingRingtone: MediaPlayer error what=$what extra=$extra")
                        false
                    }
                    prepare()
                }
                if (generation.get() != expectedGen) {
                    try {
                        player.release()
                    } catch (_: Exception) {
                    }
                    abandonIncomingAudioFocusLocked()
                    return
                }
                player.start()
                mediaPlayer = player
                Log.d(TAG, "startIncomingRingtone: playing $uri")
            } catch (e: Exception) {
                Log.w(TAG, "startIncomingRingtone: failed to play ringtone", e)
                mediaPlayer = null
                abandonIncomingAudioFocusLocked()
            }
        }
    }

    fun startOutgoingRingback() {
        val gen = generation.incrementAndGet()
        mainHandler.removeCallbacksAndMessages(null)
        stopPlaybackInternal()
        if (generation.get() != gen) return

        ringbackJob = scope.launch {
            var tg: ToneGenerator? = null
            try {
                val created = synchronized(ringbackLock) {
                    if (!isActive || generation.get() != gen) return@synchronized null
                    ToneGenerator(AudioManager.STREAM_VOICE_CALL, 55).also {
                        toneGenerator = it
                    }
                } ?: return@launch
                tg = created
                Log.d(TAG, "startOutgoingRingback: started ringback loop")
                while (isActive && generation.get() == gen) {
                    synchronized(ringbackLock) {
                        if (!isActive || generation.get() != gen || toneGenerator !== created) return@synchronized
                        created.startTone(ToneGenerator.TONE_SUP_RINGTONE, 1500)
                    }
                    delay(1500L)
                    synchronized(ringbackLock) {
                        if (toneGenerator === created) {
                            try {
                                created.stopTone()
                            } catch (_: Exception) {
                            }
                        }
                    }
                    if (generation.get() != gen) break
                    delay(2500L)
                }
            } catch (_: CancellationException) {
                // Normal cancellation when call is answered or ended
            } catch (e: Exception) {
                Log.w(TAG, "startOutgoingRingback: failed to play ringback tone", e)
            } finally {
                synchronized(ringbackLock) {
                    if (tg != null && toneGenerator === tg) {
                        try {
                            tg.stopTone()
                        } catch (_: Exception) {
                        }
                        try {
                            tg.release()
                        } catch (_: Exception) {
                        }
                        toneGenerator = null
                    }
                }
            }
        }
    }

    fun stopAll() {
        generation.incrementAndGet()
        mainHandler.removeCallbacksAndMessages(null)
        stopPlaybackInternal()
    }

    fun destroy() {
        stopAll()
        scope.cancel()
    }

    private fun stopPlaybackInternal() {
        ringbackJob?.cancel()
        ringbackJob = null

        synchronized(ringbackLock) {
            toneGenerator?.let { tg ->
                try {
                    tg.stopTone()
                } catch (e: Exception) {
                    Log.w(TAG, "stopAll: error stopping ToneGenerator", e)
                }
                try {
                    tg.release()
                } catch (e: Exception) {
                    Log.w(TAG, "stopAll: error releasing ToneGenerator", e)
                }
            }
            toneGenerator = null
        }

        synchronized(lock) {
            mediaPlayer?.let { player ->
                try {
                    if (player.isPlaying) {
                        player.stop()
                    }
                } catch (e: Exception) {
                    Log.w(TAG, "stopAll: error stopping MediaPlayer", e)
                }
                try {
                    player.release()
                } catch (e: Exception) {
                    Log.w(TAG, "stopAll: error releasing MediaPlayer", e)
                }
            }
            mediaPlayer = null
            abandonIncomingAudioFocusLocked()
        }

        try {
            vibrator?.cancel()
        } catch (e: Exception) {
            Log.w(TAG, "stopAll: error cancelling vibrator", e)
        }
    }

    private fun abandonIncomingAudioFocusLocked() {
        audioFocusRequest?.let { req ->
            try {
                audioManager.abandonAudioFocusRequest(req)
            } catch (e: Exception) {
                Log.w(TAG, "abandonIncomingAudioFocusLocked: failed to abandon focus", e)
            }
            audioFocusRequest = null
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
