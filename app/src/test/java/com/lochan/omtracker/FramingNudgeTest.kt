package com.lochan.omtracker

import com.lochan.omtracker.control.FramingNudge
import com.lochan.omtracker.gimbal.Om7Handle
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class FramingNudgeTest {
    @Test fun stickReadsSignedInt16() {
        val p = byteArrayOf(0x94.toByte(), 0x02, 0x6C, 0xFD.toByte(), 1, 0, 0)  // x = +660, y = -660
        val (x, y) = Om7Handle.stick(p)
        assertEquals(1f, x, 0.01f)
        assertEquals(-1f, y, 0.01f)
    }

    @Test fun restingStickDoesNothing() {
        val n = FramingNudge()
        repeat(100) { n.update(0.1f, -0.1f, 0.04f) }
        assertEquals(0f, n.offX, 0f)
        assertEquals(0f, n.offY, 0f)
    }

    @Test fun rightMovesSubjectLeftAndUpMovesItDown() {
        val n = FramingNudge()
        repeat(25) { n.update(1f, 1f, 0.04f) }
        assertTrue(n.offX < -0.2f)
        assertTrue(n.offY > 0.2f)
    }

    @Test fun staysInsideLimitAndResets() {
        val n = FramingNudge()
        repeat(500) { n.update(-1f, -1f, 0.04f) }
        assertEquals(0.30f, n.offX, 0.001f)
        assertEquals(-0.30f, n.offY, 0.001f)
        n.reset()
        assertEquals(0f, n.offX, 0f)
    }
}
