package com.lochan.omtracker.control

import kotlin.math.abs
import kotlin.math.min
import kotlin.math.sign
import kotlin.math.sqrt

/**
 * Turns a wanted speed into a smooth one: acceleration is limited, and so is jerk (how fast the acceleration
 * itself changes), which gives soft starts and stops instead of the gimbal snapping into motion. It eases into
 * the target without overshooting it. Pure Kotlin, unit-tested.
 */
class MotionShaper {
    var v = 0f
        private set
    var a = 0f
        private set

    fun reset() {
        v = 0f
        a = 0f
    }

    fun step(target: Float, dt: Float, maxAccel: Float, maxJerk: Float): Float {
        if (dt <= 0f) return v
        val dv = target - v
        if (dv == 0f && a == 0f) return v
        // The largest acceleration we can still wind back to zero (at maxJerk) before reaching the target.
        val aCap = min(maxAccel, sqrt(2f * maxJerk * abs(dv)))
        val aWant = sign(dv) * aCap
        a += (aWant - a).coerceIn(-maxJerk * dt, maxJerk * dt)
        val nv = v + a * dt
        if ((target - nv) * dv <= 0f) {
            v = target
            a = 0f
        } else {
            v = nv
        }
        return v
    }
}

/** Ignores tiny speeds (filter noise) so a still subject doesn't make the gimbal creep. */
fun deadband(v: Float, band: Float): Float = when {
    v > band -> v - band
    v < -band -> v + band
    else -> 0f
}
