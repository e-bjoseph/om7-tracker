package com.lochan.omtracker.tracking

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import com.lochan.omtracker.core.AppLog
import org.tensorflow.lite.Interpreter
import org.tensorflow.lite.gpu.CompatibilityList
import org.tensorflow.lite.gpu.GpuDelegate
import java.io.FileInputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.channels.FileChannel

/**
 * YOLO11n (Ultralytics, COCO's 80 classes) as a TensorFlow Lite model, run on the phone's GPU when it can
 * (else 4 CPU threads). Much better than EfficientDet-Lite0 at small and unusual objects. The tracker image is
 * letterboxed into the square input; output is [1, 84, N] (box centre/size, then 80 class scores).
 */
class YoloDetector private constructor(private val interp: Interpreter, private val gpu: GpuDelegate?, val size: Int, private val nchw: Boolean) {
    val onGpu: Boolean get() = gpu != null
    private val input = ByteBuffer.allocateDirect(size * size * 3 * 4).order(ByteOrder.nativeOrder())
    private val pixels = IntArray(size * size)
    private val square = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
    private val canvas = Canvas(square)
    private val paint = Paint(Paint.FILTER_BITMAP_FLAG)
    private val outShape = interp.getOutputTensor(0).shape() // [1, 84, N] or [1, N, 84]
    private val channelsFirst = outShape[1] < outShape[2]
    private val n = if (channelsFirst) outShape[2] else outShape[1]
    private val out = Array(1) { if (channelsFirst) Array(84) { FloatArray(n) } else Array(n) { FloatArray(84) } }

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
        input.rewind()
        if (nchw) {
            for (sh in intArrayOf(16, 8, 0)) for (p in pixels) input.putFloat(((p shr sh) and 0xFF) / 255f)
        } else {
            for (p in pixels) {
                input.putFloat(((p shr 16) and 0xFF) / 255f)
                input.putFloat(((p shr 8) and 0xFF) / 255f)
                input.putFloat((p and 0xFF) / 255f)
            }
        }
        input.rewind()
        interp.run(input, out)

        val o = out[0]
        fun v(c: Int, i: Int) = if (channelsFirst) o[c][i] else o[i][c]
        // Boxes come in input pixels or 0–1 depending on the export; detect which.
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
            val l = (cx - bw / 2 - ox) / w
            val t = (cy - bh / 2 - oy) / h
            val r = (cx + bw / 2 - ox) / w
            val b = (cy + bh / 2 - oy) / h
            cand += Det(NRect(l, t, r, b).clamp(), LABELS[cls], best)
        }
        return nms(cand, 0.5f, maxResults)
    }

    fun close() {
        interp.close()
        gpu?.close()
    }

    companion object {
        const val MODEL = "yolo11n_float16.tflite" // name kept; the CI export is now LiteRT w8a32

        fun load(context: Context): YoloDetector? {
            val fd = try { context.assets.openFd("models/$MODEL") } catch (t: Throwable) { return null }
            val buf = FileInputStream(fd.fileDescriptor).channel.map(FileChannel.MapMode.READ_ONLY, fd.startOffset, fd.declaredLength)
            // GPU first; if the phone's GPU can't run it, 4 CPU threads (XNNPACK).
            val gpu = try {
                val cl = CompatibilityList()
                if (cl.isDelegateSupportedOnThisDevice) GpuDelegate(cl.bestOptionsForThisDevice.setPrecisionLossAllowed(true)) else null
            } catch (t: Throwable) { AppLog.w("Detect", "YOLO GPU unavailable: ${t.message}"); null }
            if (gpu != null) {
                try {
                    val i = Interpreter(buf, Interpreter.Options().addDelegate(gpu))
                    return make(i, gpu)
                } catch (t: Throwable) {
                    AppLog.w("Detect", "YOLO on GPU failed, using CPU: ${t.message}")
                    gpu.close()
                }
            }
            return try {
                val i = Interpreter(buf, Interpreter.Options().setNumThreads(4).setUseXNNPACK(true))
                make(i, null)
            } catch (t: Throwable) {
                AppLog.e("Detect", "YOLO didn't load", t)
                null
            }
        }

        /** Input is [1, 3, S, S] (channels first, as the LiteRT export gives) or [1, S, S, 3]. */
        private fun make(i: Interpreter, gpu: GpuDelegate?): YoloDetector {
            val sh = i.getInputTensor(0).shape()
            val nchw = sh[1] == 3
            val y = YoloDetector(i, gpu, if (nchw) sh[2] else sh[1], nchw)
            AppLog.i("Detect", "YOLO input ${sh.joinToString("x")}, output ${i.getOutputTensor(0).shape().joinToString("x")}, ${if (gpu != null) "GPU" else "CPU"}")
            return y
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
