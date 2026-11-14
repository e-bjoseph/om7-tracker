package com.lochan.omtracker.tracking

import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

/*
 * Multi-subject tracking in world angles (pure Kotlin, unit-tested).
 *
 * "World angles" = where something is relative to a fixed direction: the camera's heading (from the speeds we
 * commanded, corrected by the gimbal's attitude) plus the angle inside the picture. Someone standing still keeps
 * the same world angle while the camera pans, so boxes from slightly older frames can still be matched, and the
 * filter's velocity is the subject's own motion, not ours.
 */

/** A box in world angles (degrees): centre yaw/pitch (yaw + = right, pitch + = up) and angular width/height. */
data class WBox(val x: Float, val y: Float, val w: Float, val h: Float) {
    fun iou(o: WBox): Float {
        val iw = (min(x + w / 2f, o.x + o.w / 2f) - max(x - w / 2f, o.x - o.w / 2f)).coerceAtLeast(0f)
        val ih = (min(y + h / 2f, o.y + o.h / 2f) - max(y - h / 2f, o.y - o.h / 2f)).coerceAtLeast(0f)
        val inter = iw * ih
        val union = w * h + o.w * o.h - inter
        return if (union <= 0f) 0f else inter / union
    }

    /** Centre distance in units of this box's size (0 = same centre, 1 = a full box away). */
    fun distance(o: WBox): Float = abs(o.x - x) / max(w, 0.5f) + abs(o.y - y) / max(h, 0.5f)
}

/** One sighting: world box, the image box it came from (in its own frame), score, label and frame time. */
data class Obs(val box: WBox, val img: NRect, val score: Float, val label: String, val tNs: Long)

/** 1-D constant-velocity Kalman filter: position (deg) and velocity (deg/s). */
class Kalman1D(x0: Float, v0: Float = 0f, posVar: Float = 4f, velVar: Float = 900f) {
    var x = x0
        private set
    var v = v0
        private set
    private var pxx = posVar
    private var pxv = 0f
    private var pvv = velVar

    /** Moves the state [dt] seconds ahead. [q] = how much the speed may change (acceleration variance, (deg/s²)²). */
    fun predict(dt: Float, q: Float) {
        if (dt <= 0f) return
        x += v * dt
        val dt2 = dt * dt
        val nxx = pxx + 2f * dt * pxv + dt2 * pvv + q * dt2 * dt2 / 4f
        val nxv = pxv + dt * pvv + q * dt2 * dt / 2f
        val nvv = pvv + q * dt2
        pxx = nxx
        pxv = nxv
        pvv = nvv
    }

    /** Corrects with a measured position [z] whose variance is [r] (deg²). */
    fun update(z: Float, r: Float) {
        val s = pxx + r
        val kx = pxx / s
        val kv = pxv / s
        val y = z - x
        x += kx * y
        v += kv * y
        val nxx = (1f - kx) * pxx
        val nxv = (1f - kx) * pxv
        val nvv = pvv - kv * pxv
        pxx = nxx
        pxv = nxv
        pvv = nvv
    }

    /** Forget the speed (used when a subject has been out of sight for a while: it may have stopped). */
    fun stopMoving() {
        v = 0f
        pxv = 0f
        pvv = 400f
    }

    fun reset(x0: Float, v0: Float, posVar: Float = 4f, velVar: Float = 400f) {
        x = x0
        v = v0
        pxx = posVar
        pxv = 0f
        pvv = velVar
    }
}

/** One followed thing: a Kalman filter per axis in world angles plus a smoothed size. */
class Track(val id: Int, first: Obs, private val q: Float) {
    val kx = Kalman1D(first.box.x)
    val ky = Kalman1D(first.box.y)
    var w = first.box.w
        private set
    var h = first.box.h
        private set
    /** Time the filter state refers to. */
    var tNs = first.tNs
        private set
    /** Last sighting (from any source) and when. */
    var last = first
        private set
    var lastSeenNs = first.tNs
        private set
    var hits = 1
        private set
    /** Detection rounds in a row without a match. */
    var missed = 0
        internal set
    val label: String get() = last.label
    val confirmed: Boolean get() = hits >= 2

    fun predictTo(t: Long) {
        val dt = (t - tNs) / 1e9f
        if (dt > 0f) {
            kx.predict(dt, q)
            ky.predict(dt, q)
            tNs = t
        }
    }

    fun box() = WBox(kx.x, ky.x, w, h)

    /**
     * The box at time [t]. The followed track is updated by NanoTrack every frame, so it's usually a little
     * newer than a detection: wind it back along its velocity so both are compared at the same moment.
     */
    fun boxAt(t: Long): WBox {
        val dt = (t - tNs) / 1e9f
        return if (dt >= 0f) box() else WBox(kx.x + kx.v * dt, ky.x + ky.v * dt, w, h)
    }

    /**
     * Corrects with a sighting. One older than the filter state (detections come back a frame or two late) is
     * moved forward along the current velocity first. After a gap, the filter is re-anchored on the sightings
     * themselves (OC-SORT) instead of trusting a long blind prediction.
     */
    fun correct(o: Obs, r: Float, sizeGain: Float) {
        predictTo(o.tNs)
        val lag = (tNs - o.tNs) / 1e9f
        val zx = o.box.x + kx.v * lag
        val zy = o.box.y + ky.v * lag
        val gap = (o.tNs - lastSeenNs) / 1e9f
        if (gap > REANCHOR_GAP_S) {
            val vx = ((o.box.x - last.box.x) / gap).coerceIn(-150f, 150f) * 0.5f
            val vy = ((o.box.y - last.box.y) / gap).coerceIn(-150f, 150f) * 0.5f
            kx.reset(zx, vx)
            ky.reset(zy, vy)
        } else {
            kx.update(zx, r)
            ky.update(zy, r)
        }
        w += sizeGain * (o.box.w - w)
        h += sizeGain * (o.box.h - h)
        if (o.tNs >= lastSeenNs) {
            last = o
            lastSeenNs = o.tNs
        }
        hits++
        missed = 0
    }

    companion object {
        const val REANCHOR_GAP_S = 0.35f
    }
}

/**
 * Keeps an ID on everyone in view (ByteTrack-style): confident boxes are matched first, then weak ones, but only
 * to tracks that are already sure, so a half-hidden person keeps their ID. The followed track ([protect]) is
 * never deleted here, and isn't matched while something else overlaps it ("contested"): it coasts on its own
 * velocity instead of jumping onto whoever walked in front.
 */
class TrackManager(private val q: Float = 300f, private val maxAgeNs: Long = 3_000_000_000L) {
    val tracks = ArrayList<Track>()
    private var nextId = 1

    data class Result(val matched: Map<Int, Obs>, val created: List<Int>, val contested: Boolean)

    fun reset() = tracks.clear()

    fun get(id: Int?): Track? = if (id == null) null else tracks.firstOrNull { it.id == id }

    fun create(o: Obs): Track = Track(nextId++, o, q).also { tracks.add(it) }

    fun remove(id: Int) = tracks.removeAll { it.id == id }

    fun step(obs: List<Obs>, tNs: Long, protect: Int? = null, hi: Float = 0.5f): Result {
        tracks.forEach { it.predictTo(tNs) }
        val guarded = get(protect)
        val guardedBox = guarded?.boxAt(tNs)
        val contested = guarded != null && guardedBox != null && run {
            val nearObs = obs.count { it.box.iou(guardedBox) > 0.2f }
            val nearTracks = tracks.count { it !== guarded && it.confirmed && it.boxAt(tNs).iou(guardedBox) > 0.3f }
            nearObs >= 2 || nearTracks >= 1
        }
        val pool = tracks.filter { !(contested && it === guarded) }.toMutableList()
        val matched = HashMap<Int, Obs>()
        val used = HashSet<Int>()

        fun pass(candidates: List<Int>, minIou: Float, onlySure: Boolean) {
            data class Pair3(val t: Track, val oi: Int, val s: Float)
            val pairs = ArrayList<Pair3>()
            for (t in pool) {
                if (onlySure && !t.confirmed) continue
                val tb = t.boxAt(tNs)
                // The followed track's size also comes from NanoTrack, which can drift: allow it more slack.
                val maxRatio = if (t === guarded) 2.2f else 1.6f
                for (oi in candidates) {
                    if (oi in used) continue
                    val o = obs[oi]
                    if (o.label != t.label) continue
                    val ratio = max(o.box.h, 0.1f) / max(tb.h, 0.1f)
                    if (ratio > maxRatio || ratio < 1f / maxRatio) continue
                    val iou = tb.iou(o.box)
                    val d = tb.distance(o.box)
                    if (iou < minIou && d > 0.35f) continue
                    pairs += Pair3(t, oi, iou + (0.5f - d).coerceAtLeast(0f) * 0.4f)
                }
            }
            pairs.sortByDescending { it.s }
            val taken = HashSet<Int>()
            for (p in pairs) {
                if (p.t.id in taken || p.oi in used) continue
                taken += p.t.id
                used += p.oi
                matched[p.t.id] = obs[p.oi]
            }
            pool.removeAll { it.id in taken }
        }

        val high = obs.indices.filter { obs[it].score >= hi }
        val low = obs.indices.filter { obs[it].score < hi }
        pass(high, 0.15f, onlySure = false)
        pass(low, 0.35f, onlySure = true)
        recover(obs, high, pool, used, matched)
        for ((id, o) in matched) get(id)?.correct(o, detectionNoise(o.box), 0.3f)
        for (t in tracks) if (t.id !in matched) t.missed++

        val created = ArrayList<Int>()
        for (oi in high) {
            if (oi in used) continue
            val o = obs[oi]
            // Never start a second track on top of the followed one: a twin of the subject would then "overlap"
            // it and steal its sightings. Someone really in front gets an ID once they move apart.
            if (guardedBox != null && guardedBox.iou(o.box) > (if (contested) 0.2f else 0.3f)) continue
            created += create(o).id
        }
        tracks.removeAll { t ->
            t.id != protect && ((!t.confirmed && t.missed >= 2) || tNs - t.lastSeenNs > maxAgeNs)
        }
        return Result(matched, created, contested)
    }

    /**
     * OC-SORT's recovery step: a track that has been out of sight is also tried against where it was LAST SEEN,
     * not only where its velocity says it should be by now (someone who stopped behind a pillar comes back
     * where they disappeared, not 20° further on).
     */
    private fun recover(obs: List<Obs>, cands: List<Int>, pool: MutableList<Track>, used: HashSet<Int>, matched: HashMap<Int, Obs>) {
        for (t in pool.filter { it.missed >= 1 }.sortedBy { it.missed }) {
            val lb = t.last.box
            var best = -1
            var bestS = 0f
            for (oi in cands) {
                if (oi in used) continue
                val o = obs[oi]
                if (o.label != t.label) continue
                val iou = lb.iou(o.box)
                val d = lb.distance(o.box)
                if (iou < 0.15f && d > 0.5f) continue
                val s = iou + (0.6f - d).coerceAtLeast(0f)
                if (s > bestS) {
                    bestS = s
                    best = oi
                }
            }
            if (best >= 0) {
                used += best
                matched[t.id] = obs[best]
                pool.remove(t)
            }
        }
    }

    companion object {
        /** Measurement noise (deg²): bigger boxes wobble more in absolute terms. */
        fun detectionNoise(b: WBox) = (0.05f * b.w) * (0.05f * b.w) + 0.3f

        /** NanoTrack follows every frame but can slide a little: trusted less than the detector. */
        fun trackerNoise(b: WBox) = (0.08f * b.w) * (0.08f * b.w) + 0.6f
    }
}
