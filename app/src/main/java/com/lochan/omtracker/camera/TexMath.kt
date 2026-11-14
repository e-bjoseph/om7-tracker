package com.lochan.omtracker.camera

/**
 * Matrix helpers for turning the camera texture upright for the tracker (pure Kotlin, unit-tested).
 *
 * All 3x3 matrices are column-major affine maps on normalised image coords (x, y, 1) with a top-left origin.
 * A SurfaceTexture transform matrix maps (x, 1 − y) of the image it "shows" to texture coords, and texture coords
 * equal buffer coords with a top-left origin. When the camera writes straight into a SurfaceTexture, the camera
 * service sets the sensor rotation as the buffer transform, so that matrix usually rotates by 90° already.
 */
object TexMath {
    /** Maps upright coords to sensor-buffer coords for a clockwise [rotation] that makes the sensor image upright. */
    fun uprightToSensor(rotation: Int): FloatArray = when (((rotation % 360) + 360) % 360) {
        90 -> floatArrayOf(0f, -1f, 0f, 1f, 0f, 0f, 0f, 1f, 1f) // u = y,     v = 1 - x
        180 -> floatArrayOf(-1f, 0f, 0f, 0f, -1f, 0f, 1f, 1f, 1f) // u = 1 - x, v = 1 - y
        270 -> floatArrayOf(0f, 1f, 0f, -1f, 0f, 0f, 1f, 0f, 1f) // u = 1 - y, v = x
        else -> floatArrayOf(1f, 0f, 0f, 0f, 1f, 0f, 0f, 0f, 1f)
    }

    private fun snap(v: Float) = if (v > 0.5f) 1f else if (v < -0.5f) -1f else 0f

    /**
     * The rotation/mirror inside a SurfaceTexture matrix [tex] (column-major 4x4), as the signed permutation
     * L (row-major l00, l01, l10, l11) of the map from the coords it expects to buffer coords. Null if unclear.
     */
    fun texLinear(tex: FloatArray): FloatArray? {
        val l = floatArrayOf(snap(tex[0]), snap(-tex[4]), snap(tex[1]), snap(-tex[5]))
        return if (l[0] * l[3] - l[1] * l[2] == 0f) null else l
    }

    /** "rotated 90°", "mirrored, rotated 270°", "not rotated"… for the log. */
    fun describe(tex: FloatArray): String {
        val l = texLinear(tex) ?: return "unknown"
        val mirrored = l[0] * l[3] - l[1] * l[2] < 0f
        // Rotation of the un-mirrored part, from where the image's x axis points in the buffer.
        val ex = if (mirrored) floatArrayOf(-l[0], -l[2]) else floatArrayOf(l[0], l[2])
        val rot = when {
            ex[0] > 0f -> 0
            ex[1] < 0f -> 90
            ex[0] < 0f -> 180
            else -> 270
        }
        return (if (mirrored) "mirrored, " else "") + if (rot == 0) "not rotated" else "rotated $rot°"
    }

    /**
     * Matrix for UprightProgram: upright coords → the coords [tex] expects, so the result is the sensor image
     * turned by [rotation] whatever [tex] already does. Without this the rotation would be applied twice.
     */
    fun uprightToTexInput(rotation: Int, tex: FloatArray): FloatArray {
        val u = uprightToSensor(rotation)
        val l = texLinear(tex) ?: return u
        val (l00, l01, l10, l11) = l
        // tex input d → buffer b = L·d + o, where o keeps the centre in place. L is a signed permutation, so
        // its inverse is its transpose: d = Lᵀ·(b − o).
        val o0 = 0.5f - (l00 + l01) * 0.5f
        val o1 = 0.5f - (l10 + l11) * 0.5f
        val inv = floatArrayOf(
            l00, l01, 0f,
            l10, l11, 0f,
            -(l00 * o0 + l10 * o1), -(l01 * o0 + l11 * o1), 1f,
        )
        return mul3(inv, u)
    }

    /** a·b for column-major 3x3 matrices. */
    fun mul3(a: FloatArray, b: FloatArray): FloatArray {
        val c = FloatArray(9)
        for (col in 0 until 3) for (row in 0 until 3) {
            var s = 0f
            for (k in 0 until 3) s += a[k * 3 + row] * b[col * 3 + k]
            c[col * 3 + row] = s
        }
        return c
    }

    /** Applies a column-major 3x3 affine matrix to (x, y). */
    fun apply3(m: FloatArray, x: Float, y: Float) = floatArrayOf(m[0] * x + m[3] * y + m[6], m[1] * x + m[4] * y + m[7])
}
