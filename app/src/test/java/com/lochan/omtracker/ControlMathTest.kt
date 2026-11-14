package com.lochan.omtracker

import com.lochan.omtracker.control.CommandHistory
import com.lochan.omtracker.control.softDeadzone
import com.lochan.omtracker.control.towardZero
import org.junit.Assert.assertEquals
import org.junit.Test

class ControlMathTest {
    @Test
    fun deadzoneIsSoft() {
        assertEquals(0f, softDeadzone(2f, 2.5f), 0f)
        assertEquals(0.5f, softDeadzone(3f, 2.5f), 1e-6f)
        assertEquals(-1.5f, softDeadzone(-4f, 2.5f), 1e-6f)
    }

    @Test
    fun historyIntegratesCommandedRotation() {
        val h = CommandHistory(16)
        val s = 1_000_000_000L
        h.add(0, 10f, 0f)       // 10 deg/s for 1 s
        h.add(s, 0f, -5f)       // then -5 deg/s pitch for 1 s
        val r = h.integrate(0, 2 * s)
        assertEquals(10f, r[0], 1e-4f)
        assertEquals(-5f, r[1], 1e-4f)
        val half = h.integrate(s / 2, s)
        assertEquals(5f, half[0], 1e-4f)
    }

    @Test
    fun historyWrapsAround() {
        val h = CommandHistory(4)
        for (i in 0 until 10) h.add(i * 1_000_000_000L, 1f, 0f)
        val r = h.integrate(0, 10_000_000_000L)
        assertEquals(4f, r[0], 1e-4f) // only the last 4 seconds are remembered
    }

    @Test
    fun towardZeroStopsAtZero() {
        assertEquals(0f, towardZero(0.3f, 1f), 0f)
        assertEquals(4f, towardZero(5f, 1f), 0f)
        assertEquals(-4f, towardZero(-5f, 1f), 0f)
    }
}
