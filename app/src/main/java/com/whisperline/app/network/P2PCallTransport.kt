package com.whisperline.app.network

import android.content.Context
import android.util.Base64
import android.util.Log
import com.whisperline.app.crypto.CallCrypto
import com.whisperline.app.crypto.IdentityManager
import com.whisperline.app.crypto.PairedPeer
import com.whisperline.app.crypto.SessionKeys
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import org.bouncycastle.crypto.params.X25519PrivateKeyParameters
import java.io.Closeable
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.SocketException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.SecureRandom
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

enum class CallConnectionState {
    IDLE,
    DISCOVERING,
    PUNCHING,
    RINGING_OUT,
    RINGING_IN,
    CONNECTED,
    ENDED
}

/**
 * Snapshot of active media endpoint, session keys, and relay framing parameters
 * handed to the native C++ VoIP engine.
 */
data class NativeMediaParams(
    val remoteIp: String,
    val remotePort: Int,
    val localPort: Int,
    val txKey: ByteArray,
    val rxKey: ByteArray,
    val sessionId: ByteArray,
    val udpRelayPrefix: ByteArray?,
    val useWebSocketRelay: Boolean
)

/**
 * Coordinates STUN endpoint discovery, Mainline DHT signaling, UDP hole punching,
 * ephemeral X25519 + Ed25519 session handshake, encrypted control messages, and Opus audio transport.
 */
class P2PCallTransport(
    private val identityManager: IdentityManager,
    private val context: Context? = null
) : Closeable {

    private val scope = CoroutineScope(
        SupervisorJob() + Dispatchers.IO + CoroutineExceptionHandler { _, t ->
            Log.e(TAG, "Unhandled transport coroutine error", t)
        }
    )
    private val router = UdpSocketRouter()
    private val dhtClient = DhtClient(router, identityManager)
    private val random = SecureRandom()

    private val _state = MutableStateFlow(CallConnectionState.IDLE)
    val state: StateFlow<CallConnectionState> = _state.asStateFlow()

    private val _relayConnected = MutableStateFlow(false)
    val relayConnected: StateFlow<Boolean> = _relayConnected.asStateFlow()

    private val _isUsingRelay = MutableStateFlow(false)
    val isUsingRelay: StateFlow<Boolean> = _isUsingRelay.asStateFlow()

    var onAudioFrameReceived: ((Long, ByteArray) -> Unit)? = null
    var onNativeRelayAudioPacket: ((ByteArray) -> Unit)? = null
    var onRemoteEndpointChanged: ((NativeMediaParams) -> Unit)? = null
    var onIncomingRing: (() -> Unit)? = null
    var onCallAccepted: (() -> Unit)? = null
    var onCallRejected: (() -> Unit)? = null
    var onCallEnded: ((String) -> Unit)? = null

    @Volatile
    private var currentPeer: PairedPeer? = null

    @Volatile
    private var pairingSecret: ByteArray? = null

    @Volatile
    private var punchTag: ByteArray? = null

    @Volatile
    private var isInitiator: Boolean = false

    @Volatile
    private var localEphPriv: X25519PrivateKeyParameters? = null

    @Volatile
    private var localEphPub: ByteArray? = null

    @Volatile
    private var sessionKeys: SessionKeys? = null

    @Volatile
    private var activePeerAddress: InetSocketAddress? = null

    @Volatile
    private var punchAckDeferred: CompletableDeferred<InetSocketAddress>? = null

    @Volatile
    private var helloAckDeferred: CompletableDeferred<Unit>? = null

    private val txControlSeq = AtomicLong(1L)
    private val txAudioSeq = AtomicLong(1L)
    private val callTxBytes = AtomicLong(0L)
    private val callRxBytes = AtomicLong(0L)
    private val lastPunchEchoMs = AtomicLong(0L)
    private val lastPeerActivityMs = AtomicLong(0L)
    private val directUpgradeTimestampMs = AtomicLong(0L)
    private val rxControlWindow = ReplayWindow()
    private val rxAudioWindow = ReplayWindow()

    private var keepaliveJob: Job? = null
    private var idlePinholeJob: Job? = null
    private var activeCallJob: Job? = null
    private var directUpgradeJob: Job? = null
    private var lanListenerJob: Job? = null
    private var lanAnnouncerJob: Job? = null
    private var relayRegJob: Job? = null
    private var wsReconnectJob: Job? = null

    private val okHttpClient: OkHttpClient by lazy {
        val baseFactory = javax.net.SocketFactory.getDefault()
        val noDelayFactory = object : javax.net.SocketFactory() {
            override fun createSocket(): java.net.Socket =
                baseFactory.createSocket().apply { tcpNoDelay = true }

            override fun createSocket(host: String, port: Int): java.net.Socket =
                baseFactory.createSocket(host, port).apply { tcpNoDelay = true }

            override fun createSocket(
                host: String,
                port: Int,
                localHost: java.net.InetAddress,
                localPort: Int,
            ): java.net.Socket =
                baseFactory.createSocket(host, port, localHost, localPort).apply { tcpNoDelay = true }

            override fun createSocket(host: java.net.InetAddress, port: Int): java.net.Socket =
                baseFactory.createSocket(host, port).apply { tcpNoDelay = true }

            override fun createSocket(
                address: java.net.InetAddress,
                port: Int,
                localAddress: java.net.InetAddress,
                localPort: Int,
            ): java.net.Socket =
                baseFactory.createSocket(address, port, localAddress, localPort).apply { tcpNoDelay = true }
        }
        OkHttpClient.Builder()
            .socketFactory(noDelayFactory)
            .pingInterval(WS_PING_INTERVAL_SEC, TimeUnit.SECONDS)
            .build()
    }

    private val wsLock = Any()
    private val wsAttemptCounter = AtomicLong(0L)
    private val currentWsAttemptId = AtomicLong(0L)

    @Volatile
    private var activeWebSocket: WebSocket? = null

    @Volatile
    private var pendingWebSocket: WebSocket? = null

    @Volatile
    private var activeWsUrl: String? = null

    @Volatile
    private var wsConnecting: Boolean = false

    @Volatile
    private var wsOpenDeferred: CompletableDeferred<Boolean>? = null

    private val lastWsActivityMs = AtomicLong(0L)
    private val wsReconnectAttempt = AtomicInteger(0)

    @Volatile
    private var relayAddressString: String? = null

    @Volatile
    private var relaySocketAddr: InetSocketAddress? = null

    @Volatile
    private var roomToken: ByteArray? = null

    private val mySlot: ByteArray by lazy {
        CallCrypto.sha256(identityManager.getMyEd25519PublicKey()).copyOfRange(0, RELAY_SLOT_SIZE)
    }

    @Volatile
    private var latestLocalEndpoint: StunEndpoint? = null

    @Volatile
    private var activeUpnpMapping: UpnpMapping? = null

    @Volatile
    private var lastKnownPeerRecord: PeerEndpointRecord? = null

    @Volatile
    private var latestLanPeerEndpoint: PeerEndpointRecord? = null

    @Volatile
    private var latestLanPeerTimestampMs: Long = 0L

    @Volatile
    private var lanPairingSecret: ByteArray? = null

    @Volatile
    private var lanSocket: DatagramSocket? = null

    init {
        router.onP2PPacket = { data, sender ->
            handleIncomingPacket(data, sender)
        }
    }

    suspend fun discoverLocalEndpoint(): StunEndpoint? = withContext(Dispatchers.IO) {
        var endpoint = StunClient.discoverEndpoint(router, context) ?: return@withContext null
        val localIp = endpoint.localIp
        if (!endpoint.isSymmetricNat && localIp != null && isPrivateLanIp(localIp)) {
            val mapping = UpnpPortMapper.mapUdpPort(localIp, endpoint.localPort)
            if (mapping != null) {
                activeUpnpMapping = mapping
                val useMappedPort = mapping.externalIp == null || mapping.externalIp == endpoint.publicIp
                endpoint = endpoint.copy(
                    publicPort = if (useMappedPort) mapping.externalPort else endpoint.publicPort,
                    upnpOpen = useMappedPort
                )
            }
        }
        endpoint
    }

    private fun isPrivateLanIp(ip: String?): Boolean {
        if (ip.isNullOrBlank()) return false
        val parts = ip.split('.')
        if (parts.size != 4) return false
        val a = parts[0].toIntOrNull() ?: return false
        val b = parts[1].toIntOrNull() ?: return false
        // Exclude CGNAT 100.64.0.0/10
        if (a == 100 && b in 64..127) return false
        return (a == 192 && b == 168) ||
            (a == 172 && b in 16..31) ||
            (a == 10)
    }

    fun setRelayAddress(addr: String?) {
        val cleaned = addr?.trim()?.takeIf { it.isNotEmpty() }
        relayAddressString = cleaned
        relaySocketAddr = null
        _relayConnected.value = false
        if (cleaned == null) {
            relayRegJob?.cancel()
            relayRegJob = null
            disconnectWebSocketRelay()
            return
        }
        val wsUrl = parseWebSocketUrl(cleaned)
        if (wsUrl != null) {
            relayRegJob?.cancel()
            relayRegJob = null
            if (identityManager.getPairedPeer() != null) {
                ensureWebSocketConnected(forceReconnect = wsUrl != activeWsUrl)
            }
            return
        }
        disconnectWebSocketRelay()
        scope.launch {
            val resolved = resolveRelayAddressIfNeeded()
            if (resolved != null && identityManager.getPairedPeer() != null) {
                sendRelayRegistration()
                ensureRelayRegistrationLoop()
            }
        }
    }

    private fun hasRelayConfigured(): Boolean = !relayAddressString.isNullOrBlank()

    private fun parseWebSocketUrl(raw: String?): String? {
        val trimmed = raw?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        return when {
            trimmed.startsWith("wss://", ignoreCase = true) -> "wss://" + trimmed.substring(6)
            trimmed.startsWith("ws://", ignoreCase = true) -> "ws://" + trimmed.substring(5)
            trimmed.startsWith("https://", ignoreCase = true) -> "wss://" + trimmed.substring(8)
            trimmed.startsWith("http://", ignoreCase = true) -> "ws://" + trimmed.substring(7)
            !trimmed.contains(':') && trimmed.any { it.isLetter() } -> "wss://$trimmed"
            else -> null
        }
    }

    private fun buildRelayRegPacket(): ByteArray? {
        val token = getOrDeriveRoomToken() ?: return null
        return ByteArray(4 + RELAY_ROOM_TOKEN_SIZE + RELAY_SLOT_SIZE).apply {
            System.arraycopy(RELAY_REG_MAGIC, 0, this, 0, 4)
            System.arraycopy(token, 0, this, 4, RELAY_ROOM_TOKEN_SIZE)
            System.arraycopy(mySlot, 0, this, 4 + RELAY_ROOM_TOKEN_SIZE, RELAY_SLOT_SIZE)
        }
    }

    private fun wrapRelayForwardPacket(wlPacket: ByteArray): ByteArray? {
        val token = getOrDeriveRoomToken() ?: return null
        return ByteArray(4 + RELAY_ROOM_TOKEN_SIZE + RELAY_SLOT_SIZE + wlPacket.size).apply {
            System.arraycopy(RELAY_FWD_MAGIC, 0, this, 0, 4)
            System.arraycopy(token, 0, this, 4, RELAY_ROOM_TOKEN_SIZE)
            System.arraycopy(mySlot, 0, this, 4 + RELAY_ROOM_TOKEN_SIZE, RELAY_SLOT_SIZE)
            System.arraycopy(wlPacket, 0, this, 4 + RELAY_ROOM_TOKEN_SIZE + RELAY_SLOT_SIZE, wlPacket.size)
        }
    }

    private fun disconnectWebSocketRelay() {
        wsReconnectJob?.cancel()
        wsReconnectJob = null
        wsReconnectAttempt.set(0)
        val (prevActive, prevPending) = synchronized(wsLock) {
            currentWsAttemptId.set(wsAttemptCounter.incrementAndGet())
            wsConnecting = false
            wsOpenDeferred?.complete(false)
            wsOpenDeferred = null
            activeWsUrl = null
            val active = activeWebSocket.also { activeWebSocket = null }
            val pending = pendingWebSocket.also { pendingWebSocket = null }
            active to pending
        }
        if (prevActive != null) {
            try {
                prevActive.close(1000, "Relay closed")
            } catch (_: Exception) {
            }
        }
        if (prevPending != null && prevPending !== prevActive) {
            try {
                prevPending.close(1000, "Relay closed")
            } catch (_: Exception) {
            }
        }
        _relayConnected.value = false
    }

    private fun isWithinDirectUpgradeGracePeriod(): Boolean {
        val ts = directUpgradeTimestampMs.get()
        if (ts <= 0L) return false
        val elapsed = System.currentTimeMillis() - ts
        return elapsed in 0 until DIRECT_UPGRADE_GRACE_MS
    }

    private fun setUsingRelay(usingRelay: Boolean, reason: String) {
        val prev = _isUsingRelay.value
        if (prev != usingRelay) {
            Log.d(TAG, "isUsingRelay: $prev -> $usingRelay ($reason)")
            if (prev && !usingRelay && (
                    _state.value == CallConnectionState.CONNECTED ||
                        _state.value == CallConnectionState.RINGING_IN ||
                        _state.value == CallConnectionState.RINGING_OUT
                    )
            ) {
                directUpgradeTimestampMs.set(System.currentTimeMillis())
            }
            _isUsingRelay.value = usingRelay
            if (_state.value == CallConnectionState.CONNECTED) {
                getNativeMediaParams()?.let { params ->
                    onRemoteEndpointChanged?.invoke(params)
                }
            }
        }
    }

    private fun scheduleWebSocketReconnect() {
        synchronized(wsLock) {
            if (wsConnecting) return
        }
        if (wsReconnectJob?.isActive == true) return
        val url = parseWebSocketUrl(relayAddressString) ?: return
        if (identityManager.getPairedPeer() == null) return
        val isActiveCall = when (_state.value) {
            CallConnectionState.CONNECTED,
            CallConnectionState.RINGING_IN,
            CallConnectionState.RINGING_OUT,
            CallConnectionState.PUNCHING,
            CallConnectionState.DISCOVERING -> true
            else -> false
        }
        val attempt = wsReconnectAttempt.getAndIncrement()
        val delayMs = if (isActiveCall) {
            WS_RECONNECT_FAST_DELAY_MS
        } else {
            val backoffMs = WS_RECONNECT_DELAY_MS * (1L shl attempt.coerceAtMost(4))
            backoffMs.coerceAtMost(WS_RECONNECT_MAX_DELAY_MS)
        }
        Log.d(TAG, "scheduleWebSocketReconnect: scheduling reconnect in ${delayMs}ms (attempt=$attempt, state=${_state.value})")
        wsReconnectJob = scope.launch {
            delay(delayMs)
            wsReconnectJob = null
            if (parseWebSocketUrl(relayAddressString) == url && identityManager.getPairedPeer() != null) {
                ensureWebSocketConnected(forceReconnect = true)
            }
        }
    }

    fun verifyOrReconnectRelay() {
        if (!hasRelayConfigured()) return
        if (parseWebSocketUrl(relayAddressString) == null) return
        if (identityManager.getPairedPeer() == null) return
        if (synchronized(wsLock) { activeWebSocket == null && wsConnecting }) {
            return
        }
        val ws = activeWebSocket
        if (ws == null || !_relayConnected.value) {
            Log.d(TAG, "verifyOrReconnectRelay: reconnecting (wsNull=${ws == null}, connected=${_relayConnected.value})")
            ensureWebSocketConnected(forceReconnect = true)
            return
        }
        val regPacket = buildRelayRegPacket() ?: return
        val beforeMs = lastWsActivityMs.get()
        val sent = ws.send(ByteString.of(*regPacket))
        if (!sent) {
            Log.w(TAG, "verifyOrReconnectRelay: WLRG send returned false, forcing reconnect")
            ensureWebSocketConnected(forceReconnect = true)
            return
        }
        scope.launch {
            val deadline = System.currentTimeMillis() + WS_PROBE_TIMEOUT_MS
            while (isActive && System.currentTimeMillis() < deadline) {
                if (lastWsActivityMs.get() > beforeMs) return@launch
                delay(250L)
            }
            if (activeWebSocket === ws && lastWsActivityMs.get() <= beforeMs) {
                Log.w(TAG, "verifyOrReconnectRelay: no WLOK within ${WS_PROBE_TIMEOUT_MS}ms, forcing reconnect")
                ensureWebSocketConnected(forceReconnect = true)
            }
        }
    }

    private fun ensureWebSocketConnected(forceReconnect: Boolean = false) {
        val url = parseWebSocketUrl(relayAddressString) ?: return
        if (identityManager.getPairedPeer() == null) return

        val openDeferred = CompletableDeferred<Boolean>()
        val existingActive: WebSocket?
        val existingPending: WebSocket?
        val attemptId: Long
        synchronized(wsLock) {
            existingActive = activeWebSocket
            existingPending = pendingWebSocket
            if (!forceReconnect &&
                (existingActive != null || existingPending != null) &&
                activeWsUrl == url &&
                (_relayConnected.value || wsConnecting)
            ) {
                return
            }

            wsReconnectJob?.cancel()
            wsReconnectJob = null
            attemptId = wsAttemptCounter.incrementAndGet()
            currentWsAttemptId.set(attemptId)
            activeWebSocket = null
            pendingWebSocket = null
            _relayConnected.value = false
            activeWsUrl = url
            wsConnecting = true
            wsOpenDeferred = openDeferred
        }

        if (existingActive != null) {
            try {
                existingActive.close(1000, "Reconnecting")
            } catch (_: Exception) {
            }
        }
        if (existingPending != null && existingPending !== existingActive) {
            try {
                existingPending.close(1000, "Reconnecting")
            } catch (_: Exception) {
            }
        }

        val request = try {
            Request.Builder().url(url).build()
        } catch (e: Exception) {
            Log.w(TAG, "Invalid WebSocket relay URL: ${e.message}")
            synchronized(wsLock) {
                if (attemptId == currentWsAttemptId.get()) {
                    wsConnecting = false
                }
            }
            openDeferred.complete(false)
            return
        }

        val listener = object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                synchronized(wsLock) {
                    if (attemptId != currentWsAttemptId.get()) {
                        webSocket.close(1000, null)
                        return
                    }
                    pendingWebSocket = null
                    activeWebSocket = webSocket
                    lastWsActivityMs.set(System.currentTimeMillis())
                    wsConnecting = false
                }
                Log.d(TAG, "WebSocket relay onOpen: $url (code=${response.code})")
                openDeferred.complete(true)
                val regPacket = buildRelayRegPacket()
                if (regPacket != null) {
                    val sent = webSocket.send(ByteString.of(*regPacket))
                    if (!sent) {
                        Log.w(TAG, "WebSocket relay onOpen: failed to send initial WLRG; closing and scheduling reconnect")
                        synchronized(wsLock) {
                            if (attemptId == currentWsAttemptId.get()) {
                                if (activeWebSocket === webSocket) activeWebSocket = null
                                _relayConnected.value = false
                            }
                        }
                        try {
                            webSocket.close(1000, "WLRG send failed")
                        } catch (_: Exception) {
                        }
                        if (attemptId == currentWsAttemptId.get()) {
                            scheduleWebSocketReconnect()
                        }
                    }
                }
            }

            override fun onMessage(webSocket: WebSocket, bytes: ByteString) {
                if (attemptId != currentWsAttemptId.get()) return
                lastWsActivityMs.set(System.currentTimeMillis())
                val data = bytes.toByteArray()
                if (data.size == 4 && data.contentEquals(RELAY_OK_MAGIC)) {
                    Log.d(TAG, "WebSocket relay WLOK received; relayConnected=true")
                    wsReconnectAttempt.set(0)
                    _relayConnected.value = true
                    return
                }
                handleIncomingPacket(data, WS_RELAY_SENTINEL_ADDR, fromRelayOverride = true)
            }

            override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                synchronized(wsLock) {
                    if (attemptId != currentWsAttemptId.get()) return
                    if (pendingWebSocket === webSocket) pendingWebSocket = null
                    if (activeWebSocket === webSocket) activeWebSocket = null
                    wsConnecting = false
                    _relayConnected.value = false
                }
                Log.d(TAG, "WebSocket relay closing ($code, reason=$reason)")
                openDeferred.complete(false)
                scheduleWebSocketReconnect()
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                synchronized(wsLock) {
                    if (attemptId != currentWsAttemptId.get()) return
                    if (pendingWebSocket === webSocket) pendingWebSocket = null
                    if (activeWebSocket === webSocket) activeWebSocket = null
                    wsConnecting = false
                    _relayConnected.value = false
                }
                Log.w(TAG, "WebSocket relay failure (code=${response?.code}): ${t.message}")
                openDeferred.complete(false)
                scheduleWebSocketReconnect()
            }

            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                synchronized(wsLock) {
                    if (attemptId != currentWsAttemptId.get()) return
                    if (pendingWebSocket === webSocket) pendingWebSocket = null
                    if (activeWebSocket === webSocket) activeWebSocket = null
                    wsConnecting = false
                    _relayConnected.value = false
                }
                Log.d(TAG, "WebSocket relay closed ($code, reason=$reason)")
                openDeferred.complete(false)
                scheduleWebSocketReconnect()
            }
        }

        val newWs = okHttpClient.newWebSocket(request, listener)
        val shouldClose = synchronized(wsLock) {
            if (attemptId != currentWsAttemptId.get()) {
                true
            } else {
                if (activeWebSocket == null && wsConnecting) {
                    pendingWebSocket = newWs
                }
                false
            }
        }
        if (shouldClose) {
            try {
                newWs.close(1000, "Superseded")
            } catch (_: Exception) {
            }
        }
    }

    private fun sendWebSocketRegistration() {
        val ws = activeWebSocket ?: return
        val regPacket = buildRelayRegPacket() ?: return
        ws.send(ByteString.of(*regPacket))
    }

    private suspend fun resolveRelayAddressIfNeeded(): InetSocketAddress? {
        relaySocketAddr?.let { return it }
        val raw = relayAddressString ?: return null
        val parsed = withContext(Dispatchers.IO) { parseRelayAddress(raw) }
        if (relayAddressString == raw) {
            relaySocketAddr = parsed
        }
        return parsed
    }

    private fun parseRelayAddress(raw: String): InetSocketAddress? {
        val trimmed = raw.trim()
        if (trimmed.isEmpty()) return null

        val host: String
        val port: Int
        if (trimmed.startsWith("[")) {
            val closeIdx = trimmed.indexOf(']')
            if (closeIdx <= 1) return null
            host = trimmed.substring(1, closeIdx)
            val rest = trimmed.substring(closeIdx + 1)
            port = if (rest.startsWith(":")) {
                rest.substring(1).toIntOrNull()?.takeIf { it in 1..65535 } ?: return null
            } else if (rest.isEmpty()) {
                RELAY_DEFAULT_PORT
            } else {
                return null
            }
        } else {
            val firstColon = trimmed.indexOf(':')
            val lastColon = trimmed.lastIndexOf(':')
            if (firstColon != -1 && firstColon == lastColon) {
                host = trimmed.substring(0, firstColon).trim()
                port = trimmed.substring(firstColon + 1).trim().toIntOrNull()
                    ?.takeIf { it in 1..65535 } ?: return null
            } else {
                host = trimmed
                port = RELAY_DEFAULT_PORT
            }
        }

        if (host.isEmpty()) return null
        return try {
            InetSocketAddress(InetAddress.getByName(host), port)
        } catch (_: Exception) {
            null
        }
    }

    private fun getOrDeriveRoomToken(): ByteArray? {
        roomToken?.let { return it }
        val secret = pairingSecret ?: identityManager.getPairedPeer()?.let {
            identityManager.derivePairingSecret(it)
        } ?: return null
        return CallCrypto.hkdfSha256(
            secret,
            RELAY_ROOM_SALT,
            ByteArray(0),
            RELAY_ROOM_TOKEN_SIZE
        ).also { roomToken = it }
    }

    private suspend fun sendRelayRegistration() {
        if (parseWebSocketUrl(relayAddressString) != null) {
            ensureWebSocketConnected()
            sendWebSocketRegistration()
            return
        }
        val relayAddr = resolveRelayAddressIfNeeded() ?: return
        val packet = buildRelayRegPacket() ?: return
        router.send(packet, relayAddr)
    }

    private fun ensureRelayRegistrationLoop() {
        if (parseWebSocketUrl(relayAddressString) != null) return
        if (relayRegJob?.isActive == true) return
        relayRegJob = scope.launch {
            while (isActive) {
                delay(RELAY_REG_INTERVAL_MS)
                if (relayAddressString != null && identityManager.getPairedPeer() != null) {
                    sendRelayRegistration()
                }
            }
        }
    }

    fun getCallTxBytes(): Long = callTxBytes.get()

    fun getCallRxBytes(): Long = callRxBytes.get()

    fun notifyNativePeerActivity() {
        lastPeerActivityMs.set(System.currentTimeMillis())
    }

    private suspend fun sendPacketToPeer(wlPacket: ByteArray) {
        if (_isUsingRelay.value) {
            if (parseWebSocketUrl(relayAddressString) != null) {
                val isAudio = wlPacket.size >= 3 && wlPacket[2] == PKT_AUDIO
                val ws = activeWebSocket
                if (!_relayConnected.value || ws == null) {
                    if (isAudio) return
                    Log.w(TAG, "sendPacketToPeer: WebSocket relay not ready (wsNull=${ws == null}, connected=${_relayConnected.value}); scheduling reconnect")
                    scheduleWebSocketReconnect()
                    return
                }
                if (isAudio && ws.queueSize() > WS_MAX_AUDIO_QUEUE_BYTES) {
                    return
                }
                val wrapped = wrapRelayForwardPacket(wlPacket) ?: return
                val queued = ws.send(ByteString.of(*wrapped))
                if (queued) {
                    if (_state.value == CallConnectionState.CONNECTED) {
                        callTxBytes.addAndGet((24 + wlPacket.size).toLong())
                    }
                } else {
                    Log.w(TAG, "sendPacketToPeer: WebSocket send returned false; triggering fast reconnect")
                    _relayConnected.value = false
                    scheduleWebSocketReconnect()
                }
                return
            }
            val relayAddr = relaySocketAddr
            if (relayAddr != null) {
                val wrapped = wrapRelayForwardPacket(wlPacket) ?: return
                router.send(wrapped, relayAddr)
                if (_state.value == CallConnectionState.CONNECTED) {
                    callTxBytes.addAndGet((24 + wlPacket.size).toLong())
                }
                return
            }
        }
        val target = activePeerAddress ?: return
        router.send(wlPacket, target)
        if (_state.value == CallConnectionState.CONNECTED) {
            callTxBytes.addAndGet(wlPacket.size.toLong())
        }
    }

    fun onNetworkChanged() {
        val currentState = _state.value
        Log.d(TAG, "onNetworkChanged: clearing cached endpoints and rebinding UDP socket (state=$currentState)")
        val prevMapping = activeUpnpMapping
        activeUpnpMapping = null
        if (prevMapping != null) {
            scope.launch {
                UpnpPortMapper.removePortMapping(prevMapping)
            }
        }
        latestLanPeerEndpoint = null
        latestLanPeerTimestampMs = 0L
        latestLocalEndpoint = null
        _relayConnected.value = false
        if (currentState == CallConnectionState.IDLE || currentState == CallConnectionState.ENDED) {
            activePeerAddress = null
        }
        router.rebind()
        val activeLanSecret = lanPairingSecret
        if (activeLanSecret != null) {
            lanListenerJob?.cancel()
            lanListenerJob = null
            try {
                lanSocket?.close()
            } catch (_: Exception) {
            }
            lanSocket = null
            ensureLanDiscoveryStarted(activeLanSecret)
        }
        val inActiveCall = currentState == CallConnectionState.CONNECTED ||
            currentState == CallConnectionState.RINGING_IN ||
            currentState == CallConnectionState.RINGING_OUT
        if (relayAddressString != null && identityManager.getPairedPeer() != null) {
            if (parseWebSocketUrl(relayAddressString) != null) {
                ensureWebSocketConnected(forceReconnect = true)
                if (inActiveCall) {
                    if (!_isUsingRelay.value) {
                        setUsingRelay(true, "mid-call network switch")
                    }
                    scope.launch {
                        val ready = withTimeoutOrNull(WS_CONNECT_WAIT_MS) {
                            _relayConnected.first { it }
                        } == true
                        if (ready) {
                            sendControl(CTRL_KEEPALIVE)
                        }
                    }
                }
            } else {
                scope.launch {
                    relaySocketAddr = null
                    val relayAddr = resolveRelayAddressIfNeeded()
                    if (relayAddr != null) {
                        if (inActiveCall) {
                            setUsingRelay(true, "mid-call network switch (UDP relay)")
                            activePeerAddress = relayAddr
                        }
                        sendRelayRegistration()
                        ensureRelayRegistrationLoop()
                    }
                }
            }
        }
    }

    suspend fun startOutgoingCall(
        peer: PairedPeer,
        manualPeerEndpoint: PeerEndpointRecord? = null
    ): Boolean = withContext(Dispatchers.IO) {
        try {
            ensureActive()
            Log.d(TAG, "startOutgoingCall: peer=${peer.label}, manual=${manualPeerEndpoint != null}")
            prepareSession(peer, initiator = true)
            _state.value = CallConnectionState.DISCOVERING

            val cachedEndpoint = latestLocalEndpoint
            val fastRelayAvailable = manualPeerEndpoint == null && _relayConnected.value
            val localEndpoint = if (fastRelayAvailable) {
                cachedEndpoint
            } else {
                cachedEndpoint ?: discoverLocalEndpoint()
            }
            ensureActive()
            if (localEndpoint != null) {
                latestLocalEndpoint = localEndpoint
            }
            val secret = pairingSecret ?: return@withContext false

            ensureLanDiscoveryStarted(secret)
            if (localEndpoint != null) {
                broadcastLanEndpoint(localEndpoint, secret)
            }
            if (relayAddressString != null) {
                sendRelayRegistration()
                ensureRelayRegistrationLoop()
            }

            if (localEndpoint != null) {
                Log.d(TAG, "startOutgoingCall: STUN ${localEndpoint.publicIp}:${localEndpoint.publicPort} (local ${localEndpoint.localIp}:${localEndpoint.localPort})")
                scope.launch {
                    dhtClient.publishEndpoint(localEndpoint, peer, secret)
                }
            } else if (!fastRelayAvailable) {
                Log.w(TAG, "startOutgoingCall: STUN failed, continuing with LAN/DHT lookup")
            }

            var peerRecord: PeerEndpointRecord? = manualPeerEndpoint
            var directReady = false

            if (peerRecord != null) {
                lastKnownPeerRecord = peerRecord
                _state.value = CallConnectionState.PUNCHING
                directReady = performHolePunch(peerRecord)
                ensureActive()
            } else {
                val lanPeerRecord = getFreshLanPeerEndpoint(localEndpoint?.localIp ?: StunClient.getLocalIpv4(context))
                if (lanPeerRecord != null) {
                    Log.d(TAG, "startOutgoingCall: using fresh LAN endpoint ${lanPeerRecord.localIp}:${lanPeerRecord.localPort}")
                    peerRecord = lanPeerRecord
                    lastKnownPeerRecord = lanPeerRecord
                    _state.value = CallConnectionState.PUNCHING
                    directReady = if (hasRelayConfigured()) {
                        withTimeoutOrNull(400L) { performHolePunch(lanPeerRecord) } == true
                    } else {
                        performHolePunch(lanPeerRecord)
                    }
                    ensureActive()
                } else if (fastRelayAvailable) {
                    // Instant ~100 ms call setup over already-connected relay; direct P2P upgrade runs
                    // automatically in the background once encrypted candidates are exchanged.
                    Log.i(TAG, "startOutgoingCall: relay connected, starting instant relay ring + background direct P2P upgrade")
                } else if (hasRelayConfigured()) {
                    val directResult = withTimeoutOrNull(1_500L) {
                        val fetched = fetchPeerEndpointWithRetry(peer, secret)
                        ensureActive()
                        if (fetched != null) {
                            peerRecord = fetched
                            lastKnownPeerRecord = fetched
                            _state.value = CallConnectionState.PUNCHING
                            performHolePunch(fetched)
                        } else {
                            Log.w(TAG, "startOutgoingCall: peer endpoint not found")
                            false
                        }
                    }
                    ensureActive()
                    directReady = directResult == true
                } else {
                    val fetched = fetchPeerEndpointWithRetry(peer, secret)
                    ensureActive()
                    if (fetched != null) {
                        peerRecord = fetched
                        lastKnownPeerRecord = fetched
                        _state.value = CallConnectionState.PUNCHING
                        directReady = performHolePunch(fetched)
                        ensureActive()
                    } else {
                        Log.w(TAG, "startOutgoingCall: peer endpoint not found")
                    }
                }
            }

            if (!isInitiator ||
                _state.value == CallConnectionState.RINGING_IN ||
                _state.value == CallConnectionState.CONNECTED
            ) {
                return@withContext true
            }

            if (!directReady) {
                val wsUrl = parseWebSocketUrl(relayAddressString)
                if (wsUrl != null) {
                    Log.i(TAG, "startOutgoingCall: starting via WebSocket relay $wsUrl")
                    setUsingRelay(true, "startOutgoingCall WS relay")
                    activePeerAddress = WS_RELAY_SENTINEL_ADDR
                    ensureWebSocketConnected()
                    if (!_relayConnected.value) {
                        withTimeoutOrNull(WS_CONNECT_WAIT_MS) {
                            _relayConnected.first { it }
                        }
                    }
                    sendWebSocketRegistration()
                } else {
                    val relayAddr = resolveRelayAddressIfNeeded()
                    if (relayAddr != null) {
                        Log.i(TAG, "startOutgoingCall: starting via UDP relay $relayAddr")
                        setUsingRelay(true, "startOutgoingCall UDP relay")
                        activePeerAddress = relayAddr
                        sendRelayRegistration()
                        ensureRelayRegistrationLoop()
                    } else {
                        val reason = if (peerRecord == null) "Peer endpoint not found" else "NAT hole punch timed out"
                        Log.w(TAG, "startOutgoingCall: $reason (no relay configured)")
                        endCallInternal(reason)
                        return@withContext false
                    }
                }
            }

            if (!isInitiator ||
                _state.value == CallConnectionState.RINGING_IN ||
                _state.value == CallConnectionState.CONNECTED
            ) {
                return@withContext true
            }

            val handshakeOk = performInitiatorHandshake()
            ensureActive()
            if (!handshakeOk) {
                Log.w(TAG, "startOutgoingCall: handshake failed")
                endCallInternal("Handshake failed")
                return@withContext false
            }

            _state.value = CallConnectionState.RINGING_OUT
            lastPeerActivityMs.set(System.currentTimeMillis())
            startKeepaliveLoop()
            sendControl(CTRL_RING)
            if (_isUsingRelay.value) {
                sendLocalCandidatesOverRelay()
            }
            Log.d(TAG, "startOutgoingCall: ringing out to $activePeerAddress (usingRelay=${_isUsingRelay.value})")
            true
        } catch (e: CancellationException) {
            Log.d(TAG, "startOutgoingCall: cancelled")
            throw e
        }
    }

    suspend fun startListeningForCall(
        peer: PairedPeer,
        manualPeerEndpoint: PeerEndpointRecord? = null,
        endpoint: StunEndpoint? = null,
        fetchPeerOnIdle: Boolean = true
    ): Boolean = withContext(Dispatchers.IO) {
        val currentState = _state.value
        if (currentState == CallConnectionState.RINGING_IN ||
            currentState == CallConnectionState.RINGING_OUT ||
            currentState == CallConnectionState.CONNECTED
        ) {
            Log.d(TAG, "startListeningForCall: skipping reset while in state=$currentState")
            return@withContext true
        }
        Log.d(TAG, "startListeningForCall: peer=${peer.label}, providedEndpoint=${endpoint != null}")
        prepareSession(peer, initiator = false)
        _state.value = CallConnectionState.DISCOVERING

        val localEndpoint = endpoint ?: discoverLocalEndpoint()
        latestLocalEndpoint = localEndpoint
        val secret = pairingSecret ?: return@withContext false

        ensureLanDiscoveryStarted(secret)
        broadcastLanEndpoint(localEndpoint, secret)
        if (relayAddressString != null) {
            sendRelayRegistration()
            ensureRelayRegistrationLoop()
        }

        val dhtPublished = if (localEndpoint != null) {
            dhtClient.publishEndpoint(localEndpoint, peer, secret).also { ok ->
                Log.d(TAG, "startListeningForCall: DHT publish=$ok")
            }
        } else {
            Log.w(TAG, "startListeningForCall: no STUN endpoint, skipping DHT publish (LAN only)")
            false
        }

        val peerRecord = manualPeerEndpoint ?: if (fetchPeerOnIdle) {
            fetchPeerEndpointWithRetry(peer, secret)
        } else {
            null
        }
        if (peerRecord != null) {
            lastKnownPeerRecord = peerRecord
            _state.value = CallConnectionState.PUNCHING
            performHolePunch(peerRecord)
        } else {
            Log.d(TAG, "startListeningForCall: no peer endpoint yet, waiting for incoming punch/hello")
        }

        if (_state.value != CallConnectionState.RINGING_IN &&
            _state.value != CallConnectionState.RINGING_OUT &&
            _state.value != CallConnectionState.CONNECTED
        ) {
            _state.value = CallConnectionState.IDLE
            startIdlePinholeKeepalive()
        }

        dhtPublished
    }

    suspend fun acceptCall() {
        if (_state.value != CallConnectionState.RINGING_IN) return
        _state.value = CallConnectionState.CONNECTED
        lastPeerActivityMs.set(System.currentTimeMillis())
        sendControl(CTRL_ACCEPT)
        if (_isUsingRelay.value) {
            sendLocalCandidatesOverRelay()
        }
        scope.launch {
            repeat(2) {
                delay(200L)
                if (_state.value == CallConnectionState.CONNECTED) {
                    sendControl(CTRL_ACCEPT)
                }
            }
        }
        startKeepaliveLoop()
    }

    suspend fun rejectCall() {
        if (_state.value == CallConnectionState.RINGING_IN) {
            repeat(3) { idx ->
                sendControl(CTRL_REJECT)
                if (idx < 2) delay(80L)
            }
        }
        endCallInternal("Call rejected")
    }

    suspend fun hangup() {
        if (_state.value != CallConnectionState.ENDED && _state.value != CallConnectionState.IDLE) {
            repeat(3) { idx ->
                sendControl(CTRL_HANGUP)
                if (idx < 2) delay(80L)
            }
        }
        endCallInternal("Call ended")
    }

    /**
     * Returns the current remote endpoint, session AEAD keys, and relay framing configuration
     * required to start or update the native C++ VoIP engine.
     */
    fun getNativeMediaParams(): NativeMediaParams? {
        val keys = sessionKeys ?: return null
        val usingRelay = _isUsingRelay.value
        val isWsRelay = usingRelay && parseWebSocketUrl(relayAddressString) != null
        val udpRelayAddr = if (usingRelay && !isWsRelay) relaySocketAddr else null
        val targetAddr = when {
            isWsRelay -> null
            udpRelayAddr != null -> udpRelayAddr
            else -> activePeerAddress
        }
        val udpRelayPrefix = if (udpRelayAddr != null) {
            val token = getOrDeriveRoomToken()
            if (token != null) {
                ByteArray(4 + RELAY_ROOM_TOKEN_SIZE + RELAY_SLOT_SIZE).apply {
                    System.arraycopy(RELAY_FWD_MAGIC, 0, this, 0, 4)
                    System.arraycopy(token, 0, this, 4, RELAY_ROOM_TOKEN_SIZE)
                    System.arraycopy(mySlot, 0, this, 4 + RELAY_ROOM_TOKEN_SIZE, RELAY_SLOT_SIZE)
                }
            } else {
                null
            }
        } else {
            null
        }
        return NativeMediaParams(
            remoteIp = targetAddr?.address?.hostAddress.orEmpty(),
            remotePort = targetAddr?.port ?: 0,
            localPort = router.localPort,
            txKey = keys.txKey.copyOf(),
            rxKey = keys.rxKey.copyOf(),
            sessionId = keys.sessionId.copyOf(),
            udpRelayPrefix = udpRelayPrefix,
            useWebSocketRelay = isWsRelay
        )
    }

    /**
     * Pauses the Kotlin UDP receive loop and returns a dup'd socket FD for the native C++ poll() thread.
     */
    fun pauseUdpForNativeMedia(): Int = router.pauseForNativeTransport()

    /**
     * Resumes the Kotlin UDP receive loop once the native C++ engine has closed its dup'd FD.
     */
    fun resumeUdpFromNativeMedia() {
        router.resumeFromNativeTransport()
    }

    /**
     * Forwards non-audio packets (PKT_CONTROL, STUN, DHT, WLOK) received by the native C++ poll() loop
     * back into UdpSocketRouter's signaling demultiplexer.
     */
    fun onNativeSignalingPacket(data: ByteArray, senderIp: String, senderPort: Int) {
        if (data.size == 4 && data.contentEquals(RELAY_OK_MAGIC)) {
            _relayConnected.value = true
            return
        }
        try {
            val addr = InetSocketAddress(InetAddress.getByName(senderIp), senderPort)
            router.dispatchExternalPacket(data, addr)
        } catch (e: Exception) {
            Log.w(TAG, "onNativeSignalingPacket: invalid sender $senderIp:$senderPort: ${e.message}")
        }
    }

    /**
     * Sends an already-encrypted WhisperLine audio packet produced by native C++ over the active WebSocket relay.
     */
    fun sendRawRelayPacket(wlPacket: ByteArray) {
        if (_state.value != CallConnectionState.CONNECTED) return
        val ws = activeWebSocket
        if (!_relayConnected.value || ws == null) return
        if (ws.queueSize() > WS_MAX_AUDIO_QUEUE_BYTES) return
        val wrapped = wrapRelayForwardPacket(wlPacket) ?: return
        val queued = ws.send(ByteString.of(*wrapped))
        if (queued) {
            callTxBytes.addAndGet((24 + wlPacket.size).toLong())
        } else {
            _relayConnected.value = false
            scheduleWebSocketReconnect()
        }
    }

    suspend fun sendAudioFrame(opusFrame: ByteArray) {
        if (_state.value != CallConnectionState.CONNECTED) return
        val keys = sessionKeys ?: return
        if (!_isUsingRelay.value && activePeerAddress == null) return

        val seq = txAudioSeq.getAndIncrement()
        val header = buildSessionHeader(PKT_AUDIO, keys.sessionId, seq)
        val nonce = CallCrypto.buildNonce(PKT_AUDIO, seq)
        val encrypted = CallCrypto.aeadEncrypt(keys.txKey, nonce, opusFrame, aad = header)

        val packet = ByteArray(header.size + encrypted.size)
        System.arraycopy(header, 0, packet, 0, header.size)
        System.arraycopy(encrypted, 0, packet, header.size, encrypted.size)
        sendPacketToPeer(packet)
    }

    fun createManualInviteToken(endpoint: StunEndpoint, pairingSecret: ByteArray): String =
        Companion.createManualInviteToken(endpoint, pairingSecret)

    fun parseManualInviteToken(token: String, pairingSecret: ByteArray): PeerEndpointRecord? =
        Companion.parseManualInviteToken(token, pairingSecret)

    fun ensureReceiverReady(peer: PairedPeer) {
        if (currentPeer == null || localEphPriv == null || localEphPub == null || pairingSecret == null) {
            val secret = identityManager.derivePairingSecret(peer)
            val (ephPriv, ephPub) = CallCrypto.generateEphemeralKeyPair()
            currentPeer = peer
            pairingSecret = secret
            roomToken = CallCrypto.hkdfSha256(secret, RELAY_ROOM_SALT, ByteArray(0), RELAY_ROOM_TOKEN_SIZE)
            punchTag = CallCrypto.hkdfSha256(secret, PUNCH_TAG_SALT, ByteArray(0), PUNCH_TAG_SIZE)
            localEphPriv = ephPriv
            localEphPub = ephPub
            Log.d(TAG, "ensureReceiverReady: initialized receiver session state for peer=${peer.label}")
        }
    }

    private fun prepareSession(peer: PairedPeer, initiator: Boolean) {
        keepaliveJob?.cancel()
        idlePinholeJob?.cancel()
        activeCallJob?.cancel()
        directUpgradeJob?.cancel()
        directUpgradeJob = null

        val secret = identityManager.derivePairingSecret(peer)
        val (ephPriv, ephPub) = CallCrypto.generateEphemeralKeyPair()

        currentPeer = peer
        pairingSecret = secret
        roomToken = CallCrypto.hkdfSha256(secret, RELAY_ROOM_SALT, ByteArray(0), RELAY_ROOM_TOKEN_SIZE)
        punchTag = CallCrypto.hkdfSha256(secret, PUNCH_TAG_SALT, ByteArray(0), PUNCH_TAG_SIZE)
        isInitiator = initiator
        localEphPriv = ephPriv
        localEphPub = ephPub
        sessionKeys = null
        activePeerAddress = null
        setUsingRelay(false, "prepareSession")
        txControlSeq.set(1L)
        txAudioSeq.set(1L)
        callTxBytes.set(0L)
        callRxBytes.set(0L)
        lastPunchEchoMs.set(0L)
        lastPeerActivityMs.set(0L)
        directUpgradeTimestampMs.set(0L)
        rxControlWindow.reset()
        rxAudioWindow.reset()
    }

    private suspend fun fetchPeerEndpointWithRetry(
        peer: PairedPeer,
        secret: ByteArray
    ): PeerEndpointRecord? {
        val myLocalIp = latestLocalEndpoint?.localIp ?: StunClient.getLocalIpv4(context)
        getFreshLanPeerEndpoint(myLocalIp)?.let { lan ->
            Log.d(TAG, "fetchPeerEndpointWithRetry: using fresh same-subnet LAN endpoint ${lan.localIp}:${lan.localPort}")
            return lan
        }

        repeat(3) { attempt ->
            val currentLocalIp = latestLocalEndpoint?.localIp ?: StunClient.getLocalIpv4(context)
            getFreshLanPeerEndpoint(currentLocalIp)?.let { lan ->
                Log.d(TAG, "fetchPeerEndpointWithRetry: using fresh same-subnet LAN endpoint on attempt ${attempt + 1}")
                return lan
            }
            val record = dhtClient.fetchPeerEndpoint(peer, secret)
            if (record != null) {
                Log.d(TAG, "fetchPeerEndpointWithRetry: DHT returned ${record.publicIp}:${record.publicPort} on attempt ${attempt + 1}")
                return record
            }
            if (attempt < 2) delay(1000L)
        }
        Log.w(TAG, "fetchPeerEndpointWithRetry: failed to find peer endpoint via LAN or DHT")
        return null
    }

    private fun getFreshLanPeerEndpoint(myLocalIp: String?): PeerEndpointRecord? {
        val record = latestLanPeerEndpoint ?: return null
        val ageMs = System.currentTimeMillis() - latestLanPeerTimestampMs
        if (ageMs !in 0..LAN_ENDPOINT_MAX_AGE_MS) return null
        if (!isSameSubnet(record.localIp, myLocalIp)) return null
        return record
    }

    private fun isSameSubnet(ipA: String?, ipB: String?): Boolean {
        if (ipA.isNullOrBlank() || ipB.isNullOrBlank()) return false
        val partsA = ipA.split('.')
        val partsB = ipB.split('.')
        if (partsA.size != 4 || partsB.size != 4) return false
        return try {
            val addrA = InetAddress.getByName(ipA)
            val addrB = InetAddress.getByName(ipB)
            addrA.isSiteLocalAddress && addrB.isSiteLocalAddress &&
                partsA[0] == partsB[0] && partsA[1] == partsB[1] && partsA[2] == partsB[2]
        } catch (_: Exception) {
            false
        }
    }

    private fun ensureLanDiscoveryStarted(secret: ByteArray) {
        lanPairingSecret = secret

        if (lanListenerJob?.isActive != true) {
            lanListenerJob = scope.launch {
                var socket: DatagramSocket? = null
                try {
                    socket = DatagramSocket(null).apply {
                        broadcast = true
                        reuseAddress = true
                        bind(InetSocketAddress(LAN_DISCOVERY_PORT))
                    }
                    lanSocket = socket
                    Log.d(TAG, "LAN discovery listener bound on port $LAN_DISCOVERY_PORT")

                    val buffer = ByteArray(1024)
                    while (isActive && !socket.isClosed) {
                        val packet = DatagramPacket(buffer, buffer.size)
                        socket.receive(packet)
                        val len = packet.length
                        if (len < LAN_MAGIC.size + NONCE_SIZE + 16) continue

                        val data = buffer.copyOf(len)
                        if (!hasLanMagic(data)) continue

                        val activeSecret = lanPairingSecret ?: continue
                        val recordKey = DhtClient.deriveRecordKey(activeSecret)
                        val nonce = data.copyOfRange(LAN_MAGIC.size, LAN_MAGIC.size + NONCE_SIZE)
                        val ciphertext = data.copyOfRange(LAN_MAGIC.size + NONCE_SIZE, len)
                        val plaintext = CallCrypto.aeadDecrypt(
                            key32 = recordKey,
                            nonce12 = nonce,
                            ciphertext = ciphertext,
                            aad = LAN_MAGIC
                        ) ?: continue

                        val record = PeerEndpointRecord.fromBencodeBytes(plaintext) ?: continue
                        val myLocalIp = StunClient.getLocalIpv4(context)
                        if (record.localIp != null && record.localIp == myLocalIp && record.localPort == router.localPort) {
                            continue
                        }

                        latestLanPeerEndpoint = record
                        latestLanPeerTimestampMs = System.currentTimeMillis()
                        Log.d(TAG, "LAN discovery: cached peer ${record.localIp}:${record.localPort} (public ${record.publicIp}:${record.publicPort})")
                    }
                } catch (_: SocketException) {
                    // Expected when socket is closed.
                } catch (e: Exception) {
                    Log.w(TAG, "LAN discovery listener error: ${e.message}")
                } finally {
                    try {
                        socket?.close()
                    } catch (_: Exception) {
                    }
                    if (lanSocket === socket) {
                        lanSocket = null
                    }
                }
            }
        }

        if (lanAnnouncerJob?.isActive != true) {
            lanAnnouncerJob = scope.launch {
                while (isActive) {
                    delay(LAN_BROADCAST_INTERVAL_MS)
                    val activeSecret = lanPairingSecret ?: continue
                    broadcastLanEndpoint(latestLocalEndpoint, activeSecret)
                }
            }
        }
    }

    private suspend fun broadcastLanEndpoint(endpoint: StunEndpoint?, secret: ByteArray) {
        withContext(Dispatchers.IO) {
            val localIp = endpoint?.localIp ?: StunClient.getLocalIpv4(context)
            if (!isPrivateLanIp(localIp)) return@withContext
            val localPort = endpoint?.localPort ?: router.localPort
            val publicIp = endpoint?.publicIp ?: localIp ?: return@withContext
            val publicPort = endpoint?.publicPort ?: localPort

            val record = PeerEndpointRecord(
                publicIp = publicIp,
                publicPort = publicPort,
                localIp = localIp,
                localPort = localPort,
                timestamp = System.currentTimeMillis()
            )
            val recordKey = DhtClient.deriveRecordKey(secret)
            val nonce = ByteArray(NONCE_SIZE).also { random.nextBytes(it) }
            val encrypted = CallCrypto.aeadEncrypt(
                key32 = recordKey,
                nonce12 = nonce,
                plaintext = record.toBencodeBytes(),
                aad = LAN_MAGIC
            )

            val payload = ByteArray(LAN_MAGIC.size + NONCE_SIZE + encrypted.size).apply {
                System.arraycopy(LAN_MAGIC, 0, this, 0, LAN_MAGIC.size)
                System.arraycopy(nonce, 0, this, LAN_MAGIC.size, NONCE_SIZE)
                System.arraycopy(encrypted, 0, this, LAN_MAGIC.size + NONCE_SIZE, encrypted.size)
            }

            try {
                val broadcastAddr = InetAddress.getByName("255.255.255.255")
                val packet = DatagramPacket(payload, payload.size, broadcastAddr, LAN_DISCOVERY_PORT)
                val activeSock = lanSocket
                if (activeSock != null && !activeSock.isClosed) {
                    activeSock.send(packet)
                } else {
                    DatagramSocket().use { tempSock ->
                        tempSock.broadcast = true
                        tempSock.send(packet)
                    }
                }
                Log.d(TAG, "LAN discovery: broadcast endpoint local=$localIp:$localPort public=$publicIp:$publicPort")
            } catch (e: Exception) {
                Log.w(TAG, "LAN discovery broadcast failed: ${e.message}")
            }
        }
    }

    private fun hasLanMagic(data: ByteArray): Boolean {
        if (data.size < LAN_MAGIC.size) return false
        for (i in LAN_MAGIC.indices) {
            if (data[i] != LAN_MAGIC[i]) return false
        }
        return true
    }

    fun stopLanDiscovery() {
        idlePinholeJob?.cancel()
        idlePinholeJob = null
        relayRegJob?.cancel()
        relayRegJob = null
        disconnectWebSocketRelay()
        _relayConnected.value = false
        roomToken = null
        lastKnownPeerRecord = null
        lanAnnouncerJob?.cancel()
        lanAnnouncerJob = null
        lanListenerJob?.cancel()
        lanListenerJob = null
        try {
            lanSocket?.close()
        } catch (_: Exception) {
        }
        lanSocket = null
        lanPairingSecret = null
        latestLanPeerEndpoint = null
        latestLanPeerTimestampMs = 0L
    }

    private fun buildPunchPacket(tag: ByteArray): ByteArray =
        ByteArray(3 + tag.size).apply {
            this[0] = WL_MAGIC_0
            this[1] = WL_MAGIC_1
            this[2] = PKT_PUNCH
            System.arraycopy(tag, 0, this, 3, tag.size)
        }

    private fun buildPunchTargets(
        record: PeerEndpointRecord,
        includePredictionWindow: Boolean
    ): List<InetSocketAddress> = buildList {
        val seen = HashSet<InetSocketAddress>()
        fun addTarget(ip: String, port: Int) {
            if (port !in 1..65535) return
            try {
                val addr = InetSocketAddress(InetAddress.getByName(ip), port)
                if (seen.add(addr)) add(addr)
            } catch (_: Exception) {
            }
        }

        addTarget(record.publicIp, record.publicPort)
        if (includePredictionWindow && record.publicPort > 2) {
            for (delta in -2..2) {
                if (delta == 0) continue
                val candidatePort = record.publicPort + delta
                if (candidatePort in 1..65535) {
                    addTarget(record.publicIp, candidatePort)
                }
            }
        }
        if (!record.localIp.isNullOrBlank() && record.localPort in 1..65535) {
            addTarget(record.localIp, record.localPort)
        }
    }

    private fun startIdlePinholeKeepalive() {
        idlePinholeJob?.cancel()
        if (_relayConnected.value || latestLocalEndpoint?.isSymmetricNat == true) {
            Log.d(TAG, "startIdlePinholeKeepalive: skipped (relayConnected=${_relayConnected.value}, symmetric=${latestLocalEndpoint?.isSymmetricNat})")
            return
        }
        idlePinholeJob = scope.launch {
            while (isActive) {
                delay(IDLE_PINHOLE_KEEPALIVE_INTERVAL_MS)
                if (_relayConnected.value || latestLocalEndpoint?.isSymmetricNat == true) {
                    continue
                }
                val current = _state.value
                if (current != CallConnectionState.IDLE) {
                    if (current == CallConnectionState.ENDED) break
                    continue
                }
                val tag = punchTag ?: continue
                val localIp = latestLocalEndpoint?.localIp ?: StunClient.getLocalIpv4(context)
                val record = getFreshLanPeerEndpoint(localIp) ?: lastKnownPeerRecord
                val targets = if (record != null) {
                    buildPunchTargets(record, includePredictionWindow = false)
                } else {
                    listOfNotNull(activePeerAddress)
                }
                if (targets.isEmpty()) continue
                val punchPacket = buildPunchPacket(tag)
                for (target in targets) {
                    router.send(punchPacket, target)
                }
                Log.d(TAG, "idlePinholeKeepalive: sent PKT_PUNCH to $targets")
            }
        }
    }

    private suspend fun performHolePunch(record: PeerEndpointRecord): Boolean {
        val tag = punchTag ?: return false
        val targets = buildPunchTargets(record, includePredictionWindow = true)
        if (targets.isEmpty()) {
            Log.w(TAG, "performHolePunch: no valid targets in $record")
            return false
        }
        Log.d(TAG, "performHolePunch: punching targets=$targets")

        val deferred = CompletableDeferred<InetSocketAddress>()
        punchAckDeferred = deferred

        val punchPacket = buildPunchPacket(tag)

        val senderJob = scope.launch {
            val deadline = System.currentTimeMillis() + PUNCH_TIMEOUT_MS
            while (isActive && !deferred.isCompleted && System.currentTimeMillis() < deadline) {
                for (target in targets) {
                    router.send(punchPacket, target)
                }
                delay(PUNCH_INTERVAL_MS)
            }
        }

        val peerAddr = try {
            withTimeoutOrNull(PUNCH_TIMEOUT_MS) { deferred.await() }
        } finally {
            senderJob.cancel()
            punchAckDeferred = null
        }

        if (peerAddr != null) {
            activePeerAddress = peerAddr
            Log.d(TAG, "performHolePunch: succeeded with $peerAddr")
            return true
        }
        Log.w(TAG, "performHolePunch: timed out after ${PUNCH_TIMEOUT_MS}ms")
        return false
    }

    private suspend fun performInitiatorHandshake(): Boolean {
        val secret = pairingSecret ?: return false
        val ephPub = localEphPub ?: return false
        val target = activePeerAddress ?: return false

        val helloPacket = buildSignedKeyPacket(PKT_HELLO, ephPub, secret, AAD_HELLO)
        val deferred = CompletableDeferred<Unit>()
        helloAckDeferred = deferred

        val retryJob = scope.launch {
            val deadline = System.currentTimeMillis() + HANDSHAKE_TIMEOUT_MS
            while (isActive && !deferred.isCompleted && System.currentTimeMillis() < deadline) {
                sendPacketToPeer(helloPacket)
                delay(400L)
            }
        }

        val ok = try {
            withTimeoutOrNull(HANDSHAKE_TIMEOUT_MS) { deferred.await() } != null
        } finally {
            retryJob.cancel()
            helloAckDeferred = null
        }
        Log.d(TAG, "performInitiatorHandshake: result=$ok target=$target")
        return ok
    }

    private fun buildSignedKeyPacket(
        type: Byte,
        ephPub: ByteArray,
        secret: ByteArray,
        aad: ByteArray
    ): ByteArray {
        val sig = identityManager.signEd25519(ephPub)
        val body = ByteArray(ephPub.size + sig.size).apply {
            System.arraycopy(ephPub, 0, this, 0, ephPub.size)
            System.arraycopy(sig, 0, this, ephPub.size, sig.size)
        }
        val nonce = ByteArray(NONCE_SIZE).also { random.nextBytes(it) }
        val encrypted = CallCrypto.aeadEncrypt(secret, nonce, body, aad = aad)

        return ByteArray(3 + NONCE_SIZE + encrypted.size).apply {
            this[0] = WL_MAGIC_0
            this[1] = WL_MAGIC_1
            this[2] = type
            System.arraycopy(nonce, 0, this, 3, NONCE_SIZE)
            System.arraycopy(encrypted, 0, this, 3 + NONCE_SIZE, encrypted.size)
        }
    }

    private fun handleIncomingPacket(
        data: ByteArray,
        sender: InetSocketAddress,
        fromRelayOverride: Boolean = false
    ) {
        if (data.size == 4 && data.contentEquals(RELAY_OK_MAGIC)) {
            _relayConnected.value = true
            return
        }
        if (data.size < 3 || data[0] != WL_MAGIC_0 || data[1] != WL_MAGIC_1) return
        val fromRelay = fromRelayOverride || (relaySocketAddr != null && sender == relaySocketAddr)
        if (fromRelay) {
            _relayConnected.value = true
        }
        when (data[2]) {
            PKT_PUNCH -> handlePunch(data, sender)
            PKT_HELLO -> handleHello(data, sender, fromRelay)
            PKT_HELLO_ACK -> handleHelloAck(data, sender, fromRelay)
            PKT_CONTROL -> handleControlPacket(data, sender, fromRelay)
            PKT_AUDIO -> {
                val nativeCb = onNativeRelayAudioPacket
                if (nativeCb != null) {
                    lastPeerActivityMs.set(System.currentTimeMillis())
                    if (fromRelay && !_isUsingRelay.value && !isWithinDirectUpgradeGracePeriod()) {
                        setUsingRelay(true, "received audio packet via relay")
                    }
                    if (_state.value == CallConnectionState.RINGING_OUT) {
                        _state.value = CallConnectionState.CONNECTED
                        onCallAccepted?.invoke()
                    }
                    if (_state.value == CallConnectionState.CONNECTED) {
                        callRxBytes.addAndGet((data.size + if (fromRelay) 24 else 0).toLong())
                    }
                    nativeCb(data)
                } else {
                    handleAudioPacket(data, sender, fromRelay)
                }
            }
        }
    }

    private fun handlePunch(data: ByteArray, sender: InetSocketAddress) {
        val expectedTag = punchTag ?: return
        if (data.size != 3 + expectedTag.size) return
        val rxTag = data.copyOfRange(3, data.size)
        if (!rxTag.contentEquals(expectedTag)) return

        val currentState = _state.value
        val isDirectSender = sender != WS_RELAY_SENTINEL_ADDR &&
            (relaySocketAddr == null || sender != relaySocketAddr)

        if (currentState == CallConnectionState.IDLE ||
            currentState == CallConnectionState.DISCOVERING ||
            currentState == CallConnectionState.PUNCHING
        ) {
            activePeerAddress = sender
            punchAckDeferred?.complete(sender)
            val now = System.currentTimeMillis()
            val prev = lastPunchEchoMs.get()
            if (now - prev >= PUNCH_INTERVAL_MS && lastPunchEchoMs.compareAndSet(prev, now)) {
                val punchPacket = ByteArray(3 + expectedTag.size).apply {
                    this[0] = WL_MAGIC_0
                    this[1] = WL_MAGIC_1
                    this[2] = PKT_PUNCH
                    System.arraycopy(expectedTag, 0, this, 3, expectedTag.size)
                }
                scope.launch {
                    router.send(punchPacket, sender)
                }
            }
        } else if (isDirectSender && (
                currentState == CallConnectionState.RINGING_IN ||
                    currentState == CallConnectionState.RINGING_OUT ||
                    currentState == CallConnectionState.CONNECTED
                )
        ) {
            // Echo punch back so the remote peer also confirms the direct UDP path immediately
            val now = System.currentTimeMillis()
            val prev = lastPunchEchoMs.get()
            if (now - prev >= PUNCH_INTERVAL_MS && lastPunchEchoMs.compareAndSet(prev, now)) {
                val punchPacket = ByteArray(3 + expectedTag.size).apply {
                    this[0] = WL_MAGIC_0
                    this[1] = WL_MAGIC_1
                    this[2] = PKT_PUNCH
                    System.arraycopy(expectedTag, 0, this, 3, expectedTag.size)
                }
                scope.launch {
                    router.send(punchPacket, sender)
                    delay(40L)
                    router.send(punchPacket, sender)
                }
            }

            if (_isUsingRelay.value) {
                Log.i(TAG, "handlePunch: direct UDP path verified with $sender during $currentState; upgrading off relay!")
                directUpgradeJob?.cancel()
                directUpgradeJob = null
                activePeerAddress = sender
                setUsingRelay(false, "relay-assisted direct P2P upgrade -> $sender")
            }
        }
        Log.d(TAG, "handlePunch: valid punch from $sender (state=$currentState)")
    }

    private fun compareUnsigned(a: ByteArray, b: ByteArray): Int {
        val minLen = minOf(a.size, b.size)
        for (i in 0 until minLen) {
            val cmp = (a[i].toInt() and 0xFF) - (b[i].toInt() and 0xFF)
            if (cmp != 0) return cmp
        }
        return a.size - b.size
    }

    private fun handleHello(data: ByteArray, sender: InetSocketAddress, fromRelay: Boolean) {
        val currentState = _state.value
        if (currentState == CallConnectionState.CONNECTED ||
            currentState == CallConnectionState.ENDED
        ) {
            Log.d(TAG, "handleHello: ignoring HELLO while in state=$currentState")
            return
        }
        val peer = currentPeer ?: return
        val secret = pairingSecret ?: return
        val priv = localEphPriv ?: return
        val myEphPub = localEphPub ?: return

        val pendingHelloAck = helloAckDeferred
        if (isInitiator && (
                currentState == CallConnectionState.DISCOVERING ||
                    currentState == CallConnectionState.PUNCHING ||
                    currentState == CallConnectionState.RINGING_OUT ||
                    (pendingHelloAck != null && !pendingHelloAck.isCompleted)
                )
        ) {
            val myEdPub = identityManager.getMyEd25519PublicKey()
            if (compareUnsigned(myEdPub, peer.ed25519Pub) > 0) {
                Log.d(TAG, "handleHello: glare tie-break winner (local > peer), ignoring incoming HELLO")
                return
            }
            Log.d(TAG, "handleHello: glare tie-break yield (local < peer), switching to responder")
            punchAckDeferred?.cancel()
            punchAckDeferred = null
            pendingHelloAck?.cancel()
            helloAckDeferred = null
            isInitiator = false
            if (currentState == CallConnectionState.RINGING_OUT) {
                _state.value = CallConnectionState.PUNCHING
            }
        }

        val peerEphPub = parseSignedKeyPacket(data, secret, peer.ed25519Pub, AAD_HELLO) ?: run {
            Log.w(TAG, "handleHello: invalid signed key packet from $sender")
            return
        }

        val shared = CallCrypto.computeSharedSecret(priv, peerEphPub)
        val newKeys = CallCrypto.deriveSessionKeys(shared, secret, isInitiator = false)
        val prevKeys = sessionKeys
        if (_state.value == CallConnectionState.RINGING_IN && prevKeys != null) {
            if (!newKeys.sessionId.contentEquals(prevKeys.sessionId)) {
                Log.w(TAG, "handleHello: ignoring HELLO with different sessionId while RINGING_IN")
                return
            }
            setUsingRelay(fromRelay, "handleHello-resend")
            activePeerAddress = sender
            val ackPacket = buildSignedKeyPacket(PKT_HELLO_ACK, myEphPub, secret, AAD_HELLO_ACK)
            scope.launch {
                sendPacketToPeer(ackPacket)
            }
            return
        }

        setUsingRelay(fromRelay, "handleHello")
        activePeerAddress = sender
        punchAckDeferred?.complete(sender)

        if (prevKeys == null || !prevKeys.sessionId.contentEquals(newKeys.sessionId)) {
            rxControlWindow.reset()
            rxAudioWindow.reset()
            txControlSeq.set(1L)
            txAudioSeq.set(1L)
        }
        sessionKeys = newKeys
        Log.d(TAG, "handleHello: session keys derived as responder (fromRelay=$fromRelay), sending HELLO_ACK to $sender")

        val ackPacket = buildSignedKeyPacket(PKT_HELLO_ACK, myEphPub, secret, AAD_HELLO_ACK)
        scope.launch {
            sendPacketToPeer(ackPacket)
        }
    }

    private fun handleHelloAck(data: ByteArray, sender: InetSocketAddress, fromRelay: Boolean) {
        val deferred = helloAckDeferred
        if (!isInitiator || deferred == null || deferred.isCompleted) {
            Log.d(TAG, "handleHelloAck: ignoring unexpected HELLO_ACK (isInitiator=$isInitiator, pending=${deferred != null && !deferred.isCompleted})")
            return
        }
        val peer = currentPeer ?: return
        val secret = pairingSecret ?: return
        val priv = localEphPriv ?: return

        val peerEphPub = parseSignedKeyPacket(data, secret, peer.ed25519Pub, AAD_HELLO_ACK) ?: run {
            Log.w(TAG, "handleHelloAck: invalid signed key packet from $sender")
            return
        }
        setUsingRelay(fromRelay, "handleHelloAck")
        if (!fromRelay && sender != WS_RELAY_SENTINEL_ADDR) {
            activePeerAddress = sender
        }
        punchAckDeferred?.complete(sender)

        val shared = CallCrypto.computeSharedSecret(priv, peerEphPub)
        sessionKeys = CallCrypto.deriveSessionKeys(shared, secret, isInitiator = true)
        deferred.complete(Unit)
        Log.d(TAG, "handleHelloAck: session keys derived as initiator from $sender (fromRelay=$fromRelay)")
    }

    private fun parseSignedKeyPacket(
        data: ByteArray,
        secret: ByteArray,
        peerEdPub: ByteArray,
        aad: ByteArray
    ): ByteArray? {
        if (data.size < 3 + NONCE_SIZE + 16) return null
        val nonce = data.copyOfRange(3, 3 + NONCE_SIZE)
        val ciphertext = data.copyOfRange(3 + NONCE_SIZE, data.size)
        val plaintext = CallCrypto.aeadDecrypt(secret, nonce, ciphertext, aad = aad) ?: return null
        if (plaintext.size != 32 + 64) return null

        val peerEphPub = plaintext.copyOfRange(0, 32)
        val sig = plaintext.copyOfRange(32, 96)
        if (!CallCrypto.verifyEd25519(peerEdPub, peerEphPub, sig)) return null
        return peerEphPub
    }

    private fun handleControlPacket(data: ByteArray, sender: InetSocketAddress, fromRelay: Boolean) {
        val keys = sessionKeys ?: return
        if (data.size < SESSION_HEADER_SIZE + 17) return

        val header = data.copyOfRange(0, SESSION_HEADER_SIZE)
        val rxSessionId = data.copyOfRange(3, 11)
        if (!rxSessionId.contentEquals(keys.sessionId)) return

        val seq = readLongBE(data, 11)
        if (!rxControlWindow.isAcceptable(seq)) return

        val ciphertext = data.copyOfRange(SESSION_HEADER_SIZE, data.size)
        val nonce = CallCrypto.buildNonce(PKT_CONTROL, seq)
        val plaintext = CallCrypto.aeadDecrypt(keys.rxKey, nonce, ciphertext, aad = header) ?: return

        if (!rxControlWindow.accept(seq)) return
        if (plaintext.isEmpty()) return
        if (_state.value == CallConnectionState.CONNECTED) {
            callRxBytes.addAndGet((data.size + if (fromRelay) 24 else 0).toLong())
        }
        lastPeerActivityMs.set(System.currentTimeMillis())
        if (fromRelay && !_isUsingRelay.value && !isWithinDirectUpgradeGracePeriod()) {
            setUsingRelay(true, "received packet via relay")
        }
        if (!fromRelay && sender != WS_RELAY_SENTINEL_ADDR) {
            activePeerAddress = sender
        }

        when (plaintext[0]) {
            CTRL_RING -> {
                if (_state.value != CallConnectionState.RINGING_IN &&
                    _state.value != CallConnectionState.CONNECTED
                ) {
                    _state.value = CallConnectionState.RINGING_IN
                    lastPeerActivityMs.set(System.currentTimeMillis())
                    startKeepaliveLoop()
                    if (_isUsingRelay.value) {
                        sendLocalCandidatesOverRelay()
                    }
                    onIncomingRing?.invoke()
                }
            }
            CTRL_ACCEPT -> {
                if (_state.value == CallConnectionState.RINGING_OUT) {
                    _state.value = CallConnectionState.CONNECTED
                    lastPeerActivityMs.set(System.currentTimeMillis())
                    if (_isUsingRelay.value) {
                        sendLocalCandidatesOverRelay()
                    }
                    onCallAccepted?.invoke()
                }
            }
            CTRL_REJECT -> {
                onCallRejected?.invoke()
                endCallInternal("Call rejected by peer")
            }
            CTRL_HANGUP -> {
                endCallInternal("Peer hung up")
            }
            CTRL_KEEPALIVE -> {
                // NAT keepalive acknowledged implicitly.
            }
            CTRL_CANDIDATES -> {
                if (plaintext.size > 1) {
                    val bencodeBytes = plaintext.copyOfRange(1, plaintext.size)
                    val record = PeerEndpointRecord.fromBencodeBytes(bencodeBytes)
                    if (record != null) {
                        lastKnownPeerRecord = record
                        val st = _state.value
                        if (_isUsingRelay.value && (
                                st == CallConnectionState.RINGING_IN ||
                                    st == CallConnectionState.RINGING_OUT ||
                                    st == CallConnectionState.CONNECTED
                                )
                        ) {
                            startBackgroundDirectUpgrade(record)
                        }
                    }
                }
            }
        }
    }

    private fun handleAudioPacket(data: ByteArray, sender: InetSocketAddress, fromRelay: Boolean) {
        val keys = sessionKeys ?: return
        if (data.size < SESSION_HEADER_SIZE + 16) return

        val header = data.copyOfRange(0, SESSION_HEADER_SIZE)
        val rxSessionId = data.copyOfRange(3, 11)
        if (!rxSessionId.contentEquals(keys.sessionId)) return

        val seq = readLongBE(data, 11)
        if (!rxAudioWindow.isAcceptable(seq)) return

        val ciphertext = data.copyOfRange(SESSION_HEADER_SIZE, data.size)
        val nonce = CallCrypto.buildNonce(PKT_AUDIO, seq)
        val opusFrame = CallCrypto.aeadDecrypt(keys.rxKey, nonce, ciphertext, aad = header) ?: return

        if (!rxAudioWindow.accept(seq)) return
        lastPeerActivityMs.set(System.currentTimeMillis())
        if (fromRelay && !_isUsingRelay.value && !isWithinDirectUpgradeGracePeriod()) {
            setUsingRelay(true, "received packet via relay")
        }
        if (!fromRelay && sender != WS_RELAY_SENTINEL_ADDR) {
            activePeerAddress = sender
        }
        if (_state.value == CallConnectionState.RINGING_OUT) {
            _state.value = CallConnectionState.CONNECTED
            onCallAccepted?.invoke()
        }
        if (_state.value == CallConnectionState.CONNECTED) {
            callRxBytes.addAndGet((data.size + if (fromRelay) 24 else 0).toLong())
        }
        onAudioFrameReceived?.invoke(seq, opusFrame)
    }

    private suspend fun sendControl(ctrlType: Byte, payload: ByteArray = ByteArray(0)) {
        val keys = sessionKeys ?: return
        if (!_isUsingRelay.value && activePeerAddress == null) return

        val seq = txControlSeq.getAndIncrement()
        val header = buildSessionHeader(PKT_CONTROL, keys.sessionId, seq)
        val nonce = CallCrypto.buildNonce(PKT_CONTROL, seq)
        val plain = ByteArray(1 + payload.size).apply {
            this[0] = ctrlType
            if (payload.isNotEmpty()) {
                System.arraycopy(payload, 0, this, 1, payload.size)
            }
        }
        val encrypted = CallCrypto.aeadEncrypt(keys.txKey, nonce, plain, aad = header)

        val packet = ByteArray(header.size + encrypted.size)
        System.arraycopy(header, 0, packet, 0, header.size)
        System.arraycopy(encrypted, 0, packet, header.size, encrypted.size)
        sendPacketToPeer(packet)
    }

    /**
     * Asynchronously discovers local LAN + STUN endpoints and sends them encrypted over the
     * active relay so both peers can punch a Direct P2P UDP path in the background.
     */
    private fun sendLocalCandidatesOverRelay() {
        scope.launch {
            val localIp = StunClient.getLocalIpv4(context)
            val localPort = router.localPort
            // 1. Immediately send cached STUN or LAN-only candidate so same-Wi-Fi upgrades in ~10 ms
            val initial = latestLocalEndpoint
            val fastRecord = PeerEndpointRecord(
                publicIp = initial?.publicIp ?: (localIp ?: "0.0.0.0"),
                publicPort = initial?.publicPort ?: localPort,
                localIp = initial?.localIp ?: localIp,
                localPort = localPort,
                timestamp = System.currentTimeMillis()
            )
            sendControl(CTRL_CANDIDATES, fastRecord.toBencodeBytes())

            // 2. If we didn't have a fresh STUN endpoint yet, discover it in the background and send again
            if (initial == null && _isUsingRelay.value) {
                val discovered = discoverLocalEndpoint()
                if (discovered != null && _isUsingRelay.value) {
                    latestLocalEndpoint = discovered
                    val stunRecord = PeerEndpointRecord(
                        publicIp = discovered.publicIp,
                        publicPort = discovered.publicPort,
                        localIp = discovered.localIp ?: localIp,
                        localPort = discovered.localPort,
                        timestamp = System.currentTimeMillis()
                    )
                    sendControl(CTRL_CANDIDATES, stunRecord.toBencodeBytes())
                }
            }
        }
    }

    /**
     * Probes direct UDP hole-punching in the background while the call runs smoothly over the relay.
     * Succeeds immediately on same Wi-Fi or Cone NAT; silently times out on Symmetric/Double CGNAT
     * without affecting the active relay call.
     */
    private fun startBackgroundDirectUpgrade(peerRecord: PeerEndpointRecord) {
        val tag = punchTag ?: return
        directUpgradeJob?.cancel()
        directUpgradeJob = scope.launch {
            val punchPacket = ByteArray(3 + tag.size).apply {
                this[0] = WL_MAGIC_0
                this[1] = WL_MAGIC_1
                this[2] = PKT_PUNCH
                System.arraycopy(tag, 0, this, 3, tag.size)
            }

            val targets = linkedSetOf<InetSocketAddress>()
            if (!peerRecord.localIp.isNullOrBlank() && peerRecord.localPort in 1..65535) {
                try {
                    targets.add(InetSocketAddress(InetAddress.getByName(peerRecord.localIp), peerRecord.localPort))
                } catch (_: Exception) {
                }
            }
            if (peerRecord.publicIp != "0.0.0.0" && peerRecord.publicPort in 1..65535) {
                try {
                    val pubAddr = InetAddress.getByName(peerRecord.publicIp)
                    targets.add(InetSocketAddress(pubAddr, peerRecord.publicPort))
                    for (delta in intArrayOf(-2, -1, 1, 2)) {
                        val candidatePort = peerRecord.publicPort + delta
                        if (candidatePort in 1..65535) {
                            targets.add(InetSocketAddress(pubAddr, candidatePort))
                        }
                    }
                } catch (_: Exception) {
                }
            }

            if (targets.isEmpty()) return@launch
            Log.d(TAG, "startBackgroundDirectUpgrade: probing ${targets.size} direct UDP targets while on relay")

            val deadline = System.currentTimeMillis() + DIRECT_UPGRADE_TIMEOUT_MS
            while (isActive && _isUsingRelay.value && System.currentTimeMillis() < deadline) {
                val st = _state.value
                if (st != CallConnectionState.RINGING_IN &&
                    st != CallConnectionState.RINGING_OUT &&
                    st != CallConnectionState.CONNECTED
                ) {
                    break
                }
                for (target in targets) {
                    router.send(punchPacket, target)
                }
                delay(PUNCH_INTERVAL_MS)
            }
        }
    }

    private fun startKeepaliveLoop() {
        keepaliveJob?.cancel()
        keepaliveJob = scope.launch {
            var elapsedSinceKeepaliveMs = 0L
            var lastRecoveryAttemptMs = 0L
            while (isActive) {
                delay(RING_RETRY_INTERVAL_MS)
                val current = _state.value
                if (current == CallConnectionState.ENDED || current == CallConnectionState.IDLE) {
                    break
                }
                val now = System.currentTimeMillis()
                val lastActivity = lastPeerActivityMs.get()
                if (current == CallConnectionState.CONNECTED && lastActivity > 0L) {
                    val inactiveMs = now - lastActivity
                    if (inactiveMs > PEER_INACTIVITY_TIMEOUT_MS) {
                        Log.w(
                            TAG,
                            "startKeepaliveLoop: peer inactive for ${inactiveMs}ms in CONNECTED " +
                                "(usingRelay=${_isUsingRelay.value}, relayConnected=${_relayConnected.value}, " +
                                "lastWsAgeMs=${now - lastWsActivityMs.get()}, activePeer=$activePeerAddress); ending call"
                        )
                        endCallInternal("Connection lost")
                        break
                    }
                    if (inactiveMs in 6_000L until PEER_INACTIVITY_TIMEOUT_MS &&
                        now - lastRecoveryAttemptMs >= 4_000L
                    ) {
                        lastRecoveryAttemptMs = now
                        if (!_isUsingRelay.value && hasRelayConfigured()) {
                            Log.w(TAG, "startKeepaliveLoop: direct UDP inactive for ${inactiveMs}ms; falling back to relay")
                            setUsingRelay(true, "direct UDP stalled")
                            verifyOrReconnectRelay()
                            sendControl(CTRL_KEEPALIVE)
                        } else if (_isUsingRelay.value) {
                            Log.w(TAG, "startKeepaliveLoop: relay peer inactive for ${inactiveMs}ms; probing/re-registering relay")
                            verifyOrReconnectRelay()
                            sendControl(CTRL_KEEPALIVE)
                        }
                    }
                }
                if ((current == CallConnectionState.RINGING_OUT || current == CallConnectionState.RINGING_IN) &&
                    lastActivity > 0L &&
                    now - lastActivity > RING_INACTIVITY_TIMEOUT_MS
                ) {
                    Log.w(TAG, "startKeepaliveLoop: peer inactive for ${now - lastActivity}ms in $current; ending call")
                    endCallInternal("No answer")
                    break
                }
                if (current == CallConnectionState.RINGING_OUT) {
                    sendControl(CTRL_RING)
                }
                elapsedSinceKeepaliveMs += RING_RETRY_INTERVAL_MS
                if (elapsedSinceKeepaliveMs >= KEEPALIVE_INTERVAL_MS) {
                    elapsedSinceKeepaliveMs = 0L
                    sendControl(CTRL_KEEPALIVE)
                }
            }
        }
    }

    fun resetToIdle() {
        if (_state.value == CallConnectionState.ENDED) {
            _state.value = CallConnectionState.IDLE
            startIdlePinholeKeepalive()
        }
    }

    private fun endCallInternal(reason: String) {
        Log.d(TAG, "endCallInternal: reason=$reason")
        keepaliveJob?.cancel()
        directUpgradeJob?.cancel()
        directUpgradeJob = null
        if (_state.value != CallConnectionState.ENDED) {
            _state.value = CallConnectionState.ENDED
            onCallEnded?.invoke(reason)
        }
        punchAckDeferred?.cancel()
        punchAckDeferred = null
        helloAckDeferred?.cancel()
        helloAckDeferred = null
        sessionKeys = null
        activePeerAddress = null
        directUpgradeTimestampMs.set(0L)
        setUsingRelay(false, "endCallInternal")
        txControlSeq.set(1L)
        txAudioSeq.set(1L)
        callTxBytes.set(0L)
        callRxBytes.set(0L)
        rxControlWindow.reset()
        rxAudioWindow.reset()
        val (ephPriv, ephPub) = CallCrypto.generateEphemeralKeyPair()
        localEphPriv = ephPriv
        localEphPub = ephPub
    }

    private fun buildSessionHeader(type: Byte, sessionId: ByteArray, seq: Long): ByteArray {
        val buf = ByteBuffer.allocate(SESSION_HEADER_SIZE).order(ByteOrder.BIG_ENDIAN)
        buf.put(WL_MAGIC_0)
        buf.put(WL_MAGIC_1)
        buf.put(type)
        buf.put(sessionId)
        buf.putLong(seq)
        return buf.array()
    }

    private fun readLongBE(data: ByteArray, offset: Int): Long {
        return ByteBuffer.wrap(data, offset, 8).order(ByteOrder.BIG_ENDIAN).long
    }

    override fun close() {
        val prevMapping = activeUpnpMapping
        activeUpnpMapping = null
        if (prevMapping != null) {
            CoroutineScope(Dispatchers.IO).launch {
                UpnpPortMapper.removePortMapping(prevMapping)
            }
        }
        stopLanDiscovery()
        relayRegJob?.cancel()
        disconnectWebSocketRelay()
        keepaliveJob?.cancel()
        idlePinholeJob?.cancel()
        activeCallJob?.cancel()
        directUpgradeJob?.cancel()
        scope.cancel()
        router.close()
        okHttpClient.dispatcher.executorService.shutdown()
        _state.value = CallConnectionState.ENDED
    }

    /**
     * 64-packet sliding replay/stale window. Call [isAcceptable] before AEAD verification
     * and [accept] only after AEAD verification succeeds.
     */
    private class ReplayWindow {
        private var maxSeq: Long = 0L
        private var bitmap: Long = 0L
        private val lock = Any()

        fun reset() = synchronized(lock) {
            maxSeq = 0L
            bitmap = 0L
        }

        fun isAcceptable(seq: Long): Boolean = synchronized(lock) {
            if (seq <= 0L) return false
            if (seq > maxSeq) return true
            val diff = maxSeq - seq
            if (diff >= 64L) return false
            return ((bitmap ushr diff.toInt()) and 1L) == 0L
        }

        fun accept(seq: Long): Boolean = synchronized(lock) {
            if (seq <= 0L) return false
            if (seq > maxSeq) {
                val diff = seq - maxSeq
                bitmap = if (diff >= 64L) 1L else (bitmap shl diff.toInt()) or 1L
                maxSeq = seq
                return true
            }
            val diff = maxSeq - seq
            if (diff >= 64L) return false
            val mask = 1L shl diff.toInt()
            if ((bitmap and mask) != 0L) return false
            bitmap = bitmap or mask
            return true
        }
    }

    companion object {
        private const val TAG = "P2PCallTransport"
        private const val WL_MAGIC_0 = 'W'.code.toByte()
        private const val WL_MAGIC_1 = 'L'.code.toByte()

        private const val LAN_DISCOVERY_PORT = 49321
        private const val LAN_BROADCAST_INTERVAL_MS = 15_000L
        private const val LAN_ENDPOINT_MAX_AGE_MS = 45_000L
        private const val IDLE_PINHOLE_KEEPALIVE_INTERVAL_MS = 15_000L
        private val LAN_MAGIC = "WLLAN".toByteArray(Charsets.US_ASCII)

        private const val PKT_PUNCH: Byte = 0x01
        private const val PKT_HELLO: Byte = 0x02
        private const val PKT_HELLO_ACK: Byte = 0x03
        private const val PKT_CONTROL: Byte = 0x04
        private const val PKT_AUDIO: Byte = 0x10

        private const val CTRL_RING: Byte = 0x01
        private const val CTRL_ACCEPT: Byte = 0x02
        private const val CTRL_REJECT: Byte = 0x03
        private const val CTRL_HANGUP: Byte = 0x04
        private const val CTRL_KEEPALIVE: Byte = 0x05
        private const val CTRL_CANDIDATES: Byte = 0x06

        private const val NONCE_SIZE = 12
        private const val PUNCH_TAG_SIZE = 8
        private const val SESSION_HEADER_SIZE = 3 + 8 + 8 // WL + type + sessionId(8) + seq(8)

        private const val PUNCH_INTERVAL_MS = 150L
        private const val PUNCH_TIMEOUT_MS = 10_000L
        private const val DIRECT_UPGRADE_TIMEOUT_MS = 6_000L
        private const val DIRECT_UPGRADE_GRACE_MS = 3_000L
        private const val HANDSHAKE_TIMEOUT_MS = 8_000L
        private const val KEEPALIVE_INTERVAL_MS = 5_000L
        private const val RING_RETRY_INTERVAL_MS = 1_000L
        private const val PEER_INACTIVITY_TIMEOUT_MS = 30_000L
        private const val RING_INACTIVITY_TIMEOUT_MS = 45_000L

        private val PUNCH_TAG_SALT = "wl-punch-v1".toByteArray(Charsets.UTF_8)
        private val RELAY_ROOM_SALT = "wl-relay-room-v1".toByteArray(Charsets.UTF_8)
        private val RELAY_REG_MAGIC = "WLRG".toByteArray(Charsets.US_ASCII)
        private val RELAY_FWD_MAGIC = "WLFW".toByteArray(Charsets.US_ASCII)
        private val RELAY_OK_MAGIC = "WLOK".toByteArray(Charsets.US_ASCII)
        private const val RELAY_DEFAULT_PORT = 51820
        private const val RELAY_REG_INTERVAL_MS = 15_000L
        private const val RELAY_ROOM_TOKEN_SIZE = 16
        private const val RELAY_SLOT_SIZE = 4
        private const val WS_PING_INTERVAL_SEC = 20L
        private const val WS_RECONNECT_FAST_DELAY_MS = 500L
        private const val WS_RECONNECT_DELAY_MS = 5_000L
        private const val WS_RECONNECT_MAX_DELAY_MS = 60_000L
        private const val WS_PROBE_TIMEOUT_MS = 5_000L
        private const val WS_CONNECT_WAIT_MS = 15_000L
        private const val WS_MAX_AUDIO_QUEUE_BYTES = 8192L
        private val WS_RELAY_SENTINEL_ADDR = InetSocketAddress("127.0.0.1", 0)
        private val AAD_HELLO = "WL_HELLO".toByteArray(Charsets.UTF_8)
        private val AAD_HELLO_ACK = "WL_HELLO_ACK".toByteArray(Charsets.UTF_8)

        private const val INVITE_PREFIX = "WL-INV:"
        private val INVITE_AAD = "WL-INV".toByteArray(Charsets.UTF_8)
        private const val INVITE_B64_FLAGS = Base64.URL_SAFE or Base64.NO_WRAP or Base64.NO_PADDING

        fun createManualInviteToken(endpoint: StunEndpoint, pairingSecret: ByteArray): String {
            val record = PeerEndpointRecord(
                publicIp = endpoint.publicIp,
                publicPort = endpoint.publicPort,
                localIp = endpoint.localIp,
                localPort = endpoint.localPort,
                timestamp = System.currentTimeMillis()
            )
            val nonce = ByteArray(NONCE_SIZE).also { SecureRandom().nextBytes(it) }
            val encrypted = CallCrypto.aeadEncrypt(
                key32 = pairingSecret,
                nonce12 = nonce,
                plaintext = record.toBencodeBytes(),
                aad = INVITE_AAD
            )
            val payload = ByteArray(NONCE_SIZE + encrypted.size)
            System.arraycopy(nonce, 0, payload, 0, NONCE_SIZE)
            System.arraycopy(encrypted, 0, payload, NONCE_SIZE, encrypted.size)
            return INVITE_PREFIX + Base64.encodeToString(payload, INVITE_B64_FLAGS)
        }

        fun parseManualInviteToken(token: String, pairingSecret: ByteArray): PeerEndpointRecord? {
            val tokenRegex = Regex("${Regex.escape(INVITE_PREFIX)}[A-Za-z0-9_+/=-]+")
            val candidates = listOf(
                token.replace(Regex("[\\r\\n]+"), ""),
                token.replace(Regex("\\s+"), "")
            ).distinct()

            for (candidate in candidates) {
                val extracted = tokenRegex.find(candidate)?.value ?: continue
                val encoded = extracted.substring(INVITE_PREFIX.length)
                if (encoded.isEmpty()) continue

                val payload = try {
                    Base64.decode(encoded, INVITE_B64_FLAGS)
                } catch (_: IllegalArgumentException) {
                    continue
                }
                if (payload.size < NONCE_SIZE + 16) continue

                val nonce = payload.copyOfRange(0, NONCE_SIZE)
                val ciphertext = payload.copyOfRange(NONCE_SIZE, payload.size)
                val plaintext = CallCrypto.aeadDecrypt(
                    key32 = pairingSecret,
                    nonce12 = nonce,
                    ciphertext = ciphertext,
                    aad = INVITE_AAD
                ) ?: continue

                val record = PeerEndpointRecord.fromBencodeBytes(plaintext)
                if (record != null) return record
            }
            return null
        }
    }
}
