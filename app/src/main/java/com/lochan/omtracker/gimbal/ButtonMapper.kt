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

fun keyName(code: Int): String = KeyEvent.keyCodeToString(code).removePrefix("KEYCODE_")

/** Maps the gimbal's own controls to app actions. What each one sends is learned on your unit in Gimbal Lab. */
class ButtonMapper(context: Context) {
    private val prefs = context.getSharedPreferences("buttons", Context.MODE_PRIVATE)
    private val _sigs = MutableStateFlow(load())
    val sigs: StateFlow<Map<GimbalButton, ButtonSig>> = _sigs
    val events = MutableSharedFlow<ButtonMatcher.Press>(extraBufferCapacity = 16)
    private val matcher = ButtonMatcher()
    private val watch = HandleWatch()
    private var lastLogMs = 0L
    private var skipped = 0

    fun onFrame(f: DumlFrame) {
        watch.onFrame(f)?.let { logHandle(it) }
        val presses = synchronized(matcher) { matcher.onFrame(f, _sigs.value, SystemClock.elapsedRealtimeNanos()) }
        presses.forEach { emit(it) }
    }

    /** True if this key is one of the gimbal's learned controls. */
    fun onKey(keyCode: Int): Boolean {
        if (_sigs.value.values.none { it.keyCode == keyCode }) return false
        synchronized(matcher) { matcher.onKey(keyCode, _sigs.value, SystemClock.elapsedRealtimeNanos()) }.forEach { emit(it) }
        return true
    }

    /** Finishes press counts when no frames arrive (keys only, or gimbal not connected). */
    fun tick() = synchronized(matcher) { matcher.tick(SystemClock.elapsedRealtimeNanos()) }.forEach { emit(it) }

    fun held(b: GimbalButton) = synchronized(matcher) { matcher.held(b) }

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
