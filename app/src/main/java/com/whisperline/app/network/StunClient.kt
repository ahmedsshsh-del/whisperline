package com.whisperline.app.network

import android.content.Context
import android.net.ConnectivityManager
import android.util.Log
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.SecureRandom

/**
 * Discovered NAT-mapped public endpoint and local interface endpoint for the shared UDP socket.
 */
data class StunEndpoint(
    val publicIp: String,
    val publicPort: Int,
    val localIp: String?,
    val localPort: Int,
    val isSymmetricNat: Boolean = false,
    val upnpOpen: Boolean = false
)

/**
 * Minimal RFC 5389 STUN Binding client operating over [UdpSocketRouter].
 */
object StunClient {

    private const val TAG = "StunClient"

    private val STUN_SERVERS = listOf(
        "stun.l.google.com" to 19302,
        "stun.cloudflare.com" to 3478,
        "stun1.l.google.com" to 19302
    )

    private const val BINDING_REQUEST: Short = 0x0001
    private const val BINDING_SUCCESS_RESPONSE: Int = 0x0101
    private const val MAGIC_COOKIE: Int = 0x2112A442
    private const val HEADER_SIZE = 20
    private const val TX_ID_SIZE = 12

    private const val ATTR_MAPPED_ADDRESS = 0x0001
    private const val ATTR_XOR_MAPPED_ADDRESS = 0x0020
    private const val FAMILY_IPV4 = 0x01

    private val MAGIC_COOKIE_BYTES = byteArrayOf(0x21, 0x12, 0xA4.toByte(), 0x42)
    private val random = SecureRandom()

    suspend fun discoverEndpoint(router: UdpSocketRouter, context: Context? = null): StunEndpoint? = withContext(Dispatchers.IO) {
        val localIp = getLocalIpv4(context)
        val localPort = router.localPort
        val results = mutableListOf<Pair<String, Int>>()

        for ((host, port) in STUN_SERVERS) {
            val serverAddr = try {
                val resolved = InetAddress.getAllByName(host).firstOrNull { it is Inet4Address }
                    ?: continue
                InetSocketAddress(resolved, port)
            } catch (_: Exception) {
                continue
            }

            var serverMapped: Pair<String, Int>? = null
            repeat(2) {
                if (serverMapped != null) return@repeat
                val txId = ByteArray(TX_ID_SIZE).also { random.nextBytes(it) }
                val request = buildBindingRequest(txId)
                try {
                    val response = coroutineScope {
                        val waiter = async(start = CoroutineStart.UNDISPATCHED) {
                            router.awaitStunResponse(txId, timeoutMs = 1500L)
                        }
                        router.send(request, serverAddr)
                        waiter.await()
                    }
                    if (response != null) {
                        serverMapped = parseBindingResponse(response, txId)
                    }
                } catch (_: Exception) {
                    // Try next attempt or server.
                }
            }

            val mapped = serverMapped
            if (mapped != null) {
                results.add(mapped)
                if (results.size >= 2) break
            }
        }

        val primary = results.firstOrNull() ?: return@withContext null
        val secondary = results.getOrNull(1)
        val isSymmetric = secondary != null && primary.second != secondary.second
        if (isSymmetric) {
            Log.w(
                TAG,
                "Symmetric NAT detected: server1=${primary.first}:${primary.second}, server2=${secondary?.first}:${secondary?.second}"
            )
        }
        StunEndpoint(
            publicIp = primary.first,
            publicPort = primary.second,
            localIp = localIp,
            localPort = localPort,
            isSymmetricNat = isSymmetric
        )
    }

    fun getLocalIpv4(context: Context? = null): String? {
        if (context != null) {
            try {
                val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
                val activeNetwork = cm?.activeNetwork
                val linkProps = activeNetwork?.let { cm.getLinkProperties(it) }
                if (linkProps != null) {
                    var fallback: String? = null
                    for (linkAddr in linkProps.linkAddresses) {
                        val addr = linkAddr.address
                        if (addr is Inet4Address && !addr.isLoopbackAddress) {
                            val host = addr.hostAddress ?: continue
                            if (addr.isSiteLocalAddress) return host
                            if (fallback == null) fallback = host
                        }
                    }
                    if (fallback != null) return fallback
                }
            } catch (_: Exception) {
                // Fall back to NetworkInterface enumeration.
            }
        }
        return try {
            val interfaces = NetworkInterface.getNetworkInterfaces() ?: return null
            var fallback: String? = null
            for (iface in interfaces) {
                if (!iface.isUp || iface.isLoopback || iface.isVirtual) continue
                val addrs = iface.inetAddresses
                while (addrs.hasMoreElements()) {
                    val addr = addrs.nextElement()
                    if (addr is Inet4Address && !addr.isLoopbackAddress) {
                        val host = addr.hostAddress ?: continue
                        if (addr.isSiteLocalAddress) return host
                        if (fallback == null) fallback = host
                    }
                }
            }
            fallback
        } catch (_: Exception) {
            null
        }
    }

    private fun buildBindingRequest(txId: ByteArray): ByteArray {
        val buffer = ByteBuffer.allocate(HEADER_SIZE).order(ByteOrder.BIG_ENDIAN)
        buffer.putShort(BINDING_REQUEST)
        buffer.putShort(0) // message length
        buffer.putInt(MAGIC_COOKIE)
        buffer.put(txId)
        return buffer.array()
    }

    internal fun parseBindingResponse(data: ByteArray, expectedTxId: ByteArray): Pair<String, Int>? {
        if (data.size < HEADER_SIZE) return null
        val buf = ByteBuffer.wrap(data).order(ByteOrder.BIG_ENDIAN)
        val msgType = buf.short.toInt() and 0xFFFF
        val msgLen = buf.short.toInt() and 0xFFFF
        val cookie = buf.int
        if (msgType != BINDING_SUCCESS_RESPONSE || cookie != MAGIC_COOKIE) return null

        val rxTxId = ByteArray(TX_ID_SIZE)
        buf.get(rxTxId)
        if (!rxTxId.contentEquals(expectedTxId)) return null

        val endOffset = minOf(data.size, HEADER_SIZE + msgLen)
        var offset = HEADER_SIZE
        var mappedFallback: Pair<String, Int>? = null

        while (offset + 4 <= endOffset) {
            val attrType = ((data[offset].toInt() and 0xFF) shl 8) or (data[offset + 1].toInt() and 0xFF)
            val attrLen = ((data[offset + 2].toInt() and 0xFF) shl 8) or (data[offset + 3].toInt() and 0xFF)
            val valueStart = offset + 4
            if (valueStart + attrLen > endOffset) break

            when (attrType) {
                ATTR_XOR_MAPPED_ADDRESS -> {
                    parseXorMappedIpv4(data, valueStart, attrLen)?.let { return it }
                }
                ATTR_MAPPED_ADDRESS -> {
                    if (mappedFallback == null) {
                        mappedFallback = parseMappedIpv4(data, valueStart, attrLen)
                    }
                }
            }

            val paddedLen = (attrLen + 3) and 3.inv()
            offset = valueStart + paddedLen
        }

        return mappedFallback
    }

    private fun parseXorMappedIpv4(data: ByteArray, start: Int, len: Int): Pair<String, Int>? {
        if (len < 8) return null
        val family = data[start + 1].toInt() and 0xFF
        if (family != FAMILY_IPV4) return null

        val xPort = ((data[start + 2].toInt() and 0xFF) shl 8) or (data[start + 3].toInt() and 0xFF)
        val port = xPort xor (MAGIC_COOKIE ushr 16)
        val ipBytes = ByteArray(4) { i ->
            (data[start + 4 + i].toInt() xor MAGIC_COOKIE_BYTES[i].toInt()).toByte()
        }
        val ip = InetAddress.getByAddress(ipBytes).hostAddress ?: return null
        return ip to port
    }

    private fun parseMappedIpv4(data: ByteArray, start: Int, len: Int): Pair<String, Int>? {
        if (len < 8) return null
        val family = data[start + 1].toInt() and 0xFF
        if (family != FAMILY_IPV4) return null

        val port = ((data[start + 2].toInt() and 0xFF) shl 8) or (data[start + 3].toInt() and 0xFF)
        val ipBytes = data.copyOfRange(start + 4, start + 8)
        val ip = InetAddress.getByAddress(ipBytes).hostAddress ?: return null
        return ip to port
    }
}
