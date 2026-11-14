package com.lochan.omtracker.gimbal

import kotlin.math.abs
import kotlin.math.asin
import kotlin.math.atan2

/**
 * Gimbal status push (command set 04, id 05), sent about once a second.
 *
 * Older DJI gimbals put pitch/roll/yaw (0.1°) in bytes 0–5. The OM 7 leaves those at zero and instead sends a
 * unit quaternion (w, x, y, z as little-endian floats) in bytes 24–39, which is decoded here into yaw/pitch/roll.
 * Bytes 8–9 and 20–21 are kept as raw "motor" values until Gimbal Lab tests confirm what they are.
 */
data class Attitude(
    val pitch: Float,
    val roll: Float,
    val yaw: Float,
    /** True if the angles came from the OM 7 quaternion. */
    val fromQuat: Boolean,
    val quat: FloatArray?,
    val modeByte: Int?,
    val panMotor: Float?,
    val limitFlags: Int?,
    val tiltMotor: Float?,
    val payloadSize: Int,
    val atMs: Long,
) {
    fun describe(): String = buildString {
        append("yaw %.1f pitch %.1f roll %.1f".format(yaw, pitch, roll))
        append(if (fromQuat) " (quat)" else " (bytes 0-5)")
        append(", b8 ${panMotor ?: "-"}, b20 ${tiltMotor ?: "-"}, mode ${modeByte ?: "-"}")
    }
}

object StatusPush {
    fun i16(p: ByteArray, at: Int): Int = (p[at].toInt() and 0xFF) or (p[at + 1].toInt() shl 8)

    fun f32(p: ByteArray, at: Int): Float = java.lang.Float.intBitsToFloat(
        (p[at].toInt() and 0xFF) or ((p[at + 1].toInt() and 0xFF) shl 8) or
            ((p[at + 2].toInt() and 0xFF) shl 16) or (p[at + 3].toInt() shl 24),
    )

    /** Quaternion (w, x, y, z) from bytes 24–39, or null if absent or not a unit quaternion. */
    fun quaternion(p: ByteArray): FloatArray? {
        if (p.size < 40) return null
        val q = floatArrayOf(f32(p, 24), f32(p, 28), f32(p, 32), f32(p, 36))
        val n = q.sumOf { (it * it).toDouble() }
        return if (n.isFinite() && abs(n - 1.0) < 0.05) q else null
    }

    /** ZYX Euler angles in degrees: [yaw, pitch, roll]. */
    fun euler(q: FloatArray): FloatArray {
        val (w, x, y, z) = q
        val roll = atan2(2f * (w * x + y * z), 1f - 2f * (x * x + y * y))
        val pitch = asin((2f * (w * y - z * x)).coerceIn(-1f, 1f))
        val yaw = atan2(2f * (w * z + x * y), 1f - 2f * (y * y + z * z))
        return floatArrayOf(deg(yaw), deg(pitch), deg(roll))
    }

    private fun deg(r: Float) = (r * 180.0 / Math.PI).toFloat()

    fun parse(p: ByteArray, atMs: Long): Attitude? {
        if (p.size < 6) return null
        val q = quaternion(p)
        val e = q?.let { euler(it) }
        return Attitude(
            pitch = e?.get(1) ?: (i16(p, 0) / 10f),
            roll = e?.get(2) ?: (i16(p, 2) / 10f),
            yaw = e?.get(0) ?: (i16(p, 4) / 10f),
            fromQuat = e != null,
            quat = q,
            modeByte = p.getOrNull(6)?.toInt()?.and(0xFF),
            panMotor = if (p.size >= 10) i16(p, 8) / 10f else null,
            limitFlags = p.getOrNull(10)?.toInt()?.and(0xFF),
            tiltMotor = if (p.size >= 22) i16(p, 20) / 10f else null,
            payloadSize = p.size,
            atMs = atMs,
        )
    }

    /** Signed difference a − b wrapped to −180..180. */
    fun angleDiff(a: Float, b: Float): Float {
        var d = (a - b) % 360f
        if (d > 180f) d -= 360f
        if (d < -180f) d += 360f
        return d
    }
}
