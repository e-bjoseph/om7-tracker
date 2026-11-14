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
        val count: Long,
        val hz: Float,
        val payload: ByteArray,
        val changed: BooleanArray,
        val ageMs: Long,
    ) {
        fun describe() = "%02X→%02X %02X/%02X n=%d %.1fHz [%s]".format(sender, receiver, cmdSet, cmdId, count, hz, payload.toHex())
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
            val e = entries.getOrPut(f.key) { Entry(f) }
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
            entries.values.map {
                Row(it.f.key, it.f.sender, it.f.receiver, it.f.cmdSet, it.f.cmdId, it.count, it.hz, it.last, it.changed, now - it.lastAt)
            }
        }
    }

    fun clear() = synchronized(entries) { entries.clear() }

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
