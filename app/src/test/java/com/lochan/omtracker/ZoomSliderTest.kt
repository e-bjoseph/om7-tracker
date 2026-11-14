package com.lochan.omtracker

import com.lochan.omtracker.control.ZoomSlider
import com.lochan.omtracker.control.ZoomStops
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ZoomSliderTest {
    private val ms = 1_000_000L

    /** Feeds slider positions every 55 ms (the gimbal reports about 18 times a second). */
    private fun run(z: ZoomSlider, vararg pos: Float): List<ZoomSlider.Out> {
        var t = 0L
        return pos.map { p -> t += 55 * ms; z.update(p, t) }
    }

    @Test
    fun quickPushAllTheWayJumpsWithoutCreeping() {
        val out = run(ZoomSlider(), 0f, 0.4f, 1f, 1f, 0f, 0f)
        assertTrue("no zooming during a flick", out.all { it.speed == 0f })
        assertEquals(listOf(0, 0, 0, 0, 1, 0), out.map { it.jump })
        val down = run(ZoomSlider(), 0f, -1f, -1f, 0f)
        assertEquals(-1, down.last().jump)
    }

    @Test
    fun holdingZoomsSlowOrFastAndNeverJumps() {
        val light = run(ZoomSlider(), *FloatArray(12) { 0.4f }, 0f)
        assertEquals(0f, light[3].speed, 0f)
        assertEquals("slow once held", 0.4f, light[10].speed, 0f)
        assertEquals(0, light.last().jump)
        val full = run(ZoomSlider(), 0.4f, 0.4f, 1f, *FloatArray(10) { 1f }, 0f)
        assertEquals("fast once held all the way", 1f, full[11].speed, 0f)
        assertEquals("a hold isn't a flick", 0, full.last().jump)
    }

    @Test
    fun aQuickLightTapDoesNothing() {
        val out = run(ZoomSlider(), 0.4f, 0.4f, 0f)
        assertTrue(out.all { it.speed == 0f && it.jump == 0 })
    }

    @Test
    fun stopsFollowTheCamera() {
        val s = ZoomStops.stops(0.6f, 10f)
        assertEquals(listOf(0.6f, 1f, 2f, 5f), s)
        assertEquals(2f, ZoomStops.next(s, 1f, up = true)!!, 0f)
        assertEquals("just past 1× still goes to 2×", 2f, ZoomStops.next(s, 1.03f, up = true)!!, 0f)
        assertEquals(1f, ZoomStops.next(s, 2f, up = false)!!, 0f)
        assertEquals("between stops goes to the one below", 1f, ZoomStops.next(s, 1.6f, up = false)!!, 0f)
        assertEquals(0.6f, ZoomStops.next(s, 1f, up = false)!!, 0f)
        assertEquals(null, ZoomStops.next(s, 5f, up = true))
        assertEquals(listOf(1f, 2f), ZoomStops.stops(1f, 4f))
    }
}
