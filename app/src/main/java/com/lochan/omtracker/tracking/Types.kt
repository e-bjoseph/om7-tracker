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

/**
 * Close-ups: when someone is near the camera their "person" box takes in shoulders and the arm holding the
 * gimbal, fills the frame and stops moving when they move. Their face is then a much better thing to follow.
 */
object CloseUp {
    /** Faces smaller than this (fraction of frame height) are too far away to follow well. */
    const val MIN_FACE = 0.06f
    /** Back camera only: a followed face smaller than this means they walked away; follow the body again. */
    const val FAR_FACE = 0.045f

    /** On the selfie camera, or when the person box fills most of the frame, look for their face. */
    fun isCloseUp(person: NRect, selfie: Boolean) = selfie || person.h > 0.7f || person.w > 0.7f

    /** The face that belongs to [person]: big enough, centred in the box's upper part; the biggest one. */
    fun faceOf(person: NRect, faces: List<Det>): Det? = faces
        .filter { f ->
            f.box.h >= MIN_FACE && f.box.cx in (person.l - 0.05f)..(person.r + 0.05f) &&
                f.box.cy in (person.t - 0.05f)..(person.t + 0.6f * person.h)
        }
        .maxByOrNull { it.box.w * it.box.h }

    /** The body a [face] belongs to (for when the face turns away): the smallest box with it in its upper part. */
    fun bodyOf(face: NRect, people: List<Det>): Det? = people
        .filter { p -> face.cx in p.box.l..p.box.r && face.cy in (p.box.t - 0.05f)..(p.box.t + 0.6f * p.box.h) }
        .minByOrNull { it.box.w * it.box.h }

    /** Where to aim across a person box: if one side is cut off by the frame, most of the person is beyond it. */
    fun personAimX(b: NRect): Float = when {
        b.l <= 0.01f && b.r < 0.97f -> b.cx - 0.15f * b.w
        b.r >= 0.99f && b.l > 0.03f -> b.cx + 0.15f * b.w
        else -> b.cx
    }
}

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
    /** Follow / coast / hold for the chosen subject. */
    val follow: FollowMode = FollowMode.HOLD,
    /** The subject's own angular speed (deg/s, camera-view terms: + = right / up), for feedforward. */
    val vx: Float = 0f,
    val vy: Float = 0f,
    /** Track ID of the chosen subject (0 = none). */
    val id: Int = 0,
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
