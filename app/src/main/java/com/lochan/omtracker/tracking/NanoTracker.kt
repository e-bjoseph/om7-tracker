package com.lochan.omtracker.tracking

import android.content.Context
import android.graphics.Bitmap
import com.lochan.omtracker.core.AppLog
import org.opencv.android.OpenCVLoader
import org.opencv.android.Utils
import org.opencv.core.Mat
import org.opencv.core.Rect
import org.opencv.imgproc.Imgproc
import org.opencv.video.TrackerNano
import org.opencv.video.TrackerNano_Params
import java.io.File

/** OpenCV NanoTrack: a ~2 MB network that follows any box frame to frame, fast enough to run every frame. */
class NanoTracker(context: Context) {
    val available: Boolean
    var isActive = false
        private set
    private var tracker: TrackerNano? = null
    private var rgba: Mat? = null
    private var bgr: Mat? = null
    private var backbonePath = ""
    private var headPath = ""
    private var timeNs = 0L
    private var runs = 0

    init {
        available = try {
            if (!OpenCVLoader.initLocal()) {
                AppLog.e("Nano", "OpenCV failed to load")
                false
            } else {
                val dir = File(context.filesDir, "nanotrack").apply { mkdirs() }
                backbonePath = copyAsset(context, "models/nanotrack_backbone_sim.onnx", File(dir, "backbone.onnx"))
                headPath = copyAsset(context, "models/nanotrack_head_sim.onnx", File(dir, "head.onnx"))
                true
            }
        } catch (t: Throwable) {
            AppLog.e("Nano", "NanoTrack unavailable", t)
            false
        }
    }

    private fun copyAsset(context: Context, asset: String, out: File): String {
        val size = context.assets.openFd(asset).use { it.length }
        if (!out.exists() || out.length() != size) {
            context.assets.open(asset).use { input -> out.outputStream().use { input.copyTo(it) } }
        }
        return out.absolutePath
    }

    private fun ensure(): TrackerNano? {
        if (!available) return null
        tracker?.let { return it }
        return try {
            val p = TrackerNano_Params()
            p.set_backbone(backbonePath)
            p.set_neckhead(headPath)
            rgba = Mat()
            bgr = Mat()
            TrackerNano.create(p).also { tracker = it }
        } catch (t: Throwable) {
            AppLog.e("Nano", "Could not create NanoTrack", t)
            null
        }
    }

    private fun toBgr(bmp: Bitmap): Mat {
        val a = rgba ?: Mat().also { rgba = it }
        val b = bgr ?: Mat().also { bgr = it }
        Utils.bitmapToMat(bmp, a)
        Imgproc.cvtColor(a, b, Imgproc.COLOR_RGBA2BGR)
        return b
    }

    fun init(bmp: Bitmap, box: NRect): Boolean {
        val t = ensure() ?: return false
        return try {
            val img = toBgr(bmp)
            val w = bmp.width
            val h = bmp.height
            val x = (box.l * w).toInt().coerceIn(0, w - 9)
            val y = (box.t * h).toInt().coerceIn(0, h - 9)
            val bw = (box.w * w).toInt().coerceIn(8, w - x)
            val bh = (box.h * h).toInt().coerceIn(8, h - y)
            t.init(img, Rect(x, y, bw, bh))
            isActive = true
            true
        } catch (e: Throwable) {
            AppLog.e("Nano", "Tracker init failed", e)
            isActive = false
            false
        }
    }

    /** Returns the new box and NanoTrack's confidence (0..1), or null if it lost the target. */
    fun update(bmp: Bitmap): Pair<NRect, Float>? {
        val t = tracker ?: return null
        if (!isActive) return null
        val t0 = System.nanoTime()
        return try {
            val img = toBgr(bmp)
            val r = Rect()
            val ok = t.update(img, r)
            timeNs += System.nanoTime() - t0
            runs++
            val score = t.trackingScore
            if (!ok || r.width <= 0 || r.height <= 0) {
                null
            } else {
                val w = bmp.width.toFloat()
                val h = bmp.height.toFloat()
                NRect(r.x / w, r.y / h, (r.x + r.width) / w, (r.y + r.height) / h).clamp() to score
            }
        } catch (e: Throwable) {
            AppLog.w("Nano", "Tracker update failed", e)
            null
        }
    }

    fun stop() { isActive = false }

    /** Average update time in ms since the last call, or -1 if it didn't run. */
    fun takeAvgMs(): Float {
        val r = if (runs == 0) -1f else timeNs / 1e6f / runs
        timeNs = 0L
        runs = 0
        return r
    }
}
