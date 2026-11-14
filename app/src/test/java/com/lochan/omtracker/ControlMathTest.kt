package com.lochan.omtracker

import com.lochan.omtracker.control.CommandHistory
import com.lochan.omtracker.control.RunawayCheck
import com.lochan.omtracker.control.RunawayGuard
import com.lochan.omtracker.control.softDeadzone
import com.lochan.omtracker.control.towardZero
import com.lochan.omtracker.gimbal.GimbalCmd
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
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

    /** Simulates 3 s of tracking at 30 fps while turning at 20°/s; returns true if the guard fires. */
    private fun simulateGuard(apparentAt: (Float) -> Float): Boolean {
        val g = RunawayGuard()
        val dps = 20f
        for (i in 0 until 90) {
            val tNs = i * 33_333_333L
            g.add(tNs, apparentAt(tNs / 1e9f))
            val ref = g.reference(tNs) ?: continue
            val turned = dps * ((tNs - ref.first) / 1e9f)
            if (g.check(g.driftSince(ref.second), turned)) return true
        }
        return false
    }

    @Test
    fun guardCatchesWrongWayTurns() {
        // Turning the wrong way: the subject drifts with the turn (starts 5° off, moves away at 20°/s).
        assertTrue(simulateGuard { s -> 5f + 20f * s })
    }

    @Test
    fun guardIgnoresCorrectTurnsAndSlowSubjects() {
        // Turning the right way toward a still subject: it drifts back toward the centre.
        assertFalse(simulateGuard { s -> 5f - 20f * s })
        // A subject walking the same way at 25°/s while we turn at 20°/s: it slowly gains on us. Not a runaway.
        assertFalse(simulateGuard { s -> 5f + 5f * s })
    }

    @Test
    fun guardIgnoresSubjectSwitchJumps() {
        // Correct turning, but at 1.2 s the detector jumps to someone 15° further along.
        assertFalse(simulateGuard { s -> 5f - 20f * s + if (s > 1.2f) 15f else 0f })
    }
    /** Feeds a check 30 fps frames of the subject's angle; returns the verdict (or WATCHING after 2 s). */
    private fun runCheck(deg: (Float) -> Float): RunawayCheck.Verdict {
        val c = RunawayCheck()
        c.start(0L)
        for (i in 0 until 60) {
            val tNs = i * 33_333_333L
            val v = c.onFrame(tNs, deg(tNs / 1e9f))
            if (v != RunawayCheck.Verdict.WATCHING) return v
        }
        return RunawayCheck.Verdict.WATCHING
    }

    @Test
    fun pauseCheckTellsReversedAxisFromFastSubject() {
        // Reversed axis: once the gimbal holds still (after ~0.3 s of coasting) the subject stays put.
        assertEquals(RunawayCheck.Verdict.OURS, runCheck { s -> 10f + 20f * minOf(s, 0.3f) })
        // Small box jitter while still is not movement.
        assertEquals(RunawayCheck.Verdict.OURS, runCheck { s -> 10f + if ((s * 30).toInt() % 2 == 0) 0.8f else -0.8f })
        // A fast subject keeps going while we hold still: it was just fast.
        assertEquals(RunawayCheck.Verdict.SUBJECT_MOVED, runCheck { s -> 10f + 25f * s })
        // One detector jump of 12° while still doesn't count as movement.
        assertEquals(RunawayCheck.Verdict.OURS, runCheck { s -> 10f + if (s > 0.5f) 12f else 0f })
    }

    @Test
    fun selfieCameraFlipsTiltOnly() {
        assertEquals(1f to 1f, GimbalCmd.viewSigns(invertPan = false, invertTilt = false, frontCamera = false))
        assertEquals(1f to -1f, GimbalCmd.viewSigns(invertPan = false, invertTilt = false, frontCamera = true))
        assertEquals(-1f to 1f, GimbalCmd.viewSigns(invertPan = true, invertTilt = true, frontCamera = true))
        assertEquals(1f to -1f, GimbalCmd.viewSigns(invertPan = false, invertTilt = true, frontCamera = false))
    }
}
