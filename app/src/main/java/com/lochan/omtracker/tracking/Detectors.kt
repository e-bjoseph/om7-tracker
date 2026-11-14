package com.lochan.omtracker.tracking

import android.content.Context
import com.google.mediapipe.framework.image.MPImage
import com.google.mediapipe.tasks.core.BaseOptions
import com.google.mediapipe.tasks.core.Delegate
import com.google.mediapipe.tasks.vision.core.RunningMode
import com.google.mediapipe.tasks.vision.facedetector.FaceDetector
import com.google.mediapipe.tasks.vision.gesturerecognizer.GestureRecognizer
import com.google.mediapipe.tasks.vision.objectdetector.ObjectDetector
import com.lochan.omtracker.core.AppLog

private fun base(path: String, delegate: Delegate): BaseOptions =
    BaseOptions.builder().setModelAssetPath(path).setDelegate(delegate).build()

private fun hasModel(context: Context, name: String) = context.assets.list("models")?.contains(name) == true

/** MediaPipe object + face detectors. GPU first, CPU fallback. */
class Detectors(context: Context, gpu: Boolean) {
    private var objects: ObjectDetector? = null
    private var faces: FaceDetector? = null
    val status: String

    init {
        if (hasModel(context, OBJECT_MODEL)) {
            objects = create(gpu, "object detector") { d ->
                ObjectDetector.createFromOptions(
                    context,
                    ObjectDetector.ObjectDetectorOptions.builder()
                        .setBaseOptions(base("models/$OBJECT_MODEL", d))
                        .setRunningMode(RunningMode.IMAGE)
                        .setMaxResults(10)
                        .setScoreThreshold(0.3f)
                        .build(),
                )
            }
        }
        if (hasModel(context, FACE_MODEL)) {
            faces = create(gpu, "face detector") { d ->
                FaceDetector.createFromOptions(
                    context,
                    FaceDetector.FaceDetectorOptions.builder()
                        .setBaseOptions(base("models/$FACE_MODEL", d))
                        .setRunningMode(RunningMode.IMAGE)
                        .setMinDetectionConfidence(0.5f)
                        .build(),
                )
            }
        }
        status = when {
            objects == null && faces == null -> "Detection models missing — rebuild the app with internet so they download"
            objects == null -> "Object detector missing (face tracking only)"
            faces == null -> "Face detector missing"
            else -> "Detectors ready"
        }
        AppLog.i("Detect", status)
    }

    private fun <T> create(gpu: Boolean, what: String, make: (Delegate) -> T): T? {
        if (gpu) {
            try { return make(Delegate.GPU) } catch (t: Throwable) { AppLog.w("Detect", "GPU $what failed, using CPU", t) }
        }
        return try { make(Delegate.CPU) } catch (t: Throwable) { AppLog.e("Detect", "Could not load $what", t); null }
    }

    fun objects(image: MPImage): List<Det> {
        val od = objects ?: return emptyList()
        val w = image.width.toFloat()
        val h = image.height.toFloat()
        return od.detect(image).detections().mapNotNull { d ->
            val c = d.categories().firstOrNull() ?: return@mapNotNull null
            val bb = d.boundingBox()
            Det(NRect(bb.left / w, bb.top / h, bb.right / w, bb.bottom / h).clamp(), c.categoryName(), c.score())
        }
    }

    fun faces(image: MPImage): List<Det> {
        val fd = faces ?: return emptyList()
        val w = image.width.toFloat()
        val h = image.height.toFloat()
        return fd.detect(image).detections().map { d ->
            val bb = d.boundingBox()
            val score = d.categories().firstOrNull()?.score() ?: 0.5f
            Det(NRect(bb.left / w, bb.top / h, bb.right / w, bb.bottom / h).clamp(), "face", score)
        }
    }

    fun close() {
        try { objects?.close() } catch (_: Throwable) {}
        try { faces?.close() } catch (_: Throwable) {}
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

    private var recognizer: GestureRecognizer? = null
    val status: String

    init {
        var s = "Gestures ready"
        recognizer = if (!hasModel(context, Detectors.GESTURE_MODEL)) {
            s = "Gesture model missing"
            null
        } else try {
            GestureRecognizer.createFromOptions(
                context,
                GestureRecognizer.GestureRecognizerOptions.builder()
                    .setBaseOptions(base("models/${Detectors.GESTURE_MODEL}", Delegate.CPU))
                    .setRunningMode(RunningMode.IMAGE)
                    .setNumHands(2)
                    .setMinHandDetectionConfidence(0.5f)
                    .build(),
            )
        } catch (t: Throwable) {
            AppLog.e("Gesture", "Could not load gesture model", t)
            s = "Gestures unavailable"
            null
        }
        status = s
    }

    fun recognize(image: MPImage): List<Hand> {
        val r = recognizer?.recognize(image) ?: return emptyList()
        val landmarks = r.landmarks()
        return r.gestures().mapIndexedNotNull { i, cats ->
            val c = cats.firstOrNull() ?: return@mapIndexedNotNull null
            val lm = landmarks.getOrNull(i)
            val x = lm?.map { it.x() }?.average()?.toFloat() ?: 0.5f
            val y = lm?.map { it.y() }?.average()?.toFloat() ?: 0.5f
            Hand(c.categoryName(), c.score(), x, y)
        }
    }

    fun close() {
        try { recognizer?.close() } catch (_: Throwable) {}
    }
}
