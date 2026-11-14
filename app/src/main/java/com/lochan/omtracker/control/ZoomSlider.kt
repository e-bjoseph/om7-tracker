package com.lochan.omtracker.control

import kotlin.math.abs

/**
 * The gimbal's zoom slider, used the way DJI Mimo does (OM 7 manual: "push once: switch between preset zoom
 * levels; push continuously: change zoom continuously"): a quick push jumps to the next zoom stop (1× → 2×, the
 * other way 2× → 1×), holding zooms smoothly, slowly at first and faster the longer it's held.
 *
 * Two kinds of input: the Osmo Mobile 7 says itself when a hold starts and ends and when a push was quick
 * ([holdStart], [holdEnd], [click]); other gimbals only say pressed or not ([level]), so a press shorter than
 * [flickNs] counts as a quick push and a longer one as a hold. Pure Kotlin, unit-tested.
 */
class ZoomControl(
    private val flickNs: Long = 300_000_000L,
    private val rampNs: Long = 1_500_000_000L,
    private val maxHoldNs: Long = 10_000_000_000L,
) {
    /** [speed]: -1..1 continuous zoom to apply now. [jump]: +1 next stop up, -1 next stop down, 0 none. */
    data class Out(val speed: Float, val jump: Int)

    private var holdDir = 0
    private var holdSince = 0L
    private val jumps = ArrayDeque<Int>()
    private var levelDir = 0
    private var levelSince = 0L

    fun holdStart(dir: Int, now: Long) {
        holdDir = dir
        holdSince = now
    }

    fun holdEnd(dir: Int) {
        if (holdDir == dir) holdDir = 0
    }

    fun click(dir: Int) {
        holdDir = 0
        jumps.addLast(dir)
    }

    fun stop() {
        holdDir = 0
        levelDir = 0
    }

    /** Pressed (+1 in, -1 out) or not (0), for gimbals that don't report holds themselves. */
    fun level(dir: Int, now: Long) {
        if (dir != levelDir) {
            if (levelDir != 0) {
                if (now - levelSince < flickNs) click(levelDir) else holdEnd(levelDir)
            }
            levelDir = dir
            levelSince = now
        }
        if (levelDir != 0 && holdDir != levelDir && now - levelSince >= flickNs) holdStart(levelDir, now)
    }

    fun tick(now: Long): Out {
        // A "let go" that never arrived (lost report): stop rather than zoom on.
        if (holdDir != 0 && now - holdSince > maxHoldNs) holdDir = 0
        val jump = jumps.removeFirstOrNull() ?: 0
        if (holdDir == 0) return Out(0f, jump)
        val r = ((now - holdSince).toFloat() / rampNs).coerceIn(0f, 1f)
        return Out(holdDir * (SLOW + (1f - SLOW) * r * r * (3f - 2f * r)), jump)
    }

    companion object {
        /** Starting speed as a share of full speed. */
        const val SLOW = 0.35f
    }
}

/** The camera's zoom stops: the ultra-wide if there is one, 1×, 2× and 5× if the camera reaches them. */
object ZoomStops {
    /** Zoom stops: ultra-wide (if any), 1×, the real telephoto lens's factor (or 2×), then 5×. */
    fun stops(minZoom: Float, maxZoom: Float, lensFactors: List<Float> = emptyList()): List<Float> = buildList {
        if (minZoom < 0.95f) add(minZoom.coerceAtLeast(0.4f))
        add(1f)
        val tele = lensFactors.filter { it > 1.3f }.minOrNull()
        if (tele != null && maxZoom >= tele * 0.98f) add(tele) else if (maxZoom >= 2f) add(2f)
        if (maxZoom >= 5f && (tele == null || tele < 4f)) add(5f)
    }

    /** The next stop from [zoom] going [up] (a few % past a stop counts as being on it), or null at the end. */
    fun next(stops: List<Float>, zoom: Float, up: Boolean): Float? =
        if (up) stops.firstOrNull { it > zoom * 1.04f } else stops.lastOrNull { it < zoom / 1.04f }
}
