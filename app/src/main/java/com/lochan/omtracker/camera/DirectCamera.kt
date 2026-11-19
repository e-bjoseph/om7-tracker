package com.lochan.omtracker.camera

import android.annotation.SuppressLint
import android.content.ContentValues
import android.content.Context
import android.graphics.ImageFormat
import android.graphics.SurfaceTexture
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CaptureRequest
import android.hardware.camera2.params.OutputConfiguration
import android.hardware.camera2.params.SessionConfiguration
import android.media.ImageReader
import android.media.MediaRecorder
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.ParcelFileDescriptor
import android.provider.MediaStore
import android.util.Range
import android.util.Size
import android.view.Surface
import com.lochan.omtracker.core.AppLog

/**
 * A lens the phone hides from the camera list (ultra-wide, telephoto), opened straight with Camera2. Its stream
 * goes into the same [FrameProcessor] as the main camera (preview, tracker, timelapse); video is recorded with
 * MediaRecorder from a full-size second stream, photos with an ImageReader.
 */
class DirectCamera(
    private val context: Context,
    val id: String,
    private val processor: FrameProcessor,
    private val photo: Boolean,
    private val onError: (String) -> Unit,
) {
    private val cm = context.getSystemService(CameraManager::class.java)
    val chars: CameraCharacteristics = cm.getCameraCharacteristics(id)
    private val thread = HandlerThread("direct-$id").apply { start() }
    private val handler = Handler(thread.looper)
    private var device: CameraDevice? = null
    private var session: CameraCaptureSession? = null
    private var input: Surface? = null
    private var recorder: MediaRecorder? = null
    private var recUri: Uri? = null
    private var recFd: ParcelFileDescriptor? = null
    private var jpeg: ImageReader? = null
    @Volatile var zoom = 1f; private set
    @Volatile private var closed = false
    private var retried = false
    var fps = 30
    var options: (CaptureRequest.Builder) -> Unit = {}

    val sensorOrientation: Int get() = chars.get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 90
    val zoomRange: Range<Float> get() =
        (if (Build.VERSION.SDK_INT >= 30) chars.get(CameraCharacteristics.CONTROL_ZOOM_RATIO_RANGE) else null) ?: Range(1f, 1f)
    val tanHalfLong: Float? get() {
        val f = chars.get(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS)?.firstOrNull() ?: return null
        val s = chars.get(CameraCharacteristics.SENSOR_INFO_PHYSICAL_SIZE) ?: return null
        return maxOf(s.width, s.height) / (2f * f)
    }

    private fun sizes(cls: Class<*>): List<Size> =
        chars.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)?.getOutputSizes(cls)?.toList() ?: emptyList()

    private fun best(all: List<Size>, aspect: Float, maxW: Int, maxH: Int): Size? =
        all.filter { kotlin.math.abs(it.width.toFloat() / it.height - aspect) < 0.02f && it.width <= maxW && it.height <= maxH }
            .maxByOrNull { it.width * it.height }

    val streamSize: Size get() = (if (photo) best(sizes(SurfaceTexture::class.java), 4f / 3f, 1600, 1200) else best(sizes(SurfaceTexture::class.java), 16f / 9f, 1920, 1080))
        ?: Size(1920, 1080)
    fun recordSize(uhd: Boolean): Size =
        best(sizes(MediaRecorder::class.java), 16f / 9f, if (uhd) 3840 else 1920, if (uhd) 2160 else 1080) ?: Size(1920, 1080)

    @SuppressLint("MissingPermission")
    fun open() = handler.post {
        // A lens closed a moment ago (fast lens switching) must be fully shut before the next one opens.
        lastClose?.await(1500, java.util.concurrent.TimeUnit.MILLISECONDS)
        if (!closed) openNow()
    }

    @SuppressLint("MissingPermission")
    private fun openNow() {
        val size = streamSize
        processor.openDirectInput(size) { surf ->
            input = surf
            if (photo) {
                val js = chars.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)?.getOutputSizes(ImageFormat.JPEG)
                    ?.filter { kotlin.math.abs(it.width.toFloat() / it.height - 4f / 3f) < 0.02f }?.maxByOrNull { it.width * it.height }
                if (js != null) jpeg = ImageReader.newInstance(js.width, js.height, ImageFormat.JPEG, 2)
            }
            try {
                cm.openCamera(id, object : CameraDevice.StateCallback() {
                    override fun onOpened(d: CameraDevice) {
                        if (closed) { d.close(); return }
                        device = d
                        AppLog.i(TAG, "Lens $id open, stream ${size.width}x${size.height}, distortion correction modes ${if (Build.VERSION.SDK_INT >= 28) chars.get(CameraCharacteristics.DISTORTION_CORRECTION_AVAILABLE_MODES)?.joinToString() else "-"}")
                        startSession(null)
                    }
                    override fun onDisconnected(d: CameraDevice) { d.close(); device = null; if (!closed) onError("Lens $id disconnected") }
                    override fun onError(d: CameraDevice, e: Int) { d.close(); device = null; onError("Lens $id error $e") }
                }, handler)
            } catch (t: Throwable) {
                onError("Lens $id: ${t.message}")
            }
        }
    }

    private fun startSession(rec: Surface?, then: () -> Unit = {}) {
        val d = device ?: return
        val inp = input ?: return
        session?.close()
        session = null
        val outs = listOfNotNull(inp, rec, jpeg?.surface).map { OutputConfiguration(it) }
        val cfg = SessionConfiguration(SessionConfiguration.SESSION_REGULAR, outs, { handler.post(it) }, object : CameraCaptureSession.StateCallback() {
            override fun onConfigured(s: CameraCaptureSession) {
                if (closed) { s.close(); return }
                session = s
                repeat()
                then()
            }
            override fun onConfigureFailed(s: CameraCaptureSession) {
                if (retried) { onError("Lens $id: session failed"); return }
                retried = true
                AppLog.w(TAG, "Lens $id: session failed, trying again")
                handler.postDelayed({ startSession(rec, then) }, 500)
            }
        })
        try { d.createCaptureSession(cfg) } catch (t: Throwable) { onError("Lens $id: ${t.message}") }
    }

    private fun request(template: Int): CaptureRequest.Builder? {
        val d = device ?: return null
        val b = d.createCaptureRequest(template)
        input?.let { b.addTarget(it) }
        recorder?.surface?.let { b.addTarget(it) }
        b.set(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, Range(fps, fps))
        b.set(CaptureRequest.EDGE_MODE, CaptureRequest.EDGE_MODE_HIGH_QUALITY)
        b.set(CaptureRequest.NOISE_REDUCTION_MODE, CaptureRequest.NOISE_REDUCTION_MODE_HIGH_QUALITY)
        // Straighten the ultra-wide's bent edges (the phone's own app does this; it's off unless asked for).
        if (Build.VERSION.SDK_INT >= 28 && chars.get(CameraCharacteristics.DISTORTION_CORRECTION_AVAILABLE_MODES)?.contains(CaptureRequest.DISTORTION_CORRECTION_MODE_HIGH_QUALITY) == true)
            b.set(CaptureRequest.DISTORTION_CORRECTION_MODE, CaptureRequest.DISTORTION_CORRECTION_MODE_HIGH_QUALITY)
        b.set(CaptureRequest.CONTROL_AF_MODE, if (recorder != null || !photo) CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_VIDEO else CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE)
        if (Build.VERSION.SDK_INT >= 30) b.set(CaptureRequest.CONTROL_ZOOM_RATIO, zoom)
        options(b)
        return b
    }

    private fun repeat() {
        val s = session ?: return
        val b = request(if (recorder != null) CameraDevice.TEMPLATE_RECORD else CameraDevice.TEMPLATE_PREVIEW) ?: return
        try { s.setRepeatingRequest(b.build(), null, handler) } catch (t: Throwable) { AppLog.w(TAG, "Lens $id request failed: ${t.message}") }
    }

    fun setZoom(z: Float) {
        zoom = z.coerceIn(zoomRange.lower, zoomRange.upper)
        handler.post { repeat() }
    }

    fun refresh() = handler.post { repeat() }

    /** Starts recording; [rotation] is the clockwise turn that makes the picture upright. */
    fun startRecording(uhd: Boolean, bitrate: Int, audio: Boolean, rotation: Int, name: String, hevc: Boolean, started: (Boolean) -> Unit) = handler.post {
        try {
            val size = recordSize(uhd)
            val values = ContentValues().apply {
                put(MediaStore.MediaColumns.DISPLAY_NAME, name)
                put(MediaStore.MediaColumns.MIME_TYPE, "video/mp4")
                put(MediaStore.MediaColumns.RELATIVE_PATH, "Movies/OMTracker")
                put(MediaStore.MediaColumns.IS_PENDING, 1)
            }
            val uri = context.contentResolver.insert(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, values) ?: throw IllegalStateException("no media uri")
            val fd = context.contentResolver.openFileDescriptor(uri, "rw") ?: throw IllegalStateException("no file")
            val r = if (Build.VERSION.SDK_INT >= 31) MediaRecorder(context) else @Suppress("DEPRECATION") MediaRecorder()
            if (audio) r.setAudioSource(MediaRecorder.AudioSource.CAMCORDER)
            r.setVideoSource(MediaRecorder.VideoSource.SURFACE)
            r.setOutputFormat(MediaRecorder.OutputFormat.MPEG_4)
            r.setOutputFile(fd.fileDescriptor)
            r.setVideoEncoder(if (hevc) MediaRecorder.VideoEncoder.HEVC else MediaRecorder.VideoEncoder.H264)
            r.setVideoSize(size.width, size.height)
            r.setVideoFrameRate(fps)
            r.setVideoEncodingBitRate(bitrate)
            if (audio) {
                r.setAudioEncoder(MediaRecorder.AudioEncoder.AAC)
                r.setAudioSamplingRate(48000)
                r.setAudioEncodingBitRate(192_000)
            }
            r.setOrientationHint(rotation)
            r.prepare()
            recorder = r
            recUri = uri
            recFd = fd
            startSession(r.surface) {
                try {
                    r.start()
                    AppLog.i(TAG, "Lens $id recording ${size.width}x${size.height} $fps fps ${if (hevc) "HEVC" else "H.264"} ${bitrate / 1_000_000} Mbps")
                    started(true)
                } catch (t: Throwable) {
                    AppLog.e(TAG, "Lens $id record start failed", t)
                    cleanupRecorder(false)
                    started(false)
                }
            }
        } catch (t: Throwable) {
            AppLog.e(TAG, "Lens $id recording failed", t)
            cleanupRecorder(false)
            started(false)
        }
    }

    fun stopRecording(done: (Uri?) -> Unit) = handler.post {
        val r = recorder ?: run { done(null); return@post }
        val ok = try { session?.stopRepeating(); r.stop(); true } catch (t: Throwable) { AppLog.w(TAG, "Lens $id stop: ${t.message}"); false }
        val uri = recUri
        cleanupRecorder(ok)
        startSession(null)
        done(if (ok) uri else null)
    }

    private fun cleanupRecorder(keep: Boolean) {
        try { recorder?.release() } catch (_: Throwable) {}
        recorder = null
        try { recFd?.close() } catch (_: Throwable) {}
        recFd = null
        recUri?.let { u ->
            if (keep) context.contentResolver.update(u, ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) }, null, null)
            else context.contentResolver.delete(u, null, null)
        }
        recUri = null
    }

    /** One JPEG, turned upright with [rotation], saved to [relativePath]. */
    fun takePhoto(rotation: Int, relativePath: String, name: String, done: (Uri?) -> Unit) = handler.post {
        val r = jpeg
        val s = session
        val b = request(CameraDevice.TEMPLATE_STILL_CAPTURE)
        if (r == null || s == null || b == null) { done(null); return@post }
        b.addTarget(r.surface)
        b.set(CaptureRequest.JPEG_ORIENTATION, rotation)
        b.set(CaptureRequest.JPEG_QUALITY, 95.toByte())
        r.setOnImageAvailableListener({ rd ->
            val img = rd.acquireLatestImage() ?: return@setOnImageAvailableListener
            val uri = try {
                val buf = img.planes[0].buffer
                val bytes = ByteArray(buf.remaining()).also { buf.get(it) }
                val values = ContentValues().apply {
                    put(MediaStore.MediaColumns.DISPLAY_NAME, name)
                    put(MediaStore.MediaColumns.MIME_TYPE, "image/jpeg")
                    put(MediaStore.MediaColumns.RELATIVE_PATH, relativePath)
                }
                context.contentResolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values)?.also { u ->
                    context.contentResolver.openOutputStream(u)?.use { it.write(bytes) }
                }
            } catch (t: Throwable) { AppLog.e(TAG, "Lens $id photo failed", t); null } finally { img.close() }
            rd.setOnImageAvailableListener(null, null)
            done(uri)
        }, handler)
        try { s.capture(b.build(), null, handler) } catch (t: Throwable) { done(null) }
    }

    fun close() {
        closed = true
        val latch = java.util.concurrent.CountDownLatch(1)
        lastClose = latch
        handler.post {
            if (recorder != null) { try { recorder?.stop() } catch (_: Throwable) {}; cleanupRecorder(true) }
            try { session?.close() } catch (_: Throwable) {}
            session = null
            try { device?.close() } catch (_: Throwable) {}
            device = null
            latch.countDown()
            jpeg?.close()
            jpeg = null
            processor.closeDirectInput(input)
            input = null
            thread.quitSafely()
        }
    }

    companion object {
        private const val TAG = "Camera"
        @Volatile private var lastClose: java.util.concurrent.CountDownLatch? = null
    }
}
