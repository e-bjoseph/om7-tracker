package com.lochan.omtracker.tracking

import kotlin.math.PI
import kotlin.math.abs

/** Normalized rectangle (0..1) in the upright image. */
data class NRect(val l: Float, val t: Float, val r: Float, val b: Float) {
    val w: Float get() = r - l
    val h: Float get() = b - t
    val cx: Float get() = (l + r) / 2f
    val cy: Float get() = (t + b) / 2f

    fun contains(x: Float, y: Float) = x in l..r && y in t..b

    fun iou(o: NRect): Float {
        val iw = (minOf(r, o.r) - maxOf(l, o.l)).coerceAtLeast(0f)
        val ih = (minOf(b, o.b) - maxOf(t, o.t)).coerceAtLeast(0f)
        val inter = iw * ih
        val union = w * h + o.w * o.h - inter
        return if (union <= 0f) 0f else inter / union
    }

    fun clamp() = NRect(l.coerceIn(0f, 1f), t.coerceIn(0f, 1f), r.coerceIn(0f, 1f), b.coerceIn(0f, 1f))

    companion object {
        fun centered(cx: Float, cy: Float, w: Float, h: Float) = NRect(cx - w / 2f, cy - h / 2f, cx + w / 2f, cy + h / 2f).clamp()
    }
}

data class Det(val box: NRect, val label: String, val score: Float)

enum class TrackStatus { IDLE, SEARCHING, TRACKING, LOST }

data class TargetState(
    val status: TrackStatus = TrackStatus.IDLE,
    val box: NRect? = null,
    val aimX: Float = 0.5f,
    val aimY: Float = 0.5f,
    val confidence: Float = 0f,
    val label: String = "",
    val frameNanos: Long = 0L,
    val frameW: Int = 0,
    val frameH: Int = 0,
    val fps: Float = 0f,
    val detections: List<Det> = emptyList(),
    val note: String? = null,
)

sealed class GestureEvent {
    data class Palm(val x: Float, val y: Float) : GestureEvent()
    data object Victory : GestureEvent()
}

/** One Euro filter (Casiez et al.): smooths jitter when slow, keeps lag low when fast. */
class OneEuro(private val minCutoff: Float, private val beta: Float, private val dCutoff: Float = 1f) {
    private var x: Float? = null
    private var dx = 0f
    private var lastT = 0L

    fun reset() { x = null; dx = 0f }

    fun filter(v: Float, tNs: Long): Float {
        val px = x
        if (px == null) { x = v; lastT = tNs; return v }
        val dt = ((tNs - lastT) / 1e9f).coerceIn(1e-3f, 0.5f)
        lastT = tNs
        val d = (v - px) / dt
        dx += alpha(dCutoff, dt) * (d - dx)
        val cutoff = minCutoff + beta * abs(dx)
        val nx = px + alpha(cutoff, dt) * (v - px)
        x = nx
        return nx
    }

    private fun alpha(cutoff: Float, dt: Float): Float {
        val tau = 1f / (2f * PI.toFloat() * cutoff)
        return 1f / (1f + tau / dt)
    }
}
