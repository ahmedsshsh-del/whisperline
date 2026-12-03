package com.whisperline.app.network

import java.io.ByteArrayOutputStream
import java.util.TreeMap

/**
 * Immutable byte-array wrapper with unsigned lexicographical [Comparable] ordering,
 * suitable as a [BDict] key to guarantee canonical Bencode key sorting.
 */
class ByteArrayKey(val bytes: ByteArray) : Comparable<ByteArrayKey> {

    constructor(text: String) : this(text.toByteArray(Charsets.UTF_8))

    override fun compareTo(other: ByteArrayKey): Int {
        val minLen = minOf(bytes.size, other.bytes.size)
        for (i in 0 until minLen) {
            val a = bytes[i].toInt() and 0xFF
            val b = other.bytes[i].toInt() and 0xFF
            if (a != b) return a - b
        }
        return bytes.size - other.bytes.size
    }

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is ByteArrayKey) return false
        return bytes.contentEquals(other.bytes)
    }

    override fun hashCode(): Int = bytes.contentHashCode()

    override fun toString(): String = String(bytes, Charsets.UTF_8)
}

/**
 * Abstract syntax tree for Bencode values (integers, byte strings, lists, dictionaries).
 */
sealed class BValue {

    data class BInt(val value: Long) : BValue()

    class BBytes(val bytes: ByteArray) : BValue() {
        constructor(text: String) : this(text.toByteArray(Charsets.UTF_8))

        fun asString(): String = String(bytes, Charsets.UTF_8)

        override fun equals(other: Any?): Boolean {
            if (this === other) return true
            if (other !is BBytes) return false
            return bytes.contentEquals(other.bytes)
        }

        override fun hashCode(): Int = bytes.contentHashCode()

        override fun toString(): String = "BBytes(${bytes.size} bytes)"
    }

    data class BList(val items: List<BValue>) : BValue()

    data class BDict(val entries: Map<ByteArrayKey, BValue>) : BValue() {
        operator fun get(key: String): BValue? = entries[ByteArrayKey(key)]

        fun getBytes(key: String): ByteArray? = (get(key) as? BBytes)?.bytes

        fun getString(key: String): String? = (get(key) as? BBytes)?.asString()

        fun getInt(key: String): Long? = (get(key) as? BInt)?.value

        fun getList(key: String): List<BValue>? = (get(key) as? BList)?.items

        fun getDict(key: String): BDict? = get(key) as? BDict
    }
}

/**
 * Canonical Bencode encoder and decoder (BEP-3 / BEP-44).
 */
object Bencode {

    fun encode(value: BValue): ByteArray {
        val out = ByteArrayOutputStream()
        encodeInto(value, out)
        return out.toByteArray()
    }

    private fun encodeInto(value: BValue, out: ByteArrayOutputStream) {
        when (value) {
            is BValue.BInt -> {
                out.write('i'.code)
                out.write(value.value.toString().toByteArray(Charsets.US_ASCII))
                out.write('e'.code)
            }
            is BValue.BBytes -> {
                out.write(value.bytes.size.toString().toByteArray(Charsets.US_ASCII))
                out.write(':'.code)
                out.write(value.bytes)
            }
            is BValue.BList -> {
                out.write('l'.code)
                for (item in value.items) {
                    encodeInto(item, out)
                }
                out.write('e'.code)
            }
            is BValue.BDict -> {
                out.write('d'.code)
                val sorted = TreeMap<ByteArrayKey, BValue>(value.entries)
                for ((key, v) in sorted) {
                    out.write(key.bytes.size.toString().toByteArray(Charsets.US_ASCII))
                    out.write(':'.code)
                    out.write(key.bytes)
                    encodeInto(v, out)
                }
                out.write('e'.code)
            }
        }
    }

    fun decode(data: ByteArray): BValue? {
        if (data.isEmpty()) return null
        val cursor = IntArray(1)
        val parsed = decodeAt(data, cursor) ?: return null
        return if (cursor[0] == data.size) parsed else null
    }

    private fun decodeAt(data: ByteArray, cursor: IntArray): BValue? {
        val pos = cursor[0]
        if (pos >= data.size) return null

        return when (val ch = data[pos].toInt() and 0xFF) {
            'i'.code -> decodeInt(data, cursor)
            'l'.code -> decodeList(data, cursor)
            'd'.code -> decodeDict(data, cursor)
            in '0'.code..'9'.code -> decodeBytes(data, cursor)
            else -> null
        }
    }

    private fun decodeInt(data: ByteArray, cursor: IntArray): BValue.BInt? {
        var pos = cursor[0] + 1 // skip 'i'
        val endIdx = indexOfByte(data, pos, 'e'.code.toByte())
        if (endIdx < 0 || endIdx == pos) return null

        val numStr = String(data, pos, endIdx - pos, Charsets.US_ASCII)
        if (numStr == "-0") return null
        if (numStr.length > 1 && numStr[0] == '0') return null
        if (numStr.length > 2 && numStr[0] == '-' && numStr[1] == '0') return null

        val value = numStr.toLongOrNull() ?: return null
        cursor[0] = endIdx + 1
        return BValue.BInt(value)
    }

    private fun decodeBytes(data: ByteArray, cursor: IntArray): BValue.BBytes? {
        val pos = cursor[0]
        val colonIdx = indexOfByte(data, pos, ':'.code.toByte())
        if (colonIdx < 0 || colonIdx == pos) return null

        val lenStr = String(data, pos, colonIdx - pos, Charsets.US_ASCII)
        if (lenStr.length > 1 && lenStr[0] == '0') return null
        val len = lenStr.toIntOrNull() ?: return null
        if (len < 0) return null

        val start = colonIdx + 1
        if (start + len > data.size || start + len < start) return null

        val bytes = data.copyOfRange(start, start + len)
        cursor[0] = start + len
        return BValue.BBytes(bytes)
    }

    private fun decodeList(data: ByteArray, cursor: IntArray): BValue.BList? {
        cursor[0] += 1 // skip 'l'
        val items = mutableListOf<BValue>()
        while (cursor[0] < data.size) {
            if (data[cursor[0]] == 'e'.code.toByte()) {
                cursor[0] += 1
                return BValue.BList(items)
            }
            val item = decodeAt(data, cursor) ?: return null
            items.add(item)
        }
        return null
    }

    private fun decodeDict(data: ByteArray, cursor: IntArray): BValue.BDict? {
        cursor[0] += 1 // skip 'd'
        val map = TreeMap<ByteArrayKey, BValue>()
        while (cursor[0] < data.size) {
            if (data[cursor[0]] == 'e'.code.toByte()) {
                cursor[0] += 1
                return BValue.BDict(map)
            }
            val keyVal = decodeBytes(data, cursor) ?: return null
            val value = decodeAt(data, cursor) ?: return null
            map[ByteArrayKey(keyVal.bytes)] = value
        }
        return null
    }

    private fun indexOfByte(data: ByteArray, start: Int, target: Byte): Int {
        for (i in start until data.size) {
            if (data[i] == target) return i
        }
        return -1
    }
}

internal fun bDictOf(vararg pairs: Pair<String, BValue>): BValue.BDict {
    val map = TreeMap<ByteArrayKey, BValue>()
    for ((k, v) in pairs) {
        map[ByteArrayKey(k)] = v
    }
    return BValue.BDict(map)
}
