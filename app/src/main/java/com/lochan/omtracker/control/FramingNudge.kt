package com.lochan.omtracker.control

import kotlin.math.abs
import kotlin.math.sign

/**
 * Joystick framing: while tracking, the handle's stick slides the framing point, so the subject drifts around the
 * frame (stick right = camera pans right = subject moves left, like the gimbal's own pan). Held offsets stay
 * until [reset]; they're kept inside ±[limit] of the saved framing point.
 */
class FramingNudge(private val ratePerSec: Float = 0.30f, private val limit: Float = 0.30f) {
    var offX = 0f; private set
    var offY = 0f; private set

    /** [x], [y]: stick position, -1..1 (right and up positive). */
    fun update(x: Float, y: Float, dt: Float) {
        offX = (offX - shape(x) * ratePerSec * dt).coerceIn(-limit, limit)
        offY = (offY + shape(y) * ratePerSec * dt).coerceIn(-limit, limit)
    }

    fun reset() { offX = 0f; offY = 0f }

    private fun shape(v: Float): Float {
        val a = abs(v)
        return if (a < DEAD) 0f else sign(v) * ((a - DEAD) / (1f - DEAD)).let { it * it }
    }

    companion object { const val DEAD = 0.15f }
}
