package com.lochan.omtracker.tracking

import android.graphics.Bitmap
import com.lochan.omtracker.core.AppLog
import org.opencv.android.OpenCVLoader
import org.opencv.android.Utils
import org.opencv.core.CvType
import org.opencv.core.Mat
import org.opencv.core.Size
import org.opencv.imgproc.Imgproc
import kotlin.math.abs

/**
 * Measures how the whole picture slides between frames (phase correlation on a small grey image).
 * Used to check which way the gimbal really turns: when the camera turns right, the scene slides left.
 */
class MotionProbe {
    /** Total scene shift as a fraction of the frame width/height (+ = content moved right/down). */
    data class Result(val dx: Float, val dy: Float, val frames: Int, val usable: Int)

    @Volatile var active = false
        private set
    private var resetPending = false
    private var cvReady: Boolean? = null
    // Created on first use, after OpenCV's native library is loaded. Making a Mat any earlier crashes the app.
    private val rgba by lazy { Mat() }
    private val gray by lazy { Mat() }
    private val small by lazy { Mat() }
    private val window by lazy { Mat() }
    private var prev: Mat? = null
    private var sx = 0.0
    private var sy = 0.0
    private var frames = 0
    private var usable = 0

    @Synchronized fun start() {
        active = true
        resetPending = true
    }

    @Synchronized fun stop(): Result {
        active = false
        return Result(sx.toFloat(), sy.toFloat(), frames, usable)
    }

    /** Called on the tracker thread for every analysed frame. Cheap (~1–2 ms) and only while active. */
    @Synchronized fun onFrame(bmp: Bitmap) {
        if (!active) return
        if (cvReady == null) cvReady = try { OpenCVLoader.initLocal() } catch (t: Throwable) { AppLog.e("Probe", "OpenCV not available", t); false }
        if (cvReady != true) return
        if (resetPending) {
            resetPending = false
            sx = 0.0
            sy = 0.0
            frames = 0
            usable = 0
            prev?.release()
            prev = null
        }
        val scale = 160.0 / maxOf(bmp.width, bmp.height)
        val w = (bmp.width * scale).toInt().coerceAtLeast(16)
        val h = (bmp.height * scale).toInt().coerceAtLeast(16)
        Utils.bitmapToMat(bmp, rgba)
        Imgproc.cvtColor(rgba, gray, Imgproc.COLOR_RGBA2GRAY)
        Imgproc.resize(gray, small, Size(w.toDouble(), h.toDouble()), 0.0, 0.0, Imgproc.INTER_AREA)
        val cur = Mat()
        small.convertTo(cur, CvType.CV_32F)
        frames++
        val last = prev
        if (last != null && last.size() == cur.size()) {
            if (window.empty() || window.size() != cur.size()) Imgproc.createHanningWindow(window, cur.size(), CvType.CV_32F)
            val response = DoubleArray(1)
            val p = Imgproc.phaseCorrelate(last, cur, window, response)
            // Ignore frames with no clear match (blank wall, blur) or impossible jumps.
            if (response[0] > 0.05 && abs(p.x) < w * 0.25 && abs(p.y) < h * 0.25) {
                sx += p.x / w
                sy += p.y / h
                usable++
            }
        }
        last?.release()
        prev = cur
    }
}
