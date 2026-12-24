package com.whisperline.app.service

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.net.ConnectivityManager
import android.net.Network
import android.net.wifi.WifiManager
import android.os.Binder
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import com.whisperline.app.MainActivity
import com.whisperline.app.audio.CallStats
import com.whisperline.app.audio.NativeVoiceEngine
import com.whisperline.app.audio.RingtonePlayer
import com.whisperline.app.crypto.CallLogEntry
import com.whisperline.app.crypto.CallLogManager
import com.whisperline.app.crypto.IdentityManager
import com.whisperline.app.crypto.PairedPeer
import com.whisperline.app.crypto.PairingPayload
import com.whisperline.app.network.CallConnectionState
import com.whisperline.app.network.P2PCallTransport
import com.whisperline.app.network.StunEndpoint
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.util.concurrent.atomic.AtomicBoolean

data class WhisperUiState(
    val pairedPeer: PairedPeer? = null,
    val myQrPayload: String = "",
    val safetyNumber: String? = null,
    val stunEndpoint: StunEndpoint? = null,
    val dhtStatus: String = "Idle",
    val manualInviteToken: String? = null,
    val callState: CallConnectionState = CallConnectionState.IDLE,
    val isMuted: Boolean = false,
    val isSpeakerOn: Boolean = false,
    val isNoiseSuppressionEnabled: Boolean = true,
    val callDurationSec: Long = 0L,
    val callBytesTotal: Long = 0L,
    val packetsSent: Long = 0L,
    val packetsRx: Long = 0L,
    val callStats: CallStats = CallStats(),
    val relayAddress: String = "",
    val relayConnected: Boolean = false,
    val isUsingRelay: Boolean = false,
    val totalLoggedDurationSec: Long = 0L,
    val totalLoggedBytes: Long = 0L,
    val callLogs: List<CallLogEntry> = emptyList(),
    val errorMessage: String? = null
)

object CallServiceHolder {
    private val _service = MutableStateFlow<CallForegroundService?>(null)
    val service: StateFlow<CallForegroundService?> = _service.asStateFlow()

    private val _uiState = MutableStateFlow(WhisperUiState())
    val uiState: StateFlow<WhisperUiState> = _uiState.asStateFlow()

    internal fun attach(instance: CallForegroundService) {
        _service.value = instance
    }

    internal fun detach(instance: CallForegroundService) {
        if (_service.value === instance) {
            _service.value = null
        }
    }

    internal fun publish(state: WhisperUiState) {
        _uiState.value = state
    }
}

class CallForegroundService : Service() {

    inner class LocalBinder : Binder() {
        fun getService(): CallForegroundService = this@CallForegroundService
    }

    private val binder = LocalBinder()
    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    private lateinit var identityManager: IdentityManager
    private lateinit var callLogManager: CallLogManager
    private lateinit var transport: P2PCallTransport
    private lateinit var voiceEngine: NativeVoiceEngine
    private lateinit var ringtonePlayer: RingtonePlayer
    private lateinit var notificationManager: NotificationManager
    private var wakeLock: PowerManager.WakeLock? = null
    private var screenWakeLock: PowerManager.WakeLock? = null
    private var wifiLock: WifiManager.WifiLock? = null

    private val _uiState = MutableStateFlow(WhisperUiState())
    val uiState: StateFlow<WhisperUiState> = _uiState.asStateFlow()

    private var presenceLoopJob: Job? = null
    private var presenceRefreshJob: Job? = null
    private var networkChangeJob: Job? = null
    private var outgoingCallJob: Job? = null
    private var callTimerJob: Job? = null
    private var resetEndedJob: Job? = null
    private val activeAudioStarted = AtomicBoolean(false)
    private val adoptedUdpActive = AtomicBoolean(false)

    private var connectivityManager: ConnectivityManager? = null

    @Volatile
    private var lastActiveNetwork: Network? = null

    @Volatile
    private var isBackgroundListening: Boolean = false

    @Volatile
    private var currentCallWasOutgoing: Boolean = false

    @Volatile
    private var currentCallConnected: Boolean = false

    private val wakeEventReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            val action = intent?.action ?: return
            if (action == Intent.ACTION_USER_PRESENT || action == PowerManager.ACTION_DEVICE_IDLE_MODE_CHANGED) {
                Log.d(TAG, "wakeEventReceiver: $action -> verifying relay health")
                verifyRelayHealth()
            }
        }
    }

    private val networkCallback = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: Network) {
            if (network == lastActiveNetwork) return
            lastActiveNetwork = network
            Log.d(TAG, "NetworkCallback.onAvailable: network=$network")
            scheduleNetworkChangeRefresh()
        }

        override fun onLost(network: Network) {
            if (network == lastActiveNetwork) {
                lastActiveNetwork = null
                Log.d(TAG, "NetworkCallback.onLost: network=$network")
                scheduleNetworkChangeRefresh()
            }
        }
    }

    override fun onCreate() {
        super.onCreate()
        notificationManager = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        createNotificationChannels()

        val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
        wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "WhisperLine::CallWakeLock").apply {
            setReferenceCounted(false)
        }
        @Suppress("DEPRECATION")
        screenWakeLock = pm.newWakeLock(
            PowerManager.SCREEN_BRIGHT_WAKE_LOCK or PowerManager.ACQUIRE_CAUSES_WAKEUP,
            "WhisperLine::IncomingScreenWake"
        ).apply {
            setReferenceCounted(false)
        }

        val wm = applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
        val wifiMode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            WifiManager.WIFI_MODE_FULL_LOW_LATENCY
        } else {
            @Suppress("DEPRECATION")
            WifiManager.WIFI_MODE_FULL_HIGH_PERF
        }
        wifiLock = wm?.createWifiLock(wifiMode, "WhisperLine::WifiLock")?.apply {
            setReferenceCounted(false)
        }

        identityManager = IdentityManager(this)
        callLogManager = CallLogManager(this)
        ringtonePlayer = RingtonePlayer(this)
        voiceEngine = NativeVoiceEngine(this) { err ->
            updateUiState { it.copy(errorMessage = err) }
        }.apply {
            onSpeakerStateChanged = { isSpk ->
                updateUiState { it.copy(isSpeakerOn = isSpk) }
            }
            onAudioRouteChanged = { route ->
                updateUiState { it.copy(callStats = it.callStats.copy(activeRoute = route)) }
            }
        }

        val initialUsage = callLogManager.getSummary()
        updateUiState {
            it.copy(
                totalLoggedDurationSec = initialUsage.totalDurationSec,
                totalLoggedBytes = initialUsage.totalBytes,
                callLogs = initialUsage.entries
            )
        }

        initTransport()
        reloadIdentityState()
        CallServiceHolder.attach(this)

        connectivityManager = getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
        lastActiveNetwork = connectivityManager?.activeNetwork
        try {
            connectivityManager?.registerDefaultNetworkCallback(networkCallback)
        } catch (e: Exception) {
            Log.w(TAG, "Failed to register default network callback: ${e.message}")
        }

        val wakeFilter = IntentFilter().apply {
            addAction(Intent.ACTION_USER_PRESENT)
            addAction(PowerManager.ACTION_DEVICE_IDLE_MODE_CHANGED)
        }
        try {
            ContextCompat.registerReceiver(this, wakeEventReceiver, wakeFilter, ContextCompat.RECEIVER_NOT_EXPORTED)
        } catch (e: Exception) {
            Log.w(TAG, "Failed to register wakeEventReceiver: ${e.message}")
        }

        startForegroundCompat(buildReadyNotification(), includeMic = false)

        if (_uiState.value.pairedPeer != null) {
            ServiceWatchdogReceiver.schedule(this)
            startPresenceLoop()
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_ACCEPT_CALL -> acceptIncomingCall()
            ACTION_REJECT_CALL -> rejectIncomingCall()
            ACTION_HANGUP_CALL -> hangup()
        }
        return START_STICKY
    }

    override fun onBind(intent: Intent?): IBinder = binder

    override fun onTimeout(startId: Int, fgsType: Int) {
        Log.w(TAG, "onTimeout(startId=$startId, fgsType=$fgsType): stopping service cleanly")
        stopActiveCallAudio()
        ringtonePlayer.stopAll()
        try {
            stopForeground(STOP_FOREGROUND_REMOVE)
        } catch (_: Exception) {
        }
        releaseScreenWakeLock()
        releaseWakeLock()
        releaseWifiLock()
        stopSelf(startId)
    }

    override fun onDestroy() {
        try {
            unregisterReceiver(wakeEventReceiver)
        } catch (_: Exception) {
        }
        try {
            connectivityManager?.unregisterNetworkCallback(networkCallback)
        } catch (_: Exception) {
        }
        presenceLoopJob?.cancel()
        presenceRefreshJob?.cancel()
        networkChangeJob?.cancel()
        outgoingCallJob?.cancel()
        callTimerJob?.cancel()
        resetEndedJob?.cancel()
        ringtonePlayer.destroy()
        voiceEngine.destroy()
        if (adoptedUdpActive.compareAndSet(true, false)) {
            transport.resumeUdpFromNativeMedia()
        }
        transport.close()
        releaseScreenWakeLock()
        releaseWakeLock()
        releaseWifiLock()
        serviceScope.cancel()
        CallServiceHolder.detach(this)
        super.onDestroy()
    }

    private fun initTransport() {
        transport = P2PCallTransport(identityManager, this).apply {
            onNativeRelayAudioPacket = { wlPacket ->
                voiceEngine.onRelayPacketReceived(wlPacket)
            }
            onRemoteEndpointChanged = { params ->
                if (activeAudioStarted.get()) {
                    if (params.useWebSocketRelay) {
                        voiceEngine.updateRemoteEndpoint(
                            remoteIp = params.remoteIp,
                            remotePort = params.remotePort,
                            udpRelayPrefix = params.udpRelayPrefix,
                            useWebSocketRelay = true,
                            adoptedUdpFd = -1
                        )
                        if (adoptedUdpActive.compareAndSet(true, false)) {
                            transport.resumeUdpFromNativeMedia()
                        }
                    } else {
                        val adoptedFd = if (adoptedUdpActive.compareAndSet(false, true)) {
                            val fd = transport.pauseUdpForNativeMedia()
                            if (fd < 0) {
                                adoptedUdpActive.set(false)
                            }
                            fd
                        } else {
                            -1
                        }
                        voiceEngine.updateRemoteEndpoint(
                            remoteIp = params.remoteIp,
                            remotePort = params.remotePort,
                            udpRelayPrefix = params.udpRelayPrefix,
                            useWebSocketRelay = false,
                            adoptedUdpFd = adoptedFd
                        )
                    }
                }
            }
            onIncomingRing = {
                Log.d(TAG, "onIncomingRing: wake locks + ringtone + notification (peer=${_uiState.value.pairedPeer?.label})")
                resetEndedJob?.cancel()
                presenceRefreshJob?.cancel()
                isBackgroundListening = false
                currentCallWasOutgoing = false
                currentCallConnected = false
                acquireWakeLock()
                acquireScreenWakeLock()
                updateUiState {
                    it.copy(
                        callState = CallConnectionState.RINGING_IN,
                        callDurationSec = 0L,
                        callBytesTotal = 0L,
                        packetsSent = 0L,
                        packetsRx = 0L,
                        errorMessage = null
                    )
                }
                val peerLabel = _uiState.value.pairedPeer?.label ?: "Paired Partner"
                serviceScope.launch(Dispatchers.Main) {
                    ringtonePlayer.startIncomingRingtone()
                }
                showIncomingCallNotification(peerLabel)
            }
            onCallAccepted = {
                Log.d(TAG, "onCallAccepted: partner accepted call")
            }
            onCallRejected = {
                Log.d(TAG, "onCallRejected: partner declined call")
                updateUiState { it.copy(errorMessage = "Call declined by partner.") }
            }
            onCallEnded = { reason ->
                Log.d(TAG, "onCallEnded: reason=$reason")
                handleCallEnded(reason)
            }
        }

        voiceEngine.onRelaySendPacket = { wlPacket ->
            transport.sendRawRelayPacket(wlPacket)
        }
        voiceEngine.onSignalingPacketReceived = { data, senderIp, senderPort ->
            transport.onNativeSignalingPacket(data, senderIp, senderPort)
        }

        serviceScope.launch {
            transport.state.collect { connState ->
                if (isBackgroundListening &&
                    (connState == CallConnectionState.DISCOVERING || connState == CallConnectionState.PUNCHING)
                ) {
                    return@collect
                }
                updateUiState { it.copy(callState = connState) }
                when (connState) {
                    CallConnectionState.RINGING_OUT -> ringtonePlayer.startOutgoingRingback()
                    CallConnectionState.CONNECTED -> {
                        releaseScreenWakeLock()
                        ringtonePlayer.stopAll()
                        notificationManager.cancel(NOTIFICATION_ID_INCOMING)
                        startActiveCallAudio()
                    }
                    CallConnectionState.ENDED,
                    CallConnectionState.IDLE -> ringtonePlayer.stopAll()
                    else -> Unit
                }
            }
        }

        serviceScope.launch {
            transport.relayConnected.collect { connected ->
                updateUiState { it.copy(relayConnected = connected) }
            }
        }

        serviceScope.launch {
            transport.isUsingRelay.collect { usingRelay ->
                updateUiState { it.copy(isUsingRelay = usingRelay) }
            }
        }
    }

    private fun reloadIdentityState() {
        val peer = identityManager.getPairedPeer()
        val qr = identityManager.getMyQrPayload()
        val safety = peer?.let { identityManager.getSafetyNumber(it) }
        val savedRelay = identityManager.getRelayAddress().orEmpty()
        peer?.let { transport.ensureReceiverReady(it) }
        transport.setRelayAddress(savedRelay.ifBlank { null })
        updateUiState {
            it.copy(
                pairedPeer = peer,
                myQrPayload = qr,
                safetyNumber = safety,
                relayAddress = savedRelay,
                dhtStatus = if (peer != null) "Paired • Checking network..." else "Unpaired",
                errorMessage = null
            )
        }
    }

    fun pairWithQr(qrText: String): Boolean {
        val peer = PairingPayload.decode(qrText) ?: run {
            Log.w(TAG, "pairWithQr: invalid QR payload")
            return false
        }
        Log.d(TAG, "pairWithQr: paired with ${peer.label}")
        updateUiState { it.copy(errorMessage = null) }
        identityManager.savePairedPeer(peer)
        reloadIdentityState()
        ServiceWatchdogReceiver.schedule(this)
        acquireWifiLock()
        startPresenceLoop()
        return true
    }

    fun unpair() {
        Log.d(TAG, "unpair: clearing paired peer")
        ServiceWatchdogReceiver.cancel(this)
        presenceLoopJob?.cancel()
        presenceRefreshJob?.cancel()
        releaseWifiLock()
        if (_uiState.value.callState != CallConnectionState.IDLE &&
            _uiState.value.callState != CallConnectionState.ENDED
        ) {
            hangup()
        }
        transport.stopLanDiscovery()
        identityManager.clearPairedPeer()
        isBackgroundListening = false
        updateUiState {
            it.copy(
                pairedPeer = null,
                safetyNumber = null,
                manualInviteToken = null,
                dhtStatus = "Unpaired",
                callState = CallConnectionState.IDLE,
                errorMessage = null
            )
        }
    }

    fun verifyRelayHealth() {
        serviceScope.launch {
            transport.verifyOrReconnectRelay()
        }
    }

    fun refreshPresence(forceFull: Boolean = false) {
        val peer = _uiState.value.pairedPeer ?: return
        val currentCall = _uiState.value.callState
        if (currentCall != CallConnectionState.IDLE && currentCall != CallConnectionState.ENDED) return

        presenceRefreshJob?.cancel()
        presenceRefreshJob = serviceScope.launch {
            if (!forceFull && transport.relayConnected.value) {
                Log.d(TAG, "refreshPresence: relay connected on periodic tick, verifying relay health & skipping STUN/UPnP/DHT")
                transport.verifyOrReconnectRelay()
                transport.resetToIdle()
                updateUiState {
                    it.copy(
                        dhtStatus = "Relay Connected • Standby",
                        errorMessage = null
                    )
                }
                return@launch
            }
            Log.d(TAG, "refreshPresence: starting STUN discovery for peer=${peer.label} (forceFull=$forceFull)")
            updateUiState {
                it.copy(
                    dhtStatus = "Discovering STUN endpoint...",
                    errorMessage = null
                )
            }
            val endpoint = transport.discoverLocalEndpoint()
            updateUiState {
                it.copy(
                    stunEndpoint = endpoint,
                    dhtStatus = if (endpoint != null) {
                        "STUN ${endpoint.publicIp}:${endpoint.publicPort} • Publishing DHT..."
                    } else {
                        "STUN failed • Check network"
                    }
                )
            }
            if (endpoint != null) {
                Log.d(TAG, "refreshPresence: STUN=${endpoint.publicIp}:${endpoint.publicPort}, publishing DHT")
                isBackgroundListening = true
                val ok = transport.startListeningForCall(peer, endpoint = endpoint, fetchPeerOnIdle = false)
                Log.d(TAG, "refreshPresence: DHT publish result=$ok")
                updateUiState {
                    it.copy(
                        dhtStatus = if (ok) {
                            when {
                                endpoint.upnpOpen ->
                                    "DHT Active (UPnP Open) • ${endpoint.publicIp}:${endpoint.publicPort}"
                                endpoint.isSymmetricNat ->
                                    "DHT Active (Symmetric CGNAT) • ${endpoint.publicIp}:${endpoint.publicPort}"
                                else ->
                                    "DHT Active • Listening (${endpoint.publicIp}:${endpoint.publicPort})"
                            }
                        } else {
                            "LAN Only • DHT publish failed"
                        }
                    )
                }
            } else {
                Log.w(TAG, "refreshPresence: STUN failed, starting LAN-only listening")
                isBackgroundListening = true
                transport.startListeningForCall(peer, endpoint = null, fetchPeerOnIdle = false)
            }
        }
    }

    fun startCall() {
        val peer = _uiState.value.pairedPeer ?: run {
            updateUiState { it.copy(errorMessage = "Pair with a partner first.") }
            return
        }
        Log.d(TAG, "startCall: initiating call to ${peer.label}")
        acquireWakeLock()
        outgoingCallJob?.cancel()
        resetEndedJob?.cancel()
        presenceRefreshJob?.cancel()
        isBackgroundListening = false
        currentCallWasOutgoing = true
        currentCallConnected = false
        updateUiState {
            it.copy(
                callState = CallConnectionState.DISCOVERING,
                callDurationSec = 0L,
                callBytesTotal = 0L,
                packetsSent = 0L,
                packetsRx = 0L,
                errorMessage = null
            )
        }
        outgoingCallJob = serviceScope.launch {
            try {
                val ok = transport.startOutgoingCall(peer)
                if (!ok && _uiState.value.errorMessage == null) {
                    updateUiState { it.copy(errorMessage = "Unable to reach partner.") }
                }
            } catch (e: CancellationException) {
                throw e
            }
        }
    }

    fun startCallWithManualToken(token: String) {
        val peer = _uiState.value.pairedPeer ?: run {
            updateUiState { it.copy(errorMessage = "Pair with a partner first.") }
            return
        }
        val secret = identityManager.derivePairingSecret(peer)
        val endpoint = transport.parseManualInviteToken(token, secret)
        if (endpoint == null) {
            Log.w(TAG, "startCallWithManualToken: invalid or mismatched invite token")
            updateUiState { it.copy(errorMessage = "Invalid or mismatched invite token.") }
            return
        }
        Log.d(TAG, "startCallWithManualToken: calling ${peer.label} at ${endpoint.publicIp}:${endpoint.publicPort}")
        acquireWakeLock()
        outgoingCallJob?.cancel()
        resetEndedJob?.cancel()
        presenceRefreshJob?.cancel()
        isBackgroundListening = false
        currentCallWasOutgoing = true
        currentCallConnected = false
        updateUiState {
            it.copy(
                callState = CallConnectionState.DISCOVERING,
                callDurationSec = 0L,
                callBytesTotal = 0L,
                packetsSent = 0L,
                packetsRx = 0L,
                errorMessage = null
            )
        }
        outgoingCallJob = serviceScope.launch {
            try {
                val ok = transport.startOutgoingCall(peer, manualPeerEndpoint = endpoint)
                if (!ok && _uiState.value.errorMessage == null) {
                    updateUiState { it.copy(errorMessage = "Manual invite connection failed.") }
                }
            } catch (e: CancellationException) {
                throw e
            }
        }
    }

    fun generateManualInvite() {
        val peer = _uiState.value.pairedPeer ?: run {
            updateUiState { it.copy(errorMessage = "Pair with a partner first.") }
            return
        }
        serviceScope.launch {
            updateUiState {
                it.copy(
                    dhtStatus = "Generating manual invite...",
                    errorMessage = null
                )
            }
            val endpoint = transport.discoverLocalEndpoint() ?: _uiState.value.stunEndpoint
            if (endpoint == null) {
                updateUiState {
                    it.copy(
                        errorMessage = "Cannot generate invite: STUN discovery failed.",
                        dhtStatus = "STUN unreachable"
                    )
                }
                return@launch
            }
            val secret = identityManager.derivePairingSecret(peer)
            val token = transport.createManualInviteToken(endpoint, secret)
            updateUiState {
                it.copy(
                    stunEndpoint = endpoint,
                    manualInviteToken = token,
                    dhtStatus = "Manual invite ready"
                )
            }
            isBackgroundListening = true
            transport.startListeningForCall(peer, endpoint = endpoint)
        }
    }

    fun acceptIncomingCall() {
        Log.d(TAG, "acceptIncomingCall")
        releaseScreenWakeLock()
        ringtonePlayer.stopAll()
        notificationManager.cancel(NOTIFICATION_ID_INCOMING)
        isBackgroundListening = false
        serviceScope.launch {
            transport.acceptCall()
            startActiveCallAudio()
        }
    }

    fun rejectIncomingCall() {
        Log.d(TAG, "rejectIncomingCall")
        releaseScreenWakeLock()
        releaseWakeLock()
        ringtonePlayer.stopAll()
        notificationManager.cancel(NOTIFICATION_ID_INCOMING)
        isBackgroundListening = false
        serviceScope.launch {
            transport.rejectCall()
        }
    }

    fun hangup() {
        Log.d(TAG, "hangup")
        outgoingCallJob?.cancel()
        outgoingCallJob = null
        releaseScreenWakeLock()
        ringtonePlayer.stopAll()
        notificationManager.cancel(NOTIFICATION_ID_INCOMING)
        isBackgroundListening = false
        serviceScope.launch {
            transport.hangup()
        }
        stopActiveCallAudio()
        releaseWakeLock()
    }

    fun toggleMute() {
        val next = !_uiState.value.isMuted
        voiceEngine.setMuted(next)
        updateUiState { it.copy(isMuted = next) }
    }

    fun toggleSpeaker() {
        val next = !_uiState.value.isSpeakerOn
        voiceEngine.setSpeakerphone(next)
        updateUiState { it.copy(isSpeakerOn = next) }
    }

    fun toggleNoiseSuppression() {
        val next = !_uiState.value.isNoiseSuppressionEnabled
        voiceEngine.setNoiseSuppressionEnabled(next)
        updateUiState {
            it.copy(
                isNoiseSuppressionEnabled = next,
                callStats = it.callStats.copy(noiseSuppressionEnabled = next)
            )
        }
    }

    fun clearError() {
        updateUiState { it.copy(errorMessage = null) }
    }

    fun clearCallLog() {
        val summary = callLogManager.clearLog()
        updateUiState {
            it.copy(
                totalLoggedDurationSec = summary.totalDurationSec,
                totalLoggedBytes = summary.totalBytes,
                callLogs = summary.entries
            )
        }
    }

    fun updatePeerName(newLabel: String) {
        val updated = identityManager.updatePeerLabel(newLabel) ?: return
        updateUiState { it.copy(pairedPeer = updated) }
        notificationManager.notify(NOTIFICATION_ID_READY, buildReadyNotification())
    }

    fun updateRelayAddress(address: String) {
        val cleaned = address.trim()
        identityManager.setRelayAddress(cleaned.ifEmpty { null })
        transport.setRelayAddress(cleaned.ifEmpty { null })
        updateUiState {
            it.copy(
                relayAddress = cleaned,
                relayConnected = false
            )
        }
    }

    private fun scheduleNetworkChangeRefresh() {
        networkChangeJob?.cancel()
        networkChangeJob = serviceScope.launch {
            delay(1000L)
            val state = _uiState.value.callState
            val isActiveCall = state == CallConnectionState.CONNECTED ||
                state == CallConnectionState.RINGING_IN ||
                state == CallConnectionState.RINGING_OUT
            Log.d(TAG, "scheduleNetworkChangeRefresh: network settled (state=$state), notifying transport")
            transport.onNetworkChanged()
            if (!isActiveCall && _uiState.value.pairedPeer != null) {
                refreshPresence(forceFull = true)
            }
        }
    }

    private fun startPresenceLoop() {
        acquireWifiLock()
        presenceLoopJob?.cancel()
        presenceLoopJob = serviceScope.launch {
            var isFirstTick = true
            while (isActive) {
                val peer = _uiState.value.pairedPeer
                val state = _uiState.value.callState
                if (peer != null && (state == CallConnectionState.IDLE || state == CallConnectionState.ENDED)) {
                    refreshPresence(forceFull = isFirstTick)
                    isFirstTick = false
                }
                delay(PRESENCE_REFRESH_INTERVAL_MS)
            }
        }
    }

    private fun startActiveCallAudio() {
        if (!activeAudioStarted.compareAndSet(false, true)) return
        currentCallConnected = true
        acquireWakeLock()
        acquireWifiLock()
        if (_uiState.value.callState != CallConnectionState.CONNECTED &&
            transport.state.value == CallConnectionState.CONNECTED
        ) {
            updateUiState { it.copy(callState = CallConnectionState.CONNECTED) }
        }
        startForegroundCompat(buildReadyNotification(), includeMic = hasRecordAudioPermission())

        val mediaParams = transport.getNativeMediaParams()
        if (mediaParams == null) {
            Log.e(TAG, "startActiveCallAudio: missing NativeMediaParams (session keys not ready)")
            activeAudioStarted.set(false)
            return
        }

        val adoptedFd = if (!mediaParams.useWebSocketRelay) {
            val fd = transport.pauseUdpForNativeMedia()
            if (fd >= 0) {
                adoptedUdpActive.set(true)
            }
            fd
        } else {
            -1
        }

        voiceEngine.setMuted(_uiState.value.isMuted)
        voiceEngine.setNoiseSuppressionEnabled(_uiState.value.isNoiseSuppressionEnabled)
        voiceEngine.setSpeakerphone(_uiState.value.isSpeakerOn)

        val started = voiceEngine.startCall(
            remoteIp = mediaParams.remoteIp,
            remotePort = mediaParams.remotePort,
            localPort = mediaParams.localPort,
            sessionKey = mediaParams.txKey,
            rxKey = mediaParams.rxKey,
            sessionId = mediaParams.sessionId,
            adoptedUdpFd = adoptedFd,
            udpRelayPrefix = mediaParams.udpRelayPrefix,
            useWebSocketRelay = mediaParams.useWebSocketRelay
        )
        if (!started) {
            if (adoptedUdpActive.compareAndSet(true, false)) {
                transport.resumeUdpFromNativeMedia()
            }
            activeAudioStarted.set(false)
            return
        }

        callTimerJob?.cancel()
        callTimerJob = serviceScope.launch {
            var elapsedSec = 0L
            var lastRxPackets = 0L
            while (isActive && transport.state.value == CallConnectionState.CONNECTED) {
                delay(1000L)
                if (transport.state.value != CallConnectionState.CONNECTED) break
                elapsedSec++
                val stats = voiceEngine.getCallStats()
                if (stats.packetsReceived > lastRxPackets) {
                    lastRxPackets = stats.packetsReceived
                    transport.notifyNativePeerActivity()
                }
                val bytesTotal = maxOf(
                    stats.bytesSent + stats.bytesReceived,
                    transport.getCallTxBytes() + transport.getCallRxBytes()
                )
                updateUiState {
                    it.copy(
                        callDurationSec = it.callDurationSec + 1L,
                        callBytesTotal = bytesTotal,
                        packetsSent = stats.packetsSent,
                        packetsRx = stats.packetsReceived,
                        callStats = stats
                    )
                }
                if (elapsedSec % 1800L == 0L) {
                    renewWakeLock()
                }
            }
        }
    }

    private fun stopActiveCallAudio() {
        activeAudioStarted.set(false)
        callTimerJob?.cancel()
        callTimerJob = null
        voiceEngine.stopCall()
        if (adoptedUdpActive.compareAndSet(true, false)) {
            transport.resumeUdpFromNativeMedia()
        }
        releaseWakeLock()
        startForegroundCompat(buildReadyNotification(), includeMic = false)
    }

    private fun handleCallEnded(reason: String) {
        val wasConnected = currentCallConnected
        currentCallConnected = false
        val durationSec = _uiState.value.callDurationSec
        val finalStats = voiceEngine.getCallStats()
        val txBytes = maxOf(finalStats.bytesSent, transport.getCallTxBytes())
        val rxBytes = maxOf(finalStats.bytesReceived, transport.getCallRxBytes())
        val viaRelay = transport.isUsingRelay.value || _uiState.value.isUsingRelay
        val updatedSummary = if (wasConnected || durationSec > 0L) {
            val partnerName = _uiState.value.pairedPeer?.label ?: "Paired Partner"
            callLogManager.recordCall(
                CallLogEntry(
                    timestampMs = System.currentTimeMillis(),
                    partnerName = partnerName,
                    durationSec = durationSec,
                    bytesTx = txBytes,
                    bytesRx = rxBytes,
                    isOutgoing = currentCallWasOutgoing,
                    viaRelay = viaRelay
                )
            )
        } else {
            null
        }

        notificationManager.cancel(NOTIFICATION_ID_INCOMING)
        releaseScreenWakeLock()
        stopActiveCallAudio()
        releaseWakeLock()
        voiceEngine.setSpeakerphone(false)
        isBackgroundListening = false
        updateUiState {
            it.copy(
                callState = CallConnectionState.ENDED,
                callBytesTotal = 0L,
                isMuted = false,
                isSpeakerOn = false,
                totalLoggedDurationSec = updatedSummary?.totalDurationSec ?: it.totalLoggedDurationSec,
                totalLoggedBytes = updatedSummary?.totalBytes ?: it.totalLoggedBytes,
                callLogs = updatedSummary?.entries ?: it.callLogs,
                errorMessage = if (reason == "Call ended" || reason == "Call rejected") null else reason
            )
        }
        resetEndedJob?.cancel()
        resetEndedJob = serviceScope.launch {
            delay(2000L)
            if (_uiState.value.callState == CallConnectionState.ENDED) {
                transport.resetToIdle()
                updateUiState { it.copy(callState = CallConnectionState.IDLE, callDurationSec = 0L) }
                if (_uiState.value.pairedPeer != null) {
                    refreshPresence()
                }
            }
        }
    }

    private fun updateUiState(transform: (WhisperUiState) -> WhisperUiState) {
        _uiState.update { current ->
            transform(current).also { CallServiceHolder.publish(it) }
        }
    }

    private fun hasRecordAudioPermission(): Boolean {
        return ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) ==
            PackageManager.PERMISSION_GRANTED
    }

    private fun acquireWakeLock() {
        try {
            if (wakeLock?.isHeld == false) {
                wakeLock?.acquire(60 * 60 * 1000L)
            }
        } catch (_: Exception) {
        }
    }

    private fun renewWakeLock() {
        try {
            wakeLock?.acquire(60 * 60 * 1000L)
        } catch (_: Exception) {
        }
    }

    private fun releaseWakeLock() {
        try {
            if (wakeLock?.isHeld == true) {
                wakeLock?.release()
            }
        } catch (_: Exception) {
        }
    }

    private fun acquireScreenWakeLock() {
        try {
            if (screenWakeLock?.isHeld == false) {
                screenWakeLock?.acquire(10_000L)
            }
        } catch (_: Exception) {
        }
    }

    private fun releaseScreenWakeLock() {
        try {
            if (screenWakeLock?.isHeld == true) {
                screenWakeLock?.release()
            }
        } catch (_: Exception) {
        }
    }

    private fun acquireWifiLock() {
        try {
            if (wifiLock?.isHeld == false) {
                wifiLock?.acquire()
            }
        } catch (_: Exception) {
        }
    }

    private fun releaseWifiLock() {
        try {
            if (wifiLock?.isHeld == true) {
                wifiLock?.release()
            }
        } catch (_: Exception) {
        }
    }

    private fun startForegroundCompat(notification: Notification, includeMic: Boolean) {
        when {
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE -> {
                if (includeMic) {
                    try {
                        startForeground(
                            NOTIFICATION_ID_READY,
                            notification,
                            ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE or
                                ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE or
                                ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK
                        )
                    } catch (se: SecurityException) {
                        Log.w(TAG, "startForegroundCompat: MICROPHONE/MEDIA_PLAYBACK FGS denied (${se.message}), falling back to SPECIAL_USE")
                        startForeground(
                            NOTIFICATION_ID_READY,
                            notification,
                            ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
                        )
                    }
                } else {
                    startForeground(
                        NOTIFICATION_ID_READY,
                        notification,
                        ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
                    )
                }
            }
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.R -> {
                if (includeMic) {
                    try {
                        startForeground(
                            NOTIFICATION_ID_READY,
                            notification,
                            ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE or
                                ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK
                        )
                    } catch (se: SecurityException) {
                        Log.w(TAG, "startForegroundCompat: MICROPHONE FGS denied (${se.message}), falling back")
                        startForeground(NOTIFICATION_ID_READY, notification)
                    }
                } else {
                    startForeground(NOTIFICATION_ID_READY, notification)
                }
            }
            else -> {
                startForeground(NOTIFICATION_ID_READY, notification)
            }
        }
    }

    private fun createNotificationChannels() {
        val readyChannel = NotificationChannel(
            CHANNEL_READY,
            "WhisperLine Status",
            NotificationManager.IMPORTANCE_LOW
        ).apply {
            description = "Persistent status for direct P2P call readiness"
            setShowBadge(false)
        }

        val incomingChannel = NotificationChannel(
            CHANNEL_INCOMING,
            "Incoming Calls",
            NotificationManager.IMPORTANCE_HIGH
        ).apply {
            description = "High-priority alerts for incoming WhisperLine calls"
            lockscreenVisibility = Notification.VISIBILITY_PUBLIC
            setSound(null, null)
            enableVibration(true)
        }

        notificationManager.createNotificationChannel(readyChannel)
        notificationManager.createNotificationChannel(incomingChannel)
    }

    private fun buildReadyNotification(): Notification {
        val openIntent = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
            },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        return NotificationCompat.Builder(this, CHANNEL_READY)
            .setSmallIcon(android.R.drawable.ic_menu_call)
            .setContentTitle("WhisperLine — Direct P2P Ready")
            .setContentText(_uiState.value.pairedPeer?.let { "Paired with ${it.label}" } ?: "No partner paired")
            .setOngoing(true)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setContentIntent(openIntent)
            .build()
    }

    private fun showIncomingCallNotification(peerLabel: String) {
        val fullScreenIntent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or
                Intent.FLAG_ACTIVITY_SINGLE_TOP or
                Intent.FLAG_ACTIVITY_CLEAR_TOP
            putExtra("incoming_call", true)
        }
        val pendingIntent = PendingIntent.getActivity(
            this,
            1,
            fullScreenIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val acceptActivityIntent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or
                Intent.FLAG_ACTIVITY_SINGLE_TOP or
                Intent.FLAG_ACTIVITY_CLEAR_TOP
            putExtra("incoming_call", true)
            putExtra("accept_call", true)
        }
        val acceptIntent = PendingIntent.getActivity(
            this,
            2,
            acceptActivityIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val rejectIntent = PendingIntent.getService(
            this,
            3,
            Intent(this, CallForegroundService::class.java).setAction(ACTION_REJECT_CALL),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val notification = NotificationCompat.Builder(this, CHANNEL_INCOMING)
            .setSmallIcon(android.R.drawable.sym_call_incoming)
            .setContentTitle("Incoming WhisperLine Call")
            .setContentText("$peerLabel • Direct E2EE P2P")
            .setPriority(NotificationCompat.PRIORITY_MAX)
            .setCategory(NotificationCompat.CATEGORY_CALL)
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            .setOngoing(true)
            .setSilent(true)
            .setAutoCancel(true)
            .setFullScreenIntent(pendingIntent, true)
            .setContentIntent(pendingIntent)
            .addAction(android.R.drawable.ic_menu_call, "Accept", acceptIntent)
            .addAction(android.R.drawable.ic_menu_close_clear_cancel, "Reject", rejectIntent)
            .build()

        notificationManager.notify(NOTIFICATION_ID_INCOMING, notification)

        try {
            startActivity(fullScreenIntent)
        } catch (e: Exception) {
            Log.d(TAG, "Direct startActivity blocked, relying on fullScreenIntent: ${e.message}")
        }
    }

    companion object {
        private const val TAG = "CallForegroundService"
        private const val CHANNEL_READY = "whisperline_ready"
        private const val CHANNEL_INCOMING = "whisperline_incoming_v2"
        private const val NOTIFICATION_ID_READY = 1001
        private const val NOTIFICATION_ID_INCOMING = 1002
        private const val PRESENCE_REFRESH_INTERVAL_MS = 300_000L

        const val ACTION_ACCEPT_CALL = "com.whisperline.app.ACTION_ACCEPT_CALL"
        const val ACTION_REJECT_CALL = "com.whisperline.app.ACTION_REJECT_CALL"
        const val ACTION_HANGUP_CALL = "com.whisperline.app.ACTION_HANGUP_CALL"
    }
}
