package com.whisperline.app.audio

import android.Manifest
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothHeadset
import android.bluetooth.BluetoothProfile
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.media.AudioAttributes
import android.media.AudioDeviceCallback
import android.media.AudioDeviceInfo
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.util.Log
import androidx.core.content.ContextCompat
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/**
 * Live telemetry snapshot produced by the native C++ VoIP engine and Android audio router.
 */
data class CallStats(
    val rttMs: Int = 0,
    val jitterMs: Float = 0f,
    val packetLossPct: Float = 0f,
    val bitrateKbps: Int = 24,
    val jitterDelayMs: Int = 40,
    val packetsSent: Long = 0L,
    val packetsReceived: Long = 0L,
    val bytesSent: Long = 0L,
    val bytesReceived: Long = 0L,
    val activeCodec: String = "Opus 48kHz",
    val activeRoute: String = "Earpiece",
    val lowLatencyAudio: Boolean = false,
    val noiseSuppressionEnabled: Boolean = true,
    val usingRelay: Boolean = false
)

/**
 * Thin, thread-safe Kotlin JNI bridge to the native C++ (Oboe + RNNoise + libopus + poll() UDP)
 * VoIP engine, paired with Android [AudioManager] focus and wired/Bluetooth headset routing.
 */
class NativeVoiceEngine(
    private val context: Context,
    private val onError: ((String) -> Unit)? = null
) {
    private val audioManager = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
    private val mainHandler = Handler(Looper.getMainLooper())
    private val nativeHandle = AtomicLong(0L)

    var onSpeakerStateChanged: ((Boolean) -> Unit)? = null
    var onAudioRouteChanged: ((String) -> Unit)? = null
    var onRelaySendPacket: ((ByteArray) -> Unit)? = null
    var onSignalingPacketReceived: ((ByteArray, String, Int) -> Unit)? = null

    private val running = AtomicBoolean(false)
    private val muted = AtomicBoolean(false)
    private val speakerOn = AtomicBoolean(false)
    private val nsEnabled = AtomicBoolean(true)
    private val audioModeConfigured = AtomicBoolean(false)
    private val audioDeviceCallbackRegistered = AtomicBoolean(false)
    private val headsetReceiverRegistered = AtomicBoolean(false)

    @Volatile
    private var activeRouteLabel: String = ROUTE_EARPIECE

    private var previousAudioMode: Int = AudioManager.MODE_NORMAL
    private var audioFocusRequest: AudioFocusRequest? = null

    private val headsetBroadcastReceiver = object : BroadcastReceiver() {
        override fun onReceive(ctx: Context?, intent: Intent?) {
            if (!running.get()) return
            when (intent?.action) {
                Intent.ACTION_HEADSET_PLUG -> {
                    val state = intent.getIntExtra("state", -1)
                    if (state == 1) {
                        Log.d(TAG, "Wired headset plugged in; routing audio to headset")
                        speakerOn.set(false)
                        applyAudioRouting(speakerRequested = false)
                        onSpeakerStateChanged?.invoke(false)
                    } else if (state == 0) {
                        Log.d(TAG, "Wired headset unplugged; restoring audio route")
                        applyAudioRouting(speakerRequested = speakerOn.get())
                    }
                }

                BluetoothHeadset.ACTION_CONNECTION_STATE_CHANGED -> {
                    val state = intent.getIntExtra(
                        BluetoothProfile.EXTRA_STATE,
                        BluetoothProfile.STATE_DISCONNECTED
                    )
                    if (state == BluetoothProfile.STATE_CONNECTED) {
                        Log.d(TAG, "Bluetooth headset connected; routing audio to Bluetooth")
                        speakerOn.set(false)
                        applyAudioRouting(speakerRequested = false)
                        onSpeakerStateChanged?.invoke(false)
                    } else if (state == BluetoothProfile.STATE_DISCONNECTED) {
                        Log.d(TAG, "Bluetooth headset disconnected; restoring audio route")
                        stopLegacyBluetoothSco()
                        applyAudioRouting(speakerRequested = speakerOn.get())
                    }
                }

                AudioManager.ACTION_SCO_AUDIO_STATE_UPDATED -> {
                    updateActiveRouteLabel()
                }
            }
        }
    }

    private val audioDeviceCallback = object : AudioDeviceCallback() {
        override fun onAudioDevicesAdded(addedDevices: Array<out AudioDeviceInfo>) {
            if (!running.get()) return
            val headset = addedDevices.firstOrNull { it.isSink && isHeadsetType(it.type) } ?: return
            Log.d(TAG, "AudioDeviceCallback: headset added (type=${headset.type})")
            speakerOn.set(false)
            applyAudioRouting(speakerRequested = false)
            onSpeakerStateChanged?.invoke(false)
        }

        override fun onAudioDevicesRemoved(removedDevices: Array<out AudioDeviceInfo>) {
            if (!running.get()) return
            val removed = removedDevices.firstOrNull { it.isSink && isHeadsetType(it.type) } ?: return
            Log.d(TAG, "AudioDeviceCallback: headset removed (type=${removed.type})")
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S &&
                removed.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO
            ) {
                stopLegacyBluetoothSco()
            }
            applyAudioRouting(speakerRequested = speakerOn.get())
        }
    }

    init {
        val handle = nativeCreate()
        nativeHandle.set(handle)
    }

    /**
     * Starts a native P2P / relay voice call.
     */
    @Synchronized
    fun startCall(
        remoteIp: String,
        remotePort: Int,
        localPort: Int,
        sessionKey: ByteArray? = null,
        rxKey: ByteArray? = null,
        sessionId: ByteArray? = null,
        adoptedUdpFd: Int = -1,
        udpRelayPrefix: ByteArray? = null,
        useWebSocketRelay: Boolean = false
    ): Boolean {
        if (running.get()) return true

        if (ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO)
            != PackageManager.PERMISSION_GRANTED
        ) {
            Log.e(TAG, "startCall: RECORD_AUDIO permission missing")
            onError?.invoke("Microphone permission (RECORD_AUDIO) is required for voice calls.")
            return false
        }

        val handle = nativeHandle.get()
        if (handle == 0L) {
            onError?.invoke("Native voice engine is not initialized.")
            return false
        }

        configureAudioSession()

        nativeSetMuted(handle, muted.get())
        nativeSetNoiseSuppressionEnabled(handle, nsEnabled.get())

        val started = nativeStartCall(
            handle = handle,
            remoteIp = remoteIp,
            remotePort = remotePort,
            localPort = localPort,
            txKey = sessionKey,
            rxKey = rxKey,
            sessionId = sessionId,
            adoptedUdpFd = adoptedUdpFd,
            udpRelayPrefix = udpRelayPrefix,
            useWebSocketRelay = useWebSocketRelay
        )

        if (!started) {
            Log.e(TAG, "startCall: nativeStartCall failed")
            cleanupAudioSession()
            onError?.invoke("Failed to start native Oboe/Opus voice engine.")
            return false
        }

        running.set(true)
        updateActiveRouteLabel()
        Log.i(
            TAG,
            "startCall: native engine active (remote=$remoteIp:$remotePort, wsRelay=$useWebSocketRelay, route=$activeRouteLabel)"
        )
        return true
    }

    /**
     * Updates the remote endpoint mid-call (e.g., NAT migration or seamless relay-to-direct P2P upgrade).
     */
    fun updateRemoteEndpoint(
        remoteIp: String,
        remotePort: Int,
        udpRelayPrefix: ByteArray? = null,
        useWebSocketRelay: Boolean = false,
        adoptedUdpFd: Int = -1
    ) {
        val handle = nativeHandle.get()
        if (handle == 0L) return
        nativeUpdateRemoteEndpoint(handle, remoteIp, remotePort, udpRelayPrefix, useWebSocketRelay, adoptedUdpFd)
    }

    /**
     * Feeds an incoming encrypted WhisperLine packet from Kotlin's WebSocket relay into C++.
     */
    fun onRelayPacketReceived(packet: ByteArray) {
        val handle = nativeHandle.get()
        if (handle == 0L || !running.get()) return
        nativeOnRelayPacketReceived(handle, packet)
    }

    fun setMuted(muted: Boolean) {
        this.muted.set(muted)
        val handle = nativeHandle.get()
        if (handle != 0L) {
            nativeSetMuted(handle, muted)
        }
    }

    fun setNoiseSuppressionEnabled(enabled: Boolean) {
        this.nsEnabled.set(enabled)
        val handle = nativeHandle.get()
        if (handle != 0L) {
            nativeSetNoiseSuppressionEnabled(handle, enabled)
        }
    }

    fun setSpeakerphone(enabled: Boolean) {
        speakerOn.set(enabled)
        if (running.get()) {
            applyAudioRouting(speakerRequested = enabled)
        }
    }

    fun getCallStats(): CallStats {
        val handle = nativeHandle.get()
        if (handle == 0L) {
            return CallStats(activeRoute = activeRouteLabel)
        }
        val raw = nativeGetCallStats(handle)
        if (raw == null || raw.size < 12) {
            return CallStats(activeRoute = activeRouteLabel)
        }
        return CallStats(
            rttMs = raw[0].toInt(),
            jitterMs = raw[1] / 100f,
            packetLossPct = raw[2] / 100f,
            bitrateKbps = raw[3].toInt(),
            jitterDelayMs = raw[4].toInt(),
            packetsSent = raw[5],
            packetsReceived = raw[6],
            bytesSent = raw[7],
            bytesReceived = raw[8],
            activeCodec = if (raw[9] == 1L) "Opus 48kHz • Low-Lat" else "Opus 48kHz",
            activeRoute = activeRouteLabel,
            lowLatencyAudio = raw[9] == 1L,
            noiseSuppressionEnabled = raw[10] == 1L,
            usingRelay = raw[11] == 1L
        )
    }

    @Synchronized
    fun stopCall() {
        val handle = nativeHandle.get()
        if (handle != 0L) {
            nativeStopCall(handle)
        }
        running.set(false)
        cleanupAudioSession()
    }

    @Synchronized
    fun destroy() {
        stopCall()
        val handle = nativeHandle.getAndSet(0L)
        if (handle != 0L) {
            nativeDestroy(handle)
        }
    }

    // Called from native C++ (only for WebSocket relay TX, never from Oboe audio callbacks)
    @Suppress("unused")
    private fun onNativeRelaySend(packet: ByteArray) {
        onRelaySendPacket?.invoke(packet)
    }

    // Called from native C++ (only for cold-path signaling packets on adopted UDP FD)
    @Suppress("unused")
    private fun onNativeSignalingPacket(data: ByteArray, senderIp: String, senderPort: Int) {
        onSignalingPacketReceived?.invoke(data, senderIp, senderPort)
    }

    private fun configureAudioSession() {
        previousAudioMode = audioManager.mode
        audioManager.mode = AudioManager.MODE_IN_COMMUNICATION
        audioModeConfigured.set(true)

        val focusReq = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN)
            .setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_VOICE_COMMUNICATION)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                    .setLegacyStreamType(AudioManager.STREAM_VOICE_CALL)
                    .build()
            )
            .setAcceptsDelayedFocusGain(false)
            .setOnAudioFocusChangeListener { change ->
                Log.d(TAG, "AudioFocus changed: $change")
            }
            .build()
        val result = audioManager.requestAudioFocus(focusReq)
        if (result == AudioManager.AUDIOFOCUS_REQUEST_GRANTED) {
            audioFocusRequest = focusReq
        }

        if (audioDeviceCallbackRegistered.compareAndSet(false, true)) {
            try {
                audioManager.registerAudioDeviceCallback(audioDeviceCallback, mainHandler)
            } catch (e: Exception) {
                audioDeviceCallbackRegistered.set(false)
                Log.w(TAG, "Failed to register AudioDeviceCallback: ${e.message}")
            }
        }

        if (headsetReceiverRegistered.compareAndSet(false, true)) {
            try {
                val filter = IntentFilter().apply {
                    addAction(Intent.ACTION_HEADSET_PLUG)
                    addAction(BluetoothHeadset.ACTION_CONNECTION_STATE_CHANGED)
                    addAction(AudioManager.ACTION_SCO_AUDIO_STATE_UPDATED)
                }
                ContextCompat.registerReceiver(
                    context,
                    headsetBroadcastReceiver,
                    filter,
                    ContextCompat.RECEIVER_EXPORTED
                )
            } catch (e: Exception) {
                headsetReceiverRegistered.set(false)
                Log.w(TAG, "Failed to register headset BroadcastReceiver: ${e.message}")
            }
        }

        // Automatically prefer connected headset/Bluetooth on call start
        val hasExternalHeadset = hasConnectedHeadset()
        if (hasExternalHeadset && speakerOn.get()) {
            speakerOn.set(false)
            onSpeakerStateChanged?.invoke(false)
        }
        applyAudioRouting(speakerRequested = speakerOn.get())
    }

    private fun cleanupAudioSession() {
        if (headsetReceiverRegistered.compareAndSet(true, false)) {
            try {
                context.unregisterReceiver(headsetBroadcastReceiver)
            } catch (_: Exception) {
            }
        }
        if (audioDeviceCallbackRegistered.compareAndSet(true, false)) {
            try {
                audioManager.unregisterAudioDeviceCallback(audioDeviceCallback)
            } catch (_: Exception) {
            }
        }
        audioFocusRequest?.let { req ->
            try {
                audioManager.abandonAudioFocusRequest(req)
            } catch (_: Exception) {
            }
            audioFocusRequest = null
        }
        if (audioModeConfigured.compareAndSet(true, false)) {
            try {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                    audioManager.clearCommunicationDevice()
                } else {
                    stopLegacyBluetoothSco()
                    @Suppress("DEPRECATION")
                    audioManager.isSpeakerphoneOn = false
                }
                audioManager.mode = AudioManager.MODE_NORMAL
            } catch (e: Exception) {
                Log.w(TAG, "Failed to restore AudioManager.MODE_NORMAL: ${e.message}")
            }
        }
        activeRouteLabel = ROUTE_EARPIECE
        onAudioRouteChanged?.invoke(activeRouteLabel)
    }

    private fun hasConnectedHeadset(): Boolean {
        return try {
            audioManager.getDevices(AudioManager.GET_DEVICES_OUTPUTS)
                .any { isHeadsetType(it.type) }
        } catch (_: Exception) {
            false
        }
    }

    private fun isHeadsetType(type: Int): Boolean {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
            type == AudioDeviceInfo.TYPE_BLE_HEADSET
        ) {
            return true
        }
        return type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO ||
            type == AudioDeviceInfo.TYPE_USB_HEADSET ||
            type == AudioDeviceInfo.TYPE_WIRED_HEADSET ||
            type == AudioDeviceInfo.TYPE_WIRED_HEADPHONES
    }

    private fun stopLegacyBluetoothSco() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) {
            try {
                @Suppress("DEPRECATION")
                audioManager.isBluetoothScoOn = false
                @Suppress("DEPRECATION")
                audioManager.stopBluetoothSco()
            } catch (_: Exception) {
            }
        }
    }

    private fun applyAudioRouting(speakerRequested: Boolean) {
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                val devices = audioManager.availableCommunicationDevices
                if (speakerRequested) {
                    val speaker = devices.firstOrNull { it.type == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER }
                    if (speaker != null) {
                        audioManager.setCommunicationDevice(speaker)
                    }
                } else {
                    val preferredTypes = listOf(
                        AudioDeviceInfo.TYPE_BLE_HEADSET,
                        AudioDeviceInfo.TYPE_BLUETOOTH_SCO,
                        AudioDeviceInfo.TYPE_USB_HEADSET,
                        AudioDeviceInfo.TYPE_WIRED_HEADSET,
                        AudioDeviceInfo.TYPE_WIRED_HEADPHONES,
                        AudioDeviceInfo.TYPE_BUILTIN_EARPIECE
                    )
                    val preferred = preferredTypes.firstNotNullOfOrNull { type ->
                        devices.firstOrNull { it.type == type }
                    }
                    if (preferred != null) {
                        audioManager.setCommunicationDevice(preferred)
                    } else {
                        audioManager.clearCommunicationDevice()
                    }
                }
            } else {
                if (speakerRequested) {
                    stopLegacyBluetoothSco()
                    @Suppress("DEPRECATION")
                    audioManager.isSpeakerphoneOn = true
                } else {
                    @Suppress("DEPRECATION")
                    audioManager.isSpeakerphoneOn = false
                    val outputs = audioManager.getDevices(AudioManager.GET_DEVICES_OUTPUTS)
                    val hasBtSco = outputs.any { it.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO }
                    if (hasBtSco && isBluetoothAdapterEnabled()) {
                        @Suppress("DEPRECATION")
                        audioManager.startBluetoothSco()
                        @Suppress("DEPRECATION")
                        audioManager.isBluetoothScoOn = true
                    } else {
                        stopLegacyBluetoothSco()
                    }
                }
            }
        } catch (e: Exception) {
            Log.w(TAG, "applyAudioRouting failed: ${e.message}")
        }
        updateActiveRouteLabel()
    }

    private fun isBluetoothAdapterEnabled(): Boolean {
        return try {
            @Suppress("DEPRECATION")
            BluetoothAdapter.getDefaultAdapter()?.isEnabled == true
        } catch (_: Exception) {
            false
        }
    }

    private fun updateActiveRouteLabel() {
        val route = detectActiveRoute()
        if (route != activeRouteLabel) {
            activeRouteLabel = route
            onAudioRouteChanged?.invoke(route)
        }
    }

    private fun detectActiveRoute(): String {
        return try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                when (audioManager.communicationDevice?.type) {
                    AudioDeviceInfo.TYPE_BLE_HEADSET,
                    AudioDeviceInfo.TYPE_BLUETOOTH_SCO -> ROUTE_BLUETOOTH
                    AudioDeviceInfo.TYPE_WIRED_HEADSET,
                    AudioDeviceInfo.TYPE_WIRED_HEADPHONES,
                    AudioDeviceInfo.TYPE_USB_HEADSET -> ROUTE_HEADSET
                    AudioDeviceInfo.TYPE_BUILTIN_SPEAKER -> ROUTE_SPEAKER
                    else -> if (speakerOn.get()) ROUTE_SPEAKER else ROUTE_EARPIECE
                }
            } else {
                @Suppress("DEPRECATION")
                when {
                    audioManager.isBluetoothScoOn -> ROUTE_BLUETOOTH
                    audioManager.isSpeakerphoneOn -> ROUTE_SPEAKER
                    audioManager.getDevices(AudioManager.GET_DEVICES_OUTPUTS).any {
                        it.type == AudioDeviceInfo.TYPE_WIRED_HEADSET ||
                            it.type == AudioDeviceInfo.TYPE_WIRED_HEADPHONES ||
                            it.type == AudioDeviceInfo.TYPE_USB_HEADSET
                    } -> ROUTE_HEADSET
                    else -> ROUTE_EARPIECE
                }
            }
        } catch (_: Exception) {
            if (speakerOn.get()) ROUTE_SPEAKER else ROUTE_EARPIECE
        }
    }

    private external fun nativeCreate(): Long
    private external fun nativeDestroy(handle: Long)
    private external fun nativeStartCall(
        handle: Long,
        remoteIp: String,
        remotePort: Int,
        localPort: Int,
        txKey: ByteArray?,
        rxKey: ByteArray?,
        sessionId: ByteArray?,
        adoptedUdpFd: Int,
        udpRelayPrefix: ByteArray?,
        useWebSocketRelay: Boolean
    ): Boolean
    private external fun nativeUpdateRemoteEndpoint(
        handle: Long,
        remoteIp: String,
        remotePort: Int,
        udpRelayPrefix: ByteArray?,
        useWebSocketRelay: Boolean,
        adoptedUdpFd: Int
    )
    private external fun nativeSetMuted(handle: Long, muted: Boolean)
    private external fun nativeSetNoiseSuppressionEnabled(handle: Long, enabled: Boolean)
    private external fun nativeOnRelayPacketReceived(handle: Long, packet: ByteArray)
    private external fun nativeGetCallStats(handle: Long): LongArray?
    private external fun nativeStopCall(handle: Long)

    companion object {
        private const val TAG = "NativeVoiceEngine"
        const val ROUTE_HEADSET = "Headset"
        const val ROUTE_BLUETOOTH = "Bluetooth"
        const val ROUTE_SPEAKER = "Speaker"
        const val ROUTE_EARPIECE = "Earpiece"

        init {
            System.loadLibrary("whisperline_voice")
        }
    }
}
