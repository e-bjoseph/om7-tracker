package com.lochan.omtracker.control

import kotlin.math.abs

/**
 * The gimbal's zoom slider, used the way DJI Mimo does on an Osmo Mobile 7 (manual: "push once: switch between
 * preset zoom levels; push continuously: change zoom continuously"):
 *  - a quick push all the way and back jumps to the next zoom stop (1× → 2×; the other way, 2× → 1×);
 *  - holding it zooms smoothly: slowly when pushed a little, fast when pushed all the way.
 * Holding only starts zooming after [flickNs], so a quick push jumps cleanly instead of creeping first.
 * Pure Kotlin, unit-tested.
 */
class ZoomSlider(private val flickNs: Long = 300_000_000L) {
    /** [speed]: -1..1 continuous zoom to apply now. [jump]: +1 next stop up, -1 next stop down, 0 none. */
    data class Out(val speed: Float, val jump: Int)

    private var pushedAt = -1L
    private var dir = 0
    private var full = false

    /** [pos] = slider position, -1..1: ±0.4 pushed a little, ±1 all the way, 0 at rest. */
    fun update(pos: Float, now: Long): Out {
        if (pos == 0f) {
            val jump = if (pushedAt >= 0 && full && now - pushedAt < flickNs) dir else 0
            pushedAt = -1L
            dir = 0
            full = false
            return Out(0f, jump)
        }
        val d = if (pos > 0f) 1 else -1
        if (pushedAt < 0 || d != dir) {
            pushedAt = now
            dir = d
            full = false
        }
        if (abs(pos) >= 1f) full = true
        return Out(if (now - pushedAt >= flickNs) pos else 0f, 0)
    }
}

/** The camera's zoom stops: the ultra-wide if there is one, 1×, 2× and 5× if the camera reaches them. */
object ZoomStops {
    fun stops(minZoom: Float, maxZoom: Float): List<Float> = buildList {
        if (minZoom < 0.95f) add(minZoom.coerceAtLeast(0.5f))
        add(1f)
        if (maxZoom >= 2f) add(2f)
        if (maxZoom >= 5f) add(5f)
    }

    /** The next stop from [zoom] going [up] (a few % past a stop counts as being on it), or null at the end. */
    fun next(stops: List<Float>, zoom: Float, up: Boolean): Float? =
        if (up) stops.firstOrNull { it > zoom * 1.04f } else stops.lastOrNull { it < zoom / 1.04f }
}
