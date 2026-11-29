package com.anxdroid.tombonotes.data.remote

import java.io.ByteArrayInputStream
import java.io.DataInputStream
import java.io.EOFException

/**
 * Decoder MessagePack minimale per i messaggi SignalR dell'hub notifiche di Vaultwarden.
 * Restituisce: null, Boolean, Long, Double, String, ByteArray, List<Any?>, Map<Any?, Any?>.
 * I tipi "ext" (es. timestamp) vengono restituiti come ByteArray grezzi.
 */
object MsgPack {

    /** Separa un frame binario SignalR nei singoli messaggi (prefisso di lunghezza varint). */
    fun splitFrames(data: ByteArray): List<ByteArray> {
        val out = ArrayList<ByteArray>()
        var pos = 0
        while (pos < data.size) {
            if (pos >= data.size) break
            var len = 0; var shift = 0
            while (true) {
                val b = data[pos++].toInt() and 0xFF
                len = len or ((b and 0x7F) shl shift)
                if (b and 0x80 == 0) break
                shift += 7
            }
            if (pos + len > data.size) break // frame troncato o non SignalR: ignora il resto
            out += data.copyOfRange(pos, pos + len)
            pos += len
        }
        return out
    }

    /** Ping SignalR (tipo 6) già incorniciato: [lunghezza=2][0x91 0x06]. */
    val PING: ByteArray = byteArrayOf(0x02, 0x91.toByte(), 0x06)

    fun decode(bytes: ByteArray): Any? = DataInputStream(ByteArrayInputStream(bytes)).readValue()

    private fun DataInputStream.readValue(): Any? {
        val t = read()
        if (t < 0) throw EOFException()
        return when {
            t <= 0x7f -> t.toLong()
            t in 0x80..0x8f -> readMap(t and 0x0f)
            t in 0x90..0x9f -> readArray(t and 0x0f)
            t in 0xa0..0xbf -> readStr(t and 0x1f)
            t >= 0xe0 -> (t - 0x100).toLong()
            else -> when (t) {
                0xc0 -> null
                0xc2 -> false
                0xc3 -> true
                0xc4 -> readBin(readUnsignedByte())
                0xc5 -> readBin(readUnsignedShort())
                0xc6 -> readBin(readInt())
                0xc7 -> { val n = readUnsignedByte(); readByte(); readBin(n) }
                0xc8 -> { val n = readUnsignedShort(); readByte(); readBin(n) }
                0xc9 -> { val n = readInt(); readByte(); readBin(n) }
                0xca -> readFloat().toDouble()
                0xcb -> readDouble()
                0xcc -> readUnsignedByte().toLong()
                0xcd -> readUnsignedShort().toLong()
                0xce -> readInt().toLong() and 0xffffffffL
                0xcf -> readLong()
                0xd0 -> readByte().toLong()
                0xd1 -> readShort().toLong()
                0xd2 -> readInt().toLong()
                0xd3 -> readLong()
                0xd4 -> { readByte(); readBin(1) }
                0xd5 -> { readByte(); readBin(2) }
                0xd6 -> { readByte(); readBin(4) }
                0xd7 -> { readByte(); readBin(8) }
                0xd8 -> { readByte(); readBin(16) }
                0xd9 -> readStr(readUnsignedByte())
                0xda -> readStr(readUnsignedShort())
                0xdb -> readStr(readInt())
                0xdc -> readArray(readUnsignedShort())
                0xdd -> readArray(readInt())
                0xde -> readMap(readUnsignedShort())
                0xdf -> readMap(readInt())
                else -> throw IllegalArgumentException("MessagePack: tipo non supportato 0x${t.toString(16)}")
            }
        }
    }

    private fun DataInputStream.readBin(n: Int) = ByteArray(n).also { readFully(it) }
    private fun DataInputStream.readStr(n: Int) = String(readBin(n), Charsets.UTF_8)
    private fun DataInputStream.readArray(n: Int) = List(n) { readValue() }
    private fun DataInputStream.readMap(n: Int): Map<Any?, Any?> {
        val m = LinkedHashMap<Any?, Any?>(n)
        repeat(n) { val k = readValue(); m[k] = readValue() }
        return m
    }
}
