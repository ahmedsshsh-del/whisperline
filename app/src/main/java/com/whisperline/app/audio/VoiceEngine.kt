package com.whisperline.app.audio

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.media.AudioAttributes
import android.media.AudioDeviceInfo
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.AudioTrack
import android.media.MediaRecorder
import android.media.audiofx.AcousticEchoCanceler
import android.media.audiofx.NoiseSuppressor
import android.os.Build
import android.os.Process
import androidx.core.content.ContextCompat
import io.github.jaredmdobson.concentus.OpusApplication
import io.github.jaredmdobson.concentus.OpusDecoder
import io.github.jaredmdobson.concentus.OpusEncoder
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Full-duplex 16 kHz mono Opus voice engine backed by [AudioRecord], [AudioTrack],
 * hardware AEC/NS effects (when available), and Concentus Opus codec.
 */
class VoiceEngine(
    private val context: Context,
    private val onError: ((String) -> Unit)? = null
) {
    private val audioManager = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager

    private val running = AtomicBoolean(false)
    private val muted = AtomicBoolean(false)
    private val speakerOn = AtomicBoolean(false)

    private var encoder: OpusEncoder? = null
    private var decoder: OpusDecoder? = null
    private val decoderLock = Any()

    private var audioRecord: AudioRecord? = null
    private var audioTrack: AudioTrack? = null
    private var aec: AcousticEchoCanceler? = null
    private var ns: NoiseSuppressor? = null
    private var captureThread: Thread? = null

    private var previousAudioMode: Int = AudioManager.MODE_NORMAL

    @Synchronized
    fun start(onEncodedFrame: (ByteArray) -> Unit) {
        if (running.get()) return

        if (ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO)
            != PackageManager.PERMISSION_GRANTED
        ) {
            onError?.invoke("Microphone permission (RECORD_AUDIO) is required for voice calls.")
            return
        }

        try {
            previousAudioMode = audioManager.mode
            audioManager.mode = AudioManager.MODE_IN_COMMUNICATION
            applySpeakerphoneRouting(speakerOn.get())

            val opusEncoder = OpusEncoder(SAMPLE_RATE, CHANNELS, OpusApplication.OPUS_APPLICATION_VOIP).apply {
                bitrate = BITRATE_BPS
                useDTX = true
                useInbandFEC = true
                packetLossPercent = PACKET_LOSS_PERCENT
                complexity = COMPLEXITY
            }
            val opusDecoder = OpusDecoder(SAMPLE_RATE, CHANNELS)

            val minRecBytes = AudioRecord.getMinBufferSize(
                SAMPLE_RATE,
                AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT
            ).coerceAtLeast(FRAME_SIZE_BYTES * 4)

            val record = AudioRecord(
                MediaRecorder.AudioSource.VOICE_COMMUNICATION,
                SAMPLE_RATE,
                AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT,
                minRecBytes * 2
            )

            if (record.state != AudioRecord.STATE_INITIALIZED) {
                record.release()
                onError?.invoke("Failed to initialize microphone AudioRecord.")
                return
            }

            if (AcousticEchoCanceler.isAvailable()) {
                aec = AcousticEchoCanceler.create(record.audioSessionId)?.apply {
                    enabled = true
                }
            }
            if (NoiseSuppressor.isAvailable()) {
                ns = NoiseSuppressor.create(record.audioSessionId)?.apply {
                    enabled = true
                }
            }

            val minTrackBytes = AudioTrack.getMinBufferSize(
                SAMPLE_RATE,
                AudioFormat.CHANNEL_OUT_MONO,
                AudioFormat.ENCODING_PCM_16BIT
            ).coerceAtLeast(FRAME_SIZE_BYTES * 4)

            val track = AudioTrack.Builder()
                .setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_VOICE_COMMUNICATION)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                        .build()
                )
                .setAudioFormat(
                    AudioFormat.Builder()
                        .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                        .setSampleRate(SAMPLE_RATE)
                        .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                        .build()
                )
                .setBufferSizeInBytes(minTrackBytes * 2)
                .setTransferMode(AudioTrack.MODE_STREAM)
                .setPerformanceMode(AudioTrack.PERFORMANCE_MODE_LOW_LATENCY)
                .build()

            if (track.state != AudioTrack.STATE_INITIALIZED) {
                aec?.release()
                ns?.release()
                record.release()
                track.release()
                onError?.invoke("Failed to initialize speaker AudioTrack.")
                return
            }

            encoder = opusEncoder
            synchronized(decoderLock) {
                decoder = opusDecoder
            }
            audioRecord = record
            audioTrack = track

            running.set(true)
            record.startRecording()
            track.play()

            captureThread = Thread({
                Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO)
                val pcmBuffer = ShortArray(FRAME_SAMPLES)
                val encodedBuffer = ByteArray(MAX_OPUS_PACKET_BYTES)

                while (running.get()) {
                    val read = record.read(pcmBuffer, 0, FRAME_SAMPLES, AudioRecord.READ_BLOCKING)
                    if (read == FRAME_SAMPLES) {
                        if (muted.get()) continue
                        try {
                            val len = opusEncoder.encode(
                                pcmBuffer,
                                0,
                                FRAME_SAMPLES,
                                encodedBuffer,
                                0,
                                encodedBuffer.size
                            )
                            if (len > 0) {
                                onEncodedFrame(encodedBuffer.copyOf(len))
                            }
                        } catch (_: Exception) {
                            // Ignore transient encoder errors.
                        }
                    } else if (read < 0) {
                        break
                    }
                }
            }, "WhisperLine-AudioCapture").apply {
                start()
            }
        } catch (se: SecurityException) {
            stop()
            onError?.invoke("Microphone permission denied: ${se.message ?: "SecurityException"}")
        } catch (e: Exception) {
            stop()
            onError?.invoke("Audio engine error: ${e.message ?: "Unknown error"}")
        }
    }

    fun onIncomingOpusFrame(opusBytes: ByteArray) {
        if (!running.get() || opusBytes.isEmpty()) return
        val pcmOut = ShortArray(FRAME_SAMPLES)
        val decodedSamples = synchronized(decoderLock) {
            val dec = decoder ?: return
            try {
                dec.decode(opusBytes, 0, opusBytes.size, pcmOut, 0, FRAME_SAMPLES, false)
            } catch (_: Exception) {
                0
            }
        }
        if (decodedSamples > 0) {
            try {
                audioTrack?.write(pcmOut, 0, decodedSamples, AudioTrack.WRITE_NON_BLOCKING)
            } catch (_: Exception) {
                // Ignore transient playback errors.
            }
        }
    }

    fun setMuted(muted: Boolean) {
        this.muted.set(muted)
    }

    fun setSpeakerphone(enabled: Boolean) {
        speakerOn.set(enabled)
        if (running.get()) {
            applySpeakerphoneRouting(enabled)
        }
    }

    @Synchronized
    fun stop() {
        running.set(false)

        val thread = captureThread
        captureThread = null
        if (thread != null && thread != Thread.currentThread()) {
            try {
                thread.join(300L)
            } catch (_: InterruptedException) {
            }
        }

        try {
            audioRecord?.stop()
        } catch (_: Exception) {
        }
        try {
            audioRecord?.release()
        } catch (_: Exception) {
        }
        audioRecord = null

        try {
            aec?.release()
        } catch (_: Exception) {
        }
        aec = null

        try {
            ns?.release()
        } catch (_: Exception) {
        }
        ns = null

        try {
            audioTrack?.stop()
        } catch (_: Exception) {
        }
        try {
            audioTrack?.release()
        } catch (_: Exception) {
        }
        audioTrack = null

        encoder = null
        synchronized(decoderLock) {
            decoder = null
        }

        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                audioManager.clearCommunicationDevice()
            } else {
                @Suppress("DEPRECATION")
                audioManager.isSpeakerphoneOn = false
            }
            audioManager.mode = previousAudioMode
        } catch (_: Exception) {
        }
    }

    private fun applySpeakerphoneRouting(enabled: Boolean) {
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                val targetType = if (enabled) {
                    AudioDeviceInfo.TYPE_BUILTIN_SPEAKER
                } else {
                    AudioDeviceInfo.TYPE_BUILTIN_EARPIECE
                }
                val device = audioManager.availableCommunicationDevices
                    .firstOrNull { it.type == targetType }
                if (device != null) {
                    audioManager.setCommunicationDevice(device)
                } else if (!enabled) {
                    audioManager.clearCommunicationDevice()
                }
            } else {
                @Suppress("DEPRECATION")
                audioManager.isSpeakerphoneOn = enabled
            }
        } catch (_: Exception) {
        }
    }

    companion object {
        const val SAMPLE_RATE = 16000
        const val CHANNELS = 1
        const val FRAME_DURATION_MS = 20
        const val FRAME_SAMPLES = 320
        const val FRAME_SIZE_BYTES = FRAME_SAMPLES * 2
        const val BITRATE_BPS = 16000
        const val PACKET_LOSS_PERCENT = 5
        const val COMPLEXITY = 5
        private const val MAX_OPUS_PACKET_BYTES = 1275
    }
}
