package com.lochan.omtracker

import com.lochan.omtracker.gimbal.StatusPush
import com.lochan.omtracker.gimbal.parseHex
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class StatusPushTest {
    // A real 04/05 status push from an OM 7 (from the first test log).
    private val om7 = parseHex(
        "00 00 00 00 00 00 02 00 3F FC 80 01 B4 68 44 00 00 00 00 00 CA 03 01 03 " +
            "FA 7C 7D 3F 60 7D 8B BD 55 F3 C0 BD 4B CB 9E 3D 00 00 00 00 00 00 00 00 00",
    )!!

    @Test fun decodesOm7Quaternion() {
        val q = StatusPush.quaternion(om7)
        assertNotNull(q)
        assertEquals(0.99019f, q!![0], 1e-4f)
        assertEquals(-0.06811f, q[1], 1e-4f)
        val a = StatusPush.parse(om7, 0)!!
        assertTrue(a.fromQuat)
        assertEquals(9.73f, a.yaw, 0.05f)
        assertEquals(-10.14f, a.pitch, 0.05f)
        assertEquals(-8.74f, a.roll, 0.05f)
        assertEquals(-96.1f, a.panMotor!!, 0.01f)
        assertEquals(97.0f, a.tiltMotor!!, 0.01f)
        assertEquals(2, a.modeByte)
    }

    @Test fun fallsBackToOldLayoutWithoutQuaternion() {
        val p = parseHex("64 00 F6 FF 2C 01 40 00 00 00 00")!!
        assertNull(StatusPush.quaternion(p))
        val a = StatusPush.parse(p, 0)!!
        assertEquals(10.0f, a.pitch, 1e-4f)
        assertEquals(-1.0f, a.roll, 1e-4f)
        assertEquals(30.0f, a.yaw, 1e-4f)
    }

    @Test fun angleDiffWraps() {
        assertEquals(20f, StatusPush.angleDiff(-170f, 170f), 1e-4f)
        assertEquals(-20f, StatusPush.angleDiff(170f, -170f), 1e-4f)
        assertEquals(5f, StatusPush.angleDiff(10f, 5f), 1e-4f)
    }
}
