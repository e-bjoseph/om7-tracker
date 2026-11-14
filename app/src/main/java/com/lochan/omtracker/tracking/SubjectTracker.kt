package com.lochan.omtracker.tracking

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Color
import android.os.SystemClock
import com.google.mediapipe.framework.image.BitmapImageBuilder
import com.google.mediapipe.framework.image.MPImage
import com.lochan.omtracker.camera.FrameProcessor
import com.lochan.omtracker.core.AppLog
import com.lochan.omtracker.core.AppSettings
import com.lochan.omtracker.core.SettingsStore
import com.lochan.omtracker.core.SubjectType
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import java.nio.ByteBuffer
import java.util.concurrent.Executors
import kotlin.math.abs
import kotlin.math.hypot

/**
 * Finds and follows the subject on small upright frames from [FrameProcessor].
 * A detector runs every few frames (and whenever confidence drops); NanoTrack follows the box on every frame.
 */
class SubjectTracker(private val context: Context, private val settings: SettingsStore) : FrameProcessor.AnalysisSink {
    private val exec = Executors.newSingleThreadExecutor { r -> Thread(r, "tracker").apply { priority = Thread.NORM_PRIORITY + 1 } }
    @Volatile private var busy = false
    private var bitmap: Bitmap? = null

    private val _state = MutableStateFlow(TargetState())
    val state: StateFlow<TargetState> = _state
    val gestures = MutableSharedFlow<GestureEvent>(extraBufferCapacity = 8)
    val debugFrame = MutableStateFlow<Bitmap?>(null)
    val histogram = MutableStateFlow<IntArray?>(null)
    val modelStatus = MutableStateFlow("Loading models…")
    /** Whole-picture motion, used by the automatic direction check. */
    val probe = MotionProbe()

    @Volatile var enabled = false
        private set

    /** Set by the app. The selfie camera starts face-first; a camera switch means the old box is meaningless. */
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

    private var detectors: Detectors? = null
    private var nano: NanoTracker? = null
    private var nanoTried = false
    private var gestureEngine: GestureEngine? = null
    private var detectFailures = 0
    private var lastStatsNs = 0L
    private var statsFrames = 0

    private var status = TrackStatus.IDLE
    private var box: NRect? = null
    private var label = ""
    private var conf = 0f
    private var lastSeenNs = 0L
    /** Last time the detector confirmed the tracked person/face/pet (NanoTrack alone can drift onto background). */
    private var lastMatchNs = 0L
    private var lostSinceNs = 0L
    private var note: String? = null
    private var lastDets: List<Det> = emptyList()
    private var lastDetsNs = 0L

    private var frameIndex = 0L
    private var fpsWindowStart = 0L
    private var fpsFrames = 0
    private var fps = 0f
    private val fx = OneEuro(1.2f, 0.8f)
    private val fy = OneEuro(1.2f, 0.8f)
    private val gestureHistory = ArrayDeque<String>()
    private var gestureCooldownUntil = 0L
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

    // ---------------------------------------------------------------- processing (tracker thread)

    private fun ensureModels(cfg: AppSettings) {
        if (detectors == null) detectors = Detectors(context)
        if (!nanoTried) {
            nanoTried = true
            nano = NanoTracker(context).takeIf { it.available }
        }
        if (cfg.gestures && gestureEngine == null) gestureEngine = GestureEngine(context)
        modelStatus.value = listOfNotNull(
            detectors?.status,
            if (nano == null) "NanoTrack unavailable (detector-only tracking)" else "NanoTrack ready",
            gestureEngine?.status,
        ).joinToString(" · ")
    }

    private fun process(bmp: Bitmap, tNs: Long) {
        val cfg = settings.value
        ensureModels(cfg)
        if (probe.active) probe.onFrame(bmp)
        frameIndex++
        updateFps(tNs)
        val image = BitmapImageBuilder(bmp).build()
        var dets: List<Det>? = null
        val detect: () -> List<Det> = {
            dets ?: runDetector(image, cfg.subject, label).also { d ->
                dets = d
                lastDets = d
                lastDetsNs = tNs
            }
        }

        if (disableRequest) {
            disableRequest = false
            stopTracking(TrackStatus.IDLE, null)
        }
        if (enableRequest) {
            enableRequest = false
            if (status == TrackStatus.IDLE) {
                status = TrackStatus.SEARCHING
                note = if (cfg.subject == SubjectType.OBJECT) "Long-press the subject to track it" else "Looking for a ${cfg.subject.label.lowercase()}…"
            }
        }
        if (cameraChanged) {
            cameraChanged = false
            if (status == TrackStatus.TRACKING || status == TrackStatus.LOST) {
                nano?.stop()
                status = TrackStatus.SEARCHING
                box = null
                label = ""
                note = "Looking for a ${cfg.subject.label.lowercase()}…"
            }
        }
        tapRequest?.let { p ->
            tapRequest = null
            selectAt(bmp, runDetector(image, SubjectType.OBJECT, ""), p[0], p[1], tNs, allowAnyBox = true)
        }
        palmRequest?.let { p ->
            palmRequest = null
            selectAt(bmp, runDetector(image, SubjectType.PERSON, "person"), p[0], p[1], tNs, allowAnyBox = false)
        }

        if (cfg.gestures && frameIndex % 6L == 0L) handleGestures(image, tNs)

        when (status) {
            TrackStatus.TRACKING -> trackStep(bmp, image, tNs, detect, cfg)
            TrackStatus.LOST -> lostStep(bmp, tNs, detect(), cfg)
            TrackStatus.SEARCHING -> searchStep(bmp, image, tNs, detect(), cfg)
            TrackStatus.IDLE -> if (cfg.showDetections && frameIndex % 8L == 0L) detect()
        }

        if (cfg.histogram && frameIndex % 10L == 0L) histogram.value = computeHistogram(bmp)
        if (cfg.showTrackerView && frameIndex % 5L == 0L) debugFrame.value = debugCopy(bmp)
        publish(tNs, bmp.width, bmp.height, cfg)
        logStats(tNs)
    }

    private fun runDetector(image: MPImage, subject: SubjectType, currentLabel: String): List<Det> {
        val d = detectors ?: return emptyList()
        return try {
            when {
                subject == SubjectType.FACE || currentLabel == "face" -> d.faces(image)
                subject == SubjectType.PERSON -> d.objects(image).filter { it.label == "person" }
                subject == SubjectType.PET -> d.objects(image).filter { it.label in PETS }
                else -> d.objects(image)
            }
        } catch (t: Throwable) {
            // Detectors already catch and summarise model errors; this is only for anything unexpected.
            if (detectFailures++ % 100 == 0) AppLog.w(TAG, "Detection step failed ($detectFailures)", t)
            emptyList()
        }
    }

    /** One line every 5 s while tracking is on, so a shared log shows how the tracker behaved. */
    private fun logStats(tNs: Long) {
        statsFrames++
        if (!enabled && status == TrackStatus.IDLE) { lastStatsNs = tNs; statsFrames = 0; return }
        if (lastStatsNs == 0L) lastStatsNs = tNs
        val span = tNs - lastStatsNs
        if (span < 5_000_000_000L) return
        val nanoMs = nano?.takeAvgMs()?.takeIf { it >= 0 }?.let { ", nano %.0f ms".format(it) } ?: ""
        val b = box
        AppLog.i(
            TAG,
            "%s%s, %.1f fps, %s%s%s".format(
                status, if (label.isNotEmpty()) " $label" else "", statsFrames * 1e9f / span,
                detectors?.timings() ?: "no detectors", nanoMs,
                if (b != null) ", box (%.2f, %.2f) %.2fx%.2f conf %.2f".format(b.cx, b.cy, b.w, b.h, conf) else "",
            ),
        )
        lastStatsNs = tNs
        statsFrames = 0
    }

    private fun trackStep(bmp: Bitmap, image: MPImage, tNs: Long, detect: () -> List<Det>, cfg: AppSettings) {
        val nt = nano?.takeIf { it.isActive }
        var b: NRect? = null
        var c = 0f
        if (nt != null) {
            nt.update(bmp)?.let { (nb, score) -> b = nb; c = score }
        }
        // The face detector is cheap, so a followed face gets re-checked twice as often.
        val detectEvery = if (nt == null) 1L else if (label == "face") 2L else 4L
        if (frameIndex % detectEvery == 0L || c < 0.4f || b == null) {
            val match = associate(detect(), b ?: box, relaxed = false)
            if (match != null) {
                val cur = b
                if (cur == null || c < 0.45f || match.box.iou(cur) < 0.45f) {
                    nano?.init(bmp, match.box)
                    b = match.box
                    c = maxOf(c, match.score)
                } else {
                    b = blend(cur, match.box, 0.3f)
                }
                lastSeenNs = tNs
                lastMatchNs = tNs
            }
            if (cfg.subject == SubjectType.PERSON && closeUpSwitch(bmp, image, tNs, match, b ?: box)) return
        }
        // Only for things the current detector can actually re-find (a tapped cup in Person mode can't be).
        val redetectable = when {
            label == "face" -> true
            cfg.subject == SubjectType.PERSON -> label == "person"
            cfg.subject == SubjectType.PET -> label in PETS
            cfg.subject == SubjectType.OBJECT -> label != "object"
            else -> false
        }
        if (redetectable && tNs - lastMatchNs > 3_000_000_000L) {
            status = TrackStatus.LOST
            lostSinceNs = tNs
            note = "Subject lost — looking for it"
            AppLog.d(TAG, "No $label detection for 3 s, treating it as lost (the box may have drifted)")
            return
        }
        val nb = b
        if (nb != null && c >= 0.3f) {
            box = nb
            conf = c
            lastSeenNs = tNs
            note = null
        } else if (tNs - lastSeenNs > 600_000_000L) {
            status = TrackStatus.LOST
            lostSinceNs = tNs
            note = "Subject lost — looking for it"
            AppLog.d(TAG, "Lost the subject")
        }
    }

    /**
     * Person mode: hands over between body and face. A person in close-up gets their face followed (their body
     * box fills the frame and stops moving when they move). A followed face that turned away, or on the back
     * camera got small because they walked off, hands back to the body. Returns true if it switched.
     */
    private fun closeUpSwitch(bmp: Bitmap, image: MPImage, tNs: Long, match: Det?, cur: NRect?): Boolean {
        val ref = cur ?: return false
        if (label == "person") {
            if (!CloseUp.isCloseUp(ref, selfieCamera)) return false
            val face = CloseUp.faceOf(ref, runDetector(image, SubjectType.FACE, "face")) ?: return false
            handOver(bmp, face, tNs, "Close-up: following the face")
            return true
        }
        if (label != "face") return false
        val tooFar = match != null && !selfieCamera && match.box.h < CloseUp.FAR_FACE
        val outOfSight = match == null && tNs - lastMatchNs > 800_000_000L
        if (!tooFar && !outOfSight) return false
        val body = CloseUp.bodyOf(match?.box ?: ref, runDetector(image, SubjectType.PERSON, "person")) ?: return false
        handOver(bmp, body, tNs, if (tooFar) "Further away: following the body" else "Face out of sight: following the body")
        return true
    }

    private fun handOver(bmp: Bitmap, d: Det, tNs: Long, why: String) {
        AppLog.i(TAG, "$why at (%.2f, %.2f) %.2fx%.2f".format(d.box.cx, d.box.cy, d.box.w, d.box.h))
        box = d.box
        label = d.label
        conf = d.score
        lastSeenNs = tNs
        lastMatchNs = tNs
        note = null
        nano?.init(bmp, d.box)
    }

    private fun lostStep(bmp: Bitmap, tNs: Long, dets: List<Det>, cfg: AppSettings) {
        val match = associate(dets, box, relaxed = true)
        if (match != null) {
            startTracking(bmp, match.box, if (label.isEmpty()) match.label else label, match.score, tNs)
            return
        }
        if (tNs - lostSinceNs > 4_000_000_000L) {
            if (cfg.subject == SubjectType.OBJECT || label == "object") {
                stopTracking(TrackStatus.SEARCHING, "Lost it. Long-press the subject again.")
            } else {
                status = TrackStatus.SEARCHING
                box = null
                label = ""
                note = "Looking for a ${cfg.subject.label.lowercase()}…"
            }
        }
    }

    private fun searchStep(bmp: Bitmap, image: MPImage, tNs: Long, dets: List<Det>, cfg: AppSettings) {
        if (cfg.subject == SubjectType.OBJECT) return
        val best = dets.maxByOrNull { d ->
            val centre = 1f - hypot(d.box.cx - 0.5f, d.box.cy - 0.5f)
            d.score + d.box.w * d.box.h * 2f + centre * 0.5f
        }
        // Person mode: start on the face in a close-up (always on the selfie camera, where the body may not even fit).
        if (cfg.subject == SubjectType.PERSON && (best == null || CloseUp.isCloseUp(best.box, selfieCamera))) {
            val faces = runDetector(image, SubjectType.FACE, "face")
            val face = if (best != null) CloseUp.faceOf(best.box, faces)
            else faces.filter { it.box.h >= CloseUp.MIN_FACE }.maxByOrNull { it.box.w * it.box.h }
            if (face != null) {
                startTracking(bmp, face.box, face.label, face.score, tNs)
                return
            }
        }
        if (best != null) startTracking(bmp, best.box, best.label, best.score, tNs)
    }

    private fun selectAt(bmp: Bitmap, dets: List<Det>, x: Float, y: Float, tNs: Long, allowAnyBox: Boolean) {
        val hit = dets.filter { it.box.contains(x, y) }.minByOrNull { it.box.w * it.box.h }
        when {
            hit != null -> startTracking(bmp, hit.box, hit.label, hit.score, tNs)
            allowAnyBox -> {
                val side = 0.22f * minOf(bmp.width, bmp.height)
                val bw = side / bmp.width
                val bh = side / bmp.height
                startTracking(bmp, NRect.centered(x, y, bw, bh), "object", 0.5f, tNs)
            }
            else -> {
                val near = dets.minByOrNull { hypot(it.box.cx - x, it.box.cy - y) }
                if (near != null && hypot(near.box.cx - x, near.box.cy - y) < 0.3f) startTracking(bmp, near.box, near.label, near.score, tNs)
            }
        }
    }

    private fun startTracking(bmp: Bitmap, b: NRect, lbl: String, score: Float, tNs: Long) {
        box = b
        label = lbl
        conf = score
        status = TrackStatus.TRACKING
        lastSeenNs = tNs
        lastMatchNs = tNs
        note = null
        enabled = true
        fx.reset()
        fy.reset()
        nano?.init(bmp, b)
        AppLog.i(TAG, "Tracking $lbl at (%.2f, %.2f)".format(b.cx, b.cy))
    }

    private fun stopTracking(next: TrackStatus, why: String?) {
        status = next
        box = null
        label = ""
        conf = 0f
        note = why
        nano?.stop()
        if (next == TrackStatus.IDLE) enabled = false
    }

    private fun associate(dets: List<Det>, ref: NRect?, relaxed: Boolean): Det? {
        if (ref == null) return null
        var best: Det? = null
        var bestScore = 0f
        val maxDist = if (relaxed) 0.35f else 0.18f
        for (d in dets) {
            if (label.isNotEmpty() && label != "object" && d.label != label) continue
            val ratio = (d.box.h / ref.h.coerceAtLeast(1e-3f)).let { if (it < 1f) 1f / it else it }
            if (ratio > (if (relaxed) 3f else 2f)) continue
            val iou = d.box.iou(ref)
            val dist = hypot(d.box.cx - ref.cx, d.box.cy - ref.cy)
            if (iou < 0.1f && dist > maxDist) continue
            val s = iou * 2f + (1f - dist / maxDist).coerceAtLeast(0f) + d.score * 0.3f
            if (s > bestScore) { bestScore = s; best = d }
        }
        return best
    }

    private fun blend(a: NRect, b: NRect, k: Float) =
        NRect(a.l + (b.l - a.l) * k, a.t + (b.t - a.t) * k, a.r + (b.r - a.r) * k, a.b + (b.b - a.b) * k)

    private fun handleGestures(image: MPImage, tNs: Long) {
        val ge = gestureEngine ?: return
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

    private fun publish(tNs: Long, w: Int, h: Int, cfg: AppSettings) {
        val b = box
        var ax = 0.5f
        var ay = 0.5f
        if (b != null) {
            val rawX = if (label == "person") CloseUp.personAimX(b) else b.cx
            val rawY = if (label == "person") b.t + 0.22f * b.h else b.cy
            ax = fx.filter(rawX, tNs)
            ay = fy.filter(rawY, tNs)
        }
        val showDets = cfg.showDetections && tNs - lastDetsNs < 1_000_000_000L
        _state.value = TargetState(
            status = status,
            box = b,
            aimX = ax,
            aimY = ay,
            confidence = conf,
            label = label,
            frameNanos = tNs,
            frameW = w,
            frameH = h,
            fps = fps,
            detections = if (showDets) lastDets else emptyList(),
            note = note,
        )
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
        exec.execute {
            detectors?.close()
            gestureEngine?.close()
        }
        exec.shutdown()
    }

    companion object {
        private const val TAG = "Tracker"
        val PETS = setOf("cat", "dog", "bird", "horse", "sheep", "cow")
    }
}
