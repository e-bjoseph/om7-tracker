package com.lochan.omtracker.control

import kotlin.math.atan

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
