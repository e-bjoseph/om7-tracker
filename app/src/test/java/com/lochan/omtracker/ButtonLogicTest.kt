package com.lochan.omtracker

import com.lochan.omtracker.gimbal.ButtonAnalysis
import com.lochan.omtracker.gimbal.ButtonMatcher
import com.lochan.omtracker.gimbal.ButtonSig
import com.lochan.omtracker.gimbal.DumlFrame
import com.lochan.omtracker.gimbal.GimbalButton
import com.lochan.omtracker.gimbal.HandleWatch
import com.lochan.omtracker.gimbal.Om7Handle
import com.lochan.omtracker.gimbal.ZoomEvent
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ButtonLogicTest {
    private var seq = 0

    /** The handle's controls message as an OM 6/7 sends it: stick x, y, then flags and two extra bytes. */
    private fun handle(flags: Int = 0x0001, aux: Int = 0, x: Int = 0, y: Int = 0) = DumlFrame(
        0x27, 0x02, seq++, 0x40, 0x04, 0x57,
        byteArrayOf(x.toByte(), (x shr 8).toByte(), y.toByte(), (y shr 8).toByte(), flags.toByte(), (flags shr 8).toByte(), aux.toByte(), (aux shr 8).toByte()),
        ByteArray(0),
    )

    private fun rest(n: Int) = List(n) { handle() }

    /** Three presses, each a few frames long, with rest frames in between. */
    private fun presses(vararg pressed: DumlFrame) = rest(6) + pressed.flatMap { p -> List(4) { DumlFrame(p.sender, p.receiver, seq++, p.flags, p.cmdSet, p.cmdId, p.payload, p.raw) } + rest(10) }

    @Test
    fun triggerBitsAreFoundEvenWhenOtherBitsVary() {
        val cap = presses(handle(0x0061), handle(0x0071), handle(0x0061))
        val top = ButtonAnalysis.analyze(rest(50), cap, emptyList()).first()
        assertEquals(4, top.sig.index)
        assertEquals("bits on in every press", 0x60, top.sig.mask)
        assertEquals(3, ButtonAnalysis.presses(top.sig, cap, emptyList()))
    }

    @Test
    fun twoWayZoomSliderIsOneSignedByte() {
        // Many different values: a slider position, read by its sign.
        val up = presses(handle(aux = 5), handle(aux = 6), handle(aux = 7))
        val down = presses(handle(aux = -5), handle(aux = -6), handle(aux = -7))
        val base = rest(50)
        val picked = ButtonAnalysis.choose(
            listOf(
                ButtonAnalysis.Step(GimbalButton.ZOOM_IN, ButtonAnalysis.analyze(base, up, emptyList()), up, emptyList()),
                ButtonAnalysis.Step(GimbalButton.ZOOM_OUT, ButtonAnalysis.analyze(base, down, emptyList()), down, emptyList()),
            ),
        )
        assertEquals(1, picked[GimbalButton.ZOOM_IN]!!.sign)
        assertEquals(-1, picked[GimbalButton.ZOOM_OUT]!!.sign)
        assertEquals(6, picked[GimbalButton.ZOOM_IN]!!.index)
    }

    @Test
    fun aDirectionThatAlsoFiresTheOtherWayIsNotUsed() {
        // Both directions read as positive numbers: "above 0" would zoom in on every push, so use the bits.
        val up = presses(handle(aux = 1), handle(aux = 1), handle(aux = 1))
        val down = presses(handle(aux = 2), handle(aux = 2), handle(aux = 2))
        val base = rest(50)
        val picked = ButtonAnalysis.choose(
            listOf(
                ButtonAnalysis.Step(GimbalButton.ZOOM_IN, ButtonAnalysis.analyze(base, up, emptyList()), up, emptyList()),
                ButtonAnalysis.Step(GimbalButton.ZOOM_OUT, ButtonAnalysis.analyze(base, down, emptyList()), down, emptyList()),
            ),
        )
        assertEquals(0, picked[GimbalButton.ZOOM_IN]!!.sign)
        assertEquals(0, ButtonAnalysis.presses(picked[GimbalButton.ZOOM_IN]!!, down, emptyList()))
        assertEquals(0, ButtonAnalysis.presses(picked[GimbalButton.ZOOM_OUT]!!, up, emptyList()))
    }

    @Test
    fun shutterMessageOrKeyIsOnePressEach() {
        fun shutter(code: Int) = DumlFrame(0x04, 0x02, seq++, 0x00, 0x02, 0x7C, byteArrayOf(code.toByte()), ByteArray(0))
        val cap = rest(5) + listOf(shutter(2), shutter(0)) + rest(5) + listOf(shutter(2), shutter(0)) + rest(5) + listOf(shutter(2), shutter(0))
        val top = ButtonAnalysis.analyze(rest(40), cap, emptyList()).first()
        assertTrue(top.sig.isEvent)
        assertEquals("press code, not release", 2, top.sig.value)
        assertEquals(3, ButtonAnalysis.presses(top.sig, cap, emptyList()))
        val key = ButtonAnalysis.analyze(rest(40), rest(40), listOf(24, 24, 24)).first()
        assertEquals(24, key.sig.keyCode)
    }

    @Test
    fun matcherCountsQuickPressesAndDropsHolds() {
        val trig = ButtonSig(0x27, 0x04, 0x57, 4, 0x60, mask = 0x60)
        val sigs = mapOf(GimbalButton.TRIGGER to trig)
        val m = ButtonMatcher()
        val ms = 1_000_000L
        var t = 0L
        val got = ArrayList<ButtonMatcher.Press>()
        fun feed(f: DumlFrame, dtMs: Long) {
            t += dtMs * ms
            got += m.onFrame(f, sigs, t)
        }
        // One press.
        feed(handle(0x61), 50); feed(handle(), 120); repeat(10) { feed(handle(), 55) }
        assertEquals(listOf(ButtonMatcher.Press(GimbalButton.TRIGGER, 1)), got)
        got.clear()
        // A double press (the gimbal recentres itself).
        feed(handle(0x61), 50); feed(handle(), 100); feed(handle(0x71), 150); feed(handle(), 100); repeat(10) { feed(handle(), 55) }
        assertEquals(listOf(ButtonMatcher.Press(GimbalButton.TRIGGER, 2)), got)
        got.clear()
        // A long hold (lock mode): nothing.
        feed(handle(0x61), 50); repeat(20) { feed(handle(0x61), 55) }; feed(handle(), 55); repeat(10) { feed(handle(), 55) }
        assertTrue(got.isEmpty())
    }

    @Test
    fun zoomFiresAtOnceAndReportsHeld() {
        val sigs = mapOf(GimbalButton.ZOOM_IN to ButtonSig(0x27, 0x04, 0x57, 6, 0, sign = 1))
        val m = ButtonMatcher()
        assertTrue(m.onFrame(handle(), sigs, 0L).isEmpty())
        assertEquals(listOf(ButtonMatcher.Press(GimbalButton.ZOOM_IN, 1)), m.onFrame(handle(aux = 6), sigs, 50_000_000L))
        assertTrue(m.held(GimbalButton.ZOOM_IN))
        m.onFrame(handle(), sigs, 900_000_000L)
        assertTrue(!m.held(GimbalButton.ZOOM_IN))
    }

    @Test
    fun handleWatchLogsButtonsAndStickMoves() {
        val w = HandleWatch()
        w.onFrame(handle())
        assertNotNull(w.onFrame(handle(0x0061)))
        w.onFrame(handle(0x0061, x = -300))
        val line = w.onFrame(handle(0x0061))
        assertTrue(line!!.contains("x -300"))
    }
    /** The OM 7's bytes 4 and 5 as measured: [b4, b5]. */
    private fun om7(b4: Int, b5: Int = 0, b6: Int = 0) =
        DumlFrame(0x27, 0x02, seq++, 0x40, 0x04, 0x57, byteArrayOf(0, 0, 0, 0, b4.toByte(), b5.toByte(), b6.toByte(), 0), ByteArray(0))

    @Test
    fun om7ZoomSliderCodesAsTraced() {
        // From the 0.4.6 zoom slider test: hold up = 01 03 … 81 03, hold down = 01 18 … 01 1C,
        // quick push up = 81 00, quick push down = 01 04.
        assertEquals(null, Om7Handle.zoomEvent(om7(0x01).payload))
        assertEquals(ZoomEvent.IN_START, Om7Handle.zoomEvent(om7(0x01, 0x03).payload))
        assertEquals(ZoomEvent.IN_END, Om7Handle.zoomEvent(om7(0x81, 0x03).payload))
        assertEquals(ZoomEvent.IN_CLICK, Om7Handle.zoomEvent(om7(0x81).payload))
        assertEquals(ZoomEvent.OUT_START, Om7Handle.zoomEvent(om7(0x01, 0x18).payload))
        assertEquals(ZoomEvent.OUT_END, Om7Handle.zoomEvent(om7(0x01, 0x1C).payload))
        assertEquals(ZoomEvent.OUT_CLICK, Om7Handle.zoomEvent(om7(0x01, 0x04).payload))
        assertEquals("switch button isn't zoom", null, Om7Handle.zoomEvent(om7(0x01, 0x20).payload))
        assertEquals("nor is the trigger", null, Om7Handle.zoomEvent(om7(0x11).payload))
    }

    @Test
    fun om7TriggerDoublePressDoesNotToggleTracking() {
        val m = ButtonMatcher()
        val ms = 1_000_000L
        var t = 0L
        val got = ArrayList<ButtonMatcher.Press>()
        fun feed(f: DumlFrame) {
            t += 55 * ms
            if (Om7Handle.triggerGesture(f.payload)) m.block(GimbalButton.TRIGGER, t + 1000 * ms)
            got += m.onFrame(f, Om7Handle.buttons, t)
        }
        // As logged: 61, back to rest, 71 almost a second later, rest.
        feed(om7(0x01)); feed(om7(0x61)); repeat(16) { feed(om7(0x01)) }; feed(om7(0x71)); repeat(20) { feed(om7(0x01)) }
        assertTrue(got.isEmpty())
        // A plain single press still counts, and record and switch are separate.
        feed(om7(0x11)); repeat(10) { feed(om7(0x01)) }
        feed(om7(0x01, 0x20)); repeat(10) { feed(om7(0x01)) }
        feed(om7(0x01, 0, 0x08)); repeat(10) { feed(om7(0x01)) }
        assertEquals(
            listOf(GimbalButton.TRIGGER, GimbalButton.SWITCH, GimbalButton.RECORD).map { ButtonMatcher.Press(it, 1) },
            got,
        )
    }
}
