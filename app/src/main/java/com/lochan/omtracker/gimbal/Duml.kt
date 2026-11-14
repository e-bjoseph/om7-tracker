package com.lochan.omtracker.gimbal

/**
 * DJI DUML framing, as used by Osmo Mobile gimbals over BLE (write to FFF5, notifications on FFF4).
 *
 * Frame: 55 | len(10 bit) + version | crc8(header) | sender | receiver | seq(2) | flags | cmdSet | cmdId | payload | crc16
 * Pure Kotlin so it can be unit-tested on the JVM.
 */
object Duml {
    const val APP = 0x02
    const val GIMBAL = 0x04

    fun crc8(data: ByteArray, len: Int, start: Int = 0): Int {
        var c = 0x77
        for (i in start until start + len) {
            c = c xor (data[i].toInt() and 0xFF)
            repeat(8) { c = if ((c and 1) != 0) (c ushr 1) xor 0x8C else c ushr 1 }
        }
        return c and 0xFF
    }

    fun crc16(data: ByteArray, len: Int, start: Int = 0): Int {
        var c = 0x3692
        for (i in start until start + len) {
            c = c xor (data[i].toInt() and 0xFF)
            repeat(8) { c = if ((c and 1) != 0) (c ushr 1) xor 0x8408 else c ushr 1 }
        }
        return c and 0xFFFF
    }

    fun build(
        cmdSet: Int,
        cmdId: Int,
        payload: ByteArray,
        seq: Int,
        flags: Int = 0x00,
        sender: Int = APP,
        receiver: Int = GIMBAL,
    ): ByteArray {
        val n = 11 + payload.size + 2
        require(n < 1024) { "DUML frame too long" }
        val b = ByteArray(n)
        b[0] = 0x55
        b[1] = (n and 0xFF).toByte()
        b[2] = ((1 shl 2) or ((n shr 8) and 0x03)).toByte()
        b[3] = crc8(b, 3).toByte()
        b[4] = sender.toByte()
        b[5] = receiver.toByte()
        b[6] = (seq and 0xFF).toByte()
        b[7] = ((seq shr 8) and 0xFF).toByte()
        b[8] = flags.toByte()
        b[9] = cmdSet.toByte()
        b[10] = cmdId.toByte()
        payload.copyInto(b, 11)
        val c = crc16(b, n - 2)
        b[n - 2] = (c and 0xFF).toByte()
        b[n - 1] = ((c shr 8) and 0xFF).toByte()
        return b
    }
}

class DumlFrame(
    val sender: Int,
    val receiver: Int,
    val seq: Int,
    val flags: Int,
    val cmdSet: Int,
    val cmdId: Int,
    val payload: ByteArray,
    val raw: ByteArray,
) {
    val key: Long get() = (sender.toLong() shl 24) or (receiver.toLong() shl 16) or (cmdSet.toLong() shl 8) or cmdId.toLong()
    override fun toString() = "%02X→%02X %02X/%02X [%s]".format(sender, receiver, cmdSet, cmdId, payload.toHex())
}

/** Reassembles DUML frames from BLE notifications, which may split or merge frames. */
class DumlParser {
    private var buf = ByteArray(4096)
    private var n = 0
    var crcErrors = 0L
        private set

    fun feed(data: ByteArray): List<DumlFrame> {
        if (n + data.size > buf.size) {
            if (data.size >= buf.size) {
                buf = ByteArray(data.size * 2)
                n = 0
            } else {
                val keep = (buf.size - data.size).coerceAtMost(n)
                buf.copyInto(buf, 0, n - keep, n)
                n = keep
            }
        }
        data.copyInto(buf, n)
        n += data.size

        val out = ArrayList<DumlFrame>(2)
        var i = 0
        while (true) {
            while (i < n && buf[i] != 0x55.toByte()) i++
            if (n - i < 4) break
            if (Duml.crc8(buf, 3, i) != (buf[i + 3].toInt() and 0xFF)) { i++; continue }
            val len = (buf[i + 1].toInt() and 0xFF) or ((buf[i + 2].toInt() and 0x03) shl 8)
            if (len < 13) { i++; continue }
            if (n - i < len) break
            val expected = Duml.crc16(buf, len - 2, i)
            val got = (buf[i + len - 2].toInt() and 0xFF) or ((buf[i + len - 1].toInt() and 0xFF) shl 8)
            if (expected != got) { crcErrors++; i++; continue }
            val raw = buf.copyOfRange(i, i + len)
            out += DumlFrame(
                sender = raw[4].u,
                receiver = raw[5].u,
                seq = raw[6].u or (raw[7].u shl 8),
                flags = raw[8].u,
                cmdSet = raw[9].u,
                cmdId = raw[10].u,
                payload = raw.copyOfRange(11, len - 2),
                raw = raw,
            )
            i += len
        }
        if (i > 0) {
            buf.copyInto(buf, 0, i, n)
            n -= i
        }
        return out
    }
}

private val Byte.u: Int get() = toInt() and 0xFF

fun ByteArray.toHex(sep: String = " "): String = joinToString(sep) { "%02X".format(it.toInt() and 0xFF) }

fun parseHex(text: String): ByteArray? {
    val clean = text.replace("0x", "", ignoreCase = true).filter { it.isLetterOrDigit() }
    if (clean.length % 2 != 0) return null
    return try {
        ByteArray(clean.length / 2) { clean.substring(it * 2, it * 2 + 2).toInt(16).toByte() }
    } catch (e: NumberFormatException) {
        null
    }
}
