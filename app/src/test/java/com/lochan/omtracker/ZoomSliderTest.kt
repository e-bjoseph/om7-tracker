package com.lochan.omtracker

import com.lochan.omtracker.control.ZoomControl
import com.lochan.omtracker.control.ZoomStops
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ZoomSliderTest {
    private val ms = 1_000_000L

    @Test
    fun holdZoomsSlowlyThenFasterUntilLetGo() {
        val z = ZoomControl()
        z.holdStart(1, 0L)
        val start = z.tick(10 * ms).speed
        val later = z.tick(1600 * ms).speed
        assertTrue("starts slow", start in 0.3f..0.4f)
        assertEquals("full speed after holding a while", 1f, later, 1e-3f)
        z.holdEnd(1)
        assertEquals(0f, z.tick(1700 * ms).speed, 0f)
        z.holdStart(-1, 2000 * ms)
        assertTrue(z.tick(2100 * ms).speed < 0f)
        z.holdEnd(1) // the other way's "let go" doesn't stop it
        assertTrue(z.tick(2200 * ms).speed < 0f)
    }

    @Test
    fun quickPushJumpsOnce() {
        val z = ZoomControl()
        z.click(1)
        assertEquals(1, z.tick(0L).jump)
        assertEquals(0, z.tick(33 * ms).jump)
        z.click(-1)
        assertEquals(-1, z.tick(66 * ms).jump)
    }

    @Test
    fun lostLetGoStopsAfterAWhile() {
        val z = ZoomControl()
        z.holdStart(1, 0L)
        assertEquals(0f, z.tick(11_000 * ms).speed, 0f)
    }

    @Test
    fun levelInputTellsQuickPushesFromHolds() {
        val z = ZoomControl()
        z.level(1, 0L)
        z.level(1, 100 * ms)
        z.level(0, 150 * ms)
        assertEquals("a short press is a quick push", 1, z.tick(160 * ms).jump)
        z.level(-1, 1000 * ms)
        assertEquals(0f, z.tick(1100 * ms).speed, 0f)
        z.level(-1, 1400 * ms)
        assertTrue("a long press zooms", z.tick(1450 * ms).speed < 0f)
        z.level(0, 2000 * ms)
        val out = z.tick(2010 * ms)
        assertEquals(0f, out.speed, 0f)
        assertEquals("and doesn't jump when let go", 0, out.jump)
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
