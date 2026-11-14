package com.lochan.omtracker.gimbal

import kotlin.math.abs
import kotlin.math.sign

/*
 * The gimbal's own controls. What the Osmo Mobile sends for them isn't published, so it's learned on the user's
 * unit. Known from other models (community notes): the handle pushes its controls ~18×/s as DUML 04/57
 * ("handheld stick state": stick X and Y as int16, then a button bit field and extra bytes; on an OM 6 the
 * trigger set bits 0x60 and the side wheel showed up in the extra bytes), the old handheld protocol sends the
 * shutter as 02/7C (1 = photo, 2 = record, 3 = long press), and some units send the shutter as a Bluetooth
 * volume key instead. Pure Kotlin, unit-tested.
 */

enum class GimbalButton(val label: String) {
    RECORD("Record / shutter button"),
    TRIGGER("Trigger"),
    SWITCH("Switch button"),
    ZOOM_IN("Zoom slider up (zoom in)"),
    ZOOM_OUT("Zoom slider down (zoom out)"),
}

/**
 * What one control sends. One of:
 *  - [keyCode] ≥ 0: an Android key (the gimbal acting as a Bluetooth keyboard or volume button);
 *  - [event]: a message that only shows up when the control is used, one per press ([index] < 0: any such
 *    message; otherwise one whose byte [index] is [value]);
 *  - [sign] ≠ 0: byte [index] of a steady message, read as a signed number, is pushed while it has this sign;
 *  - otherwise: byte [index] of a steady message has the bits [mask] equal to [value] while pressed.
 */
data class ButtonSig(
    val sender: Int,
    val cmdSet: Int,
    val cmdId: Int,
    val index: Int,
    val value: Int,
    val keyCode: Int = -1,
    val mask: Int = 0xFF,
    val sign: Int = 0,
    val event: Boolean = false,
) {
    fun describe(keyName: (Int) -> String = { "code $it" }): String = when {
        keyCode >= 0 -> "Key ${keyName(keyCode)}"
        index < 0 -> "Message %02X/%02X".format(cmdSet, cmdId)
        event -> "Message %02X/%02X with byte %d = 0x%02X".format(cmdSet, cmdId, index, value)
        sign != 0 -> "Message %02X/%02X byte %d %s 0".format(cmdSet, cmdId, index, if (sign > 0) "above" else "below")
        mask != 0xFF -> "Message %02X/%02X byte %d bits 0x%02X".format(cmdSet, cmdId, index, mask)
        else -> "Message %02X/%02X byte %d = 0x%02X".format(cmdSet, cmdId, index, value)
    }

    /** One press per message rather than a held state. */
    val isEvent: Boolean get() = event || index < 0

    fun sameSource(f: DumlFrame) = keyCode < 0 && f.sender == sender && f.cmdSet == cmdSet && f.cmdId == cmdId

    /** Pressed in this frame? Null if the frame doesn't carry the byte. */
    fun pressed(f: DumlFrame): Boolean? {
        if (index < 0) return true
        val b = f.payload.getOrNull(index)?.toInt() ?: return null // signed
        return if (sign != 0) sign * b > 0 else (b and 0xFF and mask) == (value and mask)
    }
}

data class Candidate(val sig: ButtonSig, val score: Float, val hits: Int)

object ButtonAnalysis {
    /**
     * Compares a hands-off [baseline] with a [capture] in which one control was used about 3 times, and ranks
     * what could be that control. Bytes that already change at rest (counters, angles) are left out.
     */
    fun analyze(baseline: List<DumlFrame>, capture: List<DumlFrame>, keyCodes: List<Int>): List<Candidate> {
        val out = ArrayList<Candidate>()
        keyCodes.groupingBy { it }.eachCount().forEach { (k, c) -> out += Candidate(ButtonSig(0, 0, 0, -1, 0, keyCode = k), 100f + c, c) }
        val baseByKey = baseline.groupBy { it.key }
        for ((key, frames) in capture.groupBy { it.key }) {
            val f0 = frames.first()
            if ((f0.flags and 0x80) != 0) continue // replies to our own commands
            val base = baseByKey[key]
            if (base == null) newMessage(f0, frames, out)
            else for (i in 0 until frames.maxOf { it.payload.size }) byteCandidates(f0, base, frames, i, out)
        }
        return out.sortedByDescending { it.score }.distinctBy { it.sig }.take(8)
    }

    /** A message that only appears when the control is used: one per press, maybe with a code in its first byte. */
    private fun newMessage(f0: DumlFrame, frames: List<DumlFrame>, out: MutableList<Candidate>) {
        val n = frames.size
        out += Candidate(ButtonSig(f0.sender, f0.cmdSet, f0.cmdId, -1, 0, event = true), 70f - abs(n - 3), n)
        val codes = frames.mapNotNull { it.payload.firstOrNull()?.toInt()?.and(0xFF) }
        val top = codes.groupingBy { it }.eachCount().maxByOrNull { it.value } ?: return
        // With press and release codes (e.g. 2 then 0), only the press code counts each press once.
        val score = if (codes.toSet().size > 1) 72f - abs(top.value - 3) else 60f
        out += Candidate(ButtonSig(f0.sender, f0.cmdSet, f0.cmdId, 0, top.key, event = true), score, top.value)
    }

    private fun byteCandidates(f0: DumlFrame, base: List<DumlFrame>, frames: List<DumlFrame>, i: Int, out: MutableList<Candidate>) {
        if (f0.cmdSet == 0x04 && f0.cmdId == 0x57 && i < 4) return // the joystick: a thumb resting on it isn't a button
        val rest = base.mapNotNull { it.payload.getOrNull(i)?.toInt()?.and(0xFF) }.toSet()
        if (rest.size != 1) return
        val r = rest.first()
        val eps = episodes(frames.map { it.payload.getOrNull(i)?.toInt()?.and(0xFF) ?: r }, r)
        if (eps.isEmpty()) return
        val n = eps.size
        val score = 50f - 4f * minOf(abs(n - 3), 5)
        fun add(sig: ButtonSig, bonus: Float) {
            out += Candidate(sig, score + bonus, n)
        }
        // Bits that came on in every press: a button in a bit field.
        val on = eps.fold(0xFF) { acc, ep -> acc and ep.fold(0) { a, v -> a or (v and r.inv() and 0xFF) } }
        if (on != 0) add(ButtonSig(f0.sender, f0.cmdSet, f0.cmdId, i, on, mask = on), 8f)
        // A byte resting at 0 that swings the same way every time: a slider or stick direction.
        if (r == 0) {
            val dirs = eps.map { ep -> ep.sumOf { v -> v.toByte().toInt() }.sign }
            if (dirs[0] != 0 && dirs.all { it == dirs[0] }) add(ButtonSig(f0.sender, f0.cmdSet, f0.cmdId, i, 0, sign = dirs[0]), 10f)
        }
        // Otherwise the value it most often had while pressed.
        val top = eps.flatten().groupingBy { it }.eachCount().maxByOrNull { it.value }!!.key
        add(ButtonSig(f0.sender, f0.cmdSet, f0.cmdId, i, top), 0f)
    }

    /** Runs of consecutive values that differ from the resting value [r]. */
    fun episodes(vals: List<Int>, r: Int): List<List<Int>> {
        val out = ArrayList<List<Int>>()
        var cur = ArrayList<Int>()
        for (v in vals) {
            if (v != r) {
                cur += v
            } else if (cur.isNotEmpty()) {
                out += cur
                cur = ArrayList()
            }
        }
        if (cur.isNotEmpty()) out += cur
        return out
    }

    /** How many separate presses [sig] sees in a capture. */
    fun presses(sig: ButtonSig, frames: List<DumlFrame>, keyCodes: List<Int>): Int {
        if (sig.keyCode >= 0) return keyCodes.count { it == sig.keyCode }
        var n = 0
        var down = false
        for (f in frames) {
            if (!sig.sameSource(f)) continue
            val p = sig.pressed(f) ?: continue
            if (sig.isEvent) {
                if (p) n++
            } else {
                if (p && !down) n++
                down = p
            }
        }
        return n
    }

    class Step(val button: GimbalButton, val candidates: List<Candidate>, val frames: List<DumlFrame>, val keys: List<Int>)

    /**
     * One signature per control: the best candidate that also fires in its own step and never in the other
     * steps (so the zoom slider's "up" can't also be its "down", or the trigger the switch button), and that
     * no other control already uses.
     */
    fun choose(steps: List<Step>, taken: Collection<ButtonSig> = emptyList()): Map<GimbalButton, ButtonSig> {
        val out = LinkedHashMap<GimbalButton, ButtonSig>()
        for (s in steps) {
            val pick = s.candidates.firstOrNull { c ->
                c.score >= 30f && c.sig !in out.values && c.sig !in taken &&
                    presses(c.sig, s.frames, s.keys) in 2..6 && // asked for 3: allow one missed or doubled
                    steps.none { o -> o !== s && presses(c.sig, o.frames, o.keys) > 0 }
            }
            if (pick != null) out[s.button] = pick.sig
        }
        return out
    }
}

/**
 * Turns the learned controls into presses. Quick presses close together are counted (1, 2 or 3: the gimbal
 * itself recentres on a double press of the trigger, for instance), long holds are dropped (the gimbal's own
 * lock and burst modes), and the zoom slider reports each push at once and whether it's still held.
 */
class ButtonMatcher(private val gapNs: Long = 400_000_000L, private val holdNs: Long = 700_000_000L) {
    data class Press(val button: GimbalButton, val count: Int)

    private class State {
        var down = false
        var downAt = 0L
        var upAt = 0L
        var count = 0
        var lastSeq = -1
    }

    private val states = HashMap<GimbalButton, State>()

    private fun instant(b: GimbalButton) = b == GimbalButton.ZOOM_IN || b == GimbalButton.ZOOM_OUT

    fun held(b: GimbalButton) = states[b]?.down == true

    fun onFrame(f: DumlFrame, sigs: Map<GimbalButton, ButtonSig>, now: Long): List<Press> {
        val out = ArrayList<Press>()
        for ((b, s) in sigs) {
            if (!s.sameSource(f)) continue
            val p = s.pressed(f) ?: continue
            val st = states.getOrPut(b) { State() }
            if (s.isEvent) {
                if (!p || f.seq == st.lastSeq) continue // the same message sent twice
                st.lastSeq = f.seq
                tap(b, st, now, out)
            } else if (p && !st.down) {
                st.down = true
                st.downAt = now
                if (instant(b)) out += Press(b, 1)
            } else if (!p && st.down) {
                st.down = false
                if (!instant(b)) {
                    if (now - st.downAt <= holdNs) {
                        st.count++
                        st.upAt = now
                    } else {
                        st.count = 0 // a hold: the gimbal's own feature
                    }
                }
            }
        }
        return out + tick(now)
    }

    fun onKey(keyCode: Int, sigs: Map<GimbalButton, ButtonSig>, now: Long): List<Press> {
        val out = ArrayList<Press>()
        for ((b, s) in sigs) if (s.keyCode == keyCode) tap(b, states.getOrPut(b) { State() }, now, out)
        return out + tick(now)
    }

    private fun tap(b: GimbalButton, st: State, now: Long, out: MutableList<Press>) {
        if (instant(b)) {
            out += Press(b, 1)
        } else {
            st.count++
            st.upAt = now
        }
    }

    /** Press sequences that have finished (no new press within the gap). */
    fun tick(now: Long): List<Press> {
        val out = ArrayList<Press>()
        for ((b, st) in states) {
            if (!st.down && st.count > 0 && now - st.upAt > gapNs) {
                out += Press(b, st.count.coerceAtMost(3))
                st.count = 0
            }
        }
        return out
    }
}

/**
 * Log lines for the handle's controls message (04/57): every change of its button and extra bytes, and each
 * stick move with how far it went, so a log shows exactly what every control sends.
 */
class HandleWatch {
    private var lastCtl: ByteArray? = null
    private var moving = false
    private var peakX = 0
    private var peakY = 0

    fun onFrame(f: DumlFrame): String? {
        if (f.cmdSet != 0x04 || f.cmdId != 0x57 || f.payload.size < 6) return null
        val p = f.payload
        val x = (p[0].toInt() and 0xFF) or (p[1].toInt() shl 8)
        val y = (p[2].toInt() and 0xFF) or (p[3].toInt() shl 8)
        val ctl = p.copyOfRange(4, p.size)
        val parts = ArrayList<String>()
        lastCtl?.let { if (!it.contentEquals(ctl)) parts += "buttons ${it.toHex()} → ${ctl.toHex()}" }
        lastCtl = ctl
        if (abs(x) + abs(y) > 3) {
            moving = true
            if (abs(x) > abs(peakX)) peakX = x
            if (abs(y) > abs(peakY)) peakY = y
        } else if (moving) {
            moving = false
            parts += "stick moved, furthest x $peakX y $peakY"
            peakX = 0
            peakY = 0
        }
        return if (parts.isEmpty()) null else "Handle: " + parts.joinToString("; ")
    }
}
