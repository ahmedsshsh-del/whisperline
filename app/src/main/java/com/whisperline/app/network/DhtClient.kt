package com.whisperline.app.network

import android.util.Log
import com.whisperline.app.crypto.CallCrypto
import com.whisperline.app.crypto.IdentityManager
import com.whisperline.app.crypto.PairedPeer
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.security.SecureRandom
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger

/**
 * Decrypted peer endpoint record stored in Mainline DHT (BEP-44) or exchanged via manual invite token.
 */
data class PeerEndpointRecord(
    val publicIp: String,
    val publicPort: Int,
    val localIp: String?,
    val localPort: Int,
    val timestamp: Long
) {
    fun toBencodeBytes(): ByteArray {
        val entries = mutableListOf(
            "ip" to BValue.BBytes(publicIp),
            "p" to BValue.BInt(publicPort.toLong()),
            "lp" to BValue.BInt(localPort.toLong()),
            "ts" to BValue.BInt(timestamp)
        )
        if (!localIp.isNullOrBlank()) {
            entries.add("lip" to BValue.BBytes(localIp))
        }
        return Bencode.encode(bDictOf(*entries.toTypedArray()))
    }

    companion object {
        fun fromBencodeBytes(data: ByteArray): PeerEndpointRecord? {
            val dict = Bencode.decode(data) as? BValue.BDict ?: return null
            val publicIp = dict.getString("ip")?.takeIf { it.isNotBlank() } ?: return null
            val publicPort = dict.getInt("p")?.toInt()?.takeIf { it in 1..65535 } ?: return null
            val localIp = dict.getString("lip")?.takeIf { it.isNotBlank() }
            val localPort = dict.getInt("lp")?.toInt()?.takeIf { it in 0..65535 } ?: 0
            val timestamp = dict.getInt("ts") ?: 0L
            return PeerEndpointRecord(
                publicIp = publicIp,
                publicPort = publicPort,
                localIp = localIp,
                localPort = localPort,
                timestamp = timestamp
            )
        }
    }
}

/**
 * Mainline BitTorrent DHT client implementing BEP-5 (`find_node`) and BEP-44 (`get` / `put` mutable items)
 * over [UdpSocketRouter].
 */
class DhtClient(
    private val router: UdpSocketRouter,
    private val identityManager: IdentityManager
) {
    private val random = SecureRandom()
    private val nodeId: ByteArray = ByteArray(NODE_ID_SIZE).also { random.nextBytes(it) }
    private val txCounter = AtomicInteger(1)

    private data class DhtNode(
        val id: ByteArray?,
        val address: InetSocketAddress
    )

    private data class GetLookupResult(
        val tokens: Map<InetSocketAddress, Pair<DhtNode, ByteArray>>,
        val bestSeq: Long?,
        val bestRecord: PeerEndpointRecord?
    )

    suspend fun publishEndpoint(
        endpoint: StunEndpoint,
        @Suppress("UNUSED_PARAMETER") peer: PairedPeer,
        pairingSecret: ByteArray
    ): Boolean = withContext(Dispatchers.IO) {
        val dhtSalt = deriveDhtSalt(pairingSecret)
        val myEdPub = identityManager.getMyEd25519PublicKey()
        val recordKey = deriveRecordKey(pairingSecret, myEdPub)
        val target = computeBep44Target(myEdPub, dhtSalt)

        val lookup = iterativeGet(
            target = target,
            dhtSalt = dhtSalt,
            recordKey = recordKey,
            expectedPubKey = myEdPub,
            stopOnRecord = false
        )

        if (lookup.tokens.isEmpty()) {
            Log.w(TAG, "publishEndpoint: no tokens collected, aborting put")
            return@withContext false
        }

        val nowSec = System.currentTimeMillis() / 1000L
        val seq = maxOf(nowSec, (lookup.bestSeq ?: 0L) + 1L)

        val record = PeerEndpointRecord(
            publicIp = endpoint.publicIp,
            publicPort = endpoint.publicPort,
            localIp = endpoint.localIp,
            localPort = endpoint.localPort,
            timestamp = System.currentTimeMillis()
        )

        val nonce = ByteArray(NONCE_SIZE).also { random.nextBytes(it) }
        val ciphertext = CallCrypto.aeadEncrypt(
            key32 = recordKey,
            nonce12 = nonce,
            plaintext = record.toBencodeBytes(),
            aad = dhtSalt
        )
        val encrypted = ByteArray(NONCE_SIZE + ciphertext.size).apply {
            System.arraycopy(nonce, 0, this, 0, NONCE_SIZE)
            System.arraycopy(ciphertext, 0, this, NONCE_SIZE, ciphertext.size)
        }

        val signBuffer = buildBep44SignBuffer(dhtSalt, seq, encrypted)
        val signature = identityManager.signEd25519(signBuffer)

        val putTargets = lookup.tokens.values
            .filter { it.first.id != null }
            .sortedWith { (nodeA, _), (nodeB, _) -> compareDistance(nodeA.id!!, nodeB.id!!, target) }
            .take(MAX_PUT_TARGETS)
            .ifEmpty { lookup.tokens.values.take(MAX_PUT_TARGETS) }

        Log.d(TAG, "publishEndpoint: collected ${lookup.tokens.size} tokens, sending put (seq=$seq) to ${putTargets.size} closest nodes")

        val results = coroutineScope {
            putTargets.map { (node, token) ->
                async {
                    sendPut(
                        address = node.address,
                        token = token,
                        pubKey = myEdPub,
                        salt = dhtSalt,
                        seq = seq,
                        sig = signature,
                        encryptedValue = encrypted
                    )
                }
            }.awaitAll()
        }

        val ackCount = results.count { it }
        Log.d(TAG, "publishEndpoint: $ackCount/${putTargets.size} put acks received")
        ackCount > 0
    }

    suspend fun fetchPeerEndpoint(
        peer: PairedPeer,
        pairingSecret: ByteArray
    ): PeerEndpointRecord? = withContext(Dispatchers.IO) {
        val dhtSalt = deriveDhtSalt(pairingSecret)
        val recordKey = deriveRecordKey(pairingSecret, peer.ed25519Pub)
        val target = computeBep44Target(peer.ed25519Pub, dhtSalt)

        val lookup = iterativeGet(
            target = target,
            dhtSalt = dhtSalt,
            recordKey = recordKey,
            expectedPubKey = peer.ed25519Pub,
            stopOnRecord = false
        )

        if (lookup.bestRecord != null) {
            Log.d(TAG, "fetchPeerEndpoint: HIT ${lookup.bestRecord.publicIp}:${lookup.bestRecord.publicPort} (seq=${lookup.bestSeq})")
        } else {
            Log.d(TAG, "fetchPeerEndpoint: MISS (tokens=${lookup.tokens.size})")
        }
        lookup.bestRecord
    }

    private suspend fun iterativeGet(
        target: ByteArray,
        dhtSalt: ByteArray,
        recordKey: ByteArray,
        expectedPubKey: ByteArray,
        stopOnRecord: Boolean
    ): GetLookupResult = coroutineScope {
        val queried = ConcurrentHashMap.newKeySet<InetSocketAddress>()
        val tokens = ConcurrentHashMap<InetSocketAddress, Pair<DhtNode, ByteArray>>()
        val candidates = ConcurrentHashMap<InetSocketAddress, DhtNode>()

        val bootstrapNodes = resolveBootstrapNodes()
        Log.d(TAG, "Bootstrap resolved ${bootstrapNodes.size} nodes")

        // When node.id == null (bootstrap nodes), always send BEP-5 find_node and seed candidates first.
        val bootstrapResponses = bootstrapNodes.map { node ->
            queried.add(node.address)
            async { node to sendFindNode(node.address, target) }
        }.awaitAll()

        for ((_, resp) in bootstrapResponses) {
            val r = resp?.getDict("r") ?: continue
            r.getBytes("nodes")?.let { compactNodes ->
                for (discovered in parseCompactNodes(compactNodes)) {
                    candidates.putIfAbsent(discovered.address, discovered)
                }
            }
        }
        Log.d(TAG, "Bootstrap find_node seeded ${candidates.size} candidates")

        var bestSeq: Long? = null
        var bestRecord: PeerEndpointRecord? = null

        for (hop in 0 until MAX_HOPS) {
            if (stopOnRecord && bestRecord != null) {
                Log.d(TAG, "Hop $hop: stopping early after finding verified record")
                break
            }

            val closestK = candidates.values
                .filter { it.id != null }
                .sortedWith { a, b -> compareDistance(a.id, b.id, target) }
                .take(K)
            if (closestK.isNotEmpty() && closestK.all { queried.contains(it.address) }) {
                Log.d(TAG, "Hop $hop: converged (all ${closestK.size} closest nodes queried)")
                break
            }

            val batch = candidates.values
                .filter { !queried.contains(it.address) }
                .sortedWith { a, b -> compareDistance(a.id, b.id, target) }
                .take(ALPHA)

            if (batch.isEmpty()) {
                Log.d(TAG, "Hop $hop: no unqueried candidates left")
                break
            }
            batch.forEach { queried.add(it.address) }
            Log.d(TAG, "Hop $hop: querying ${batch.size} nodes (candidates=${candidates.size}, tokens=${tokens.size})")

            val responses = batch.map { node ->
                async {
                    val resp = if (node.id == null) {
                        sendFindNode(node.address, target)
                    } else {
                        sendGet(node.address, target)
                    }
                    node to resp
                }
            }.awaitAll()

            for ((node, resp) in responses) {
                val r = resp?.getDict("r") ?: continue

                if (node.id != null) {
                    r.getBytes("token")?.let { token ->
                        tokens[node.address] = node to token
                    }
                }

                r.getBytes("nodes")?.let { compactNodes ->
                    for (discovered in parseCompactNodes(compactNodes)) {
                        candidates.putIfAbsent(discovered.address, discovered)
                    }
                }

                val vBytes = r.getBytes("v")
                val sigBytes = r.getBytes("sig")
                val seq = r.getInt("seq")
                val kBytes = r.getBytes("k")

                if (vBytes != null && sigBytes != null && seq != null) {
                    if (kBytes != null && !kBytes.contentEquals(expectedPubKey)) {
                        continue
                    }
                    val signBuf = buildBep44SignBuffer(dhtSalt, seq, vBytes)
                    if (!CallCrypto.verifyEd25519(expectedPubKey, signBuf, sigBytes)) {
                        continue
                    }
                    if (vBytes.size < NONCE_SIZE + 16) {
                        continue
                    }
                    val nonce = vBytes.copyOfRange(0, NONCE_SIZE)
                    val ciphertext = vBytes.copyOfRange(NONCE_SIZE, vBytes.size)
                    val plaintext = CallCrypto.aeadDecrypt(
                        key32 = recordKey,
                        nonce12 = nonce,
                        ciphertext = ciphertext,
                        aad = dhtSalt
                    ) ?: continue

                    val parsed = PeerEndpointRecord.fromBencodeBytes(plaintext) ?: continue
                    if (bestSeq == null || seq > bestSeq ||
                        (seq == bestSeq && parsed.timestamp > (bestRecord?.timestamp ?: 0L))
                    ) {
                        bestSeq = seq
                        bestRecord = parsed
                        Log.d(TAG, "Hop $hop: verified PeerEndpointRecord seq=$seq from ${node.address}")
                    }
                }
            }

            if (stopOnRecord && bestRecord != null) {
                Log.d(TAG, "Hop $hop: found valid PeerEndpointRecord, stopping lookup")
                break
            }
        }

        Log.d(TAG, "iterativeGet finished: tokens=${tokens.size}, bestSeq=$bestSeq, hasRecord=${bestRecord != null}")
        GetLookupResult(
            tokens = tokens.toMap(),
            bestSeq = bestSeq,
            bestRecord = bestRecord
        )
    }

    private suspend fun sendFindNode(address: InetSocketAddress, target: ByteArray): BValue.BDict? {
        val txId = nextTxId()
        val query = bDictOf(
            "t" to BValue.BBytes(txId),
            "y" to BValue.BBytes("q"),
            "q" to BValue.BBytes("find_node"),
            "a" to bDictOf(
                "id" to BValue.BBytes(nodeId),
                "target" to BValue.BBytes(target)
            )
        )
        return rpcQuery(address, txId, query)
    }

    private suspend fun sendGet(address: InetSocketAddress, target: ByteArray): BValue.BDict? {
        val txId = nextTxId()
        val query = bDictOf(
            "t" to BValue.BBytes(txId),
            "y" to BValue.BBytes("q"),
            "q" to BValue.BBytes("get"),
            "a" to bDictOf(
                "id" to BValue.BBytes(nodeId),
                "target" to BValue.BBytes(target)
            )
        )
        return rpcQuery(address, txId, query)
    }

    private suspend fun sendPut(
        address: InetSocketAddress,
        token: ByteArray,
        pubKey: ByteArray,
        salt: ByteArray,
        seq: Long,
        sig: ByteArray,
        encryptedValue: ByteArray
    ): Boolean {
        val txId = nextTxId()
        val query = bDictOf(
            "t" to BValue.BBytes(txId),
            "y" to BValue.BBytes("q"),
            "q" to BValue.BBytes("put"),
            "a" to bDictOf(
                "id" to BValue.BBytes(nodeId),
                "k" to BValue.BBytes(pubKey),
                "salt" to BValue.BBytes(salt),
                "seq" to BValue.BInt(seq),
                "sig" to BValue.BBytes(sig),
                "token" to BValue.BBytes(token),
                "v" to BValue.BBytes(encryptedValue)
            )
        )
        val resp = rpcQuery(address, txId, query) ?: return false
        val ack = resp.getString("y") == "r"
        Log.d(TAG, "sendPut: ack=$ack from $address")
        return ack
    }

    private suspend fun rpcQuery(
        address: InetSocketAddress,
        txId: ByteArray,
        query: BValue.BDict,
        timeoutMs: Long = RPC_TIMEOUT_MS
    ): BValue.BDict? {
        val payload = Bencode.encode(query)
        return try {
            coroutineScope {
                val waiter = async(start = CoroutineStart.UNDISPATCHED) {
                    router.awaitDhtResponse(txId, timeoutMs)
                }
                router.send(payload, address)
                waiter.await() as? BValue.BDict
            }
        } catch (_: Exception) {
            null
        }
    }

    private suspend fun resolveBootstrapNodes(): List<DhtNode> = coroutineScope {
        BOOTSTRAP_NODES.map { (host, port) ->
            async(Dispatchers.IO) {
                try {
                    val addr = InetAddress.getAllByName(host).firstOrNull { it is Inet4Address }
                        ?: return@async null
                    DhtNode(id = null, address = InetSocketAddress(addr, port))
                } catch (_: Exception) {
                    null
                }
            }
        }.awaitAll().filterNotNull()
    }

    private fun nextTxId(): ByteArray {
        val id = txCounter.getAndIncrement()
        return byteArrayOf(
            ((id ushr 8) and 0xFF).toByte(),
            (id and 0xFF).toByte()
        )
    }

    private fun parseCompactNodes(compact: ByteArray): List<DhtNode> {
        val count = compact.size / COMPACT_NODE_SIZE
        if (count == 0) return emptyList()
        val list = ArrayList<DhtNode>(count)
        for (i in 0 until count) {
            val offset = i * COMPACT_NODE_SIZE
            val id = compact.copyOfRange(offset, offset + NODE_ID_SIZE)
            val ipBytes = compact.copyOfRange(offset + NODE_ID_SIZE, offset + NODE_ID_SIZE + 4)
            val port = ((compact[offset + NODE_ID_SIZE + 4].toInt() and 0xFF) shl 8) or
                (compact[offset + NODE_ID_SIZE + 5].toInt() and 0xFF)
            if (port in 1..65535) {
                try {
                    val addr = InetAddress.getByAddress(ipBytes)
                    list.add(DhtNode(id = id, address = InetSocketAddress(addr, port)))
                } catch (_: Exception) {
                    // Skip invalid address.
                }
            }
        }
        return list
    }

    private fun compareDistance(a: ByteArray?, b: ByteArray?, target: ByteArray): Int {
        if (a == null && b == null) return 0
        if (a == null) return 1
        if (b == null) return -1
        val len = minOf(a.size, b.size, target.size)
        for (i in 0 until len) {
            val da = (a[i].toInt() xor target[i].toInt()) and 0xFF
            val db = (b[i].toInt() xor target[i].toInt()) and 0xFF
            if (da != db) return da - db
        }
        return 0
    }

    companion object {
        private const val TAG = "DhtClient"
        private const val NODE_ID_SIZE = 20
        private const val COMPACT_NODE_SIZE = 26
        private const val MAX_HOPS = 16
        private const val ALPHA = 4
        private const val K = 8
        private const val MAX_PUT_TARGETS = 8
        private const val RPC_TIMEOUT_MS = 1800L
        private const val NONCE_SIZE = 12

        private val DHT_SALT_LABEL = "wl-dht-salt-v1".toByteArray(Charsets.UTF_8)
        private val DHT_RECORD_LABEL = "wl-dht-record-v1".toByteArray(Charsets.UTF_8)

        private val BOOTSTRAP_NODES = listOf(
            "router.bittorrent.com" to 6881,
            "dht.transmissionbt.com" to 6881,
            "router.utorrent.com" to 6881
        )

        fun deriveDhtSalt(pairingSecret: ByteArray): ByteArray =
            CallCrypto.hkdfSha256(
                ikm = pairingSecret,
                salt = DHT_SALT_LABEL,
                info = ByteArray(0),
                length = 16
            )

        fun deriveRecordKey(
            pairingSecret: ByteArray,
            publisherEdPub: ByteArray = ByteArray(0)
        ): ByteArray =
            CallCrypto.hkdfSha256(
                ikm = pairingSecret,
                salt = DHT_RECORD_LABEL,
                info = publisherEdPub,
                length = 32
            )

        fun computeBep44Target(ed25519Pub: ByteArray, salt: ByteArray): ByteArray =
            CallCrypto.sha1(ed25519Pub + salt)

        fun seqNonce(seq: Long): ByteArray =
            CallCrypto.buildNonce(0x44.toByte(), seq)

        /**
         * Builds the canonical BEP-44 signing buffer:
         * `4:salt<bencoded(salt)>3:seqi<seq>e1:v<bencoded(v)>`
         */
        fun buildBep44SignBuffer(salt: ByteArray, seq: Long, vBytes: ByteArray): ByteArray {
            val out = ByteArrayOutputStream()
            out.write("4:salt".toByteArray(Charsets.US_ASCII))
            out.write(Bencode.encode(BValue.BBytes(salt)))
            out.write("3:seqi".toByteArray(Charsets.US_ASCII))
            out.write(seq.toString().toByteArray(Charsets.US_ASCII))
            out.write('e'.code)
            out.write("1:v".toByteArray(Charsets.US_ASCII))
            out.write(Bencode.encode(BValue.BBytes(vBytes)))
            return out.toByteArray()
        }
    }
}
