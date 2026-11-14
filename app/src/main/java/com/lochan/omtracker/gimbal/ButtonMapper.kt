package com.lochan.omtracker.gimbal

import android.content.Context
import android.os.SystemClock
import android.view.KeyEvent
import com.lochan.omtracker.core.AppLog
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import org.json.JSONArray
import org.json.JSONObject

enum class GimbalButton(val label: String) {
    RECORD("Record / shutter button"),
    TRIGGER("Trigger (one press)"),
    SWITCH("Switch button (one press)"),
    ZOOM_IN("Zoom slider: zoom in"),
    ZOOM_OUT("Zoom slider: zoom out"),
}

/**
 * A learned button signature: either a key event (gimbal acting as a Bluetooth keyboard), a whole message type
 * (index = -1), or one payload byte becoming a value.
 */
data class ButtonSig(val sender: Int, val cmdSet: Int, val cmdId: Int, val index: Int, val value: Int, val keyCode: Int = -1) {
    fun describe(): String = when {
        keyCode >= 0 -> "Key ${KeyEvent.keyCodeToString(keyCode)}"
        index < 0 -> "Message %02X/%02X from %02X".format(cmdSet, cmdId, sender)
        else -> "Message %02X/%02X byte %d = 0x%02X".format(cmdSet, cmdId, index, value)
    }
}

data class Candidate(val sig: ButtonSig, val score: Float, val hits: Int)

/** Maps gimbal messages to app actions. The mapping is learned on your own unit in Gimbal Lab. */
class ButtonMapper(context: Context) {
    private val prefs = context.getSharedPreferences("buttons", Context.MODE_PRIVATE)
    private val _sigs = MutableStateFlow(load())
    val sigs: StateFlow<Map<GimbalButton, ButtonSig>> = _sigs
    val events = MutableSharedFlow<GimbalButton>(extraBufferCapacity = 16)
    private val lastValue = HashMap<GimbalButton, Int>()
    private val lastFire = HashMap<GimbalButton, Long>()

    fun onFrame(f: DumlFrame) {
        for ((button, s) in _sigs.value) {
            if (s.keyCode >= 0 || s.sender != f.sender || s.cmdSet != f.cmdSet || s.cmdId != f.cmdId) continue
            if (s.index < 0) { fire(button, 250); continue }
            val v = if (s.index < f.payload.size) f.payload[s.index].toInt() and 0xFF else -1
            val prev = synchronized(lastValue) { lastValue.put(button, v) }
            if (v == s.value && prev != s.value) fire(button, 120)
        }
    }

    /** Returns the mapped button if this key is mapped. */
    fun onKey(keyCode: Int): GimbalButton? {
        val b = _sigs.value.entries.firstOrNull { it.value.keyCode == keyCode }?.key ?: return null
        fire(b, 150)
        return b
    }

    private fun fire(b: GimbalButton, debounceMs: Long) {
        val now = SystemClock.uptimeMillis()
        synchronized(lastFire) {
            if (now - (lastFire[b] ?: 0L) < debounceMs) return
            lastFire[b] = now
        }
        AppLog.d("Buttons", "Gimbal button: $b")
        events.tryEmit(b)
    }

    fun set(b: GimbalButton, sig: ButtonSig) {
        _sigs.value = _sigs.value + (b to sig)
        save()
    }

    fun clear(b: GimbalButton) {
        _sigs.value = _sigs.value - b
        save()
    }

    /**
     * Compares a quiet baseline with a window where the user pressed a button, and ranks what changed.
     * Noisy bytes (counters, angles) are ignored because they already vary in the baseline.
     */
    fun analyze(baseline: List<DumlFrame>, capture: List<DumlFrame>, keyCodes: List<Int>): List<Candidate> {
        val out = ArrayList<Candidate>()
        keyCodes.groupingBy { it }.eachCount().forEach { (k, c) ->
            out += Candidate(ButtonSig(0, 0, 0, -1, 0, k), 100f + c, c)
        }
        val baseByKey = baseline.groupBy { it.key }
        for ((key, frames) in capture.groupBy { it.key }) {
            val f0 = frames.first()
            val base = baseByKey[key]
            if (base == null) {
                val hits = frames.size
                out += Candidate(ButtonSig(f0.sender, f0.cmdSet, f0.cmdId, -1, 0), if (hits in 1..8) 60f - hits else 20f, hits)
                continue
            }
            val maxLen = frames.maxOf { it.payload.size }
            for (i in 0 until maxLen) {
                val baseVals = base.mapNotNull { it.payload.getOrNull(i)?.toInt()?.and(0xFF) }.toSet()
                if (baseVals.size > 3) continue
                val fresh = frames.mapNotNull { it.payload.getOrNull(i)?.toInt()?.and(0xFF) }.filter { it !in baseVals }
                if (fresh.isEmpty()) continue
                val value = fresh.groupingBy { it }.eachCount().maxBy { it.value }.key
                val edges = countEdges(frames, i, value)
                val score = 40f + (if (baseVals.size == 1) 10f else 0f) - baseVals.size * 2f + minOf(edges, 4) * 3f
                out += Candidate(ButtonSig(f0.sender, f0.cmdSet, f0.cmdId, i, value), score, edges)
            }
        }
        return out.sortedByDescending { it.score }.take(6)
    }

    private fun countEdges(frames: List<DumlFrame>, index: Int, value: Int): Int {
        var edges = 0
        var prev = -1
        for (f in frames) {
            val v = f.payload.getOrNull(index)?.toInt()?.and(0xFF) ?: -1
            if (v == value && prev != value) edges++
            prev = v
        }
        return edges
    }

    private fun save() {
        val arr = JSONArray()
        _sigs.value.forEach { (b, s) ->
            arr.put(JSONObject().apply {
                put("button", b.name); put("sender", s.sender); put("cmdSet", s.cmdSet); put("cmdId", s.cmdId)
                put("index", s.index); put("value", s.value); put("keyCode", s.keyCode)
            })
        }
        prefs.edit().putString("sigs", arr.toString()).apply()
    }

    private fun load(): Map<GimbalButton, ButtonSig> = try {
        val arr = JSONArray(prefs.getString("sigs", "[]"))
        (0 until arr.length()).associate { i ->
            val o = arr.getJSONObject(i)
            GimbalButton.valueOf(o.getString("button")) to ButtonSig(
                o.getInt("sender"), o.getInt("cmdSet"), o.getInt("cmdId"), o.getInt("index"), o.getInt("value"), o.optInt("keyCode", -1),
            )
        }
    } catch (e: Exception) {
        emptyMap()
    }
}
