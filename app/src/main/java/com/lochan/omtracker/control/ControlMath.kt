package com.lochan.omtracker.control

import kotlin.math.abs
import kotlin.math.atan
import kotlin.math.sign

/** Records commanded gimbal speeds so the control loop can subtract rotation that happened after a frame was captured. */
class CommandHistory(private val capacity: Int = 512) {
    private val t = LongArray(capacity)
    private val yaw = FloatArray(capacity)
    private val pitch = FloatArray(capacity)
    private var head = 0
    private var size = 0

    @Synchronized
    fun add(tNs: Long, yawDps: Float, pitchDps: Float) {
        t[head] = tNs
        yaw[head] = yawDps
        pitch[head] = pitchDps
        head = (head + 1) % capacity
        if (size < capacity) size++
    }

    /** Commanded rotation in degrees [yaw, pitch] between [fromNs] and [toNs]. Each entry holds until the next. */
    @Synchronized
    fun integrate(fromNs: Long, toNs: Long): FloatArray {
        var sy = 0.0
        var sp = 0.0
        for (k in 0 until size) {
            val i = (head - size + k + capacity) % capacity
            val start = t[i]
            val end = if (k == size - 1) toNs else t[(i + 1) % capacity]
            val a = maxOf(start, fromNs)
            val b = minOf(end, toNs)
            if (b > a) {
                val dt = (b - a) / 1e9
                sy += yaw[i] * dt
                sp += pitch[i] * dt
            }
        }
        return floatArrayOf(sy.toFloat(), sp.toFloat())
    }
}

/** Zero inside ±[dz], and shifted toward zero outside it so motion starts gently. */
fun softDeadzone(e: Float, dz: Float): Float = when {
    e > dz -> e - dz
    e < -dz -> e + dz
    else -> 0f
}

fun atanDeg(x: Float): Float = Math.toDegrees(atan(x.toDouble())).toFloat()

fun towardZero(v: Float, step: Float): Float = when {
    v > step -> v - step
    v < -step -> v + step
    else -> 0f
}

/**
 * Spots a reversed pan or tilt direction while tracking. Turning the right way makes the subject drift back
 * toward the centre; if over 1–2.5 s it drifts the same way we turned, by most of the amount we turned, the axis
 * is almost certainly inverted. Frame-to-frame jumps over [jumpDeg] (detector switching subjects) are ignored.
 */
class RunawayGuard(private val jumpDeg: Float = 6f) {
    private val cap = 96
    private val t = LongArray(cap)
    private val c = FloatArray(cap)
    private var head = 0
    private var size = 0
    private var lastApparent = Float.NaN
    private var continuous = 0f
    private var streak = 0

    fun reset() {
        size = 0
        lastApparent = Float.NaN
        continuous = 0f
        streak = 0
    }

    /** Adds the subject's angle from the centre (+ = right or up) for a new frame. */
    fun add(tNs: Long, apparentDeg: Float) {
        if (!lastApparent.isNaN()) {
            val d = apparentDeg - lastApparent
            if (abs(d) <= jumpDeg) continuous += d
        }
        lastApparent = apparentDeg
        t[head] = tNs
        c[head] = continuous
        head = (head + 1) % cap
        if (size < cap) size++
    }

    /** Oldest sample 1–2.5 s before [nowNs] as (time, drift so far), or null. */
    fun reference(nowNs: Long): Pair<Long, Float>? {
        for (k in 0 until size) {
            val i = (head - size + k + cap) % cap
            val age = nowNs - t[i]
            if (age in 1_000_000_000L..2_500_000_000L) return t[i] to c[i]
        }
        return null
    }

    /** How far the subject drifted (jumps removed) since a [reference] value. */
    fun driftSince(ref: Float): Float = continuous - ref

    /** Call once per frame with the drift and the rotation we commanded over the same span; true when confirmed. */
    fun check(drift: Float, turned: Float): Boolean {
        streak = if (isRunaway(drift, turned)) streak + 1 else 0
        return streak >= 4
    }

    companion object {
        /**
         * Turning the right way, the subject drifts against the turn; turning the wrong way, it drifts with it by
         * about as much as we turned. A correct axis only trips this if the subject outruns the camera nearly 2:1.
         */
        fun isRunaway(drift: Float, turned: Float, minTurnDeg: Float = 12f): Boolean =
            abs(turned) >= minTurnDeg && drift * sign(turned) >= 0.8f * abs(turned)
    }
}
