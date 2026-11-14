package com.lochan.omtracker.tracking

import android.content.Context
import android.os.SystemClock
import com.google.mediapipe.framework.image.MPImage
import com.google.mediapipe.tasks.core.BaseOptions
import com.google.mediapipe.tasks.core.Delegate
import com.google.mediapipe.tasks.vision.core.RunningMode
import com.google.mediapipe.tasks.vision.facedetector.FaceDetector
import com.google.mediapipe.tasks.vision.gesturerecognizer.GestureRecognizer
import com.google.mediapipe.tasks.vision.objectdetector.ObjectDetector
import com.lochan.omtracker.core.AppLog

/*
 * All MediaPipe models run on the CPU (XNNPACK). The int8 EfficientDet model can't run on MediaPipe's GPU
 * delegate (every frame fails with "ToTensorConverter: input data size does not match"), and on this class of
 * phone int8-on-CPU is as fast as float16-on-GPU while leaving the GPU free for the camera preview.
 */
private fun base(path: String): BaseOptions =
    BaseOptions.builder().setModelAssetPath(path).setDelegate(Delegate.CPU).build()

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

/** MediaPipe object + face detectors (CPU). */
class Detectors(context: Context) {
    private val objects: Slot<ObjectDetector>? = if (!hasModel(context, OBJECT_MODEL)) null else Slot(
        "Object detector",
        {
            ObjectDetector.createFromOptions(
                context,
                ObjectDetector.ObjectDetectorOptions.builder()
                    .setBaseOptions(base("models/$OBJECT_MODEL"))
                    .setRunningMode(RunningMode.IMAGE)
                    .setMaxResults(10)
                    .setScoreThreshold(0.3f)
                    .build(),
            )
        },
        { it.close() },
    ).load()

    private val faces: Slot<FaceDetector>? = if (!hasModel(context, FACE_MODEL)) null else Slot(
        "Face detector",
        {
            FaceDetector.createFromOptions(
                context,
                FaceDetector.FaceDetectorOptions.builder()
                    .setBaseOptions(base("models/$FACE_MODEL"))
                    .setRunningMode(RunningMode.IMAGE)
                    .setMinDetectionConfidence(0.5f)
                    .build(),
            )
        },
        { it.close() },
    ).load()

    init {
        AppLog.i("Detect", status)
    }

    val status: String
        get() {
            val o = objects?.problem ?: if (objects?.engine == null) "Object detector missing" else null
            val f = faces?.problem ?: if (faces?.engine == null) "Face detector missing" else null
            return when {
                o == null && f == null -> "Detectors ready (CPU)"
                objects == null && faces == null -> "Detection models missing — rebuild the app with internet so they download"
                else -> listOfNotNull(o, f).joinToString(" · ")
            }
        }

    fun objects(image: MPImage): List<Det> = objects?.run(emptyList<Det>()) { od ->
        val w = image.width.toFloat()
        val h = image.height.toFloat()
        od.detect(image).detections().mapNotNull { d ->
            val c = d.categories().firstOrNull() ?: return@mapNotNull null
            val bb = d.boundingBox()
            Det(NRect(bb.left / w, bb.top / h, bb.right / w, bb.bottom / h).clamp(), c.categoryName(), c.score())
        }
    } ?: emptyList()

    fun faces(image: MPImage): List<Det> = faces?.run(emptyList<Det>()) { fd ->
        val w = image.width.toFloat()
        val h = image.height.toFloat()
        fd.detect(image).detections().map { d ->
            val bb = d.boundingBox()
            val score = d.categories().firstOrNull()?.score() ?: 0.5f
            Det(NRect(bb.left / w, bb.top / h, bb.right / w, bb.bottom / h).clamp(), "face", score)
        }
    } ?: emptyList()

    /** "objects 24 ms, faces 3 ms" averaged since the last call (for the periodic tracker log line). */
    fun timings(): String = listOfNotNull(
        objects?.takeAvgMs()?.takeIf { it >= 0 }?.let { "objects %.0f ms".format(it) },
        faces?.takeAvgMs()?.takeIf { it >= 0 }?.let { "faces %.0f ms".format(it) },
    ).joinToString(", ").ifEmpty { "no detector runs" }

    fun close() {
        objects?.shutdown()
        faces?.shutdown()
    }

    companion object {
        const val OBJECT_MODEL = "efficientdet_lite0.tflite"
        const val FACE_MODEL = "blaze_face_short_range.tflite"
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
