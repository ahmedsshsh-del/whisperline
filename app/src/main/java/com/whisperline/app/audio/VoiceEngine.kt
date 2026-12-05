package com.whisperline.app.audio

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.media.AudioAttributes
import android.media.AudioDeviceInfo
import android.media.AudioFocusRequest
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.AudioTrack
import android.media.MediaRecorder
import android.media.audiofx.AcousticEchoCanceler
import android.media.audiofx.AutomaticGainControl
import android.media.audiofx.NoiseSuppressor
import android.os.Build
import android.os.Process
import android.util.Log
import androidx.core.content.ContextCompat
import io.github.jaredmdobson.concentus.OpusApplication
import io.github.jaredmdobson.concentus.OpusDecoder
import io.github.jaredmdobson.concentus.OpusEncoder
import io.github.jaredmdobson.concentus.OpusSignal
import java.util.TreeMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.locks.LockSupport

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
    private val recordLock = Any()
    private val trackLock = Any()

    private var audioRecord: AudioRecord? = null
    private var audioTrack: AudioTrack? = null
    private var aec: AcousticEchoCanceler? = null
    private var ns: NoiseSuppressor? = null
    private var agc: AutomaticGainControl? = null
    private var captureThread: Thread? = null
    private var playbackThread: Thread? = null

    private val jitterLock = Any()
    private val jitterBuffer = TreeMap<Long, ByteArray>()
    private var playoutStarted = false
    private var nextPlaySeq = -1L
    private var targetBufferFrames = 3

    private var previousAudioMode: Int = AudioManager.MODE_NORMAL
    private var audioFocusRequest: AudioFocusRequest? = null

    @Synchronized
    fun start(onEncodedFrame: (ByteArray) -> Unit) {
        if (running.get()) return

        if (ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO)
            != PackageManager.PERMISSION_GRANTED
        ) {
            Log.e(TAG, "start: RECORD_AUDIO permission missing")
            onError?.invoke("Microphone permission (RECORD_AUDIO) is required for voice calls.")
            return
        }

        try {
            Log.d(TAG, "start: initializing VoiceEngine (sampleRate=$SAMPLE_RATE, bitrate=$BITRATE_BPS)")
            previousAudioMode = audioManager.mode
            audioManager.mode = AudioManager.MODE_IN_COMMUNICATION
            val focusReq = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_EXCLUSIVE)
                .setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_VOICE_COMMUNICATION)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                        .build()
                )
                .setOnAudioFocusChangeListener { change ->
                    Log.d(TAG, "Audio focus changed: $change")
                }
                .build()
            val focusResult = audioManager.requestAudioFocus(focusReq)
            if (focusResult == AudioManager.AUDIOFOCUS_REQUEST_GRANTED) {
                audioFocusRequest = focusReq
                Log.d(TAG, "start: audio focus granted (AUDIOFOCUS_GAIN_TRANSIENT_EXCLUSIVE)")
            } else {
                Log.w(TAG, "start: audio focus not granted (result=$focusResult)")
            }
            applySpeakerphoneRouting(speakerOn.get())

            val opusEncoder = OpusEncoder(SAMPLE_RATE, CHANNELS, OpusApplication.OPUS_APPLICATION_VOIP).apply {
                bitrate = BITRATE_BPS
                useVBR = true
                useConstrainedVBR = true
                useDTX = false
                useInbandFEC = true
                packetLossPercent = PACKET_LOSS_PERCENT
                complexity = COMPLEXITY
                signalType = OpusSignal.OPUS_SIGNAL_VOICE
            }
            val opusDecoder = OpusDecoder(SAMPLE_RATE, CHANNELS)

            val record = buildAudioRecord()
            if (record.state != AudioRecord.STATE_INITIALIZED) {
                Log.e(TAG, "start: AudioRecord failed to initialize (state=${record.state})")
                record.release()
                cleanupAudioRoutingAndFocus()
                onError?.invoke("Failed to initialize microphone AudioRecord.")
                return
            }

            attachAudioEffects(record.audioSessionId)

            val track = buildAudioTrack()
            if (track.state != AudioTrack.STATE_INITIALIZED) {
                Log.e(TAG, "start: AudioTrack failed to initialize (state=${track.state})")
                releaseAudioEffects()
                record.release()
                track.release()
                cleanupAudioRoutingAndFocus()
                onError?.invoke("Failed to initialize speaker AudioTrack.")
                return
            }

            encoder = opusEncoder
            synchronized(decoderLock) {
                decoder = opusDecoder
            }
            synchronized(recordLock) {
                audioRecord = record
            }
            synchronized(trackLock) {
                audioTrack = track
            }

            running.set(true)
            record.startRecording()
            track.play()
            Log.d(TAG, "start: VoiceEngine started (useDTX=false)")

            playbackThread = Thread({
                Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO)
                val pcmOut = ShortArray(FRAME_SAMPLES)
                var consecutiveLost = 0
                var goodFramesSinceLoss = 0
                var wasPlayoutStarted = false
                var nextFrameNs = System.nanoTime()

                while (running.get() && !Thread.currentThread().isInterrupted) {
                    var started: Boolean
                    var packet: ByteArray? = null
                    var nextPacket: ByteArray? = null

                    synchronized(jitterLock) {
                        started = playoutStarted
                        if (started) {
                            while (jitterBuffer.isNotEmpty() && jitterBuffer.firstKey() < nextPlaySeq) {
                                jitterBuffer.pollFirstEntry()
                            }
                            if (jitterBuffer.isNotEmpty() && nextPlaySeq < jitterBuffer.firstKey() - MAX_STORED_FRAMES) {
                                nextPlaySeq = jitterBuffer.firstKey()
                            }
                            while (jitterBuffer.size > targetBufferFrames + 4) {
                                jitterBuffer.pollFirstEntry()
                                if (jitterBuffer.isNotEmpty()) {
                                    nextPlaySeq = jitterBuffer.firstKey()
                                }
                            }
                            packet = jitterBuffer.remove(nextPlaySeq)
                            if (packet == null) {
                                nextPacket = jitterBuffer[nextPlaySeq + 1L]
                            }
                            nextPlaySeq++
                            if (packet == null && jitterBuffer.isEmpty() && consecutiveLost >= 8) {
                                playoutStarted = false
                                consecutiveLost = 0
                                goodFramesSinceLoss = 0
                            }
                        }
                    }

                    if (!started) {
                        wasPlayoutStarted = false
                        consecutiveLost = 0
                        goodFramesSinceLoss = 0
                        try {
                            Thread.sleep(10L)
                        } catch (_: InterruptedException) {
                            break
                        }
                        continue
                    }

                    if (!wasPlayoutStarted) {
                        wasPlayoutStarted = true
                        consecutiveLost = 0
                        goodFramesSinceLoss = 0
                        nextFrameNs = System.nanoTime()
                    }

                    val decodedSamples = synchronized(decoderLock) {
                        val dec = decoder ?: return@synchronized 0
                        try {
                            when {
                                packet != null -> {
                                    val samples = dec.decode(packet, 0, packet!!.size, pcmOut, 0, FRAME_SAMPLES, false)
                                    consecutiveLost = 0
                                    goodFramesSinceLoss++
                                    if (goodFramesSinceLoss >= 150) {
                                        goodFramesSinceLoss = 0
                                        synchronized(jitterLock) {
                                            if (targetBufferFrames > MIN_JITTER_FRAMES) {
                                                targetBufferFrames--
                                            }
                                        }
                                    }
                                    samples
                                }
                                nextPacket != null -> {
                                    val samples = dec.decode(nextPacket, 0, nextPacket!!.size, pcmOut, 0, FRAME_SAMPLES, true)
                                    consecutiveLost++
                                    goodFramesSinceLoss = 0
                                    synchronized(jitterLock) {
                                        if (targetBufferFrames < MAX_JITTER_FRAMES) {
                                            targetBufferFrames++
                                        }
                                    }
                                    samples
                                }
                                consecutiveLost < 4 -> {
                                    val samples = dec.decode(null, 0, 0, pcmOut, 0, FRAME_SAMPLES, false)
                                    consecutiveLost++
                                    goodFramesSinceLoss = 0
                                    synchronized(jitterLock) {
                                        if (targetBufferFrames < MAX_JITTER_FRAMES) {
                                            targetBufferFrames++
                                        }
                                    }
                                    samples
                                }
                                else -> {
                                    pcmOut.fill(0)
                                    FRAME_SAMPLES
                                }
                            }
                        } catch (e: Exception) {
                            Log.w(TAG, "Opus decode error: ${e.message}")
                            0
                        }
                    }

                    if (decodedSamples > 0) {
                        val track = synchronized(trackLock) {
                            if (!running.get()) null else audioTrack
                        }
                        if (track != null) {
                            val written = try {
                                track.write(pcmOut, 0, decodedSamples, AudioTrack.WRITE_BLOCKING)
                            } catch (e: IllegalStateException) {
                                Log.w(TAG, "AudioTrack.write IllegalStateException: ${e.message}")
                                0
                            } catch (e: Exception) {
                                Log.w(TAG, "AudioTrack.write threw exception: ${e.message}")
                                AudioTrack.ERROR_DEAD_OBJECT
                            }
                            if (written < 0 && running.get()) {
                                Log.w(TAG, "AudioTrack.write returned $written; recreating AudioTrack")
                                recreateAudioTrack()
                            }
                        }
                    }

                    nextFrameNs += 20_000_000L
                    val remainingNs = nextFrameNs - System.nanoTime()
                    if (remainingNs > 0L) {
                        LockSupport.parkNanos(remainingNs)
                    }
                }
            }, "WhisperLine-AudioPlayback").apply { start() }

            captureThread = Thread({
                Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO)
                val pcmBuffer = ShortArray(FRAME_SAMPLES)
                val encodedBuffer = ByteArray(MAX_OPUS_PACKET_BYTES)
                var currentRecord = record
                var retryCount = 0

                while (running.get() && !Thread.currentThread().isInterrupted) {
                    val read = try {
                        currentRecord.read(pcmBuffer, 0, FRAME_SAMPLES, AudioRecord.READ_BLOCKING)
                    } catch (e: Exception) {
                        Log.w(TAG, "AudioRecord.read threw exception: ${e.message}")
                        AudioRecord.ERROR_INVALID_OPERATION
                    }

                    if (read == FRAME_SAMPLES) {
                        retryCount = 0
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
                        } catch (e: Exception) {
                            Log.w(TAG, "Opus encode error: ${e.message}")
                        }
                    } else if (read < 0) {
                        if (!running.get()) break
                        retryCount++
                        Log.w(TAG, "AudioRecord.read returned $read; recovery attempt $retryCount/$MAX_RECORD_RETRIES")
                        if (retryCount > MAX_RECORD_RETRIES) {
                            Log.e(TAG, "AudioRecord recovery failed after $MAX_RECORD_RETRIES attempts; stopping capture")
                            running.set(false)
                            onError?.invoke("Microphone capture failed (code $read).")
                            break
                        }
                        try {
                            Thread.sleep(RECORD_RECOVERY_BACKOFF_MS)
                        } catch (_: InterruptedException) {
                            if (!running.get()) break
                        }
                        if (!running.get()) break
                        val recovered = recreateAudioRecord()
                        if (recovered != null) {
                            currentRecord = recovered
                        } else if (retryCount >= MAX_RECORD_RETRIES) {
                            Log.e(TAG, "AudioRecord recreation failed after $MAX_RECORD_RETRIES attempts; stopping capture")
                            running.set(false)
                            onError?.invoke("Microphone capture failed to recover (code $read).")
                            break
                        }
                    }
                }
            }, "WhisperLine-AudioCapture").apply {
                start()
            }
        } catch (se: SecurityException) {
            Log.e(TAG, "start: SecurityException: ${se.message}", se)
            stop()
            onError?.invoke("Microphone permission denied: ${se.message ?: "SecurityException"}")
        } catch (e: Exception) {
            Log.e(TAG, "start: Audio engine error: ${e.message}", e)
            stop()
            onError?.invoke("Audio engine error: ${e.message ?: "Unknown error"}")
        }
    }

    fun onIncomingOpusFrame(seq: Long, opusBytes: ByteArray) {
        if (!running.get() || opusBytes.isEmpty()) return
        synchronized(jitterLock) {
            if (playoutStarted && seq < nextPlaySeq) return
            jitterBuffer[seq] = opusBytes
            while (jitterBuffer.size > MAX_STORED_FRAMES) {
                val oldest = jitterBuffer.pollFirstEntry()
                if (playoutStarted && oldest != null && oldest.key >= nextPlaySeq && jitterBuffer.isNotEmpty()) {
                    nextPlaySeq = jitterBuffer.firstKey()
                }
            }
            if (!playoutStarted && jitterBuffer.size >= targetBufferFrames) {
                playoutStarted = true
                nextPlaySeq = jitterBuffer.firstKey()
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
        Log.d(TAG, "stop: stopping VoiceEngine")
        running.set(false)

        try {
            synchronized(recordLock) {
                audioRecord?.stop()
            }
        } catch (_: Exception) {
        }
        try {
            synchronized(trackLock) {
                audioTrack?.pause()
                audioTrack?.flush()
                audioTrack?.stop()
            }
        } catch (_: Exception) {
        }

        val thread = captureThread
        captureThread = null
        val playThread = playbackThread
        playbackThread = null

        thread?.interrupt()
        playThread?.interrupt()

        if (thread != null && thread != Thread.currentThread()) {
            try {
                thread.join(1000L)
            } catch (_: InterruptedException) {
            }
        }
        if (playThread != null && playThread != Thread.currentThread()) {
            try {
                playThread.join(1000L)
            } catch (_: InterruptedException) {
            }
        }

        synchronized(recordLock) {
            releaseAudioRecordLocked()
        }

        synchronized(trackLock) {
            releaseAudioTrackLocked()
        }

        synchronized(jitterLock) {
            jitterBuffer.clear()
            playoutStarted = false
            nextPlaySeq = -1L
            targetBufferFrames = 3
        }

        encoder = null
        synchronized(decoderLock) {
            decoder = null
        }

        cleanupAudioRoutingAndFocus()
    }

    private fun cleanupAudioRoutingAndFocus() {
        audioFocusRequest?.let { req ->
            try {
                audioManager.abandonAudioFocusRequest(req)
            } catch (e: Exception) {
                Log.w(TAG, "cleanupAudioRoutingAndFocus: failed to abandon audio focus: ${e.message}")
            }
            audioFocusRequest = null
        }
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                audioManager.clearCommunicationDevice()
            } else {
                @Suppress("DEPRECATION")
                audioManager.isSpeakerphoneOn = false
            }
            audioManager.mode = previousAudioMode
        } catch (e: Exception) {
            Log.w(TAG, "cleanupAudioRoutingAndFocus: failed to restore audio mode: ${e.message}")
        }
    }

    private fun buildAudioRecord(): AudioRecord {
        val minRecBytes = AudioRecord.getMinBufferSize(
            SAMPLE_RATE,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT
        ).coerceAtLeast(FRAME_SIZE_BYTES * 2)

        return AudioRecord(
            MediaRecorder.AudioSource.VOICE_COMMUNICATION,
            SAMPLE_RATE,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT,
            minRecBytes
        )
    }

    private fun buildAudioTrack(): AudioTrack {
        val minTrackBytes = AudioTrack.getMinBufferSize(
            SAMPLE_RATE,
            AudioFormat.CHANNEL_OUT_MONO,
            AudioFormat.ENCODING_PCM_16BIT
        ).coerceAtLeast(FRAME_SIZE_BYTES * 3)

        return AudioTrack.Builder()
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
            .setBufferSizeInBytes(minTrackBytes)
            .setTransferMode(AudioTrack.MODE_STREAM)
            .setPerformanceMode(AudioTrack.PERFORMANCE_MODE_LOW_LATENCY)
            .build()
    }

    private fun attachAudioEffects(audioSessionId: Int) {
        if (AcousticEchoCanceler.isAvailable()) {
            aec = AcousticEchoCanceler.create(audioSessionId)?.apply {
                enabled = true
            }
        }
        if (NoiseSuppressor.isAvailable()) {
            ns = NoiseSuppressor.create(audioSessionId)?.apply {
                enabled = true
            }
        }
        if (AutomaticGainControl.isAvailable()) {
            agc = AutomaticGainControl.create(audioSessionId)?.apply {
                enabled = true
            }
        }
    }

    private fun releaseAudioEffects() {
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
            agc?.release()
        } catch (_: Exception) {
        }
        agc = null
    }

    private fun releaseAudioRecordLocked() {
        try {
            audioRecord?.stop()
        } catch (_: Exception) {
        }
        try {
            audioRecord?.release()
        } catch (_: Exception) {
        }
        audioRecord = null
        releaseAudioEffects()
    }

    private fun releaseAudioTrackLocked() {
        try {
            audioTrack?.stop()
        } catch (_: Exception) {
        }
        try {
            audioTrack?.release()
        } catch (_: Exception) {
        }
        audioTrack = null
    }

    private fun recreateAudioRecord(): AudioRecord? {
        synchronized(recordLock) {
            if (!running.get()) return null
            releaseAudioRecordLocked()
            return try {
                val newRecord = buildAudioRecord()
                if (newRecord.state != AudioRecord.STATE_INITIALIZED) {
                    Log.e(TAG, "recreateAudioRecord: failed to initialize (state=${newRecord.state})")
                    newRecord.release()
                    null
                } else {
                    attachAudioEffects(newRecord.audioSessionId)
                    newRecord.startRecording()
                    audioRecord = newRecord
                    Log.d(TAG, "recreateAudioRecord: AudioRecord recreated successfully")
                    newRecord
                }
            } catch (e: SecurityException) {
                Log.e(TAG, "recreateAudioRecord: SecurityException: ${e.message}", e)
                null
            } catch (e: Exception) {
                Log.e(TAG, "recreateAudioRecord: error: ${e.message}", e)
                null
            }
        }
    }

    private fun recreateAudioTrack() {
        synchronized(trackLock) {
            if (!running.get()) return
            releaseAudioTrackLocked()
            try {
                val newTrack = buildAudioTrack()
                if (newTrack.state == AudioTrack.STATE_INITIALIZED) {
                    newTrack.play()
                    audioTrack = newTrack
                    Log.d(TAG, "recreateAudioTrack: AudioTrack recreated successfully")
                } else {
                    Log.e(TAG, "recreateAudioTrack: failed to initialize (state=${newTrack.state})")
                    newTrack.release()
                }
            } catch (e: Exception) {
                Log.e(TAG, "recreateAudioTrack: error: ${e.message}", e)
            }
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
        private const val TAG = "VoiceEngine"
        const val SAMPLE_RATE = 16000
        const val CHANNELS = 1
        const val FRAME_DURATION_MS = 20
        const val FRAME_SAMPLES = 320
        const val FRAME_SIZE_BYTES = FRAME_SAMPLES * 2
        const val BITRATE_BPS = 20000
        const val PACKET_LOSS_PERCENT = 10
        const val COMPLEXITY = 3
        private const val MIN_JITTER_FRAMES = 2
        private const val MAX_JITTER_FRAMES = 6
        private const val MAX_STORED_FRAMES = 18
        private const val MAX_OPUS_PACKET_BYTES = 1275
        private const val MAX_RECORD_RETRIES = 3
        private const val RECORD_RECOVERY_BACKOFF_MS = 150L
    }
}
