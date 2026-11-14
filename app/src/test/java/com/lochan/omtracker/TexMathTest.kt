package com.lochan.omtracker

import com.lochan.omtracker.camera.TexMath
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * The tracker image must come out upright whatever transform the camera put on its buffers. These build the
 * SurfaceTexture matrices the way Android's GLConsumer does (flips, 90° rotation, crop, then a final vertical flip).
 */
class TexMathTest {
    private fun mul4(a: FloatArray, b: FloatArray) = FloatArray(16).also { c ->
        for (col in 0 until 4) for (row in 0 until 4) c[col * 4 + row] = (0 until 4).sumOf { k -> (a[k * 4 + row] * b[col * 4 + k]).toDouble() }.toFloat()
    }
    private fun apply4(m: FloatArray, x: Float, y: Float) = floatArrayOf(m[0] * x + m[4] * y + m[12], m[1] * x + m[5] * y + m[13])
    private val ident = floatArrayOf(1f, 0f, 0f, 0f, 0f, 1f, 0f, 0f, 0f, 0f, 1f, 0f, 0f, 0f, 0f, 1f)
    private val flipH = floatArrayOf(-1f, 0f, 0f, 0f, 0f, 1f, 0f, 0f, 0f, 0f, 1f, 0f, 1f, 0f, 0f, 1f)
    private val flipV = floatArrayOf(1f, 0f, 0f, 0f, 0f, -1f, 0f, 0f, 0f, 0f, 1f, 0f, 0f, 1f, 0f, 1f)
    private val rot90 = floatArrayOf(0f, 1f, 0f, 0f, -1f, 0f, 0f, 0f, 0f, 0f, 1f, 0f, 1f, 0f, 0f, 1f)
    private fun crop(sx: Float, sy: Float, tx: Float, ty: Float) =
        floatArrayOf(sx, 0f, 0f, 0f, 0f, sy, 0f, 0f, 0f, 0f, 1f, 0f, tx, ty, 0f, 1f)

    private fun consumer(fh: Boolean, fv: Boolean, r90: Boolean, cr: FloatArray): FloatArray {
        var x = ident
        if (fh) x = mul4(x, flipH)
        if (fv) x = mul4(x, flipV)
        if (r90) x = mul4(x, rot90)
        return mul4(flipV, mul4(cr, x))
    }

    @Test
    fun trackerImageIsUprightForEveryBufferTransform() {
        val pts = listOf(0.1f, 0.35f, 0.8f)
        for (fh in listOf(false, true)) for (fv in listOf(false, true)) for (r90 in listOf(false, true)) {
            for (cr in listOf(crop(1f, 1f, 0f, 0f), crop(0.98f, 0.99f, 0.01f, 0.005f))) {
                val tex = consumer(fh, fv, r90, cr)
                val plain = consumer(false, false, false, cr)
                for (rot in listOf(0, 90, 180, 270)) {
                    val f = TexMath.uprightToTexInput(rot, tex)
                    for (x in pts) for (y in pts) {
                        val d = TexMath.apply3(f, x, y)
                        val got = apply4(tex, d[0], 1f - d[1])
                        val b = TexMath.apply3(TexMath.uprightToSensor(rot), x, y)
                        val want = apply4(plain, b[0], 1f - b[1])
                        val what = "fh=$fh fv=$fv r90=$r90 rot=$rot at ($x, $y)"
                        assertEquals(what, want[0], got[0], 1e-4f)
                        assertEquals(what, want[1], got[1], 1e-4f)
                    }
                }
            }
        }
    }

    @Test
    fun typicalBackCameraNeedsNoExtraTurnInPortrait() {
        // The camera service rotates back-camera buffers by the sensor's 90°. Before 0.3.2 the app rotated by 90°
        // again, so the tracker saw a sideways, squashed picture. In portrait the fix must now be "do nothing".
        val tex = consumer(fh = false, fv = false, r90 = true, cr = crop(1f, 1f, 0f, 0f))
        assertEquals("rotated 90°", TexMath.describe(tex))
        val f = TexMath.uprightToTexInput(90, tex)
        val identity = floatArrayOf(1f, 0f, 0f, 0f, 1f, 0f, 0f, 0f, 1f)
        for (i in 0 until 9) assertEquals(identity[i], f[i], 1e-6f)
        assertEquals("not rotated", TexMath.describe(consumer(false, false, false, crop(1f, 1f, 0f, 0f))))
    }
}
