package com.whisperline.app.network

import android.os.ParcelFileDescriptor
import android.system.Os
import android.util.Log
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.Closeable
import java.io.IOException
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.SocketException
import java.net.SocketTimeoutException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Owns a single UDP [DatagramSocket] bound to `0.0.0.0` and demultiplexes incoming packets
 * between STUN transactions, Mainline DHT Bencode responses, and WhisperLine (`WL`) P2P frames.
 */
class UdpSocketRouter(bindPort: Int = 0) : Closeable {

    private val socketLock = Any()

    @Volatile
    private var socket: DatagramSocket = createSocket(bindPort)

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val pendingStun = ConcurrentHashMap<ByteArrayKey, CompletableDeferred<ByteArray>>()
    private val pendingDht = ConcurrentHashMap<ByteArrayKey, CompletableDeferred<BValue>>()
    private var receiveJob: Job? = null
    private val nativeOwnsReceive = AtomicBoolean(false)

    @Volatile
    var onP2PPacket: ((data: ByteArray, senderAddress: InetSocketAddress) -> Unit)? = null

    val localPort: Int
        get() = socket.localPort

    val isClosed: Boolean
        get() = socket.isClosed

    init {
        startReceiveLoop()
    }

    private fun createSocket(port: Int): DatagramSocket =
        DatagramSocket(null).apply {
            reuseAddress = true
            soTimeout = RECEIVE_TIMEOUT_MS
            bind(InetSocketAddress(InetAddress.getByName("0.0.0.0"), port))
        }

    fun rebind() {
        synchronized(socketLock) {
            val oldSocket = socket
            receiveJob?.cancel()
            pendingStun.values.forEach { it.cancel() }
            pendingStun.clear()
            pendingDht.values.forEach { it.cancel() }
            pendingDht.clear()
            if (!oldSocket.isClosed) {
                try {
                    oldSocket.close()
                } catch (_: Exception) {
                }
            }
            val newSocket = createSocket(0)
            socket = newSocket
            if (!nativeOwnsReceive.get()) {
                startReceiveLoop()
            }
            Log.d(TAG, "rebind: new localPort=${newSocket.localPort}")
        }
    }

    /**
     * Pauses the Kotlin receive loop and returns a `dup()`'d file descriptor of the active
     * NAT-punched UDP socket so the native C++ `poll()` thread can read/write directly with
     * zero contention. Returns -1 if duplicating the FD fails.
     */
    fun pauseForNativeTransport(): Int {
        synchronized(socketLock) {
            if (socket.isClosed) return -1
            nativeOwnsReceive.set(true)
            receiveJob?.cancel()
            receiveJob = null
            return try {
                val pfd = ParcelFileDescriptor.fromDatagramSocket(socket)
                val rawFd = ParcelFileDescriptor.dup(pfd.fileDescriptor).detachFd()
                Log.d(TAG, "pauseForNativeTransport: handed dup fd=$rawFd (port=${socket.localPort}) to C++")
                rawFd
            } catch (e: Exception) {
                Log.w(TAG, "pauseForNativeTransport: failed to dup socket FD: ${e.message}")
                nativeOwnsReceive.set(false)
                startReceiveLoop()
                -1
            }
        }
    }

    /**
     * Resumes the Kotlin receive loop after the native C++ engine has closed its dup'd FD.
     */
    fun resumeFromNativeTransport() {
        synchronized(socketLock) {
            if (nativeOwnsReceive.compareAndSet(true, false) && !socket.isClosed) {
                startReceiveLoop()
                Log.d(TAG, "resumeFromNativeTransport: resumed Kotlin UDP receive loop (port=${socket.localPort})")
            }
        }
    }

    /**
     * Cold-path entry point for non-audio packets (PKT_CONTROL, STUN, DHT) forwarded by the
     * native C++ poll() loop while it owns the dup'd UDP socket FD.
     */
    fun dispatchExternalPacket(data: ByteArray, sender: InetSocketAddress) {
        dispatchPacket(data, sender)
    }

    private fun startReceiveLoop() {
        val activeSocket = socket
        receiveJob = scope.launch {
            val buffer = ByteArray(MAX_PACKET_SIZE)
            while (isActive && !activeSocket.isClosed && !nativeOwnsReceive.get()) {
                try {
                    val packet = DatagramPacket(buffer, buffer.size)
                    activeSocket.receive(packet)
                    val len = packet.length
                    if (len <= 0) continue

                    val data = buffer.copyOf(len)
                    val sender = InetSocketAddress(packet.address, packet.port)
                    dispatchPacket(data, sender)
                } catch (_: SocketTimeoutException) {
                    // Periodic timeout so native handoff can pause cleanly without blocking.
                } catch (_: SocketException) {
                    // Expected when socket is closed.
                    break
                } catch (_: Exception) {
                    // Ignore malformed packet or transient receive error.
                }
            }
        }
    }

    private fun dispatchPacket(data: ByteArray, sender: InetSocketAddress) {
        val len = data.size
        when {
            len >= STUN_HEADER_SIZE &&
                data[4] == STUN_COOKIE_0 &&
                data[5] == STUN_COOKIE_1 &&
                data[6] == STUN_COOKIE_2 &&
                data[7] == STUN_COOKIE_3 -> {
                val txKey = ByteArrayKey(data.copyOfRange(8, 20))
                pendingStun.remove(txKey)?.complete(data)
            }

            len >= 2 && data[0] == BENCODE_DICT_PREFIX -> {
                val decoded = Bencode.decode(data) as? BValue.BDict ?: return
                val txBytes = decoded.getBytes("t") ?: return
                val txKey = ByteArrayKey(txBytes)
                pendingDht.remove(txKey)?.complete(decoded)
            }

            len >= 3 && data[0] == WL_MAGIC_0 && data[1] == WL_MAGIC_1 -> {
                onP2PPacket?.invoke(data, sender)
            }
        }
    }

    suspend fun send(data: ByteArray, address: InetSocketAddress) {
        val activeSocket = socket
        if (activeSocket.isClosed) return
        withContext(Dispatchers.IO) {
            if (!activeSocket.isClosed) {
                val packet = DatagramPacket(data, data.size, address)
                try {
                    activeSocket.send(packet)
                } catch (e: IOException) {
                    Log.w(TAG, "send failed to $address: ${e.message}")
                } catch (e: SecurityException) {
                    Log.w(TAG, "send blocked to $address: ${e.message}")
                }
            }
        }
    }

    suspend fun awaitStunResponse(txId: ByteArray, timeoutMs: Long = 2000L): ByteArray? {
        if (socket.isClosed) return null
        val key = ByteArrayKey(txId)
        val deferred = CompletableDeferred<ByteArray>()
        pendingStun[key] = deferred
        return try {
            withTimeoutOrNull(timeoutMs) { deferred.await() }
        } finally {
            pendingStun.remove(key, deferred)
        }
    }

    suspend fun awaitDhtResponse(txId: ByteArray, timeoutMs: Long = 2000L): BValue? {
        if (socket.isClosed) return null
        val key = ByteArrayKey(txId)
        val deferred = CompletableDeferred<BValue>()
        pendingDht[key] = deferred
        return try {
            withTimeoutOrNull(timeoutMs) { deferred.await() }
        } finally {
            pendingDht.remove(key, deferred)
        }
    }

    override fun close() {
        synchronized(socketLock) {
            onP2PPacket = null
            pendingStun.values.forEach { it.cancel() }
            pendingStun.clear()
            pendingDht.values.forEach { it.cancel() }
            pendingDht.clear()
            receiveJob?.cancel()
            scope.cancel()
            if (!socket.isClosed) {
                socket.close()
            }
        }
    }

    companion object {
        private const val TAG = "UdpSocketRouter"
        private const val MAX_PACKET_SIZE = 4096
        private const val RECEIVE_TIMEOUT_MS = 100
        private const val STUN_HEADER_SIZE = 20

        private const val STUN_COOKIE_0 = 0x21.toByte()
        private const val STUN_COOKIE_1 = 0x12.toByte()
        private const val STUN_COOKIE_2 = 0xA4.toByte()
        private const val STUN_COOKIE_3 = 0x42.toByte()

        private const val BENCODE_DICT_PREFIX = 'd'.code.toByte()
        private const val WL_MAGIC_0 = 'W'.code.toByte()
        private const val WL_MAGIC_1 = 'L'.code.toByte()
    }
}
