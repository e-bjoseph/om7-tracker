package com.lochan.omtracker.gimbal

import android.os.SystemClock

/** Keeps per-message statistics for Gimbal Lab, and records capture windows for button learning. */
class PacketMonitor {
    data class Row(
        val key: Long,
        val sender: Int,
        val receiver: Int,
        val cmdSet: Int,
        val cmdId: Int,
        val flags: Int,
        val count: Long,
        val hz: Float,
        val payload: ByteArray,
        val changed: BooleanArray,
        val ageMs: Long,
    ) {
        fun describe() = "%02X→%02X %02X/%02X f%02X n=%d %.1fHz [%s]".format(sender, receiver, cmdSet, cmdId, flags, count, hz, payload.toHex())
    }

    class Capture {
        private val frames = ArrayList<DumlFrame>()
        private val keys = ArrayList<Int>()
        @Synchronized fun addFrame(f: DumlFrame) { if (frames.size < 20_000) frames += f }
        @Synchronized fun addKey(k: Int) { keys += k }
        @Synchronized fun frames(): List<DumlFrame> = frames.toList()
        @Synchronized fun keys(): List<Int> = keys.toList()
    }

    private class Entry(val f: DumlFrame) {
        var count = 0L
        var last: ByteArray = f.payload
        var changed = BooleanArray(f.payload.size)
        var lastAt = 0L
        var windowStart = SystemClock.uptimeMillis()
        var windowCount = 0
        var hz = 0f
    }

    private val entries = LinkedHashMap<Long, Entry>()
    @Volatile private var capture: Capture? = null

    fun onFrame(f: DumlFrame) {
        val now = SystemClock.uptimeMillis()
        synchronized(entries) {
            // Keyed by message type *and* flags, so replies (flags 0x80+) show up apart from pushes.
            val e = entries.getOrPut(f.key or (f.flags.toLong() shl 32)) { Entry(f) }
            val prev = e.last
            e.changed = BooleanArray(f.payload.size) { i -> i >= prev.size || prev[i] != f.payload[i] }
            e.last = f.payload
            e.count++
            e.lastAt = now
            e.windowCount++
            val span = now - e.windowStart
            if (span >= 2000) {
                e.hz = e.windowCount * 1000f / span
                e.windowCount = 0
                e.windowStart = now
            }
        }
        capture?.addFrame(f)
    }

    fun rows(): List<Row> {
        val now = SystemClock.uptimeMillis()
        return synchronized(entries) {
            entries.map { (k, e) ->
                Row(k, e.f.sender, e.f.receiver, e.f.cmdSet, e.f.cmdId, e.f.flags, e.count, e.hz, e.last, e.changed, now - e.lastAt)
            }
        }
    }

    fun clear() = synchronized(entries) { entries.clear() }

    /** Last payload of every message type, to compare against later with [diffSince]. */
    fun snapshot(): Map<Long, ByteArray> = synchronized(entries) { entries.mapValues { it.value.last } }

    /** One line per message type whose payload changed since [snap], listing only the changed bytes. */
    fun diffSince(snap: Map<Long, ByteArray>): List<String> = synchronized(entries) {
        entries.mapNotNull { (k, e) ->
            val old = snap[k] ?: return@mapNotNull null
            val cur = e.last
            val idx = (0 until maxOf(old.size, cur.size)).filter { i -> old.getOrNull(i) != cur.getOrNull(i) }
            if (idx.isEmpty()) return@mapNotNull null
            fun hx(b: Byte?) = b?.let { "%02X".format(it.toInt() and 0xFF) } ?: "--"
            "%02X→%02X %02X/%02X changed: ".format(e.f.sender, e.f.receiver, e.f.cmdSet, e.f.cmdId) +
                idx.take(20).joinToString(" ") { i -> "[$i]${hx(old.getOrNull(i))}→${hx(cur.getOrNull(i))}" } +
                (if (idx.size > 20) " …+${idx.size - 20} more" else "")
        }
    }

    fun startCapture(): Capture = Capture().also { capture = it }

    fun stopCapture(): Capture? {
        val c = capture
        capture = null
        return c
    }

    /** Key presses (e.g. from the gimbal's Bluetooth-keyboard mode) during learning. Returns true if captured. */
    fun onKeyDuringCapture(keyCode: Int): Boolean {
        val c = capture ?: return false
        c.addKey(keyCode)
        return true
    }
}
