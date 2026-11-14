package com.lochan.omtracker.tracking

import android.content.Context
import android.graphics.RectF
import android.os.SystemClock
import com.google.mediapipe.framework.image.MPImage
import com.google.mediapipe.tasks.core.BaseOptions
import com.google.mediapipe.tasks.core.Delegate
import com.google.mediapipe.tasks.vision.core.ImageProcessingOptions
import com.google.mediapipe.tasks.vision.core.RunningMode
import com.google.mediapipe.tasks.vision.facedetector.FaceDetector
import com.google.mediapipe.tasks.vision.gesturerecognizer.GestureRecognizer
import com.google.mediapipe.tasks.vision.imageembedder.ImageEmbedder
import com.google.mediapipe.tasks.vision.objectdetector.ObjectDetector
import com.google.mediapipe.tasks.vision.poselandmarker.PoseLandmarker
import com.lochan.omtracker.core.AppLog

/*
 * MediaPipe models run on the CPU (XNNPACK) by default. The int8 EfficientDet model can't run on MediaPipe's GPU
 * delegate (every frame fails with "ToTensorConverter: input data size does not match"), so the optional GPU
 * mode uses the float16 version of the same detector.
 */
private fun base(path: String, gpu: Boolean = false): BaseOptions =
    BaseOptions.builder().setModelAssetPath(path).setDelegate(if (gpu) Delegate.GPU else Delegate.CPU).build()

private fun hasModel(context: Context, name: String) = context.assets.list("models")?.contains(name) == true

/**
 * One MediaPipe model with self-healing: failures are logged once (then summarised every 10 s), five failures
 * in a row reload the model, and if it still fails it's switched off with a clear status message.
 */
private class Slot<T : Any>(private val what: String, private val make: () -> T, private val close: (T) -> Unit) {
    var engine: T? = null
        private set
    var problem: String? = null
        private set
    private var streak = 0
    private var total = 0
    private var reloaded = false
    private var lastLogMs = 0L
    private var timeNs = 0L
    private var runs = 0

    fun load(): Slot<T> {
        engine = try { make() } catch (t: Throwable) {
            AppLog.e("Detect", "Could not load $what", t)
            problem = "$what didn't load"
            null
        }
        return this
    }

    fun <R> run(empty: R, block: (T) -> R): R {
        val e = engine ?: return empty
        val t0 = System.nanoTime()
        return try {
            block(e).also {
                streak = 0
                timeNs += System.nanoTime() - t0
                runs++
            }
        } catch (t: Throwable) {
            streak++
            total++
            val now = SystemClock.elapsedRealtime()
            if (total == 1) AppLog.w("Detect", "$what failed", t)
            else if (now - lastLogMs > 10_000) AppLog.w("Detect", "$what failed $total times so far: ${t.message?.take(160)}")
            if (total == 1 || now - lastLogMs > 10_000) lastLogMs = now
            if (streak >= 5) {
                try { close(e) } catch (_: Throwable) {}
                engine = null
                if (!reloaded) {
                    reloaded = true
                    streak = 0
                    AppLog.w("Detect", "Reloading $what after repeated failures")
                    load()
                } else {
                    problem = "$what keeps failing — tap-to-track still works"
                    AppLog.e("Detect", "Switched off $what: ${t.message?.take(160)}")
                }
            }
            empty
        }
    }

    /** Average run time in ms since the last call, or -1 if it didn't run. */
    fun takeAvgMs(): Float {
        val r = if (runs == 0) -1f else timeNs / 1e6f / runs
        timeNs = 0L
        runs = 0
        return r
    }

    fun shutdown() {
        engine?.let { try { close(it) } catch (_: Throwable) {} }
        engine = null
    }
}

/**
 * MediaPipe models used by the tracker: objects (people, pets, things), faces (short range for the selfie camera,
 * full range for the back camera), an image embedder for fingerprints, and a pose model for where the head is.
 * Created and used only on the tracker's worker thread.
 */
class Detectors(private val context: Context, wantGpu: Boolean) {
    /** True if the object detector runs on the GPU (float16 model). */
    var gpu = false
        private set

    private var objects: Slot<ObjectDetector>? = makeObjects(wantGpu)

    private val facesNear: Slot<FaceDetector>? = makeFaces(FACE_MODEL, "Face detector")
    private val facesFar: Slot<FaceDetector>? = makeFaces(FACE_FAR_MODEL, "Face detector (far)")

    private val embedder: Slot<ImageEmbedder>? = if (!hasModel(context, EMBED_MODEL)) null else Slot(
        "Image embedder",
        {
            ImageEmbedder.createFromOptions(
                context,
                ImageEmbedder.ImageEmbedderOptions.builder()
                    .setBaseOptions(base("models/$EMBED_MODEL"))
                    .setRunningMode(RunningMode.IMAGE)
                    .build(),
            )
        },
        { it.close() },
    ).load()

    private val pose: Slot<PoseLandmarker>? = if (!hasModel(context, POSE_MODEL)) null else Slot(
        "Pose",
        {
            PoseLandmarker.createFromOptions(
                context,
                PoseLandmarker.PoseLandmarkerOptions.builder()
                    .setBaseOptions(base("models/$POSE_MODEL"))
                    .setRunningMode(RunningMode.IMAGE)
                    .setNumPoses(1)
                    .build(),
            )
        },
        { it.close() },
    ).load()

    init {
        AppLog.i("Detect", status)
    }

    private fun makeObjects(useGpu: Boolean): Slot<ObjectDetector>? {
        fun slot(model: String, onGpu: Boolean) = Slot(
            if (onGpu) "Object detector (GPU)" else "Object detector",
            {
                ObjectDetector.createFromOptions(
                    context,
                    ObjectDetector.ObjectDetectorOptions.builder()
                        .setBaseOptions(base("models/$model", onGpu))
                        .setRunningMode(RunningMode.IMAGE)
                        .setMaxResults(10)
                        .setScoreThreshold(0.25f)
                        .build(),
                )
            },
            { it.close() },
        ).load()
        if (useGpu && hasModel(context, OBJECT_MODEL_GPU)) {
            val s = slot(OBJECT_MODEL_GPU, true)
            if (s.engine != null) {
                gpu = true
                return s
            }
            AppLog.w("Detect", "The GPU detector didn't load; using the CPU one")
        }
        gpu = false
        return if (hasModel(context, OBJECT_MODEL)) slot(OBJECT_MODEL, false) else null
    }

    private fun makeFaces(model: String, what: String): Slot<FaceDetector>? = if (!hasModel(context, model)) null else Slot(
        what,
        {
            FaceDetector.createFromOptions(
                context,
                FaceDetector.FaceDetectorOptions.builder()
                    .setBaseOptions(base("models/$model"))
                    .setRunningMode(RunningMode.IMAGE)
                    .setMinDetectionConfidence(0.5f)
                    .build(),
            )
        },
        { it.close() },
    ).load()

    val status: String
        get() {
            val parts = ArrayList<String>()
            parts += when {
                objects == null -> "Object model missing"
                objects?.problem != null -> objects!!.problem!!
                objects?.engine == null -> "Object detector off"
                else -> "Detectors ready (${if (gpu) "GPU" else "CPU"})"
            }
            if (facesNear?.engine == null) parts += facesNear?.problem ?: "Face model missing"
            if (facesFar?.engine == null) parts += "far faces use the near model"
            parts += if (embedder?.engine != null) "fingerprints ready" else "fingerprints: colours only"
            parts += if (pose?.engine != null) "pose ready" else "no pose model"
            return parts.joinToString(" · ")
        }

    fun objects(image: MPImage): List<Det> {
        // A GPU detector that keeps failing switches itself off: fall back to the CPU one.
        if (gpu && objects?.engine == null) {
            AppLog.w("Detect", "GPU detector stopped; switching to the CPU one")
            objects = makeObjects(false)
        }
        return objects?.run(emptyList<Det>()) { od ->
            val w = image.width.toFloat()
            val h = image.height.toFloat()
            od.detect(image).detections().mapNotNull { d ->
                val c = d.categories().firstOrNull() ?: return@mapNotNull null
                val bb = d.boundingBox()
                Det(NRect(bb.left / w, bb.top / h, bb.right / w, bb.bottom / h).clamp(), c.categoryName(), c.score())
            }
        } ?: emptyList()
    }

    /** [far] = back camera: use the full-range model (faces up to about 5 m) when it's there. */
    fun faces(image: MPImage, far: Boolean): List<Det> {
        val slot = if (far && facesFar?.engine != null) facesFar else facesNear
        return slot?.run(emptyList<Det>()) { fd ->
            val w = image.width.toFloat()
            val h = image.height.toFloat()
            fd.detect(image).detections().map { d ->
                val bb = d.boundingBox()
                val score = d.categories().firstOrNull()?.score() ?: 0.5f
                Det(NRect(bb.left / w, bb.top / h, bb.right / w, bb.bottom / h).clamp(), "face", score)
            }
        } ?: emptyList()
    }

    val canEmbed: Boolean get() = embedder?.engine != null

    /** Image embedding of a region (normalised coords), or null. */
    fun embed(image: MPImage, roi: NRect): FloatArray? {
        val r = roi.clamp()
        if (r.w < 0.02f || r.h < 0.02f) return null
        return embedder?.run(null as FloatArray?) { e ->
            val opts = ImageProcessingOptions.builder().setRegionOfInterest(RectF(r.l, r.t, r.r, r.b)).build()
            e.embed(image, opts).embeddingResult().embeddings().firstOrNull()?.floatEmbedding()
        }
    }

    val canPose: Boolean get() = pose?.engine != null

    /**
     * Where the head is in [image] (normalised x, y), from the most reliable visible landmarks: nose, then eyes,
     * then ears, then a point above the shoulders. Null if no person or nothing visible enough.
     */
    fun head(image: MPImage): FloatArray? = pose?.run(null as FloatArray?) { p ->
        val lm = p.detect(image).landmarks().firstOrNull()
        if (lm == null || lm.size < 13) {
            null
        } else {
            fun vis(i: Int): Float = lm[i].visibility().orElse(0f)
            fun x(i: Int): Float = lm[i].x()
            fun y(i: Int): Float = lm[i].y()
            when {
                vis(0) >= 0.5f -> floatArrayOf(x(0), y(0))
                vis(2) >= 0.5f && vis(5) >= 0.5f -> floatArrayOf((x(2) + x(5)) / 2f, (y(2) + y(5)) / 2f)
                vis(7) >= 0.5f || vis(8) >= 0.5f -> if (vis(7) >= vis(8)) floatArrayOf(x(7), y(7)) else floatArrayOf(x(8), y(8))
                vis(11) >= 0.5f && vis(12) >= 0.5f -> {
                    val sw = kotlin.math.abs(x(11) - x(12))
                    floatArrayOf((x(11) + x(12)) / 2f, (y(11) + y(12)) / 2f - 0.6f * sw)
                }
                else -> null
            }
        }
    }

    /** "objects 24 ms, faces 3 ms, embed 6 ms, pose 20 ms" averaged since the last call. */
    fun timings(): String = listOfNotNull(
        objects?.takeAvgMs()?.takeIf { it >= 0 }?.let { "objects %.0f ms".format(it) },
        listOfNotNull(facesNear?.takeAvgMs(), facesFar?.takeAvgMs()).filter { it >= 0 }.maxOrNull()?.let { "faces %.0f ms".format(it) },
        embedder?.takeAvgMs()?.takeIf { it >= 0 }?.let { "embed %.0f ms".format(it) },
        pose?.takeAvgMs()?.takeIf { it >= 0 }?.let { "pose %.0f ms".format(it) },
    ).joinToString(", ").ifEmpty { "no detector runs" }

    fun close() {
        objects?.shutdown()
        facesNear?.shutdown()
        facesFar?.shutdown()
        embedder?.shutdown()
        pose?.shutdown()
    }

    companion object {
        const val OBJECT_MODEL = "efficientdet_lite0.tflite"
        const val OBJECT_MODEL_GPU = "efficientdet_lite0_fp16.tflite"
        const val FACE_MODEL = "blaze_face_short_range.tflite"
        const val FACE_FAR_MODEL = "blaze_face_full_range.tflite"
        const val EMBED_MODEL = "mobilenet_v3_small.tflite"
        const val POSE_MODEL = "pose_landmarker_lite.task"
        const val GESTURE_MODEL = "gesture_recognizer.task"
    }
}

/** MediaPipe gesture recognizer (Open_Palm, Victory, Thumb_Up, …). CPU, run a few times per second. */
class GestureEngine(context: Context) {
    data class Hand(val gesture: String, val score: Float, val x: Float, val y: Float)

    private val slot: Slot<GestureRecognizer>? = if (!hasModel(context, Detectors.GESTURE_MODEL)) null else Slot(
        "Gesture recognizer",
        {
            GestureRecognizer.createFromOptions(
                context,
                GestureRecognizer.GestureRecognizerOptions.builder()
                    .setBaseOptions(base("models/${Detectors.GESTURE_MODEL}"))
                    .setRunningMode(RunningMode.IMAGE)
                    .setNumHands(2)
                    .setMinHandDetectionConfidence(0.5f)
                    .build(),
            )
        },
        { it.close() },
    ).load()

    val status: String
        get() = when {
            slot == null -> "Gesture model missing"
            slot.problem != null -> slot.problem!!
            slot.engine == null -> "Gestures unavailable"
            else -> "Gestures ready"
        }

    fun recognize(image: MPImage): List<Hand> = slot?.run(emptyList<Hand>()) { gr ->
        val r = gr.recognize(image)
        val landmarks = r.landmarks()
        r.gestures().mapIndexedNotNull { i, cats ->
            val c = cats.firstOrNull() ?: return@mapIndexedNotNull null
            val lm = landmarks.getOrNull(i)
            val x = lm?.map { it.x() }?.average()?.toFloat() ?: 0.5f
            val y = lm?.map { it.y() }?.average()?.toFloat() ?: 0.5f
            Hand(c.categoryName(), c.score(), x, y)
        }
    } ?: emptyList()

    fun close() {
        slot?.shutdown()
    }
}
