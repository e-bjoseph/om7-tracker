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
import java.util.concurrent.ConcurrentLinkedQueue

fun keyName(code: Int): String = KeyEvent.keyCodeToString(code).removePrefix("KEYCODE_")

/**
 * Maps the gimbal's own controls to app actions. An Osmo Mobile 7 uses its measured layout ([Om7Handle]);
 * other gimbals use what was learned on the unit in Gimbal Lab.
 */
class ButtonMapper(context: Context) {
    private val prefs = context.getSharedPreferences("buttons", Context.MODE_PRIVATE)
    private val _sigs = MutableStateFlow(load())
    /** What was learned in Gimbal Lab (not used on an Osmo Mobile 7). */
    val sigs: StateFlow<Map<GimbalButton, ButtonSig>> = _sigs
    private val _om7 = MutableStateFlow(false)
    /** The connected gimbal reported itself as an Osmo Mobile 7. */
    val om7: StateFlow<Boolean> = _om7
    val events = MutableSharedFlow<ButtonMatcher.Press>(extraBufferCapacity = 16)
    private val matcher = ButtonMatcher()
    private val watch = HandleWatch()
    private val zoomEvents = ConcurrentLinkedQueue<ZoomEvent>()
    private var lastZoomEvent: ZoomEvent? = null
    @Volatile private var handleAtMs = 0L
    @Volatile private var traceFromMs = 0L
    @Volatile private var traceUntilMs = 0L
    private val traceLast = HashMap<Long, ByteArray>()
    private var lastLogMs = 0L
    private var skipped = 0

    /** The signatures in use: the OM 7's own layout, or the learned ones. */
    fun active(): Map<GimbalButton, ButtonSig> = if (_om7.value) Om7Handle.buttons else _sigs.value

    /** Handle joystick, -1..1 (right / up positive); zero when no fresh handle report. */
    @Volatile var stickX = 0f; private set
    @Volatile var stickY = 0f; private set
    fun stick(): Pair<Float, Float> = if (handleFresh()) stickX to stickY else 0f to 0f

    fun onFrame(f: DumlFrame) {
        if (f.cmdSet == 0x04 && f.cmdId == 0x1C && f.payload.isNotEmpty()) {
            val isOm7 = (f.payload[0].toInt() and 0xFF) == Om7Handle.TYPE
            if (isOm7 != _om7.value) {
                _om7.value = isOm7
                AppLog.i("Buttons", if (isOm7) "Osmo Mobile 7: using its button layout" else "Gimbal type 0x%02X: using learned buttons".format(f.payload[0].toInt() and 0xFF))
            }
        }
        if (tracing) trace(f) else watch.onFrame(f)?.let { logHandle(it) }
        val now = SystemClock.elapsedRealtimeNanos()
        val presses = synchronized(matcher) {
            if (_om7.value && Om7Handle.isHandle(f)) {
                handleAtMs = SystemClock.uptimeMillis()
                Om7Handle.stick(f.payload).let { stickX = it.first; stickY = it.second }
                // Each code lasts one report (sometimes two): act on its first one.
                val ev = Om7Handle.zoomEvent(f.payload)
                if (ev != null && ev != lastZoomEvent) {
                    zoomEvents.add(ev)
                    AppLog.d("Buttons", "Zoom slider: $ev")
                }
                lastZoomEvent = ev
                // A double press or hold of the trigger (recentre, lock) is the gimbal's, not a tracking toggle.
                if (Om7Handle.triggerGesture(f.payload)) matcher.block(GimbalButton.TRIGGER, now + 1_000_000_000L)
            }
            matcher.onFrame(f, active(), now)
        }
        presses.forEach { emit(it) }
    }

    /**
     * For [seconds], logs every change of the handle message (04/57) and the gimbal's other frequent status
     * messages (04/27, 04/6F), frame by frame with milliseconds: how the zoom slider reports being held.
     */
    fun startTrace(seconds: Int) {
        synchronized(traceLast) { traceLast.clear() }
        traceFromMs = SystemClock.uptimeMillis()
        traceUntilMs = traceFromMs + seconds * 1000L
    }

    fun stopTrace() {
        traceUntilMs = 0L
    }

    val tracing: Boolean get() = SystemClock.uptimeMillis() < traceUntilMs

    private fun trace(f: DumlFrame) {
        if (f.cmdSet != 0x04 || (f.cmdId != 0x57 && f.cmdId != 0x27 && f.cmdId != 0x6F)) return
        val changed = synchronized(traceLast) {
            val prev = traceLast.put(f.key, f.payload)
            prev == null || !prev.contentEquals(f.payload)
        }
        if (changed) AppLog.d("Trace", "+%d ms %02X/%02X [%s]".format(SystemClock.uptimeMillis() - traceFromMs, f.cmdSet, f.cmdId, f.payload.toHex()))
    }

    /** True if this key is one of the gimbal's controls. */
    fun onKey(keyCode: Int): Boolean {
        val sigs = active()
        if (sigs.values.none { it.keyCode == keyCode }) return false
        synchronized(matcher) { matcher.onKey(keyCode, sigs, SystemClock.elapsedRealtimeNanos()) }.forEach { emit(it) }
        return true
    }

    /** Finishes press counts when no frames arrive (keys only, or gimbal not connected). */
    fun tick() = synchronized(matcher) { matcher.tick(SystemClock.elapsedRealtimeNanos()) }.forEach { emit(it) }

    fun held(b: GimbalButton) = synchronized(matcher) { matcher.held(b) }

    /** Next zoom slider event from an Osmo Mobile 7 (hold started/ended, quick push), or null. */
    fun pollZoomEvent(): ZoomEvent? = zoomEvents.poll()

    /** The handle is still reporting (a lost link mid-hold must stop the zoom). */
    fun handleFresh() = SystemClock.uptimeMillis() - handleAtMs < 500

    /** Other gimbals: the learned zoom controls as pressed (+1 in, -1 out) or not (0). */
    fun zoomLevel(): Int = when {
        _om7.value -> 0
        held(GimbalButton.ZOOM_IN) -> 1
        held(GimbalButton.ZOOM_OUT) -> -1
        else -> 0
    }

    private fun emit(p: ButtonMatcher.Press) {
        AppLog.d("Buttons", "Gimbal button: ${p.button}" + if (p.count > 1) " ×${p.count}" else "")
        events.tryEmit(p)
    }

    /** At most ~8 handle lines a second, so holding the zoom slider doesn't flood the log. */
    private fun logHandle(line: String) {
        val now = SystemClock.uptimeMillis()
        if (now - lastLogMs < 120) {
            skipped++
            return
        }
        lastLogMs = now
        AppLog.d("Gimbal", if (skipped > 0) "$line (+$skipped more)" else line)
        skipped = 0
    }

    fun set(b: GimbalButton, sig: ButtonSig) {
        _sigs.value = _sigs.value + (b to sig)
        save()
    }

    fun setAll(m: Map<GimbalButton, ButtonSig>) {
        _sigs.value = _sigs.value + m
        save()
    }

    fun clear(b: GimbalButton) {
        _sigs.value = _sigs.value - b
        save()
    }

    private fun save() {
        val arr = JSONArray()
        _sigs.value.forEach { (b, s) ->
            arr.put(JSONObject().apply {
                put("button", b.name); put("sender", s.sender); put("cmdSet", s.cmdSet); put("cmdId", s.cmdId)
                put("index", s.index); put("value", s.value); put("keyCode", s.keyCode)
                put("mask", s.mask); put("sign", s.sign); put("event", s.event)
            })
        }
        prefs.edit().putString("sigs", arr.toString()).apply()
    }

    private fun load(): Map<GimbalButton, ButtonSig> = try {
        val arr = JSONArray(prefs.getString("sigs", "[]"))
        (0 until arr.length()).associate { i ->
            val o = arr.getJSONObject(i)
            GimbalButton.valueOf(o.getString("button")) to ButtonSig(
                o.getInt("sender"), o.getInt("cmdSet"), o.getInt("cmdId"), o.getInt("index"), o.getInt("value"),
                keyCode = o.optInt("keyCode", -1), mask = o.optInt("mask", 0xFF), sign = o.optInt("sign", 0),
                event = o.optBoolean("event", false),
            )
        }
    } catch (e: Exception) {
        emptyMap()
    }
}
