package com.lochan.omtracker

import com.lochan.omtracker.tracking.MotionProbe
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test

class MotionProbeTest {
    /**
     * v0.2.0 crashed on launch because MotionProbe made OpenCV Mats in its constructor, before OpenCV's native
     * library was loaded. Unit tests run without that library, so this fails if that ever comes back.
     */
    @Test
    fun constructsBeforeOpenCvIsLoaded() {
        val p = MotionProbe()
        assertFalse(p.active)
        assertEquals(0, p.stop().frames)
    }
}
