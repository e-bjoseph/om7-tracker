package com.lochan.omtracker.gimbal

import kotlin.math.roundToInt

/**
 * Payload builders for the gimbal command set (0x04), plus the safety allow-list.
 * Only motion commands are allowed, plus one read-only question (general 00/01 "what version are you?",
 * empty payload) used to check that the gimbal hears us. Calibration, parameter writes, resets,
 * suspend/lock and everything else are refused.
 */
object GimbalCmd {
    const val GENERAL = 0x00
    const val VERSION = 0x01
    const val SET = 0x04
    const val PWM = 0x01
    const val PUSH = 0x05
    const val SPEED = 0x0C
    const val ANGLE = 0x14
    const val ORIENT = 0x3A
    const val MODE = 0x4C

    private fun put16(out: ByteArray, at: Int, v: Int) {
        out[at] = (v and 0xFF).toByte()
        out[at + 1] = ((v shr 8) and 0xFF).toByte()
    }

    private fun deci(v: Float, limit: Int) = (v * 10f).roundToInt().coerceIn(-limit, limit)
    private fun dur(seconds: Float) = (seconds * 10f).roundToInt().coerceIn(1, 255).toByte()

    /** Speed control: yaw, roll, pitch in deg/s (0.1 deg/s units on the wire), 0x80 flag, duration in 0.1 s. */
    fun speed(yawDps: Float, rollDps: Float, pitchDps: Float, durationS: Float): ByteArray {
        val b = ByteArray(8)
        put16(b, 0, deci(yawDps, 1200))
        put16(b, 2, deci(rollDps, 1200))
        put16(b, 4, deci(pitchDps, 1200))
        b[6] = 0x80.toByte()
        b[7] = dur(durationS)
        return b
    }

    /**
     * Multipliers from a camera-view command (+yaw = picture turns right, +pitch = picture tilts up) to the gimbal.
     * The selfie camera looks the opposite way to the back camera, so the gimbal's "tilt up" points it down:
     * its tilt flips. Pan doesn't: turning clockwise turns every camera to its own right.
     */
    fun viewSigns(invertPan: Boolean, invertTilt: Boolean, frontCamera: Boolean): Pair<Float, Float> =
        (if (invertPan) -1f else 1f) to (if (invertTilt != frontCamera) -1f else 1f)

    /** Angle move: yaw, roll, pitch in degrees; mode 0x04 relative, 0x05 absolute; duration in 0.1 s. */
    fun angle(yawDeg: Float, rollDeg: Float, pitchDeg: Float, relative: Boolean, durationS: Float): ByteArray {
        val b = ByteArray(8)
        put16(b, 0, deci(yawDeg, 1800))
        put16(b, 2, deci(rollDeg, 1800))
        put16(b, 4, deci(pitchDeg, 1800))
        b[6] = (if (relative) 0x04 else 0x05).toByte()
        b[7] = dur(durationS)
        return b
    }

    fun orientation(portrait: Boolean) = ByteArray(2).also { put16(it, 0, if (portrait) 900 else 0) }

    fun mode(mode: Int) = byteArrayOf(mode.toByte(), 0)

    data class Check(val ok: Boolean, val reason: String)

    fun check(cmdSet: Int, cmdId: Int, payload: ByteArray): Check {
        if (cmdSet == GENERAL && cmdId == VERSION && payload.isEmpty()) return Check(true, "")
        if (cmdSet != SET) return Check(false, "Blocked: only gimbal command set 0x04 is allowed")
        return when (cmdId) {
            SPEED, ANGLE, ORIENT, PWM -> Check(true, "")
            MODE -> {
                val m = payload.firstOrNull()?.toInt()?.and(0xFF) ?: 0xFF
                if (m <= 2) Check(true, "") else Check(false, "Blocked: mode $m may start auto-calibration (use 0, 1 or 2)")
            }
            else -> Check(false, "Blocked: command 0x%02X is not on the safe list".format(cmdId))
        }
    }
}
