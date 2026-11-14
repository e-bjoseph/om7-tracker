package com.lochan.omtracker

import com.lochan.omtracker.tracking.Kalman1D
import com.lochan.omtracker.tracking.NRect
import com.lochan.omtracker.tracking.Obs
import com.lochan.omtracker.tracking.TrackManager
import com.lochan.omtracker.tracking.WBox
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs

class TrackCoreTest {
    private val img = NRect(0.4f, 0.3f, 0.6f, 0.9f)
    private fun ns(s: Float) = (s * 1e9).toLong()
    private fun person(x: Float, t: Float, score: Float = 0.9f, w: Float = 8f) = Obs(WBox(x, 0f, w, 20f), img, score, "person", ns(t))

    @Test
    fun kalmanLearnsTheSubjectsSpeed() {
        val k = Kalman1D(10f)
        for (i in 1..20) {
            k.predict(0.1f, 300f)
            k.update(10f + 20f * 0.1f * i, 0.3f)
        }
        assertEquals(20f, k.v, 3f)
        assertEquals(50f, k.x, 1f)
    }

    @Test
    fun followedIdSurvivesTwoPeopleCrossing() {
        val tm = TrackManager()
        var chosen: Int? = null
        // A walks right from -24°, B walks left from +24°, both at 20°/s. When they overlap, B (in front) hides A.
        for (i in 0..24) {
            val t = i * 0.1f
            val xa = -24f + 20f * t
            val xb = 24f - 20f * t
            val obs = if (abs(xa - xb) < 4f) listOf(person(xb, t)) else listOf(person(xa, t), person(xb, t))
            val r = tm.step(obs, ns(t), protect = chosen)
            if (i == 2) chosen = tm.tracks.minByOrNull { it.box().x }!!.id // pick A (the left one)
            if (chosen != null && i > 2) assertNotNull(tm.get(chosen))
            if (r.contested) assertTrue(abs(xa - xb) < 16f)
        }
        val a = tm.get(chosen)!!
        val xaEnd = -24f + 20f * 2.4f
        assertEquals("followed track stays on A", xaEnd, a.box().x, 4f)
        assertTrue("and keeps A's direction", a.kx.v > 5f)
    }

    @Test
    fun weakBoxesKeepAnExistingTrack() {
        val tm = TrackManager()
        for (i in 0..5) tm.step(listOf(person(0f, i * 0.1f)), ns(i * 0.1f))
        val id = tm.tracks.single().id
        // Half hidden: the detector is unsure (0.35), but the box is where the track expects it.
        for (i in 6..12) {
            val r = tm.step(listOf(person(0.2f, i * 0.1f, score = 0.35f)), ns(i * 0.1f))
            assertTrue(r.matched.containsKey(id))
            assertTrue(r.created.isEmpty())
        }
        assertEquals(1, tm.tracks.size)
    }

    @Test
    fun reanchorsOnSightingsAfterAGap() {
        val tm = TrackManager()
        for (i in 0..5) tm.step(listOf(person(20f * i * 0.1f, i * 0.1f)), ns(i * 0.1f))
        val id = tm.tracks.single().id
        // Out of sight for 1 s (it stopped behind something), then seen standing at 12°.
        for (i in 6..15) tm.step(emptyList(), ns(i * 0.1f), protect = id)
        tm.step(listOf(person(12f, 1.6f)), ns(1.6f), protect = id)
        val t = tm.get(id)!!
        assertEquals(12f, t.box().x, 1.5f)
        assertTrue("speed comes from the sightings, not the long blind guess", t.kx.v < 10f)
    }

    @Test
    fun unconfirmedNoiseIsDropped() {
        val tm = TrackManager()
        tm.step(listOf(person(30f, 0f)), ns(0f))
        for (i in 1..3) tm.step(emptyList(), ns(i * 0.1f))
        assertFalse(tm.tracks.any())
    }
    @Test
    fun noTwinTrackOnTheFollowedSubject() {
        val tm = TrackManager()
        tm.step(listOf(person(0f, 0f)), ns(0f))
        tm.step(listOf(person(0f, 0.1f)), ns(0.1f))
        val id = tm.tracks.single().id
        // NanoTrack moves it along at 20°/s every frame; the detector's boxes arrive 0.2 s late and bigger.
        var t = 0.1f
        repeat(24) { k ->
            t += 0.033f
            val x = 20f * (t - 0.1f)
            val nb = WBox(x, 0f, 8f, 20f)
            tm.get(id)!!.correct(Obs(nb, img, 0.8f, "person", ns(t)), TrackManager.trackerNoise(nb), 0.03f)
            if (k % 4 == 3) {
                val td = t - 0.2f
                val r = tm.step(listOf(Obs(WBox(20f * (td - 0.1f), 0f, 13f, 32f), img, 0.9f, "person", ns(td))), ns(td), protect = id)
                assertTrue("matched, not a twin", r.matched.containsKey(id) && r.created.isEmpty())
            }
        }
        assertEquals(1, tm.tracks.size)
    }
}
