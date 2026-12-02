package com.lochan.omtracker.camera

import android.graphics.SurfaceTexture
import android.opengl.EGL14
import android.opengl.EGLSurface
import android.opengl.GLES20
import android.os.Handler
import android.os.HandlerThread
import android.util.Size
import android.view.Surface
import androidx.camera.core.CameraEffect
import androidx.camera.core.SurfaceOutput
import androidx.camera.core.SurfaceProcessor
import androidx.camera.core.SurfaceRequest
import com.lochan.omtracker.core.AppLog
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.Executor

/**
 * Sits between the camera and the preview (a CameraX effect). For every camera frame it:
 *  1. draws the frame to the preview output (unchanged),
 *  2. draws a small upright copy (e.g. 640x360) into an offscreen buffer and hands it to the tracker,
 *  3. optionally draws the frame into a timelapse encoder.
 * The full-resolution video is recorded by CameraX straight from the camera, so 4K never waits on the tracker.
 */
class FrameProcessor : SurfaceProcessor {
    interface AnalysisSink {
        fun isBusy(): Boolean
        fun onFrame(rgba: ByteBuffer, width: Int, height: Int, rotation: Int, timestampNs: Long)
    }

    private val thread = HandlerThread("frame-gl").apply { start() }
    private val handler = Handler(thread.looper)
    val executor: Executor = Executor { handler.post(it) }

    private var egl: EglCore? = null
    private var pbuffer: EGLSurface = EGL14.EGL_NO_SURFACE
    private var previewProgram: OesProgram? = null
    private var uprightProgram: UprightProgram? = null

    private class Input(val texture: Int, val surfaceTexture: SurfaceTexture, val surface: Surface, val size: Size)
    private var input: Input? = null
    private val outputs = LinkedHashMap<SurfaceOutput, EGLSurface>()
    private val texMatrix = FloatArray(16)
    private val outMatrix = FloatArray(16)

    @Volatile var analysisSink: AnalysisSink? = null
    private var lastTexInfo = ""

    /** Clockwise rotation that turns the sensor image upright for the current device orientation. */
    @Volatile var uprightRotation: Int = 90
    @Volatile var analysisLongSide: Int = 640
    @Volatile var inputSize: Size = Size(0, 0)
        private set
    @Volatile var frameCount: Long = 0
        private set

    private var fbo = 0
    private var fboTex = 0
    private var fboW = 0
    private var fboH = 0
    private var readBuffer: ByteBuffer? = null

    private class Lapse(val encoder: LapseEncoder, val intervalNs: Long, val rotation: Int) {
        var surface: EGLSurface = EGL14.EGL_NO_SURFACE
        var lastTs = Long.MIN_VALUE
        var frames = 0L
    }
    private var lapse: Lapse? = null
    @Volatile var lapseFrames: Long = 0
        private set
    @Volatile private var released = false

    private fun ensureGl(): EglCore {
        egl?.let { return it }
        val e = EglCore()
        pbuffer = e.createPbuffer(1, 1)
        e.makeCurrent(pbuffer)
        previewProgram = OesProgram()
        uprightProgram = UprightProgram()
        egl = e
        return e
    }

    // ---- input from a lens opened directly (DirectCamera), and its on-screen preview

    private var directWin: Surface? = null
    private var directEs: EGLSurface = EGL14.EGL_NO_SURFACE
    private var directW = 0
    private var directH = 0

    /** Selfie: show the on-screen preview as a mirror, as phone cameras do (recordings stay unmirrored). */
    @Volatile var mirrorPreview = false

    fun setDirectPreview(surface: Surface?, w: Int, h: Int) = handler.post {
        if (directEs != EGL14.EGL_NO_SURFACE) { egl?.releaseSurface(directEs); directEs = EGL14.EGL_NO_SURFACE }
        directWin = surface
        directW = w
        directH = h
    }

    fun openDirectInput(size: Size, ready: (Surface) -> Unit) = handler.post {
        if (released) return@post
        val e = try { ensureGl() } catch (t: Throwable) { AppLog.e("GL", "EGL init failed", t); return@post }
        e.makeCurrent(pbuffer)
        input?.surfaceTexture?.setOnFrameAvailableListener(null)
        val tex = GlUtil.createOesTexture()
        val st = SurfaceTexture(tex)
        st.setDefaultBufferSize(size.width, size.height)
        val surface = Surface(st)
        val inp = Input(tex, st, surface, size)
        input = inp
        inputSize = size
        st.setOnFrameAvailableListener({ onFrame(inp) }, handler)
        directInputs[surface] = inp
        AppLog.i("GL", "Lens stream into effect: ${size.width}x${size.height}")
        ready(surface)
    }

    /** Releases the lens stream that fed [surface]; leaves alone a newer stream that replaced it (the main camera). */
    fun closeDirectInput(surface: Surface?) = handler.post {
        val inp = directInputs.remove(surface) ?: return@post
        if (input === inp) input = null
        inp.surfaceTexture.setOnFrameAvailableListener(null)
        inp.surfaceTexture.release()
        inp.surface.release()
        egl?.let { it.makeCurrent(pbuffer); GLES20.glDeleteTextures(1, intArrayOf(inp.texture), 0) }
    }
    private val directInputs = HashMap<Surface?, Input>()

    // ---- Wi-Fi live view: the upright picture drawn into the stream encoder's surface, every frame

    private var streamWin: Surface? = null
    private var streamEs: EGLSurface = EGL14.EGL_NO_SURFACE
    private var streamW = 0
    private var streamH = 0

    /** Only draw the live-view stream while someone is watching (saves GPU work and heat). */
    @Volatile var streamActive = false
    private var streamCount = 0L

    /**
     * Sets (or with null, removes) the live-view surface. Waits until the GL thread has let go of the old one, so
     * the caller can release it straight after (releasing it while it's being drawn into crashed the app).
     */
    fun setStreamOutput(surface: Surface?, w: Int, h: Int) {
        val done = java.util.concurrent.CountDownLatch(1)
        val posted = handler.post {
            try {
                if (streamEs != EGL14.EGL_NO_SURFACE) { egl?.releaseSurface(streamEs); streamEs = EGL14.EGL_NO_SURFACE }
                streamWin = surface
                streamW = w
                streamH = h
            } finally { done.countDown() }
        }
        if (posted && android.os.Looper.myLooper() != handler.looper) done.await(1, java.util.concurrent.TimeUnit.SECONDS)
    }

    // ---- Webcam output: the upright picture into an H.264 encoder's surface, every frame, while a computer is connected

    private var webcamWin: Surface? = null
    private var webcamEs: EGLSurface = EGL14.EGL_NO_SURFACE
    private var webcamW = 0
    private var webcamH = 0
    @Volatile var webcamActive = false

    /** Sets (or with null, removes) the webcam encoder's surface. Waits for the GL thread like [setStreamOutput]. */
    fun setWebcamOutput(surface: Surface?, w: Int, h: Int) {
        val done = java.util.concurrent.CountDownLatch(1)
        val posted = handler.post {
            try {
                if (webcamEs != EGL14.EGL_NO_SURFACE) { egl?.releaseSurface(webcamEs); webcamEs = EGL14.EGL_NO_SURFACE }
                webcamWin = surface
                webcamW = w
                webcamH = h
            } finally { done.countDown() }
        }
        if (posted && android.os.Looper.myLooper() != handler.looper) done.await(1, java.util.concurrent.TimeUnit.SECONDS)
    }

    private fun drawWebcam(e: EglCore, inp: Input) {
        val win = webcamWin ?: return
        if (webcamEs == EGL14.EGL_NO_SURFACE) webcamEs = e.createWindowSurface(win)
        drawUpright(e, inp, webcamEs, webcamW, webcamH)
    }

    private fun drawStream(e: EglCore, inp: Input) {
        val win = streamWin ?: return
        if (streamEs == EGL14.EGL_NO_SURFACE) streamEs = e.createWindowSurface(win)
        drawUpright(e, inp, streamEs, streamW, streamH)
    }

    private fun drawDirect(e: EglCore, inp: Input) {
        val win = directWin ?: return
        if (directEs == EGL14.EGL_NO_SURFACE) directEs = e.createWindowSurface(win)
        drawUpright(e, inp, directEs, directW, directH, mirrorPreview)
    }

    /** The whole upright picture without stretching: fit inside [w]×[h], centred, black bars. */
    private fun drawUpright(e: EglCore, inp: Input, es: EGLSurface, directW: Int, directH: Int, mirror: Boolean = false) {
        e.makeCurrent(es)
        val sz = inp.size
        val uw = (if (uprightRotation % 180 == 90) sz.height else sz.width).toFloat()
        val uh = (if (uprightRotation % 180 == 90) sz.width else sz.height).toFloat()
        val k = minOf(directW / uw, directH / uh)
        val vw = (uw * k).toInt()
        val vh = (uh * k).toInt()
        GLES20.glClearColor(0f, 0f, 0f, 1f)
        GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT)
        GLES20.glViewport((directW - vw) / 2, (directH - vh) / 2, vw, vh)
        val m = TexMath.uprightToTexInput(uprightRotation, texMatrix)
        uprightProgram?.draw(inp.texture, texMatrix, if (mirror) TexMath.mul3(m, MIRROR_X) else m, flipY = false)
        e.swap(es)
    }

    override fun onInputSurface(request: SurfaceRequest) {
        if (released) { request.willNotProvideSurface(); return }
        val e = try { ensureGl() } catch (t: Throwable) {
            AppLog.e("GL", "EGL init failed", t)
            request.willNotProvideSurface()
            return
        }
        e.makeCurrent(pbuffer)
        val tex = GlUtil.createOesTexture()
        val size = request.resolution
        val st = SurfaceTexture(tex)
        st.setDefaultBufferSize(size.width, size.height)
        val surface = Surface(st)
        val inp = Input(tex, st, surface, size)
        input?.surfaceTexture?.setOnFrameAvailableListener(null)
        input = inp
        inputSize = size
        st.setOnFrameAvailableListener({ onFrame(inp) }, handler)
        AppLog.i("GL", "Camera stream into effect: ${size.width}x${size.height}")
        request.provideSurface(surface, executor) {
            st.setOnFrameAvailableListener(null)
            st.release()
            surface.release()
            egl?.let { eg ->
                eg.makeCurrent(pbuffer)
                GLES20.glDeleteTextures(1, intArrayOf(tex), 0)
            }
            if (input === inp) input = null
        }
    }

    override fun onOutputSurface(output: SurfaceOutput) {
        if (released) { output.close(); return }
        val e = try { ensureGl() } catch (t: Throwable) { output.close(); return }
        val surface = output.getSurface(executor) {
            outputs.remove(output)?.let { es -> egl?.releaseSurface(es) }
            output.close()
        }
        try {
            outputs[output] = e.createWindowSurface(surface)
            AppLog.i("GL", "Output ${output.size.width}x${output.size.height} targets=${output.targets}")
        } catch (t: Throwable) {
            AppLog.e("GL", "Output surface failed", t)
            output.close()
        }
    }

    private fun onFrame(inp: Input) {
        val e = egl ?: return
        if (released || input !== inp) return
        e.makeCurrent(pbuffer)
        try { inp.surfaceTexture.updateTexImage() } catch (t: Throwable) { return }
        inp.surfaceTexture.getTransformMatrix(texMatrix)
        val ts = inp.surfaceTexture.timestamp
        frameCount++
        val texInfo = TexMath.describe(texMatrix)
        if (texInfo != lastTexInfo) {
            lastTexInfo = texInfo
            AppLog.i("GL", "Camera texture arrives $texInfo (taken into account for the tracker image)")
        }

        val prog = previewProgram ?: return
        for ((out, es) in outputs) {
            try {
                e.makeCurrent(es)
                out.updateTransformMatrix(outMatrix, texMatrix)
                GLES20.glViewport(0, 0, out.size.width, out.size.height)
                prog.draw(inp.texture, outMatrix)
                e.setPresentationTime(es, ts)
                e.swap(es)
            } catch (t: Throwable) {
                AppLog.w("GL", "Drawing an output failed", t)
            }
        }

        if (directWin != null && outputs.isEmpty()) {
            try { drawDirect(e, inp) } catch (t: Throwable) { AppLog.w("GL", "Lens preview failed", t); directWin = null }
        }
        // Live view at 24 fps (every 5th camera frame skipped) and only while someone watches.
        if (streamWin != null && streamActive && (streamCount++ % 5L) != 4L) {
            try { drawStream(e, inp) } catch (t: Throwable) { AppLog.w("GL", "Live view frame failed", t); streamWin = null }
        }
        if (webcamWin != null && webcamActive) {
            try { drawWebcam(e, inp) } catch (t: Throwable) { AppLog.w("GL", "Webcam frame failed", t); webcamWin = null }
        }
        val sink = analysisSink
        if (sink != null && !sink.isBusy()) {
            try { renderAnalysis(e, inp, sink, ts) } catch (t: Throwable) { AppLog.w("GL", "Analysis frame failed", t) }
        }
        lapse?.let { l ->
            try { renderLapse(e, inp, l, ts) } catch (t: Throwable) { AppLog.w("GL", "Timelapse frame failed", t) }
        }
    }

    /** Size of the upright tracker image for a sensor-oriented input [size]. */
    fun uprightSize(size: Size, rotation: Int, longSide: Int): Size {
        val sw = size.width.coerceAtLeast(1)
        val sh = size.height.coerceAtLeast(1)
        val w: Int
        val h: Int
        if (sw >= sh) { w = longSide; h = longSide * sh / sw } else { w = longSide * sw / sh; h = longSide }
        val ew = w and 1.inv()
        val eh = h and 1.inv()
        return if (rotation % 180 == 90) Size(eh, ew) else Size(ew, eh)
    }

    private fun renderAnalysis(e: EglCore, inp: Input, sink: AnalysisSink, ts: Long) {
        val rot = uprightRotation
        val s = uprightSize(inp.size, rot, analysisLongSide)
        ensureFbo(s.width, s.height)
        e.makeCurrent(pbuffer)
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, fbo)
        GLES20.glViewport(0, 0, s.width, s.height)
        uprightProgram?.draw(inp.texture, texMatrix, TexMath.uprightToTexInput(rot, texMatrix), flipY = true)
        val buf = readBuffer ?: return
        buf.clear()
        GLES20.glReadPixels(0, 0, s.width, s.height, GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, buf)
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, 0)
        buf.rewind()
        sink.onFrame(buf, s.width, s.height, rot, ts)
    }

    private fun ensureFbo(w: Int, h: Int) {
        if (fbo != 0 && w == fboW && h == fboH) return
        if (fbo != 0) {
            GLES20.glDeleteFramebuffers(1, intArrayOf(fbo), 0)
            GLES20.glDeleteTextures(1, intArrayOf(fboTex), 0)
        }
        val t = IntArray(1)
        GLES20.glGenTextures(1, t, 0)
        fboTex = t[0]
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, fboTex)
        GLES20.glTexImage2D(GLES20.GL_TEXTURE_2D, 0, GLES20.GL_RGBA, w, h, 0, GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, null)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)
        val f = IntArray(1)
        GLES20.glGenFramebuffers(1, f, 0)
        fbo = f[0]
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, fbo)
        GLES20.glFramebufferTexture2D(GLES20.GL_FRAMEBUFFER, GLES20.GL_COLOR_ATTACHMENT0, GLES20.GL_TEXTURE_2D, fboTex, 0)
        val status = GLES20.glCheckFramebufferStatus(GLES20.GL_FRAMEBUFFER)
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, 0)
        if (status != GLES20.GL_FRAMEBUFFER_COMPLETE) AppLog.e("GL", "Analysis framebuffer incomplete: $status")
        fboW = w
        fboH = h
        readBuffer = ByteBuffer.allocateDirect(w * h * 4).order(ByteOrder.nativeOrder())
        AppLog.i("GL", "Tracker image ${w}x$h")
    }

    // ---------------------------------------------------------------- timelapse

    fun startLapse(encoder: LapseEncoder, intervalNs: Long, rotation: Int) {
        handler.post {
            lapseFrames = 0
            lapse = Lapse(encoder, intervalNs, rotation)
        }
    }

    fun stopLapse(onStopped: (LapseEncoder?) -> Unit) {
        handler.post {
            val l = lapse
            lapse = null
            if (l != null && l.surface != EGL14.EGL_NO_SURFACE) egl?.releaseSurface(l.surface)
            onStopped(l?.encoder)
        }
    }

    private fun renderLapse(e: EglCore, inp: Input, l: Lapse, ts: Long) {
        if (l.lastTs != Long.MIN_VALUE && ts - l.lastTs < l.intervalNs) return
        if (l.surface == EGL14.EGL_NO_SURFACE) l.surface = e.createWindowSurface(l.encoder.inputSurface)
        l.lastTs = ts
        e.makeCurrent(l.surface)
        GLES20.glViewport(0, 0, l.encoder.width, l.encoder.height)
        uprightProgram?.draw(inp.texture, texMatrix, TexMath.uprightToTexInput(l.rotation, texMatrix), flipY = false)
        e.setPresentationTime(l.surface, l.frames * 1_000_000_000L / 30L)
        e.swap(l.surface)
        l.frames++
        lapseFrames = l.frames
    }

    fun release() {
        handler.post {
            released = true
            lapse = null
            outputs.forEach { (o, s) -> egl?.releaseSurface(s); o.close() }
            outputs.clear()
            input?.surfaceTexture?.setOnFrameAvailableListener(null)
            egl?.let { e ->
                e.makeCurrent(pbuffer)
                if (fbo != 0) GLES20.glDeleteFramebuffers(1, intArrayOf(fbo), 0)
                if (fboTex != 0) GLES20.glDeleteTextures(1, intArrayOf(fboTex), 0)
                e.releaseSurface(pbuffer)
                e.release()
            }
            egl = null
            thread.quitSafely()
        }
    }
}

/** CameraX effect wrapper: routes the preview stream through [FrameProcessor]. */
class TrackingEffect(processor: FrameProcessor) :
    CameraEffect(CameraEffect.PREVIEW, processor.executor, processor, { t -> AppLog.e("Effect", "Camera effect error", t) })

/** Upright (u, v) → (1 − u, v), column-major 3×3: mirrors the selfie preview. */
private val MIRROR_X = floatArrayOf(-1f, 0f, 0f, 0f, 1f, 0f, 1f, 0f, 1f)
