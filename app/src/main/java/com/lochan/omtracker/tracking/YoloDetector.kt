package com.lochan.omtracker.tracking

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import com.lochan.omtracker.core.AppLog
import com.google.ai.edge.litert.Accelerator
import com.google.ai.edge.litert.CompiledModel
import com.google.ai.edge.litert.Environment
import com.google.ai.edge.litert.TensorBuffer

/**
 * YOLO11n (Ultralytics, COCO's 80 classes) as a TensorFlow Lite model, run on the phone's GPU when it can
 * (else 4 CPU threads). Much better than EfficientDet-Lite0 at small and unusual objects. The tracker image is
 * letterboxed into the square input; output is [1, 84, N] (box centre/size, then 80 class scores).
 */
class YoloDetector private constructor(
    private val model: CompiledModel,
    private val inBufs: List<TensorBuffer>,
    private val outBufs: List<TensorBuffer>,
    val accel: String,
) {
    val onGpu: Boolean get() = accel != "CPU"
    val size = SIZE
    private val input = FloatArray(3 * SIZE * SIZE)
    private val pixels = IntArray(SIZE * SIZE)
    private val square = Bitmap.createBitmap(SIZE, SIZE, Bitmap.Config.ARGB_8888)
    private val canvas = Canvas(square)
    private val paint = Paint(Paint.FILTER_BITMAP_FLAG)

    fun detect(bmp: Bitmap, minScore: Float = 0.30f, maxResults: Int = 10): List<Det> {
        // Letterbox: fit the image inside the square, grey bars, remember where it went.
        val k = minOf(size.toFloat() / bmp.width, size.toFloat() / bmp.height)
        val w = bmp.width * k
        val h = bmp.height * k
        val ox = (size - w) / 2f
        val oy = (size - h) / 2f
        canvas.drawColor(0xFF727272.toInt())
        canvas.drawBitmap(bmp, null, android.graphics.RectF(ox, oy, ox + w, oy + h), paint)
        square.getPixels(pixels, 0, size, 0, 0, size, size)
        val plane = size * size
        for (i in 0 until plane) { // channels first: R plane, G plane, B plane
            val p = pixels[i]
            input[i] = ((p shr 16) and 0xFF) / 255f
            input[plane + i] = ((p shr 8) and 0xFF) / 255f
            input[2 * plane + i] = (p and 0xFF) / 255f
        }
        inBufs[0].writeFloat(input)
        model.run(inBufs, outBufs)
        val o = outBufs[0].readFloat() // [1, 84, N], flattened
        val n = o.size / 84
        fun v(c: Int, i: Int) = o[c * n + i]
        var maxCoord = 0f
        for (i in 0 until minOf(n, 64)) maxCoord = maxOf(maxCoord, v(0, i), v(1, i))
        val scale = if (maxCoord > 2f) 1f else size.toFloat()
        val cand = ArrayList<Det>()
        for (i in 0 until n) {
            var best = 0f
            var cls = -1
            for (c in 0 until 80) {
                val s = v(4 + c, i)
                if (s > best) { best = s; cls = c }
            }
            if (best < minScore || cls < 0) continue
            val cx = v(0, i) * scale
            val cy = v(1, i) * scale
            val bw = v(2, i) * scale
            val bh = v(3, i) * scale
            cand += Det(NRect((cx - bw / 2 - ox) / w, (cy - bh / 2 - oy) / h, (cx + bw / 2 - ox) / w, (cy + bh / 2 - oy) / h).clamp(), LABELS[cls], best)
        }
        return nms(cand, 0.5f, maxResults)
    }

    fun close() {
        inBufs.forEach { it.close() }
        outBufs.forEach { it.close() }
        model.close()
    }

    companion object {
        const val MODEL = "yolo11n_float16.tflite" // name kept; the CI export is LiteRT float32 (the GPU runs it at fp16)
        const val SIZE = 320

        /** LiteRT 2 compiled model: GPU (ML Drift) first, else CPU. Says which in the log. */
        fun load(context: Context): YoloDetector? {
            if (context.assets.list("models")?.contains(MODEL) != true) return null
            val env = Environment.create()
            for ((acc, name) in listOf(Accelerator.GPU to "GPU", Accelerator.CPU to "CPU")) {
                try {
                    val m = CompiledModel.create(context.assets, "models/$MODEL", CompiledModel.Options(acc), env)
                    val y = YoloDetector(m, m.createInputBuffers(), m.createOutputBuffers(), name)
                    y.detect(Bitmap.createBitmap(64, 64, Bitmap.Config.ARGB_8888)) // warm up, and proves it runs here
                    AppLog.i("Detect", "YOLO running on $name (LiteRT)")
                    return y
                } catch (t: Throwable) {
                    AppLog.w("Detect", "YOLO on $name failed: ${t.message?.take(200)}")
                }
            }
            return null
        }

        /** Per-class non-maximum suppression, best first. */
        fun nms(dets: List<Det>, iou: Float, max: Int): List<Det> {
            val out = ArrayList<Det>()
            for (d in dets.sortedByDescending { it.score }) {
                if (out.size >= max) break
                if (out.none { it.label == d.label && iouOf(it.box, d.box) > iou }) out += d
            }
            return out
        }

        private fun iouOf(a: NRect, b: NRect): Float {
            val iw = (minOf(a.r, b.r) - maxOf(a.l, b.l)).coerceAtLeast(0f)
            val ih = (minOf(a.b, b.b) - maxOf(a.t, b.t)).coerceAtLeast(0f)
            val inter = iw * ih
            val u = a.w * a.h + b.w * b.h - inter
            return if (u <= 0f) 0f else inter / u
        }

        val LABELS = listOf(
            "person", "bicycle", "car", "motorcycle", "airplane", "bus", "train", "truck", "boat", "traffic light",
            "fire hydrant", "stop sign", "parking meter", "bench", "bird", "cat", "dog", "horse", "sheep", "cow",
            "elephant", "bear", "zebra", "giraffe", "backpack", "umbrella", "handbag", "tie", "suitcase", "frisbee",
            "skis", "snowboard", "sports ball", "kite", "baseball bat", "baseball glove", "skateboard", "surfboard", "tennis racket", "bottle",
            "wine glass", "cup", "fork", "knife", "spoon", "bowl", "banana", "apple", "sandwich", "orange",
            "broccoli", "carrot", "hot dog", "pizza", "donut", "cake", "chair", "couch", "potted plant", "bed",
            "dining table", "toilet", "tv", "laptop", "mouse", "remote", "keyboard", "cell phone", "microwave", "oven",
            "toaster", "sink", "refrigerator", "book", "clock", "vase", "scissors", "teddy bear", "hair drier", "toothbrush",
        )
    }
}
