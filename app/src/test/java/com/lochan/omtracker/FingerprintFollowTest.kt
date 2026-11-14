package com.lochan.omtracker

import com.lochan.omtracker.control.MotionShaper
import com.lochan.omtracker.control.deadband
import com.lochan.omtracker.core.ThermalPolicy
import com.lochan.omtracker.tracking.Appearance
import com.lochan.omtracker.tracking.FollowLogic
import com.lochan.omtracker.tracking.FollowMode
import com.lochan.omtracker.tracking.Fingerprint
import com.lochan.omtracker.tracking.Gallery
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs

class FingerprintFollowTest {
    private fun argb(r: Int, g: Int, b: Int) = (0xFF shl 24) or (r shl 16) or (g shl 8) or b

    /** A 20x40 "person": [top] colour on the upper half, [bottom] on the lower, with a little noise. */
    private fun person(top: Int, bottom: Int, seed: Int): IntArray {
        val rnd = java.util.Random(seed.toLong())
        return IntArray(20 * 40) { i ->
            val c = if (i / 20 < 20) top else bottom
            val n = rnd.nextInt(21) - 10
            argb(
                (((c shr 16) and 0xFF) + n).coerceIn(0, 255),
                (((c shr 8) and 0xFF) + n).coerceIn(0, 255),
                ((c and 0xFF) + n).coerceIn(0, 255),
            )
        }
    }

    private fun print(px: IntArray) = Fingerprint(
        null,
        Appearance.join(Appearance.histogram(px, 20, 0, 0, 20, 20, 1), Appearance.histogram(px, 20, 0, 20, 20, 40, 1)),
    )

    @Test
    fun coloursTellPeopleApart() {
        val red = argb(200, 30, 30)
        val jeans = argb(40, 60, 150)
        val green = argb(40, 170, 60)
        val black = argb(15, 15, 15)
        val me1 = print(person(red, jeans, 1))
        val me2 = print(person(red, jeans, 2))
        val other = print(person(green, black, 3))
        assertTrue(Appearance.similarity(me1, me2) > 0.8f)
        assertTrue(Appearance.similarity(me1, other) < 0.3f)
    }

    @Test
    fun halfOutOfFrameStillMatches() {
        val red = argb(200, 30, 30)
        val jeans = argb(40, 60, 150)
        val full = print(person(red, jeans, 1))
        val topOnly = Fingerprint(null, Appearance.join(Appearance.histogram(person(red, jeans, 2), 20, 0, 0, 20, 20, 1), null))
        val otherTop = Fingerprint(null, Appearance.join(Appearance.histogram(person(argb(40, 170, 60), jeans, 3), 20, 0, 0, 20, 20, 1), null))
        assertTrue("same shirt, legs cut off", Appearance.similarity(full, topOnly) > 0.8f)
        assertTrue("other shirt, legs cut off", Appearance.similarity(full, otherTop) < 0.3f)
    }

    @Test
    fun embeddingAndColoursMix() {
        val h = FloatArray(Appearance.BINS) { if (it == 5) 1f else 0f }
        val a = Fingerprint(floatArrayOf(1f, 0f, 0f), h)
        assertEquals(1f, Appearance.similarity(a, Fingerprint(floatArrayOf(1f, 0f, 0f), h)), 1e-4f)
        val far = Appearance.similarity(a, Fingerprint(floatArrayOf(0f, 1f, 0f), h))
        assertEquals("colours alone still count", 0.4f, far, 1e-4f)
    }

    @Test
    fun galleryKeepsDifferentViewsOnly() {
        val g = Gallery(capacity = 3)
        val front = Fingerprint(floatArrayOf(1f, 0f, 0f, 0f), null)
        assertTrue(g.add(front))
        assertTrue(!g.add(Fingerprint(floatArrayOf(1f, 0.01f, 0f, 0f), null)))
        assertTrue(g.add(Fingerprint(floatArrayOf(0f, 1f, 0f, 0f), null)))
        assertTrue(g.add(Fingerprint(floatArrayOf(0f, 0f, 1f, 0f), null)))
        assertTrue(g.add(Fingerprint(floatArrayOf(0f, 0f, 0f, 1f), null)))
        assertEquals(3, g.size)
        assertEquals("the first view is kept", 1f, g.best(front), 1e-4f)
    }

    @Test
    fun followCoastHoldTiming() {
        val f = FollowLogic()
        assertEquals(FollowMode.FOLLOW, f.mode(1_000_000_000L, 800_000_000L))
        assertEquals(FollowMode.COAST, f.mode(1_500_000_000L, 800_000_000L))
        assertEquals(FollowMode.HOLD, f.mode(2_000_000_000L, 800_000_000L))
    }

    @Test
    fun reacquireNeedsAClearWinner() {
        val f = FollowLogic()
        val close = listOf(FollowLogic.Candidate(1, 0.70f), FollowLogic.Candidate(2, 0.66f))
        repeat(4) { assertNull(f.reacquire(close, others = 0)) }
        val clear = listOf(FollowLogic.Candidate(1, 0.70f), FollowLogic.Candidate(2, 0.40f))
        assertNull(f.reacquire(clear))
        assertEquals(1, f.reacquire(clear))
        val veryClear = listOf(FollowLogic.Candidate(3, 0.90f), FollowLogic.Candidate(2, 0.40f))
        assertEquals(3, f.reacquire(veryClear))
    }

    @Test
    fun loneCandidateIsPickedUpAfterAFewChecks() {
        val f = FollowLogic()
        val lone = listOf(FollowLogic.Candidate(7, 0.45f))
        assertNull(f.reacquire(lone, others = 0))
        assertNull(f.reacquire(lone, others = 0))
        assertEquals(7, f.reacquire(lone, others = 0))
        val g = FollowLogic()
        repeat(5) { assertNull(g.reacquire(lone, others = 1)) }
    }

    @Test
    fun shaperRampsSmoothlyWithoutOvershoot() {
        val s = MotionShaper()
        val dt = 0.04f
        var lastA = 0f
        var peak = 0f
        repeat(150) {
            val v = s.step(30f, dt, 60f, 240f)
            peak = maxOf(peak, v)
            assertTrue(abs(s.a) <= 60.01f)
            // Jerk stays limited all the way (the last step may snap onto the target).
            if (abs(30f - v) > 0.5f) assertTrue(abs(s.a - lastA) <= 240f * dt + 0.01f)
            lastA = s.a
        }
        assertEquals(30f, s.v, 0.01f)
        assertTrue(peak <= 30.0001f)
        repeat(150) { s.step(0f, dt, 60f, 240f) }
        assertEquals(0f, s.v, 0.01f)
    }

    @Test
    fun thermalLevelsAndRates() {
        assertEquals(0, ThermalPolicy.level(Float.NaN, 0))
        assertEquals("warm but fine (0.4.0 log: 0.85 with light status)", 0, ThermalPolicy.level(0.84f, 1))
        assertEquals(1, ThermalPolicy.level(0.88f, 1))
        assertEquals(2, ThermalPolicy.level(0.5f, 3))
        assertEquals(3, ThermalPolicy.level(0.97f, 0))
        assertEquals(-1L, ThermalPolicy.rates(3).gestureMs)
        assertTrue(ThermalPolicy.rates(0).embedMs < ThermalPolicy.rates(2).embedMs)
        assertEquals(0f, deadband(1f, 1.5f), 0f)
        assertEquals(1f, deadband(2.5f, 1.5f), 1e-6f)
    }
}
