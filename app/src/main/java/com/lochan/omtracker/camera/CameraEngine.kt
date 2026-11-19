package com.lochan.omtracker.camera

import android.annotation.SuppressLint
import android.content.ContentValues
import android.content.Context
import android.content.pm.PackageManager
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CaptureRequest
import android.hardware.camera2.params.MeteringRectangle
import android.net.Uri
import android.os.Build
import android.os.SystemClock
import android.provider.MediaStore
import android.util.Range
import android.util.Size
import android.view.Surface
import androidx.camera.camera2.interop.Camera2CameraControl
import androidx.camera.camera2.interop.Camera2CameraInfo
import androidx.camera.camera2.interop.Camera2Interop
import androidx.camera.camera2.interop.CaptureRequestOptions
import androidx.camera.camera2.interop.ExperimentalCamera2Interop
import androidx.camera.core.AspectRatio
import androidx.camera.core.Camera
import androidx.camera.core.CameraSelector
import androidx.camera.core.DynamicRange
import androidx.camera.core.FocusMeteringAction
import androidx.camera.core.ImageCapture
import androidx.camera.core.ImageCaptureException
import androidx.camera.core.Preview
import androidx.camera.core.UseCaseGroup
import androidx.camera.core.ZoomState
import androidx.camera.core.resolutionselector.AspectRatioStrategy
import androidx.camera.core.resolutionselector.ResolutionSelector
import androidx.camera.core.resolutionselector.ResolutionStrategy
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.video.FallbackStrategy
import androidx.camera.video.MediaStoreOutputOptions
import androidx.camera.video.Quality
import androidx.camera.video.QualitySelector
import androidx.camera.video.Recorder
import androidx.camera.video.Recording
import androidx.camera.video.VideoCapture
import androidx.camera.video.VideoRecordEvent
import androidx.camera.view.PreviewView
import androidx.core.content.ContextCompat
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LiveData
import androidx.lifecycle.Observer
import com.lochan.omtracker.core.AppLog
import com.lochan.omtracker.core.AppSettings
import com.lochan.omtracker.core.SettingsStore
import com.lochan.omtracker.tracking.NRect
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.TimeUnit

enum class CaptureMode(val label: String) {
    PANO("PANO"),
    PHOTO("PHOTO"),
    VIDEO("VIDEO"),
    DYNAMIC_ZOOM("DYNAMICZOOM"),
    TIMELAPSE("TIMELAPSE"),
    HYPERLAPSE("HYPERLAPSE"),
    MOTIONLAPSE("MOTIONLAPSE");

    val isPhoto: Boolean get() = this == PHOTO || this == PANO
    val isLapse: Boolean get() = this == TIMELAPSE || this == HYPERLAPSE || this == MOTIONLAPSE
}

data class ManualControls(
    val iso: Int? = null,
    val shutterNs: Long? = null,
    val focusDiopters: Float? = null,
    val awbMode: Int = CaptureRequest.CONTROL_AWB_MODE_AUTO,
)

data class ManualCaps(val isoMin: Int, val isoMax: Int, val expMinNs: Long, val expMaxNs: Long, val minFocusDiopters: Float)

data class CameraUiState(
    val bound: Boolean = false,
    val error: String? = null,
    val recording: Boolean = false,
    val lapse: Boolean = false,
    val recordStartMs: Long = 0,
    val recordedMs: Long = 0,
    val audioLevel: Float = 0f,
    val lastMedia: Uri? = null,
    val zoom: Float = 1f,
    val minZoom: Float = 1f,
    val maxZoom: Float = 1f,
    val videoLabel: String = "",
    val evIndex: Int = 0,
    val evMin: Int = 0,
    val evMax: Int = 0,
    val evStep: Float = 0f,
    val manual: ManualControls = ManualControls(),
    val caps: ManualCaps? = null,
    val direct: Boolean = false,
    val lensFactor: Float = 1f,
)

/** Owns CameraX: binds the right use cases per mode, records, takes photos, exposes zoom/focus/pro controls. */
@androidx.annotation.OptIn(ExperimentalCamera2Interop::class)
class CameraEngine(private val context: Context, private val settings: SettingsStore) {
    val processor = FrameProcessor()
    private val effect = TrackingEffect(processor)
    private val mainExecutor = ContextCompat.getMainExecutor(context)
    private var provider: ProcessCameraProvider? = null
    private var camera: Camera? = null
    private var preview: Preview? = null
    private var videoCapture: VideoCapture<Recorder>? = null
    private var imageCapture: ImageCapture? = null
    private var recording: Recording? = null
    private var lapseEncoder: LapseEncoder? = null
    private var zoomLive: LiveData<ZoomState>? = null
    private var direct: DirectCamera? = null
    private var extensions: androidx.camera.extensions.ExtensionsManager? = null
    private var directPreview: Triple<Surface, Int, Int>? = null
    @Volatile var lensFactor = 1f; private set
    private var lensKey: String? = null
    /** Asked to change lens for a zoom level (key, zoom); the owner of the lens choice rebinds. */
    var onLensWanted: ((String?, Float) -> Unit)? = null
    /** Zoom to set once the next bind is done (after a lens change). */
    @Volatile var pendingZoom: Float? = null
    private val zoomObserver = Observer<ZoomState> { z ->
        zoomRatio = z.zoomRatio
        publishZoom(z.minZoomRatio, z.maxZoomRatio)
    }

    val state = MutableStateFlow(CameraUiState())
    var lensFacing = CameraSelector.LENS_FACING_BACK
        private set
    var mode = CaptureMode.VIDEO
        private set
    @Volatile var displayRotation = Surface.ROTATION_90
        private set
    @Volatile private var tanHalfLongBase = 0.62f
    @Volatile private var zoomRatio = 1f
    @Volatile private var zoomTarget = 1f
    @Volatile private var zoomTargetAtMs = 0L
    private var sensorOrientation = 90

    // ---------------------------------------------------------------- binding

    fun bind(owner: LifecycleOwner, previewView: PreviewView, mode: CaptureMode, lensFacing: Int, lensKey: String? = null) {
        lastBind = { bind(owner, previewView, mode, lensFacing, lensKey) }
        hookLifecycle(owner)
        val future = ProcessCameraProvider.getInstance(context)
        future.addListener({
            try {
                provider = future.get()
                if (settings.value.nightPhoto && extensions == null) {
                    val ef = androidx.camera.extensions.ExtensionsManager.getInstanceAsync(context, provider!!)
                    ef.addListener({
                        extensions = try { ef.get() } catch (t: Throwable) { null }
                        try { doBind(owner, previewView, mode, lensFacing, lensKey) } catch (t: Throwable) {
                            AppLog.e(TAG, "Camera bind failed", t)
                            state.update { it.copy(bound = false, error = "Camera error: ${t.message}") }
                        }
                    }, mainExecutor)
                    return@addListener
                }
                doBind(owner, previewView, mode, lensFacing, lensKey)
                pendingZoom?.let { z -> pendingZoom = null; android.os.Handler(android.os.Looper.getMainLooper()).postDelayed({ setZoom(z) }, 400) }
            } catch (t: Throwable) {
                AppLog.e(TAG, "Camera bind failed", t)
                state.update { it.copy(bound = false, error = "Camera error: ${t.message}") }
            }
        }, mainExecutor)
    }

    private fun doBind(owner: LifecycleOwner, previewView: PreviewView, mode: CaptureMode, lensFacing: Int, lensKey: String?) {
        val p = provider ?: return
        if (recording != null || lapseEncoder != null) stopRecording()
        this.mode = mode
        this.lensFacing = lensFacing
        zoomLive?.removeObserver(zoomObserver)
        p.unbindAll()
        direct?.close()
        direct = null
        this.lensKey = lensKey
        val lens = lensKey?.let { k -> lenses().firstOrNull { it.key == k } }
        lensFactor = lens?.factor ?: 1f
        val main = if (lens == null && mode == CaptureMode.VIDEO && settings.value.hevc)
            lenses().firstOrNull { it.facing == lensFacing && !it.hidden && it.physicalId == null } else null
        if (main != null) {
            bindDirect(main, mode)
            return
        }
        if (lens?.hidden == true) {
            if (mode == CaptureMode.VIDEO || mode == CaptureMode.PHOTO || mode == CaptureMode.DYNAMIC_ZOOM) {
                bindDirect(lens, mode)
                return
            }
            AppLog.w(TAG, "${lens.label} works in photo and video only, using the main lens for $mode")
            lensFactor = 1f
            this.lensKey = null
        }
        preview = null
        videoCapture = null
        imageCapture = null

        val cfg = settings.value
        val rot = displayRotation
        var selector = selectorFor(lensFacing, lensKey)
        if (!p.hasCamera(selector)) {
            AppLog.w(TAG, "Lens $lensKey not available, using the default one")
            selector = selectorFor(lensFacing, null)
            lensFactor = 1f
        }
        if (!p.hasCamera(selector)) {
            state.update { it.copy(bound = false, error = "No camera for this lens") }
            return
        }
        val isVideo = mode == CaptureMode.VIDEO || mode == CaptureMode.DYNAMIC_ZOOM
        var fps = if (isVideo) cfg.video.fps else 30
        if (fps != 30 && !supportsFps(p, selector, fps)) {
            AppLog.w(TAG, "$fps fps not supported here, using 30")
            fps = 30
        }
        // Lock video to a constant frame rate (e.g. 30–30) so the camera never drops to 15–24 fps indoors,
        // which shows up as stutter. Slightly darker in very dim light, but every frame is evenly spaced.
        val lock: Int? = if (isVideo && supportsFps(p, selector, fps)) fps else null

        val group = UseCaseGroup.Builder()
        val pv = when {
            mode.isPhoto -> buildPreview(AspectRatio.RATIO_4_3, null, rot, null)
            mode.isLapse -> buildPreview(AspectRatio.RATIO_16_9, Size(3840, 2160), rot, null)
            else -> buildPreview(AspectRatio.RATIO_16_9, null, rot, lock)
        }
        group.addUseCase(pv)
        when {
            mode.isPhoto -> {
                val ic = ImageCapture.Builder()
                    .setCaptureMode(ImageCapture.CAPTURE_MODE_MINIMIZE_LATENCY)
                    .setResolutionSelector(ResolutionSelector.Builder().setAspectRatioStrategy(AspectRatioStrategy.RATIO_4_3_FALLBACK_AUTO_STRATEGY).build())
                    .setTargetRotation(rot)
                    .build()
                imageCapture = ic
                group.addUseCase(ic)
            }
            mode.isLapse -> Unit
            else -> {
                val vc = buildVideo(cfg, rot, fps, lock)
                videoCapture = vc
                group.addUseCase(vc)
            }
        }
        group.addEffect(effect)
        pv.setSurfaceProvider(previewView.surfaceProvider)
        preview = pv

        val night = mode == CaptureMode.PHOTO && cfg.nightPhoto
        val ext = extensions
        val bindSel = if (night && ext != null && ext.isExtensionAvailable(selector, androidx.camera.extensions.ExtensionMode.NIGHT))
            ext.getExtensionEnabledCameraSelector(selector, androidx.camera.extensions.ExtensionMode.NIGHT) else selector
        val cam = try {
            p.bindToLifecycle(owner, bindSel, group.build())
        } catch (t: Throwable) {
            if (bindSel === selector) throw t
            // Night mode can't run with our tracking effect: bind it plain (tracking pauses in Night photo).
            AppLog.w(TAG, "Night mode without tracking: ${t.message}")
            p.unbindAll()
            val g2 = UseCaseGroup.Builder().addUseCase(pv)
            imageCapture?.let { g2.addUseCase(it) }
            p.bindToLifecycle(owner, bindSel, g2.build())
        }
        if (bindSel !== selector) AppLog.i(TAG, "Night mode on")
        camera = cam
        readCharacteristics(cam)
        zoomLive = cam.cameraInfo.zoomState.also { it.observe(owner, zoomObserver) }
        val ex = cam.cameraInfo.exposureState
        updateUprightRotation()
        state.update {
            it.copy(
                bound = true,
                direct = false,
                error = null,
                videoLabel = describe(cfg, mode, fps),
                evIndex = ex.exposureCompensationIndex,
                evMin = ex.exposureCompensationRange.lower,
                evMax = ex.exposureCompensationRange.upper,
                evStep = ex.exposureCompensationStep.toFloat(),
                caps = readCaps(cam),
            )
        }
        applyManual(state.value.manual)
        AppLog.i(TAG, "Bound $mode, lens=$lensFacing, rotation=$rot, fps=$fps${if (lock != null) " (locked)" else ""}")
    }

    private fun buildPreview(ratio: Int, size: Size?, rot: Int, lockFps: Int?): Preview {
        val rs = ResolutionSelector.Builder().setAspectRatioStrategy(AspectRatioStrategy(ratio, AspectRatioStrategy.FALLBACK_RULE_AUTO))
        if (size != null) rs.setResolutionStrategy(ResolutionStrategy(size, ResolutionStrategy.FALLBACK_RULE_CLOSEST_LOWER_THEN_HIGHER))
        val b = Preview.Builder().setResolutionSelector(rs.build()).setTargetRotation(rot)
        b.setPreviewStabilizationEnabled(false)
        if (lockFps != null) Camera2Interop.Extender(b).setCaptureRequestOption(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, Range(lockFps, lockFps))
        sharp(Camera2Interop.Extender(b))
        return b.build()
    }

    private fun buildVideo(cfg: AppSettings, rot: Int, fps: Int, lockFps: Int?): VideoCapture<Recorder> {
        val quality = if (cfg.video.uhd) Quality.UHD else Quality.FHD
        val qs = QualitySelector.from(quality, FallbackStrategy.lowerQualityOrHigherThan(Quality.FHD))
        val rb = Recorder.Builder().setQualitySelector(qs)
        if (cfg.highBitrate) rb.setTargetVideoEncodingBitRate(if (cfg.video.uhd) 80_000_000 else if (fps == 60) 40_000_000 else 24_000_000)
        val vb = VideoCapture.Builder(rb.build()).setTargetRotation(rot).setVideoStabilizationEnabled(false)
        if (lockFps != null) Camera2Interop.Extender(vb).setCaptureRequestOption(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, Range(lockFps, lockFps))
        sharp(Camera2Interop.Extender(vb))
        return vb.build()
    }

    /** Best-quality sharpening and noise cleanup, and optical stabilisation (fine on a gimbal: it only damps shake). */
    private fun <T> sharp(e: Camera2Interop.Extender<T>) {
        e.setCaptureRequestOption(CaptureRequest.EDGE_MODE, CaptureRequest.EDGE_MODE_HIGH_QUALITY)
        e.setCaptureRequestOption(CaptureRequest.NOISE_REDUCTION_MODE, CaptureRequest.NOISE_REDUCTION_MODE_HIGH_QUALITY)
        e.setCaptureRequestOption(CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE, CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE_ON)
        e.setCaptureRequestOption(CaptureRequest.TONEMAP_MODE, CaptureRequest.TONEMAP_MODE_HIGH_QUALITY)
    }

    /**
     * Lens test: tries to open each hidden camera id directly (Camera2, one at a time, with our camera paused)
     * and logs whether the phone allows it. [done] runs on the main thread afterwards so the caller can rebind.
     */
    /** Logs which phone-maker modes (HDR, Night, …) and which HDR video formats this phone gives apps. */
    fun checkExtras() {
        val p = provider ?: return
        val f = androidx.camera.extensions.ExtensionsManager.getInstanceAsync(context, p)
        f.addListener({
            try {
                val em = f.get()
                val modes = mapOf(
                    "HDR" to androidx.camera.extensions.ExtensionMode.HDR, "Night" to androidx.camera.extensions.ExtensionMode.NIGHT,
                    "Bokeh" to androidx.camera.extensions.ExtensionMode.BOKEH, "Face retouch" to androidx.camera.extensions.ExtensionMode.FACE_RETOUCH,
                    "Auto" to androidx.camera.extensions.ExtensionMode.AUTO,
                )
                for ((name, sel) in listOf("back" to CameraSelector.DEFAULT_BACK_CAMERA, "front" to CameraSelector.DEFAULT_FRONT_CAMERA)) {
                    val ok = modes.filter { em.isExtensionAvailable(sel, it.value) }.keys
                    AppLog.i(TAG, "Extensions ($name): ${if (ok.isEmpty()) "none" else ok.joinToString()}")
                }
            } catch (t: Throwable) { AppLog.i(TAG, "Extensions: not available (${t.message})") }
            try {
                val info = camera?.cameraInfo ?: return@addListener
                val caps = Recorder.getVideoCapabilities(info)
                AppLog.i(TAG, "Video dynamic ranges: ${caps.supportedDynamicRanges.joinToString { "${it.encoding}/${it.bitDepth}bit" }} (encoding 1=SDR, 2=HDR unspecified, 3=HLG, 4=HDR10, 5=HDR10+)")
                caps.supportedDynamicRanges.forEach { dr -> AppLog.i(TAG, "  ${dr.encoding}/${dr.bitDepth}: ${caps.getSupportedQualities(dr).joinToString()}") }
            } catch (t: Throwable) { AppLog.i(TAG, "Video dynamic ranges: unknown (${t.message})") }
        }, mainExecutor)
    }

    fun probeHiddenLenses(ids: List<String>, done: () -> Unit) {
        provider?.unbindAll()
        val cm = context.getSystemService(CameraManager::class.java)
        val handler = android.os.Handler(android.os.Looper.getMainLooper())
        fun next(i: Int) {
            if (i >= ids.size) { done(); return }
            val id = ids[i]
            try {
                cm.openCamera(id, object : android.hardware.camera2.CameraDevice.StateCallback() {
                    override fun onOpened(d: android.hardware.camera2.CameraDevice) {
                        AppLog.i(TAG, "Lens test: camera $id OPENS"); d.close(); handler.postDelayed({ next(i + 1) }, 300)
                    }
                    override fun onDisconnected(d: android.hardware.camera2.CameraDevice) { d.close() }
                    override fun onError(d: android.hardware.camera2.CameraDevice, e: Int) {
                        AppLog.i(TAG, "Lens test: camera $id refused (error $e)"); d.close(); handler.postDelayed({ next(i + 1) }, 300)
                    }
                }, handler)
            } catch (t: Throwable) {
                AppLog.i(TAG, "Lens test: camera $id blocked (${t.javaClass.simpleName}: ${t.message})"); handler.post { next(i + 1) }
            }
        }
        next(0)
    }

    private fun supportsFps(p: ProcessCameraProvider, selector: CameraSelector, fps: Int): Boolean = try {
        val info = selector.filter(p.availableCameraInfos).firstOrNull()
        val ranges = info?.let { Camera2CameraInfo.from(it).getCameraCharacteristic(CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES) }
        ranges?.any { it.lower == fps && it.upper == fps } == true
    } catch (t: Throwable) {
        false
    }

    private fun describe(cfg: AppSettings, mode: CaptureMode, fps: Int): String = when {
        mode.isPhoto -> "Photo 4:3"
        mode.isLapse -> "Lapse ≤4K"
        else -> (if (cfg.video.uhd) "4K" else "1080p") + " $fps"
    }

    private fun readCharacteristics(cam: Camera) {
        val c2 = Camera2CameraInfo.from(cam.cameraInfo)
        sensorOrientation = c2.getCameraCharacteristic(CameraCharacteristics.SENSOR_ORIENTATION) ?: 90
        val focal = c2.getCameraCharacteristic(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS)?.firstOrNull()
        val phys = c2.getCameraCharacteristic(CameraCharacteristics.SENSOR_INFO_PHYSICAL_SIZE)
        if (focal != null && phys != null && focal > 0f) tanHalfLongBase = maxOf(phys.width, phys.height) / (2f * focal)
    }

    private fun readCaps(cam: Camera): ManualCaps? = try {
        val c2 = Camera2CameraInfo.from(cam.cameraInfo)
        val iso = c2.getCameraCharacteristic(CameraCharacteristics.SENSOR_INFO_SENSITIVITY_RANGE)
        val exp = c2.getCameraCharacteristic(CameraCharacteristics.SENSOR_INFO_EXPOSURE_TIME_RANGE)
        val focus = c2.getCameraCharacteristic(CameraCharacteristics.LENS_INFO_MINIMUM_FOCUS_DISTANCE) ?: 0f
        if (iso != null && exp != null) ManualCaps(iso.lower, iso.upper, exp.lower, exp.upper, focus) else null
    } catch (t: Throwable) {
        null
    }

    // ---------------------------------------------------------------- orientation & optics

    fun setDisplayRotation(rotation: Int) {
        displayRotation = rotation
        preview?.targetRotation = rotation
        videoCapture?.targetRotation = rotation
        imageCapture?.targetRotation = rotation
        updateUprightRotation()
    }

    fun updateUprightRotation() {
        val deg = when (displayRotation) {
            Surface.ROTATION_90 -> 90
            Surface.ROTATION_180 -> 180
            Surface.ROTATION_270 -> 270
            else -> 0
        }
        val base = if (lensFacing == CameraSelector.LENS_FACING_FRONT) (sensorOrientation + deg) % 360 else (sensorOrientation - deg + 360) % 360
        processor.uprightRotation = (base + settings.value.analysisRotationOffset) % 360
    }

    /** tan(half of the field of view) along the long side of the frame, at the current zoom. */
    fun tanHalfLong(): Float = tanHalfLongBase / zoomRatio.coerceAtLeast(0.3f)

    fun currentZoom(): Float = zoomRatio * lensFactor

    /** If another lens on this side suits zoom [ratio] better (and we're not recording), asks for it: true. */
    fun switchFor(ratio: Float): Boolean {
        if (state.value.recording) return false
        val side = sideLenses()
        if (side.size < 2) return false
        val want = side.filter { it.factor <= ratio * 1.04f }.maxByOrNull { it.factor } ?: side.minBy { it.factor }
        val main = side.firstOrNull { !it.hidden }?.key
        val cur = lensKey ?: main
        if (want.key == cur || (!want.hidden && direct == null)) return false
        AppLog.i(TAG, "Zoom %.1f×: switching to ${want.label}".format(ratio))
        pendingZoom = ratio
        onLensWanted?.invoke(if (want.hidden) want.key else null, ratio)
        return true
    }

    /**
     * Sets the zoom the user sees (lens factor × digital zoom). With [switchLens] (a zoom stop, not a held
     * slider) and while not recording, picks the lens that suits it best: the longest one not past the zoom.
     */
    fun setZoom(ratio: Float, switchLens: Boolean = false) {
        if (switchLens && switchFor(ratio)) return
        val digital = (ratio / lensFactor).coerceIn(digitalMin, maxOf(digitalMin, digitalMax))
        zoomTarget = digital * lensFactor
        zoomTargetAtMs = SystemClock.uptimeMillis()
        val d = direct
        if (d != null) {
            d.setZoom(digital)
            zoomRatio = d.zoom
            state.update { it.copy(zoom = zoomRatio * lensFactor) }
        } else {
            camera?.cameraControl?.setZoomRatio(digital)
        }
    }

    /**
     * Multiplies the zoom. Calls in quick succession (a held zoom slider, 30 a second) build on the last ratio
     * asked for: the camera reports its zoom a frame or two late, and building on that made zooming stutter.
     */
    fun zoomBy(factor: Float) = setZoom(zoomNow() * factor)

    fun focusAt(previewView: PreviewView, x: Float, y: Float, lock: Boolean) {
        val cam = camera ?: return
        val pt = previewView.meteringPointFactory.createPoint(x, y)
        val b = FocusMeteringAction.Builder(pt, FocusMeteringAction.FLAG_AF or FocusMeteringAction.FLAG_AE)
        if (lock) b.disableAutoCancel() else b.setAutoCancelDuration(4, TimeUnit.SECONDS)
        cam.cameraControl.startFocusAndMetering(b.build())
    }

    fun setEv(index: Int) {
        camera?.cameraControl?.setExposureCompensationIndex(index)
        state.update { it.copy(evIndex = index) }
        direct?.refresh()
    }

    @Volatile private var subjectRegion: NRect? = null

    /**
     * Points continuous autofocus and auto-exposure at [r] (upright tracker-image coordinates), or back to the
     * camera's own choice with null. Only the regions change, nothing is triggered or locked, so focus keeps
     * following as the subject moves. Skipped for anything set manually in Pro.
     */
    fun meterSubject(r: NRect?) {
        if (r == subjectRegion) return
        subjectRegion = r
        pushOptions()
    }

    fun applyManual(m: ManualControls) {
        state.update { it.copy(manual = m) }
        pushOptions()
    }

    /** Manual Pro settings plus the subject's focus/exposure regions, as one set of Camera2 options. */
    private fun pushOptions() {
        direct?.let { it.refresh(); return }
        val cam = camera ?: return
        val m = state.value.manual
        val effect = settings.value.colorEffect
        val b = CaptureRequestOptions.Builder()
        if (m.iso != null || m.shutterNs != null) {
            b.setCaptureRequestOption(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_OFF)
            b.setCaptureRequestOption(CaptureRequest.SENSOR_SENSITIVITY, m.iso ?: 200)
            b.setCaptureRequestOption(CaptureRequest.SENSOR_EXPOSURE_TIME, m.shutterNs ?: 16_666_667L)
        }
        if (m.focusDiopters != null) {
            b.setCaptureRequestOption(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_OFF)
            b.setCaptureRequestOption(CaptureRequest.LENS_FOCUS_DISTANCE, m.focusDiopters)
        }
        if (m.awbMode != CaptureRequest.CONTROL_AWB_MODE_AUTO) b.setCaptureRequestOption(CaptureRequest.CONTROL_AWB_MODE, m.awbMode)
        if (effect != 0) b.setCaptureRequestOption(CaptureRequest.CONTROL_EFFECT_MODE, effect)
        subjectRegion?.let { r ->
            val c2 = Camera2CameraInfo.from(cam.cameraInfo)
            val reg = sensorRegion(c2, r)
            if (reg != null) {
                val maxAf = c2.getCameraCharacteristic(CameraCharacteristics.CONTROL_MAX_REGIONS_AF) ?: 0
                val maxAe = c2.getCameraCharacteristic(CameraCharacteristics.CONTROL_MAX_REGIONS_AE) ?: 0
                if (m.focusDiopters == null && maxAf > 0) b.setCaptureRequestOption(CaptureRequest.CONTROL_AF_REGIONS, arrayOf(reg))
                if (m.iso == null && m.shutterNs == null && maxAe > 0) b.setCaptureRequestOption(CaptureRequest.CONTROL_AE_REGIONS, arrayOf(reg))
            }
        }
        try {
            Camera2CameraControl.from(cam.cameraControl).setCaptureRequestOptions(b.build())
        } catch (t: Throwable) {
            AppLog.w(TAG, "Couldn't apply camera options", t)
        }
    }

    /**
     * Converts an upright tracker-image box to sensor coordinates for 3A regions. The tracker image is the
     * camera stream turned upright, and the stream is the active sensor area cropped to its aspect ratio. With
     * the zoom-ratio API (Android 11+) regions are relative to the zoomed view, so zoom needs no correction.
     */
    private fun sensorRegion(c2: Camera2CameraInfo, r: NRect): MeteringRectangle? =
        c2.getCameraCharacteristic(CameraCharacteristics.SENSOR_INFO_ACTIVE_ARRAY_SIZE)?.let { sensorRegion(it, r) }

    private fun sensorRegion(active: android.graphics.Rect, r: NRect): MeteringRectangle? {
        val u = TexMath.uprightToSensor(processor.uprightRotation)
        val p = TexMath.apply3(u, r.l, r.t)
        val q = TexMath.apply3(u, r.r, r.b)
        val x0 = minOf(p[0], q[0]).coerceIn(0f, 1f)
        val x1 = maxOf(p[0], q[0]).coerceIn(0f, 1f)
        val y0 = minOf(p[1], q[1]).coerceIn(0f, 1f)
        val y1 = maxOf(p[1], q[1]).coerceIn(0f, 1f)
        if (x1 - x0 < 0.01f || y1 - y0 < 0.01f) return null
        val inSize = processor.inputSize
        val streamAspect = if (inSize.width > 0 && inSize.height > 0) {
            maxOf(inSize.width, inSize.height).toFloat() / minOf(inSize.width, inSize.height)
        } else 16f / 9f
        val aw = active.width().toFloat()
        val ah = active.height().toFloat()
        var cw = aw
        var ch = ah
        if (aw / ah < streamAspect) ch = aw / streamAspect else cw = ah * streamAspect
        val left = active.left + (aw - cw) / 2f
        val top = active.top + (ah - ch) / 2f
        val rx = (left + x0 * cw).toInt()
        val ry = (top + y0 * ch).toInt()
        val rw = ((x1 - x0) * cw).toInt().coerceAtLeast(32)
        val rh = ((y1 - y0) * ch).toInt().coerceAtLeast(32)
        return MeteringRectangle(rx, ry, rw, rh, MeteringRectangle.METERING_WEIGHT_MAX)
    }

    // ---------------------------------------------------------------- capture

    private fun stamp() = SimpleDateFormat("yyyyMMdd_HHmmss_SSS", Locale.US).format(Date())

    @SuppressLint("MissingPermission")
    fun startVideo(): Boolean {
        direct?.let { d ->
            if (state.value.recording) return true
            val cfg = settings.value
            val micOk = ContextCompat.checkSelfPermission(context, android.Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
            val rate = if (cfg.highBitrate) (if (cfg.video.uhd) 80_000_000 else 24_000_000) else (if (cfg.video.uhd) 45_000_000 else 16_000_000)
            d.startRecording(cfg.video.uhd, rate, cfg.audio && micOk, processor.uprightRotation, "OMT_${stamp()}.mp4", cfg.hevc) { ok ->
                mainExecutor.execute {
                    if (ok) state.update { it.copy(recording = true, lapse = false, recordStartMs = android.os.SystemClock.elapsedRealtime(), recordedMs = 0) }
                    else state.update { it.copy(error = "Recording on this lens failed") }
                }
            }
            return true
        }
        val vc = videoCapture ?: return false
        if (recording != null) return true
        val values = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, "OMT_${stamp()}.mp4")
            put(MediaStore.MediaColumns.MIME_TYPE, "video/mp4")
            put(MediaStore.MediaColumns.RELATIVE_PATH, "Movies/OMTracker")
        }
        val opts = MediaStoreOutputOptions.Builder(context.contentResolver, MediaStore.Video.Media.EXTERNAL_CONTENT_URI)
            .setContentValues(values).build()
        var pending = vc.output.prepareRecording(context, opts)
        val micOk = ContextCompat.checkSelfPermission(context, android.Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
        if (settings.value.audio && micOk) pending = pending.withAudioEnabled()
        recording = pending.start(mainExecutor) { e ->
            when (e) {
                is VideoRecordEvent.Start -> {
                    state.update { it.copy(recording = true, lapse = false, recordStartMs = android.os.SystemClock.elapsedRealtime(), recordedMs = 0) }
                    AppLog.i(TAG, "Recording started")
                }
                is VideoRecordEvent.Status -> {
                    val stats = e.recordingStats
                    state.update { it.copy(recordedMs = stats.recordedDurationNanos / 1_000_000, audioLevel = stats.audioStats.audioAmplitude.toFloat()) }
                }
                is VideoRecordEvent.Finalize -> {
                    recording = null
                    if (e.hasError()) AppLog.e(TAG, "Recording finished with error ${e.error}", e.cause)
                    val uri = e.outputResults.outputUri.takeIf { it != Uri.EMPTY }
                    state.update { it.copy(recording = false, lastMedia = uri ?: it.lastMedia) }
                    AppLog.i(TAG, "Recording saved: $uri")
                }
                else -> Unit
            }
        }
        return true
    }

    /** Starts a timelapse-style recording that keeps one frame every [intervalNs]. */
    fun startLapse(intervalNs: Long): String? {
        if (lapseEncoder != null) return null
        val input = processor.inputSize
        if (input.width == 0) return "Camera not ready yet"
        val rot = processor.uprightRotation
        val upright = if (rot % 180 == 90) Size(input.height, input.width) else input
        val (w, h) = LapseEncoder.encodableSize(upright.width and 1.inv(), upright.height and 1.inv())
        val bitrate = if (w * h >= 3840 * 2160) 50_000_000 else 20_000_000
        val enc = try { LapseEncoder(context, w, h, bitrate) } catch (t: Throwable) {
            AppLog.e(TAG, "Could not start the timelapse encoder", t)
            return "Could not start recording: ${t.message}"
        }
        lapseEncoder = enc
        processor.startLapse(enc, intervalNs, rot)
        state.update { it.copy(recording = true, lapse = true, recordStartMs = android.os.SystemClock.elapsedRealtime(), recordedMs = 0) }
        AppLog.i(TAG, "Lapse started ${w}x$h, one frame every ${intervalNs / 1_000_000} ms")
        return null
    }

    fun stopRecording() {
        direct?.let { d ->
            if (state.value.recording && !state.value.lapse) d.stopRecording { uri ->
                mainExecutor.execute { state.update { it.copy(recording = false, lastMedia = uri ?: it.lastMedia) }; AppLog.i(TAG, "Recording saved: $uri") }
            }
        }
        recording?.stop()
        val enc = lapseEncoder
        if (enc != null) {
            lapseEncoder = null
            processor.stopLapse { e ->
                (e ?: enc).stop { uri ->
                    state.update { it.copy(recording = false, lapse = false, lastMedia = uri ?: it.lastMedia) }
                }
            }
        }
    }

    fun takePhoto(relativePath: String = "Pictures/OMTracker", onDone: (Uri?) -> Unit = {}) {
        direct?.let { d ->
            d.takePhoto(processor.uprightRotation, relativePath, "OMT_${stamp()}.jpg") { uri ->
                mainExecutor.execute { state.update { it.copy(lastMedia = uri ?: it.lastMedia) }; onDone(uri) }
            }
            return
        }
        val ic = imageCapture
        if (ic == null) { onDone(null); return }
        val values = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, "OMT_${stamp()}.jpg")
            put(MediaStore.MediaColumns.MIME_TYPE, "image/jpeg")
            put(MediaStore.MediaColumns.RELATIVE_PATH, relativePath)
        }
        val opts = ImageCapture.OutputFileOptions.Builder(context.contentResolver, MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values).build()
        ic.takePicture(opts, mainExecutor, object : ImageCapture.OnImageSavedCallback {
            override fun onImageSaved(output: ImageCapture.OutputFileResults) {
                state.update { it.copy(lastMedia = output.savedUri ?: it.lastMedia) }
                onDone(output.savedUri)
            }

            override fun onError(exception: ImageCaptureException) {
                AppLog.e(TAG, "Photo failed", exception)
                onDone(null)
            }
        })
    }

    // ---------------------------------------------------------------- diagnostics

    fun report(): String {
        val cam = camera ?: return if (direct != null) "Direct lens: camera ${direct?.id}, ×%.2f, zoom %.2f\nLens choices: ${lenses().joinToString { it.key + " " + it.label + (if (it.hidden) " ×%.2f".format(it.factor) else "") }}".format(lensFactor, zoomRatio) else "Camera not bound"
        return try {
            val c2 = Camera2CameraInfo.from(cam.cameraInfo)
            val level = when (c2.getCameraCharacteristic(CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL)) {
                CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL_LEGACY -> "LEGACY"
                CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL_LIMITED -> "LIMITED"
                CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL_FULL -> "FULL"
                CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL_3 -> "LEVEL_3"
                CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL_EXTERNAL -> "EXTERNAL"
                else -> "unknown"
            }
            val fps = c2.getCameraCharacteristic(CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES)?.joinToString()
            val vstab = c2.getCameraCharacteristic(CameraCharacteristics.CONTROL_AVAILABLE_VIDEO_STABILIZATION_MODES)?.joinToString()
            val ois = c2.getCameraCharacteristic(CameraCharacteristics.LENS_INFO_AVAILABLE_OPTICAL_STABILIZATION)?.joinToString()
            val focal = c2.getCameraCharacteristic(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS)?.joinToString()
            val phys = c2.getCameraCharacteristic(CameraCharacteristics.SENSOR_INFO_PHYSICAL_SIZE)
            val tsSource = c2.getCameraCharacteristic(CameraCharacteristics.SENSOR_INFO_TIMESTAMP_SOURCE)
            val qualities = try {
                Recorder.getVideoCapabilities(cam.cameraInfo).getSupportedQualities(DynamicRange.SDR).joinToString()
            } catch (t: Throwable) { "?" }
            buildString {
                appendLine("Camera id: ${c2.cameraId}, lens facing: $lensFacing, mode: $mode")
                appendLine("Hardware level: $level")
                appendLine("Sensor orientation: $sensorOrientation, display rotation: $displayRotation, upright rotation: ${processor.uprightRotation}")
                appendLine("Effect input: ${processor.inputSize}, frames: ${processor.frameCount}")
                appendLine("Video qualities: $qualities")
                appendLine("AE fps ranges: $fps")
                appendLine("Video stabilization modes: $vstab (0 = off)")
                appendLine("OIS modes: $ois")
                appendLine("Focal lengths: $focal mm, sensor: $phys mm, tan(half long FOV): ${"%.3f".format(tanHalfLongBase)}")
                appendLine("Timestamp source: $tsSource (0 = unknown, 1 = realtime)")
                appendLine("Zoom: $zoomRatio (range ${state.value.minZoom}–${state.value.maxZoom})")
                appendLine("All cameras: ${cameraList()}")
                appendLine("Lens choices: ${lenses().joinToString { it.key + " " + it.label + (if (it.hidden) " x" + "%.2f".format(it.factor) else "") }}")
                appendLine("Camera id probe: ${try { probeIds() } catch (t: Throwable) { "failed" }}")
            }
        } catch (t: Throwable) {
            "Camera report failed: ${t.message}"
        }
    }

    /** One selectable lens: a listed camera id, or a lens inside a combined (logical) camera. */
    data class Lens(val key: String, val label: String, val facing: Int, val cameraId: String, val physicalId: String?, val hidden: Boolean = false, val factor: Float = 1f)

    /** Every lens the phone lets an app use, found from the camera list (id and the lenses inside combined cameras). */
    @Volatile private var lensCache: List<Lens>? = null
    fun lenses(): List<Lens> = lensCache ?: findLenses().also { if (it.isNotEmpty()) lensCache = it }

    private fun findLenses(): List<Lens> = try {
        val cm = context.getSystemService(CameraManager::class.java)
        val out = ArrayList<Lens>()
        for (id in cm.cameraIdList) {
            val ch = cm.getCameraCharacteristics(id)
            val facing = when (ch.get(CameraCharacteristics.LENS_FACING)) {
                CameraCharacteristics.LENS_FACING_BACK -> CameraSelector.LENS_FACING_BACK
                CameraCharacteristics.LENS_FACING_FRONT -> CameraSelector.LENS_FACING_FRONT
                else -> continue
            }
            val phys = if (Build.VERSION.SDK_INT >= 28) ch.physicalCameraIds.toList() else emptyList()
            if (phys.size > 1) {
                for (pid in phys) {
                    val pc = cm.getCameraCharacteristics(pid)
                    out += Lens("$id/$pid", lensName(facing, pc), facing, id, pid)
                }
            }
            out += Lens(id, lensName(facing, ch) + if (phys.size > 1) " (auto)" else "", facing, id, null)
        }
        // Lenses the phone leaves off the list but lets apps open (ultra-wide, telephoto): ids just past the list.
        val listed = cm.cameraIdList.toSet()
        val mainEq = out.associate { it.facing to eqFocal(cm.getCameraCharacteristics(it.cameraId)) }
        for (n in 0..9) {
            val id = n.toString()
            if (id in listed) continue
            val ch = try { cm.getCameraCharacteristics(id) } catch (t: Throwable) { continue }
            val facing = when (ch.get(CameraCharacteristics.LENS_FACING)) {
                CameraCharacteristics.LENS_FACING_BACK -> CameraSelector.LENS_FACING_BACK
                CameraCharacteristics.LENS_FACING_FRONT -> CameraSelector.LENS_FACING_FRONT
                else -> continue
            }
            val eq = eqFocal(ch) ?: continue
            val base = mainEq[facing] ?: continue
            val factor = eq / base
            if (kotlin.math.abs(factor - 1f) < 0.1f) continue // the main lens again
            if (out.any { it.hidden && it.facing == facing && kotlin.math.abs(it.factor - factor) < 0.1f }) continue
            out += Lens(id, lensName(facing, ch), facing, id, null, hidden = true, factor = factor)
        }
        out
    } catch (t: Throwable) {
        AppLog.w(TAG, "Lens list failed: ${t.message}")
        emptyList()
    }

    private fun eqFocal(ch: CameraCharacteristics): Float? {
        val f = ch.get(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS)?.firstOrNull() ?: return null
        val s = ch.get(CameraCharacteristics.SENSOR_INFO_PHYSICAL_SIZE) ?: return null
        val d = kotlin.math.sqrt(s.width * s.width + s.height * s.height)
        return if (d > 0f) f * 43.27f / d else null
    }

    /** Lenses on one side with their zoom factor (main = 1): the zoom stops and lens switches come from these. */
    fun sideLenses(facing: Int = lensFacing): List<Lens> {
        val all = lenses().filter { it.facing == facing && it.physicalId == null }
        return all.filter { it.hidden } + all.filter { !it.hidden }.take(1)
    }

    // ---- the direct camera path isn't run by CameraX, so it follows the app's lifecycle itself: closed when the
    // app goes to the background (Android takes the camera away anyway), reopened when it comes back.
    private var lastBind: (() -> Unit)? = null
    private var hooked: LifecycleOwner? = null
    private var directDropped = false
    private var reopenTries = 0

    private fun hookLifecycle(owner: LifecycleOwner) {
        if (hooked === owner) return
        hooked = owner
        owner.lifecycle.addObserver(androidx.lifecycle.LifecycleEventObserver { _, e ->
            when (e) {
                androidx.lifecycle.Lifecycle.Event.ON_STOP -> if (direct != null) {
                    if (state.value.recording) stopRecording()
                    direct?.close()
                    direct = null
                    directDropped = true
                    AppLog.i(TAG, "App in background: lens closed")
                }
                androidx.lifecycle.Lifecycle.Event.ON_START -> if (directDropped) {
                    directDropped = false
                    reopenTries = 0
                    AppLog.i(TAG, "App back: reopening the lens")
                    lastBind?.invoke()
                }
                else -> {}
            }
        })
    }

    /** The lens was taken away (another app, the system) while we're on screen: reopen it, a few times at most. */
    private fun onDirectLost(msg: String) {
        AppLog.e(TAG, msg)
        mainExecutor.execute {
            val visible = hooked?.lifecycle?.currentState?.isAtLeast(androidx.lifecycle.Lifecycle.State.STARTED) == true
            if (!visible) { directDropped = true; return@execute }
            if (reopenTries++ < 3) {
                android.os.Handler(android.os.Looper.getMainLooper()).postDelayed({ lastBind?.invoke() }, 800L * reopenTries)
            } else state.update { it.copy(error = msg) }
        }
    }

    private fun bindDirect(lens: Lens, mode: CaptureMode) {
        camera = null
        val d = try { DirectCamera(context, lens.cameraId, processor, mode.isPhoto) { msg -> onDirectLost(msg) } } catch (t: Throwable) {
            state.update { it.copy(bound = false, error = "Lens error: ${t.message}") }
            return
        }
        direct = d
        d.fps = settings.value.video.fps.takeIf { it == 30 || it == 24 } ?: 30
        d.options = { b -> directOptions(b) }
        sensorOrientation = d.sensorOrientation
        d.tanHalfLong?.let { tanHalfLongBase = it }
        zoomRatio = 1f
        updateUprightRotation()
        processor.mirrorPreview = lens.facing == CameraSelector.LENS_FACING_FRONT
        directPreview?.let { (sf, w, h) -> processor.setDirectPreview(sf, w, h) }
        d.open()
        val cfg = settings.value
        state.update {
            it.copy(bound = true, direct = true, error = null, caps = null,
                videoLabel = if (mode.isPhoto) "Photo 4:3 · ${lens.label}" else (if (cfg.video.uhd) "4K" else "1080p") + " ${d.fps}" + (if (cfg.hevc) " HEVC" else "") + (if (lens.hidden) " · ${lens.label}" else ""))
        }
        publishZoom(d.zoomRange.lower, d.zoomRange.upper)
        AppLog.i(TAG, "Bound $mode on ${lens.label} (camera ${lens.cameraId}, ×%.2f), zoom %.1f–%.1f".format(lens.factor, d.zoomRange.lower, d.zoomRange.upper))
    }

    private fun directOptions(b: CaptureRequest.Builder) {
        val m = state.value.manual
        if (m.iso != null || m.shutterNs != null) {
            b.set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_OFF)
            b.set(CaptureRequest.SENSOR_SENSITIVITY, m.iso ?: 200)
            b.set(CaptureRequest.SENSOR_EXPOSURE_TIME, m.shutterNs ?: 16_666_667L)
        }
        if (m.focusDiopters != null) {
            b.set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_OFF)
            b.set(CaptureRequest.LENS_FOCUS_DISTANCE, m.focusDiopters)
        }
        if (m.awbMode != CaptureRequest.CONTROL_AWB_MODE_AUTO) b.set(CaptureRequest.CONTROL_AWB_MODE, m.awbMode)
        val effect = settings.value.colorEffect
        if (effect != 0) b.set(CaptureRequest.CONTROL_EFFECT_MODE, effect)
        b.set(CaptureRequest.CONTROL_AE_EXPOSURE_COMPENSATION, state.value.evIndex)
        // Focus and exposure follow the tracked subject, as on the main camera path.
        val d = direct ?: return
        subjectRegion?.let { r ->
            val active = d.chars.get(CameraCharacteristics.SENSOR_INFO_ACTIVE_ARRAY_SIZE) ?: return@let
            val reg = sensorRegion(active, r) ?: return@let
            if (m.focusDiopters == null && (d.chars.get(CameraCharacteristics.CONTROL_MAX_REGIONS_AF) ?: 0) > 0) b.set(CaptureRequest.CONTROL_AF_REGIONS, arrayOf(reg))
            if (m.iso == null && m.shutterNs == null && (d.chars.get(CameraCharacteristics.CONTROL_MAX_REGIONS_AE) ?: 0) > 0) b.set(CaptureRequest.CONTROL_AE_REGIONS, arrayOf(reg))
        }
    }

    /** The screen surface that shows a directly opened lens (null when it goes away). */
    fun setDirectSurface(surface: Surface?, w: Int, h: Int) {
        directPreview = surface?.let { Triple(it, w, h) }
        processor.setDirectPreview(surface, w, h)
    }

    /** Zoom shown to the user: the lens's own factor times its digital zoom; range across this side's lenses. */
    private fun publishZoom(minDigital: Float, maxDigital: Float) {
        val side = try { sideLenses() } catch (t: Throwable) { emptyList() }
        val canSwitch = !state.value.recording && side.size > 1
        val lo = if (canSwitch) side.minOf { it.factor } else lensFactor * minDigital
        val hi = maxOf(lensFactor * maxDigital, if (canSwitch) side.maxOf { it.factor } else 0f)
        digitalMin = minDigital
        digitalMax = maxDigital
        state.update { it.copy(zoom = zoomRatio * lensFactor, minZoom = lo, maxZoom = hi, lensFactor = lensFactor) }
    }
    private var digitalMin = 1f
    private var digitalMax = 1f

    private fun lensName(facing: Int, ch: CameraCharacteristics): String {
        val focal = ch.get(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS)?.firstOrNull()
        val size = ch.get(CameraCharacteristics.SENSOR_INFO_PHYSICAL_SIZE)
        val eq = if (focal != null && size != null && size.width > 0f) " %.0fmm".format(focal * 36f / size.width) else ""
        return (if (facing == CameraSelector.LENS_FACING_FRONT) "Front" else "Back") + eq
    }

    @androidx.annotation.OptIn(ExperimentalCamera2Interop::class)
    private fun selectorFor(facing: Int, key: String?): CameraSelector {
        val lens = key?.let { k -> lenses().firstOrNull { it.key == k } }
        val b = CameraSelector.Builder().requireLensFacing(lens?.facing ?: facing)
        if (lens != null) {
            b.addCameraFilter { infos -> infos.filter { Camera2CameraInfo.from(it).cameraId == lens.cameraId } }
            if (lens.physicalId != null && Build.VERSION.SDK_INT >= 28) b.setPhysicalCameraId(lens.physicalId)
        }
        return b.build()
    }

    /** Camera ids 0–9 probed one by one, to see whether the phone has lenses it doesn't list. */
    private fun probeIds(): String {
        val cm = context.getSystemService(CameraManager::class.java)
        val listed = cm.cameraIdList.toSet()
        return (0..9).map { it.toString() }.joinToString { id ->
            try {
                val ch = cm.getCameraCharacteristics(id)
                val focal = ch.get(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS)?.joinToString("/") { "%.2f".format(it) }
                "$id ok $focal mm${if (id in listed) "" else " (not listed)"}"
            } catch (t: Throwable) { "$id no" }
        }
    }

    /** Every camera the phone lists (id, facing, focal lengths, lenses inside a combined one), for the log. */
    private fun cameraList(): String = try {
        val cm = context.getSystemService(CameraManager::class.java)
        cm.cameraIdList.joinToString { id ->
            val ch = cm.getCameraCharacteristics(id)
            val facing = when (ch.get(CameraCharacteristics.LENS_FACING)) {
                CameraCharacteristics.LENS_FACING_BACK -> "back"
                CameraCharacteristics.LENS_FACING_FRONT -> "front"
                else -> "other"
            }
            val focal = ch.get(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS)?.joinToString("/") { "%.2f".format(it) }
            val phys = if (Build.VERSION.SDK_INT >= 28) ch.physicalCameraIds.takeIf { it.isNotEmpty() }?.joinToString("+", " lenses ") ?: "" else ""
            "$id $facing $focal mm$phys"
        }
    } catch (t: Throwable) {
        "? (${t.message})"
    }

    /** The zoom last asked for if that was just now (a slider move in progress), otherwise the camera's own. */
    fun zoomNow(): Float = if (SystemClock.uptimeMillis() - zoomTargetAtMs < 300) zoomTarget else zoomRatio

    fun release() {
        try { stopRecording() } catch (_: Throwable) {}
        try { provider?.unbindAll() } catch (_: Throwable) {}
        direct?.close()
        direct = null
        processor.release()
    }

    companion object {
        private const val TAG = "Camera"
    }
}
