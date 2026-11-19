package com.lochan.omtracker.tracking

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.os.SystemClock
import com.google.mediapipe.framework.image.BitmapImageBuilder
import com.google.mediapipe.framework.image.MPImage
import com.lochan.omtracker.camera.FrameProcessor
import com.lochan.omtracker.control.atanDeg
import com.lochan.omtracker.core.AppLog
import com.lochan.omtracker.core.AppSettings
import com.lochan.omtracker.core.SettingsStore
import com.lochan.omtracker.core.SubjectType
import com.lochan.omtracker.core.ThermalPolicy
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import java.nio.ByteBuffer
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.Executors
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.tan

/**
 * Finds and follows the subject on small upright frames from [FrameProcessor].
 *
 * Two threads. The tracker thread runs NanoTrack on the chosen subject every frame and does the bookkeeping;
 * a worker thread runs the slower models (detector, faces, fingerprints, pose, gestures) on a copy of the frame
 * and hands the results back, so the two never wait for each other. Everyone in view gets an ID (TrackManager)
 * in world angles, which keeps late results lined up. The chosen ID keeps a gallery of fingerprints; that
 * gallery, not a guess, decides who it is after someone walks in front or when they come back into the frame.
 */
class SubjectTracker(private val context: Context, private val settings: SettingsStore) : FrameProcessor.AnalysisSink {
    private val exec = Executors.newSingleThreadExecutor { r -> Thread(r, "tracker").apply { priority = Thread.NORM_PRIORITY + 1 } }
    private val worker = Executors.newSingleThreadExecutor { r -> Thread(r, "detector") }
    @Volatile private var busy = false
    @Volatile private var workerBusy = false
    private var bitmap: Bitmap? = null

    /** The latest upright tracker image (360×640-ish), for on-demand models like Mirage. */
    fun snapshot(): Bitmap? = bitmap
    private var workBitmap: Bitmap? = null
    private val results = ConcurrentLinkedQueue<Result>()

    private val _state = MutableStateFlow(TargetState())
    val state: StateFlow<TargetState> = _state
    val gestures = MutableSharedFlow<GestureEvent>(extraBufferCapacity = 8)
    val debugFrame = MutableStateFlow<Bitmap?>(null)
    val histogram = MutableStateFlow<IntArray?>(null)
    val modelStatus = MutableStateFlow("Loading models…")
    /** Whole-picture motion, used by the automatic direction check. */
    val probe = MotionProbe()

    /** Camera heading [yaw, pitch] in degrees (camera-view terms) at a System.nanoTime; set by the app. */
    @Volatile var headingAt: (Long) -> FloatArray = { floatArrayOf(0f, 0f) }
    /** tan(half field of view) along the long side at the current zoom; set by the app. */
    @Volatile var tanHalfLong: () -> Float = { 0.73f }
    /** 0 = cool … 3 = hot (ThermalPolicy); set by the app. */
    @Volatile var thermalLevel: () -> Int = { 0 }

    @Volatile var enabled = false
        private set

    /** Set by the app. The selfie camera starts face-first; a camera switch means the old subject is meaningless. */
    @Volatile var selfieCamera = false
        set(v) {
            if (v != field) cameraChanged = true
            field = v
        }
    @Volatile private var cameraChanged = false
    @Volatile private var tapRequest: FloatArray? = null
    @Volatile private var palmRequest: FloatArray? = null
    @Volatile private var enableRequest = false
    @Volatile private var disableRequest = false

    // ---- worker thread
    private var detectors: Detectors? = null
    private var gestureEngine: GestureEngine? = null
    private val gestureHistory = ArrayDeque<String>()
    private var gestureCooldownUntil = 0L
    private var lastTimingNs = 0L
    @Volatile private var workerStatus = "Loading models…"
    @Volatile private var workerTimings = ""
    @Volatile private var canPose = false

    // ---- tracker thread
    private enum class Kind { PERSON, FACE, PET, OBJECT }
    private enum class Purpose { GALLERY, CHECK, CANDIDATE }
    private class Crop(val id: Int, val box: NRect, val purpose: Purpose)
    private class Job(
        val tNs: Long, val head: FloatArray, val thX: Float, val thY: Float, val w: Int, val h: Int,
        val objects: Boolean, val faces: Boolean, val crops: List<Crop>, val poseBox: NRect?,
        val gestures: Boolean, val tap: FloatArray?, val palm: FloatArray?, val bodyPrint: Boolean,
    )
    private class Result(val job: Job, val objects: List<Det>?, val faces: List<Det>?, val prints: List<Pair<Crop, Fingerprint>>, val head: FloatArray?)

    private var nano: NanoTracker? = null
    private var nanoTried = false
    private var kind = Kind.PERSON
    private var status = TrackStatus.IDLE
    private val tm = TrackManager()
    private var chosen: Int? = null
    private var chosenLabel = ""
    private val follow = FollowLogic()
    private var mode = FollowMode.HOLD
    private var lastDetNs = 0L
    private var lastNanoNs = 0L
    private var nanoBox: WBox? = null
    private var holdSinceNs = 0L
    private var contestUntilNs = 0L
    private var contested = false
    /** Last time a detection was matched to the chosen track (checked or not). */
    private var lastMatchNs = 0L
    /** Face close-ups: last time a person box was seen right under the followed head (the face itself may be turned). */
    private var lastBodyNs = 0L
    /** Since when detections have been missing the chosen track (for one diagnostic line per gap). */
    private var missSinceNs = 0L
    private var missLogged = false
    private var verifyPending = false
    private var mismatches = 0
    private var pendingNanoInit = false
    private val knownOthers = HashSet<Int>()
    private val bodyGallery = Gallery()
    private val faceGallery = Gallery()
    private val objGallery = Gallery()
    private var lastGalleryNs = 0L
    private var lastCheckNs = 0L
    private var lastCandNs = 0L
    private var lastPoseNs = 0L
    private var lastGestureNs = 0L
    private var lastPersonsNs = 0L
    private var lastJobNs = 0L
    private var lastLookLogNs = 0L
    /** Aim point inside the chosen body box (0..1 across, 0..1 down) from the linked face or the pose. */
    private var aimRel: FloatArray? = null
    private var aimRelNs = 0L
    private var displayDets: List<Det> = emptyList()
    private var displayDetsNs = 0L
    private var note: String? = null

    private var frameIndex = 0L
    private var fpsWindowStart = 0L
    private var fpsFrames = 0
    private var fps = 0f
    private var lastStatsNs = 0L
    private var statsFrames = 0
    private var statsResults = 0
    private val fx = OneEuro(1.2f, 0.8f)
    private val fy = OneEuro(1.2f, 0.8f)
    private var clockBase = -1 // 0: System.nanoTime, 1: elapsedRealtimeNanos

    // ---------------------------------------------------------------- public controls (any thread)

    fun setEnabled(on: Boolean) {
        enabled = on
        if (on) { enableRequest = true; disableRequest = false } else { disableRequest = true; enableRequest = false }
    }

    /** Track whatever is at this point (upright normalized coordinates). */
    fun tapAt(x: Float, y: Float) {
        tapRequest = floatArrayOf(x, y)
        enabled = true
    }

    /** Box drawn on the screen (like DJI Mimo): track exactly that area, whatever it is. Frame coords 0–1. */
    fun boxAt(l: Float, t: Float, r: Float, b: Float) {
        tapRequest = floatArrayOf(l, t, r, b)
        enabled = true
    }

    /** Palm gesture: lock onto the person showing it. */
    fun lockOnPersonAt(x: Float, y: Float) {
        palmRequest = floatArrayOf(x, y)
        enabled = true
    }

    // ---------------------------------------------------------------- frames (GL thread)

    override fun isBusy() = busy

    override fun onFrame(rgba: ByteBuffer, width: Int, height: Int, rotation: Int, timestampNs: Long) {
        val b = bitmap?.takeIf { it.width == width && it.height == height }
            ?: Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888).also { bitmap = it }
        rgba.rewind()
        b.copyPixelsFromBuffer(rgba)
        val tNs = toNanoTime(timestampNs)
        busy = true
        exec.execute {
            try { process(b, tNs) } catch (t: Throwable) { AppLog.e(TAG, "Tracking step failed", t) } finally { busy = false }
        }
    }

    private fun toNanoTime(ts: Long): Long {
        val now = System.nanoTime()
        val rt = SystemClock.elapsedRealtimeNanos()
        if (clockBase < 0) clockBase = if (abs(rt - ts) < abs(now - ts)) 1 else 0
        return if (clockBase == 1) now - (rt - ts) else ts
    }

    // ---------------------------------------------------------------- tracker thread

    private fun process(bmp: Bitmap, tNs: Long) {
        val cfg = settings.value
        if (!nanoTried) {
            nanoTried = true
            nano = NanoTracker(context).takeIf { it.available }
        }
        if (probe.active) probe.onFrame(bmp)
        frameIndex++
        updateFps(tNs)
        val thL = tanHalfLong()
        val ratio = minOf(bmp.width, bmp.height).toFloat() / maxOf(bmp.width, bmp.height)
        val portrait = bmp.height >= bmp.width
        val thX = if (portrait) thL * ratio else thL
        val thY = if (portrait) thL else thL * ratio
        val head = headingAt(tNs)

        handleRequests(cfg)
        while (true) {
            val r = results.poll() ?: break
            statsResults++
            try { onResult(r, cfg) } catch (t: Throwable) { AppLog.e(TAG, "Using detector results failed", t) }
        }
        if (chosen != null && (status == TrackStatus.TRACKING || status == TrackStatus.LOST)) {
            if (pendingNanoInit) initNano(bmp, head, thX, thY)
            nanoStep(bmp, tNs, head, thX, thY)
            updateMode(tNs)
        }
        if (!workerBusy) schedule(bmp, tNs, head, thX, thY, cfg)
        if (cfg.histogram && frameIndex % 10L == 0L) histogram.value = computeHistogram(bmp)
        if (cfg.showTrackerView && frameIndex % 5L == 0L) debugFrame.value = debugCopy(bmp)
        publish(tNs, bmp.width, bmp.height, head, thX, thY, cfg)
        logStats(tNs)
    }

    private fun handleRequests(cfg: AppSettings) {
        if (disableRequest) {
            disableRequest = false
            stopAll(TrackStatus.IDLE, null)
        }
        if (enableRequest) {
            enableRequest = false
            if (status == TrackStatus.IDLE) startSearch(cfg)
        }
        if (cameraChanged) {
            cameraChanged = false
            if (status != TrackStatus.IDLE) {
                resetSubject()
                startSearch(cfg)
            }
        }
    }

    private fun startSearch(cfg: AppSettings) {
        status = TrackStatus.SEARCHING
        note = if (cfg.subject == SubjectType.OBJECT) "Long-press the subject to track it" else "Looking for a ${cfg.subject.label.lowercase()}…"
    }

    private fun resetSubject() {
        tm.reset()
        chosen = null
        chosenLabel = ""
        nano?.stop()
        knownOthers.clear()
        bodyGallery.clear()
        faceGallery.clear()
        objGallery.clear()
        aimRel = null
        verifyPending = false
        contested = false
        lastBodyNs = 0L
        missSinceNs = 0L
        mismatches = 0
        mode = FollowMode.HOLD
        follow.reset()
        fx.reset()
        fy.reset()
    }

    private fun stopAll(next: TrackStatus, why: String?) {
        resetSubject()
        status = next
        note = why
        if (next == TrackStatus.IDLE) enabled = false
    }

    // ---- geometry: image box ↔ world angles

    private fun toWorld(b: NRect, head: FloatArray, thX: Float, thY: Float): WBox {
        val xl = atanDeg((2f * b.l - 1f) * thX)
        val xr = atanDeg((2f * b.r - 1f) * thX)
        val yt = -atanDeg((2f * b.t - 1f) * thY)
        val yb = -atanDeg((2f * b.b - 1f) * thY)
        return WBox(head[0] + (xl + xr) / 2f, head[1] + (yt + yb) / 2f, xr - xl, yt - yb)
    }

    private fun toImage(w: WBox, head: FloatArray, thX: Float, thY: Float): NRect {
        val l = (tanD(w.x - w.w / 2f - head[0]) / thX + 1f) / 2f
        val r = (tanD(w.x + w.w / 2f - head[0]) / thX + 1f) / 2f
        val t = (-tanD(w.y + w.h / 2f - head[1]) / thY + 1f) / 2f
        val b = (-tanD(w.y - w.h / 2f - head[1]) / thY + 1f) / 2f
        return NRect(l, t, r, b)
    }

    private fun tanD(deg: Float) = tan(Math.toRadians(deg.coerceIn(-85f, 85f).toDouble())).toFloat()

    private fun obsOf(d: Det, j: Job) = Obs(toWorld(d.box, j.head, j.thX, j.thY), d.box, d.score, d.label, j.tNs)

    private fun chosenImage(head: FloatArray, thX: Float, thY: Float): NRect? =
        tm.get(chosen)?.let { toImage(it.box(), head, thX, thY).clamp() }?.takeIf { it.w > 0.02f && it.h > 0.02f }

    private fun gallery() = when (kind) {
        Kind.PERSON -> bodyGallery
        Kind.FACE -> faceGallery
        else -> objGallery
    }

    // ---- NanoTrack: the chosen subject, every frame

    private fun initNano(bmp: Bitmap, head: FloatArray, thX: Float, thY: Float) {
        pendingNanoInit = false
        val b = chosenImage(head, thX, thY)
        if (b == null) nano?.stop() else nano?.init(bmp, b)
    }

    private fun nanoStep(bmp: Bitmap, tNs: Long, head: FloatArray, thX: Float, thY: Float) {
        val t = tm.get(chosen) ?: return
        val n = nano?.takeIf { it.isActive } ?: return
        val (nb, score) = n.update(bmp) ?: return
        // While someone overlaps the subject (or we're checking who it is), NanoTrack may be on the wrong person.
        // Objects don't swap places with look-alikes the way people do: a confident NanoTrack keeps them through an overlap.
        val solid = (kind == Kind.OBJECT || kind == Kind.PET) && score >= 0.55f
        if (score < 0.35f || ((tNs < contestUntilNs || verifyPending) && !solid)) return
        val o = Obs(toWorld(nb, head, thX, thY), nb, score, t.label, tNs)
        t.correct(o, TrackManager.trackerNoise(o.box), 0.03f) // NanoTrack moves the box; the detector sizes it
        lastNanoNs = tNs
        nanoBox = o.box
    }

    private fun updateMode(tNs: Long) {
        // NanoTrack follows a face well even when the face detector misses it (turned head, blur).
        val confirm = when {
            chosenLabel == "object" -> 2_000_000_000L
            // Objects: the detector often misses them for a moment (hand in front, odd angle); NanoTrack carries them.
            kind == Kind.OBJECT || kind == Kind.PET -> 4_000_000_000L
            kind == Kind.FACE -> 2_000_000_000L
            else -> 1_500_000_000L
        }
        // NanoTrack sightings only count while the detector (or a fingerprint check) keeps confirming them:
        // on its own it can slide onto the background. In a face close-up, a body right under the head also
        // confirms them (the face detector misses heads turned to the side).
        val confirmedNs = if (kind == Kind.FACE) max(lastDetNs, lastBodyNs) else lastDetNs
        val seen = if (!verifyPending && tNs - confirmedNs <= confirm) max(lastDetNs, lastNanoNs) else lastDetNs
        val m = follow.mode(tNs, seen)
        if (m != mode) {
            when (m) {
                FollowMode.FOLLOW -> AppLog.i(TAG, "Following #$chosen")
                FollowMode.COAST -> AppLog.i(TAG, "#$chosen out of sight: coasting at its last speed")
                FollowMode.HOLD -> {
                    holdSinceNs = tNs
                    follow.reset()
                    // Don't let the lost subject's box keep flying along its old speed.
                    tm.get(chosen)?.let {
                        it.kx.stopMoving()
                        it.ky.stopMoving()
                    }
                    AppLog.i(TAG, "Holding still, looking for #$chosen (${gallery().size} views in its gallery)")
                }
            }
            mode = m
        }
        status = if (m == FollowMode.HOLD) TrackStatus.LOST else TrackStatus.TRACKING
        note = if (m == FollowMode.HOLD) "Lost sight: holding still and looking" else null
        if (m == FollowMode.HOLD && chosenLabel == "object" && tNs - holdSinceNs > 8_000_000_000L) {
            stopAll(TrackStatus.SEARCHING, "Lost it. Long-press the subject again.")
        }
    }

    // ---- results from the worker

    private fun onResult(r: Result, cfg: AppSettings) {
        val j = r.job
        if (j.tap != null || j.palm != null) {
            select(r, cfg)
            return
        }
        rememberDisplay(r)
        if (status == TrackStatus.IDLE) return
        if (status == TrackStatus.SEARCHING) {
            search(r, cfg)
            return
        }
        val id = chosen ?: return
        var matched: Obs? = null
        val dets = detsFor(kind, r)
        if (dets != null) {
            val res = tm.step(dets.map { obsOf(it, j) }, j.tNs, protect = id)
            if (res.contested) {
                if (!contested) AppLog.i(TAG, "Someone overlaps #$id: keeping to its path until they part")
                contested = true
                contestUntilNs = j.tNs + 500_000_000L
            } else if (contested) {
                // They've parted: check once that we kept the right one.
                contested = false
                verifyPending = true
            }
            matched = res.matched[id]
            if (matched != null) lastMatchNs = j.tNs
            val gapLimit = if (kind == Kind.FACE) 1_500_000_000L else 700_000_000L
            // A head that NanoTrack kept following on its body while it was turned away needs no new check.
            val confirmedNs = if (kind == Kind.FACE) max(lastDetNs, lastBodyNs) else lastDetNs
            matched?.let { m ->
                if (verifyPending || lastDetNs == 0L || j.tNs - confirmedNs > gapLimit) {
                    // Back after a gap, an overlap or a failed check: make sure it's really them first.
                    if (!verifyPending) AppLog.d(TAG, "#$id seen again after %.1f s: checking it's them".format((j.tNs - lastDetNs).coerceAtLeast(0L) / 1e9f))
                    verifyPending = true
                } else {
                    lastDetNs = max(lastDetNs, j.tNs)
                    val nb = nanoBox
                    val dt = (lastNanoNs - m.tNs) / 1e9f
                    val t = tm.get(id)
                    if (nb != null && t != null && lastNanoNs > m.tNs) {
                        val ahead = WBox(m.box.x + t.kx.v * dt, m.box.y + t.ky.v * dt, m.box.w, m.box.h)
                        if (ahead.iou(nb) < 0.3f) pendingNanoInit = true // NanoTrack slid off: restart it on the detection
                    }
                    if (mode == FollowMode.FOLLOW && !res.contested) res.matched.keys.filter { it != id }.forEach { knownOthers += it }
                }
            }
        }
        // Only when no face was found at all (head turned away): a face seen elsewhere means NanoTrack is off it.
        if (kind == Kind.FACE && matched == null && r.faces?.isEmpty() == true && r.objects != null) {
            tm.get(id)?.let { t ->
                val people = r.objects.filter { it.label == "person" && it.score >= 0.5f }
                if (CloseUp.bodyOf(toImage(t.boxAt(j.tNs), j.head, j.thX, j.thY), people) != null) lastBodyNs = j.tNs
            }
        }
        if (dets != null) noteMisses(id, dets, matched, j)
        if (kind == Kind.PERSON) linkAim(r, matched)
        onPrints(r)
        if (cfg.subject == SubjectType.PERSON) closeUp(r, matched)
    }

    /**
     * One log line when the detector has missed the chosen subject for over a second while following: says whether
     * nothing was found at all, or something was found nearby that didn't count as them (and how far off it was).
     */
    private fun noteMisses(id: Int, dets: List<Det>, matched: Obs?, j: Job) {
        if (matched != null || mode != FollowMode.FOLLOW) {
            missSinceNs = 0L
            missLogged = false
            return
        }
        if (missSinceNs == 0L) missSinceNs = j.tNs
        if (missLogged || j.tNs - missSinceNs < 1_000_000_000L) return
        missLogged = true
        val tb = tm.get(id)?.boxAt(j.tNs) ?: return
        val near = dets.map { obsOf(it, j).box }.minByOrNull { tb.distance(it) }
        AppLog.d(
            TAG,
            "No $chosenLabel match for #$id for %.1f s: %d in view".format((j.tNs - missSinceNs) / 1e9f, dets.size) +
                (near?.let { ", nearest %.2f boxes away, overlap %.2f, size ×%.2f".format(tb.distance(it), tb.iou(it), it.h / tb.h) } ?: ""),
        )
    }

    private fun detsFor(k: Kind, r: Result): List<Det>? = when (k) {
        Kind.PERSON -> r.objects?.filter { it.label == "person" }
        Kind.FACE -> r.faces
        Kind.PET -> r.objects?.filter { it.label in PETS }
        // Only things of the same kind can be mixed up with a tracked object: a hand or the person holding it
        // passing in front isn't a rival (that used to stop NanoTrack and drop the object for a moment).
        Kind.OBJECT -> r.objects?.let { o -> if (chosenLabel == "object") o else o.filter { it.label == chosenLabel } }
    }

    private fun rememberDisplay(r: Result) {
        val d = r.objects ?: r.faces ?: return
        displayDets = d.filter { it.score >= 0.5f }
        displayDetsNs = r.job.tNs
    }

    /** Where to aim inside the body: the eyes of the face in its upper part, else the head from the pose. */
    private fun linkAim(r: Result, matched: Obs?) {
        val j = r.job
        val body = matched?.takeIf { it.tNs == j.tNs }?.img
        if (body != null && body.w > 0.02f && body.h > 0.02f) {
            val face = r.faces?.let { CloseUp.faceOf(body, it) }
            if (face != null) {
                val ex = face.box.cx
                val ey = face.box.t + 0.4f * face.box.h
                aimRel = floatArrayOf(((ex - body.l) / body.w).coerceIn(0f, 1f), ((ey - body.t) / body.h).coerceIn(0f, 1f))
                aimRelNs = j.tNs
                return
            }
        }
        val hp = r.head ?: return
        val pb = j.poseBox ?: return
        if (j.tNs - aimRelNs < 600_000_000L) return // a face link is fresher
        aimRel = floatArrayOf(((hp[0] - pb.l) / pb.w).coerceIn(0f, 1f), ((hp[1] - pb.t) / pb.h).coerceIn(0f, 1f))
        aimRelNs = j.tNs
    }

    // ---- fingerprints

    private fun onPrints(r: Result) {
        if (r.prints.isEmpty()) return
        val g = gallery()
        val cands = ArrayList<FollowLogic.Candidate>()
        for ((c, fp) in r.prints) {
            val s = g.best(fp)
            when (c.purpose) {
                Purpose.GALLERY -> if (c.id == chosen && (g.size < 2 || s >= keepMatch())) {
                    val before = g.size
                    if (g.add(fp) && g.size > before) {
                        AppLog.d(TAG, if (before == 0) "Gallery #${c.id}: first view" else "Gallery #${c.id}: ${g.size} views (this one matched %.2f)".format(s))
                    }
                }
                Purpose.CHECK -> if (c.id == chosen) check(s, r.job.tNs, g.size)
                Purpose.CANDIDATE -> cands += FollowLogic.Candidate(c.id, s)
            }
        }
        if (cands.isNotEmpty() && mode == FollowMode.HOLD) reacquire(cands, r.job.tNs)
    }

    /** Fingerprint score that means "still them". Faces use a general-purpose embedder, so they score lower. */
    private fun keepMatch() = if (kind == Kind.FACE) 0.30f else 0.45f

    /** Other subjects of the same kind seen in the latest round: the only ones the chosen ID could be mixed up with. */
    private fun othersInView() = tm.tracks.count { it.id != chosen && it.confirmed && it.missed == 0 }

    private fun check(s: Float, tNs: Long, gallerySize: Int) {
        // With nobody else around there's no one to confuse them with: a low score is the light or the angle.
        // Named objects (laptop, vase…) now only count others of the same kind, so "alone" holds for them too:
        // their look changes a lot as they turn (a laptop's screen), which failed the check with nothing to mix up.
        val alone = (kind != Kind.OBJECT || chosenLabel != "object") && othersInView() == 0
        val ok = gallerySize == 0 || s >= keepMatch() || alone
        if (gallerySize > 0 && s < keepMatch()) AppLog.d(TAG, "Check #$chosen: match %.2f%s".format(s, if (ok) ", low but nobody else around" else ""))
        if (verifyPending) {
            verifyPending = false
            if (ok) {
                lastDetNs = tNs
                mismatches = 0
                pendingNanoInit = true
                AppLog.i(TAG, "Checked: it's still #$chosen (match %.2f)".format(s))
            } else {
                AppLog.i(TAG, "That isn't #$chosen (match %.2f): holding and looking".format(s))
                loseIdentity()
            }
            return
        }
        if (ok) {
            mismatches = 0
            if (chosenLabel == "object") lastDetNs = tNs // tapped things: the fingerprint is the only confirmation
        } else if (++mismatches >= 2) {
            AppLog.i(TAG, "#$chosen stopped looking like the subject (match %.2f): holding and looking".format(s))
            loseIdentity()
        }
    }

    /** The chosen track is probably someone (or something) else now: hold, and let the gallery find them. */
    private fun loseIdentity() {
        lastDetNs = 0L
        lastNanoNs = 0L
        mismatches = 0
        verifyPending = true // a later motion match must pass a fingerprint check first
        nano?.stop()
    }

    private fun reacquire(cands: List<FollowLogic.Candidate>, tNs: Long) {
        val inView = tm.tracks.count { it.confirmed && it.missed == 0 && cands.none { c -> c.id == it.id } }
        val pick = follow.reacquire(cands, others = inView)
        if (pick == null) {
            if (tNs - lastLookLogNs > 2_000_000_000L) {
                lastLookLogNs = tNs
                AppLog.d(TAG, "Looking for #$chosen: " + cands.joinToString { "#%d %.2f".format(it.id, it.score) })
            }
            return
        }
        val t = tm.get(pick) ?: return
        val s = cands.first { it.id == pick }.score
        val next = cands.filter { it.id != pick }.maxOfOrNull { it.score } ?: 0f
        AppLog.i(
            TAG,
            "Found #$chosen again as #$pick after %.1f s (match %.2f, next best %.2f)".format((tNs - holdSinceNs) / 1e9f, s, next),
        )
        chosen = pick
        chosenLabel = t.label
        lastDetNs = tNs
        verifyPending = false
        mismatches = 0
        pendingNanoInit = true
        knownOthers.remove(pick)
    }

    // ---- close-ups: body ↔ face (person mode)

    private fun closeUp(r: Result, matched: Obs?) {
        val j = r.job
        val id = chosen ?: return
        val t = tm.get(id) ?: return
        if (kind == Kind.PERSON) {
            val faces = r.faces ?: return
            val body = matched?.takeIf { it.tNs == j.tNs && !verifyPending }?.img ?: return
            if (!CloseUp.isCloseUp(body, selfieCamera)) return
            val face = CloseUp.faceOf(body, faces) ?: return
            switchKind(Kind.FACE, face, j, "Close-up: following the face")
        } else if (kind == Kind.FACE) {
            val people = r.objects?.filter { it.label == "person" && it.score >= 0.5f } ?: return
            val tooFar = !selfieCamera && matched != null && matched.img.h < CloseUp.FAR_FACE
            // On the selfie camera the body is a poor thing to follow (it fills the frame): keep the head while
            // NanoTrack still follows it, and fall back to the body only once that's lost too (or after 5 s).
            val gone = j.tNs - lastDetNs
            val outOfSight = if (selfieCamera) gone > 2_000_000_000L && (mode != FollowMode.FOLLOW || gone > 5_000_000_000L)
            else gone > 1_200_000_000L
            if (!tooFar && !outOfSight) return
            val faceImg = matched?.img ?: toImage(t.box(), j.head, j.thX, j.thY)
            val body = CloseUp.bodyOf(faceImg, people) ?: return
            switchKind(Kind.PERSON, body, j, if (tooFar) "Further away: following the body" else "Face out of sight: following the body")
        }
    }

    private fun switchKind(k: Kind, d: Det, j: Job, why: String) {
        tm.reset()
        knownOthers.clear()
        val t = tm.create(obsOf(d, j))
        chosen = t.id
        chosenLabel = d.label
        kind = k
        lastDetNs = j.tNs
        lastBodyNs = 0L
        missSinceNs = 0L
        verifyPending = false
        mismatches = 0
        pendingNanoInit = true
        aimRel = null
        lastGalleryNs = 0L
        AppLog.i(TAG, "$why (#${t.id})")
    }

    // ---- starting

    private fun search(r: Result, cfg: AppSettings) {
        val j = r.job
        fun rank(d: Det): Float {
            val centre = 1f - hypot(d.box.cx - 0.5f, d.box.cy - 0.5f)
            return d.score + d.box.w * d.box.h * 2f + centre * 0.5f
        }
        when (cfg.subject) {
            SubjectType.OBJECT -> Unit
            SubjectType.FACE -> r.faces?.maxByOrNull { rank(it) }?.let { start(Kind.FACE, it, j) }
            SubjectType.PET -> r.objects?.filter { it.label in PETS && it.score >= 0.5f }?.maxByOrNull { rank(it) }?.let { start(Kind.PET, it, j) }
            SubjectType.PERSON -> {
                val best = r.objects?.filter { it.label == "person" && it.score >= 0.5f }?.maxByOrNull { rank(it) }
                // Start on the face in a close-up (always on the selfie camera, where the body may not even fit).
                if (best == null || CloseUp.isCloseUp(best.box, selfieCamera)) {
                    val faces = r.faces.orEmpty()
                    val face = if (best != null) CloseUp.faceOf(best.box, faces)
                    else faces.filter { it.box.h >= CloseUp.MIN_FACE }.maxByOrNull { it.box.w * it.box.h }
                    if (face != null) {
                        start(Kind.FACE, face, j)
                        return
                    }
                }
                if (best != null) start(Kind.PERSON, best, j)
            }
        }
    }

    private fun select(r: Result, cfg: AppSettings) {
        val j = r.job
        val p = j.tap ?: j.palm ?: return
        if (p.size == 4) { // a drawn box: that area is the subject, no detector needed
            start(Kind.OBJECT, Det(NRect(p[0], p[1], p[2], p[3]).clamp(), "object", 0.5f), j)
            if (status == TrackStatus.IDLE) startSearch(cfg)
            return
        }
        val dets = if (j.palm != null) r.objects.orEmpty().filter { it.label == "person" } else r.objects.orEmpty()
        val hit = dets.filter { it.box.contains(p[0], p[1]) && it.score >= 0.4f }.minByOrNull { it.box.w * it.box.h }
        when {
            hit != null -> start(kindFor(hit.label), hit, j)
            j.palm != null -> {
                val near = dets.minByOrNull { hypot(it.box.cx - p[0], it.box.cy - p[1]) }
                if (near != null && hypot(near.box.cx - p[0], near.box.cy - p[1]) < 0.3f) start(Kind.PERSON, near, j)
            }
            else -> {
                val side = 0.22f * minOf(j.w, j.h)
                start(Kind.OBJECT, Det(NRect.centered(p[0], p[1], side / j.w, side / j.h), "object", 0.5f), j)
            }
        }
        if (status == TrackStatus.IDLE) startSearch(cfg)
    }

    private fun kindFor(label: String) = when {
        label == "person" -> Kind.PERSON
        label == "face" -> Kind.FACE
        label in PETS -> Kind.PET
        else -> Kind.OBJECT
    }

    private fun start(k: Kind, d: Det, j: Job) {
        resetSubject()
        kind = k
        val t = tm.create(obsOf(d, j))
        chosen = t.id
        chosenLabel = d.label
        status = TrackStatus.TRACKING
        mode = FollowMode.FOLLOW
        lastDetNs = j.tNs
        lastNanoNs = 0L
        lastGalleryNs = 0L
        pendingNanoInit = true
        note = null
        enabled = true
        AppLog.i(TAG, "Tracking ${d.label} #${t.id} at (%.2f, %.2f) %.2fx%.2f".format(d.box.cx, d.box.cy, d.box.w, d.box.h))
    }

    // ---- what the worker should do next

    private fun schedule(bmp: Bitmap, tNs: Long, head: FloatArray, thX: Float, thY: Float, cfg: AppSettings) {
        val rates = ThermalPolicy.rates(thermalLevel())
        val tap = tapRequest
        val palm = palmRequest
        val searching = status == TrackStatus.SEARCHING
        val active = status == TrackStatus.TRACKING || status == TrackStatus.LOST
        val idle = status == TrackStatus.IDLE
        val detectGap = if (idle) 500_000_000L else rates.detectMs * 1_000_000L
        val dueDetect = tNs - lastJobNs >= detectGap && (searching || active || (idle && cfg.showDetections))
        val dueGestures = cfg.gestures && rates.gestureMs >= 0 && tNs - lastGestureNs >= rates.gestureMs * 1_000_000L

        var objects = tap != null || palm != null
        var faces = false
        if (dueDetect) when {
            searching -> {
                objects = objects || cfg.subject != SubjectType.FACE
                faces = cfg.subject == SubjectType.PERSON || cfg.subject == SubjectType.FACE
            }
            active -> when (kind) {
                Kind.PERSON -> { objects = true; faces = true }
                Kind.FACE -> {
                    faces = true
                    // Look for the body now and then (for when the face turns away or they step back).
                    val gap = if (tNs - lastDetNs > 500_000_000L) 300_000_000L else 1_000_000_000L
                    if (cfg.subject == SubjectType.PERSON && tNs - lastPersonsNs >= gap) {
                        objects = true
                        lastPersonsNs = tNs
                    }
                }
                Kind.PET, Kind.OBJECT -> objects = true
            }
            else -> objects = true
        }
        val crops = if (active) cropsFor(tNs, head, thX, thY, rates) else emptyList()
        val poseBox = if (active && kind == Kind.PERSON && mode == FollowMode.FOLLOW && canPose && rates.poseMs >= 0 &&
            tNs - lastPoseNs >= rates.poseMs * 1_000_000L && tNs - aimRelNs > 600_000_000L
        ) chosenImage(head, thX, thY)?.also { lastPoseNs = tNs } else null
        if (!objects && !faces && crops.isEmpty() && poseBox == null && !dueGestures) return

        if (tap != null) tapRequest = null
        if (palm != null) palmRequest = null
        if (objects || faces) lastJobNs = tNs
        if (dueGestures) lastGestureNs = tNs
        val wb = workBitmap?.takeIf { it.width == bmp.width && it.height == bmp.height }
            ?: Bitmap.createBitmap(bmp.width, bmp.height, Bitmap.Config.ARGB_8888).also { workBitmap = it }
        Canvas(wb).drawBitmap(bmp, 0f, 0f, null)
        val job = Job(
            tNs, head, thX, thY, bmp.width, bmp.height, objects, faces, crops, poseBox,
            dueGestures, tap, palm, kind == Kind.PERSON,
        )
        workerBusy = true
        worker.execute { runJob(job, wb) }
    }

    /** Fingerprint crops: views for the gallery, a check that the chosen one is still them, and candidates. */
    private fun cropsFor(tNs: Long, head: FloatArray, thX: Float, thY: Float, rates: ThermalPolicy.Rates): List<Crop> {
        val id = chosen ?: return emptyList()
        val out = ArrayList<Crop>()
        val img = chosenImage(head, thX, thY)
        val checkEvery = if (chosenLabel == "object") 700_000_000L else 1_500_000_000L
        if (img != null) {
            val clean = tm.get(id)?.let { t -> tm.tracks.none { it.id != id && it.confirmed && it.box().iou(t.box()) > 0.05f } } ?: false
            // A pending check only makes sense on a real, fresh sighting (not on where a lost subject used to be).
            val freshSighting = tNs - lastMatchNs < 500_000_000L
            when {
                (verifyPending && freshSighting) || (!verifyPending && mode != FollowMode.HOLD && gallery().size > 0 && tNs - lastCheckNs >= checkEvery) -> {
                    out += Crop(id, img, Purpose.CHECK)
                    lastCheckNs = tNs
                }
                mode == FollowMode.FOLLOW && clean && tNs >= contestUntilNs && tNs - lastGalleryNs >= rates.embedMs * 1_000_000L -> {
                    out += Crop(id, img, Purpose.GALLERY)
                    lastGalleryNs = tNs
                }
            }
        }
        if (mode == FollowMode.HOLD && tNs - lastCandNs >= max(rates.embedMs / 2, 400L) * 1_000_000L) {
            lastCandNs = tNs
            val last = tm.get(id)?.last?.box // where it was last seen: people often come back the way they left
            tm.tracks
                .filter { it.confirmed && it.missed == 0 && it.id !in knownOthers && (chosenLabel == "object" || it.label == chosenLabel) }
                .sortedBy { c -> last?.let { c.box().distance(it) } ?: 0f }
                .take(3)
                .forEach { c ->
                    val b = toImage(c.box(), head, thX, thY).clamp()
                    if (b.w > 0.02f && b.h > 0.02f) out += Crop(c.id, b, Purpose.CANDIDATE)
                }
        }
        return out
    }

    // ---------------------------------------------------------------- worker thread

    private fun runJob(j: Job, bmp: Bitmap) {
        try {
            val d = ensureDetectors()
            val image = BitmapImageBuilder(bmp).build()
            val objects = if (j.objects) d.objects(image, bmp) else null
            val faces = if (j.faces) d.faces(image) else null
            val prints = if (j.crops.isEmpty()) emptyList() else {
                val px = IntArray(bmp.width * bmp.height)
                bmp.getPixels(px, 0, bmp.width, 0, 0, bmp.width, bmp.height)
                j.crops.map { c -> c to fingerprint(d, image, px, bmp.width, bmp.height, c.box, j.bodyPrint && c.box.h > c.box.w * 0.8f) }
            }
            val head = j.poseBox?.let { poseHead(d, bmp, it) }
            if (j.gestures) gestureStep(image, j.tNs)
            if (j.tNs - lastTimingNs > 5_000_000_000L) {
                lastTimingNs = j.tNs
                workerTimings = d.timings()
                workerStatus = d.status
            }
            results.add(Result(j, objects, faces, prints, head))
        } catch (t: Throwable) {
            AppLog.e(TAG, "Worker step failed", t)
        } finally {
            workerBusy = false
        }
    }

    private fun ensureDetectors(): Detectors = detectors ?: Detectors(context).also {
        detectors = it
        canPose = it.canPose
        workerStatus = it.status
    }

    private fun fingerprint(d: Detectors, image: MPImage, px: IntArray, w: Int, h: Int, b: NRect, body: Boolean): Fingerprint {
        val emb = d.embed(image, b)
        val hist = if (body) {
            // Clothes: the top and bottom half separately, leaving out the edges (background).
            val x0 = ((b.l + 0.2f * b.w) * w).toInt()
            val x1 = ((b.r - 0.2f * b.w) * w).toInt()
            Appearance.join(
                Appearance.histogram(px, w, x0, ((b.t + 0.12f * b.h) * h).toInt(), x1, ((b.t + 0.5f * b.h) * h).toInt()),
                Appearance.histogram(px, w, x0, ((b.t + 0.5f * b.h) * h).toInt(), x1, ((b.t + 0.9f * b.h) * h).toInt()),
            )
        } else {
            Appearance.histogram(
                px, w,
                ((b.l + 0.1f * b.w) * w).toInt(), ((b.t + 0.1f * b.h) * h).toInt(),
                ((b.r - 0.1f * b.w) * w).toInt(), ((b.b - 0.1f * b.h) * h).toInt(),
            )
        }
        return Fingerprint(emb, hist)
    }

    /** Head position (normalised, whole frame) from the pose model run on a crop around the body. */
    private fun poseHead(d: Detectors, bmp: Bitmap, pb: NRect): FloatArray? {
        val m = 0.1f
        val l = ((pb.l - m * pb.w).coerceIn(0f, 1f) * bmp.width).toInt()
        val t = ((pb.t - m * pb.h).coerceIn(0f, 1f) * bmp.height).toInt()
        val r = ((pb.r + m * pb.w).coerceIn(0f, 1f) * bmp.width).toInt()
        val b = ((pb.b + m * pb.h).coerceIn(0f, 1f) * bmp.height).toInt()
        if (r - l < 24 || b - t < 24) return null
        val crop = Bitmap.createBitmap(bmp, l, t, r - l, b - t)
        val hp = d.head(BitmapImageBuilder(crop).build()) ?: return null
        return floatArrayOf((l + hp[0] * (r - l)) / bmp.width, (t + hp[1] * (b - t)) / bmp.height)
    }

    private fun gestureStep(image: MPImage, tNs: Long) {
        val ge = gestureEngine ?: GestureEngine(context).also { gestureEngine = it }
        val hands = try { ge.recognize(image) } catch (t: Throwable) { emptyList() }
        val top = hands.maxByOrNull { it.score }
        val name = if (top != null && top.score > 0.6f) top.gesture else "None"
        gestureHistory.addLast(name)
        while (gestureHistory.size > 4) gestureHistory.removeFirst()
        if (tNs < gestureCooldownUntil || name == "None" || top == null) return
        if (gestureHistory.count { it == name } >= 3) {
            val ev = when (name) {
                "Open_Palm" -> GestureEvent.Palm(top.x, top.y)
                "Victory" -> GestureEvent.Victory
                else -> null
            } ?: return
            gestureCooldownUntil = tNs + 2_500_000_000L
            gestureHistory.clear()
            AppLog.i(TAG, "Gesture: $name")
            gestures.tryEmit(ev)
        }
    }

    // ---------------------------------------------------------------- output (tracker thread)

    private fun publish(tNs: Long, w: Int, h: Int, head: FloatArray, thX: Float, thY: Float, cfg: AppSettings) {
        val t = tm.get(chosen)
        var box: NRect? = null
        var ax = 0.5f
        var ay = 0.5f
        var vx = 0f
        var vy = 0f
        var conf = 0f
        val active = status == TrackStatus.TRACKING || status == TrackStatus.LOST
        if (t != null && active) {
            t.predictTo(tNs)
            val b = toImage(t.box(), head, thX, thY)
            val c = b.clamp()
            box = c
            val rel = aimRel?.takeIf { kind == Kind.PERSON && tNs - aimRelNs < 1_000_000_000L }
            val rawX = when {
                rel != null -> b.l + rel[0] * b.w
                kind == Kind.PERSON -> CloseUp.personAimX(c)
                else -> b.cx
            }
            val rawY = when {
                rel != null -> b.t + rel[1] * b.h
                kind == Kind.PERSON -> b.t + 0.22f * b.h
                kind == Kind.FACE -> b.t + 0.4f * b.h // the eyes
                else -> b.cy
            }
            ax = fx.filter(rawX, tNs)
            ay = fy.filter(rawY, tNs)
            vx = t.kx.v
            vy = t.ky.v
            conf = t.last.score
        }
        val shown = when {
            !cfg.showDetections -> emptyList()
            t != null && active -> tm.tracks.filter { it.id != t.id && it.confirmed && it.missed <= 1 }
                .map { Det(toImage(it.box(), head, thX, thY).clamp(), it.label, it.last.score) }
            tNs - displayDetsNs < 1_000_000_000L -> displayDets
            else -> emptyList()
        }
        modelStatus.value = "$workerStatus · ${if (nano == null) "NanoTrack unavailable" else "NanoTrack ready"}"
        _state.value = TargetState(
            status = status,
            box = box,
            aimX = ax,
            aimY = ay,
            confidence = conf,
            label = if (t != null && active) chosenLabel else "",
            frameNanos = tNs,
            frameW = w,
            frameH = h,
            fps = fps,
            detections = shown,
            note = note,
            follow = if (t != null && active) mode else FollowMode.HOLD,
            vx = vx,
            vy = vy,
            id = if (t != null && active) t.id else 0,
        )
    }

    /** One line every 5 s while tracking is on, so a shared log shows how the tracker behaved. */
    private fun logStats(tNs: Long) {
        statsFrames++
        if (!enabled && status == TrackStatus.IDLE) {
            lastStatsNs = tNs
            statsFrames = 0
            statsResults = 0
            return
        }
        if (lastStatsNs == 0L) lastStatsNs = tNs
        val span = tNs - lastStatsNs
        if (span < 5_000_000_000L) return
        val nanoMs = nano?.takeAvgMs()?.takeIf { it >= 0 }?.let { ", nano %.0f ms".format(it) } ?: ""
        val t = tm.get(chosen)
        val s = _state.value
        val what = if (t != null) "$mode ${chosenLabel.ifEmpty { "subject" }} #${t.id}" else status.toString()
        val others = tm.tracks.count { it.id != chosen && it.confirmed }
        AppLog.i(
            TAG,
            "%s, %.1f fps, worker %.1f/s: %s%s, %d other%s, gallery %d, heat %d%s".format(
                what, statsFrames * 1e9f / span, statsResults * 1e9f / span, workerTimings.ifEmpty { "starting" }, nanoMs,
                others, if (others == 1) "" else "s", gallery().size, thermalLevel(),
                if (s.box != null) ", box (%.2f, %.2f) %.2fx%.2f, moving %+.0f/%+.0f °/s".format(s.box.cx, s.box.cy, s.box.w, s.box.h, s.vx, s.vy) else "",
            ),
        )
        lastStatsNs = tNs
        statsFrames = 0
        statsResults = 0
    }

    private fun updateFps(tNs: Long) {
        if (fpsWindowStart == 0L) fpsWindowStart = tNs
        fpsFrames++
        val span = tNs - fpsWindowStart
        if (span >= 1_000_000_000L) {
            fps = fpsFrames * 1e9f / span
            fpsFrames = 0
            fpsWindowStart = tNs
        }
    }

    private fun computeHistogram(bmp: Bitmap): IntArray {
        val w = bmp.width
        val h = bmp.height
        val px = IntArray(w * h)
        bmp.getPixels(px, 0, w, 0, 0, w, h)
        val bins = IntArray(64)
        var i = 0
        while (i < px.size) {
            val c = px[i]
            val y = (Color.red(c) * 299 + Color.green(c) * 587 + Color.blue(c) * 114) / 1000
            bins[(y shr 2).coerceIn(0, 63)]++
            i += 4
        }
        return bins
    }

    private fun debugCopy(bmp: Bitmap): Bitmap {
        val scale = 320f / maxOf(bmp.width, bmp.height)
        return Bitmap.createScaledBitmap(bmp, (bmp.width * scale).toInt().coerceAtLeast(1), (bmp.height * scale).toInt().coerceAtLeast(1), true)
    }

    fun release() {
        worker.execute {
            detectors?.close()
            gestureEngine?.close()
        }
        worker.shutdown()
        exec.shutdown()
    }

    companion object {
        private const val TAG = "Tracker"
        val PETS = setOf("cat", "dog", "bird", "horse", "sheep", "cow")
    }
}
