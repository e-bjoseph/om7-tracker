package com.lochan.omtracker

import com.lochan.omtracker.gimbal.Duml
import com.lochan.omtracker.gimbal.DumlParser
import com.lochan.omtracker.gimbal.GimbalCmd
import com.lochan.omtracker.gimbal.parseHex
import com.lochan.omtracker.gimbal.toHex
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class DumlTest {
    @Test
    fun headerCrcMatchesKnownVector() {
        assertEquals(0x33, Duml.crc8(byteArrayOf(0x55, 0x0D, 0x04), 3))
    }

    @Test
    fun crcSeedsAreTheTwoPublishedConventions() {
        // 0x77 reflected = 0xEE, 0x3692 reflected = 0x496C (lib-osmo-ble lists the reflected forms)
        assertEquals(0xEE, Integer.reverse(0x77) ushr 24)
        assertEquals(0x496C, Integer.reverse(0x3692) ushr 16)
    }

    @Test
    fun speedFrameMatchesReference() {
        val frame = Duml.build(GimbalCmd.SET, GimbalCmd.SPEED, GimbalCmd.speed(30f, 0f, 0f, 0.2f), seq = 1)
        assertEquals("55 15 04 A9 02 04 01 00 00 04 0C 2C 01 00 00 00 00 80 02 23 DE", frame.toHex())
        val stop = Duml.build(GimbalCmd.SET, GimbalCmd.SPEED, GimbalCmd.speed(0f, 0f, 0f, 0.1f), seq = 2)
        assertEquals("55 15 04 A9 02 04 02 00 00 04 0C 00 00 00 00 00 00 80 01 08 F0", stop.toHex())
    }

    @Test
    fun speedIsClampedTo120DegPerSecond() {
        val p = GimbalCmd.speed(500f, 0f, -500f, 0.2f)
        assertEquals(1200, (p[0].toInt() and 0xFF) or (p[1].toInt() shl 8))
        assertEquals(-1200, (p[4].toInt() and 0xFF) or (p[5].toInt() shl 8))
    }

    @Test
    fun parserReassemblesSplitAndMergedFrames() {
        val a = Duml.build(0x04, 0x05, ByteArray(49) { it.toByte() }, seq = 7, sender = 0x04, receiver = 0x02)
        val b = Duml.build(0x04, 0x0C, GimbalCmd.speed(-10f, 0f, 5f, 0.2f), seq = 8)
        val stream = byteArrayOf(0x00, 0x13) + a + b
        val p = DumlParser()
        val out = ArrayList<com.lochan.omtracker.gimbal.DumlFrame>()
        var i = 0
        while (i < stream.size) {
            val end = minOf(i + 20, stream.size)
            out += p.feed(stream.copyOfRange(i, end))
            i = end
        }
        assertEquals(2, out.size)
        assertEquals(0x05, out[0].cmdId)
        assertEquals(49, out[0].payload.size)
        assertEquals(7, out[0].seq)
        assertEquals(0x0C, out[1].cmdId)
        assertEquals(0L, p.crcErrors)
    }

    @Test
    fun parserRejectsCorruptFrames() {
        val f = Duml.build(0x04, 0x0C, GimbalCmd.speed(10f, 0f, 0f, 0.2f), seq = 1)
        f[12] = (f[12] + 1).toByte()
        assertTrue(DumlParser().feed(f).isEmpty())
    }

    @Test
    fun safetyListBlocksDangerousCommands() {
        assertTrue(GimbalCmd.check(0x04, 0x0C, ByteArray(8)).ok)
        assertTrue(GimbalCmd.check(0x04, 0x4C, byteArrayOf(2, 0)).ok)
        assertFalse(GimbalCmd.check(0x04, 0x4C, byteArrayOf(3, 0)).ok) // auto-calibrate on OM 4 SE
        assertFalse(GimbalCmd.check(0x04, 0x08, ByteArray(0)).ok) // calibration
        assertFalse(GimbalCmd.check(0x04, 0x11, ByteArray(0)).ok) // param save
        assertTrue(GimbalCmd.check(0x00, 0x01, ByteArray(0)).ok) // read-only version question
        assertFalse(GimbalCmd.check(0x00, 0x01, ByteArray(1)).ok) // ...but only with no payload
        assertFalse(GimbalCmd.check(0x00, 0x07, ByteArray(0)).ok) // enter loader
        assertFalse(GimbalCmd.check(0x00, 0x0B, ByteArray(0)).ok) // reboot
        assertFalse(GimbalCmd.check(0x04, 0x0D, ByteArray(2)).ok) // suspend
        assertFalse(GimbalCmd.check(0x04, 0x39, ByteArray(0)).ok) // lock
    }

    @Test
    fun hexParsing() {
        assertArrayEquals(byteArrayOf(0x64, 0x00, 0x80.toByte()), parseHex("64 00 0x80"))
        assertEquals(null, parseHex("6"))
    }
}
