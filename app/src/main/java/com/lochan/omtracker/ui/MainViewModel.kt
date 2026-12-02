package com.lochan.omtracker.ui

import android.Manifest
import android.app.Application
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.SystemClock
import android.view.KeyEvent
import androidx.camera.core.CameraSelector
import androidx.camera.view.PreviewView
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.viewModelScope
import com.lochan.omtracker.App
import com.lochan.omtracker.BuildConfig
import com.lochan.omtracker.camera.CameraEngine
import com.lochan.omtracker.camera.CaptureMode
import com.lochan.omtracker.camera.ManualControls
import com.lochan.omtracker.control.DollyZoom
import com.lochan.omtracker.control.JoystickSource
import com.lochan.omtracker.control.ScriptSource
import com.lochan.omtracker.control.TrackingController
import com.lochan.omtracker.control.ZoomControl
import com.lochan.omtracker.control.ZoomStops
import com.lochan.omtracker.core.AppLog
import com.lochan.omtracker.core.ThermalWatch
import com.lochan.omtracker.core.AppSettings
import com.lochan.omtracker.core.SubjectType
import com.lochan.omtracker.gimbal.Attitude
import com.lochan.omtracker.gimbal.ButtonAnalysis
import com.lochan.omtracker.gimbal.ButtonMatcher
import com.lochan.omtracker.gimbal.GimbalButton
import com.lochan.omtracker.gimbal.GimbalCmd
import com.lochan.omtracker.gimbal.GimbalController
import com.lochan.omtracker.gimbal.StatusPush
import com.lochan.omtracker.gimbal.ZoomEvent
import com.lochan.omtracker.gimbal.keyName
import com.lochan.omtracker.gimbal.parseHex
import com.lochan.omtracker.tracking.GestureEvent
import com.lochan.omtracker.tracking.SubjectTracker
import com.lochan.omtracker.tracking.FollowMode
import com.lochan.omtracker.tracking.NRect
import com.lochan.omtracker.tracking.TrackStatus
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import java.lang.ref.WeakReference
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.coroutines.resume
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.ln
import kotlin.math.pow
import kotlin.math.sign

class MainViewModel(app: Application) : AndroidViewModel(app) {
    private val appRef = app as App
    val settings = appRef.settings
    val gimbal = appRef.gimbal
    val link = appRef.link
    val buttons = appRef.buttons
    val monitor = appRef.monitor
    val engine = CameraEngine(app, settings)
    val tracker = SubjectTracker(app, settings)
    private val joystick = JoystickSource(settings)
    private val script = ScriptSource()
    val trackingCtl = TrackingController(tracker, gimbal, settings, { engine.tanHalfLong() }, {
        // While tracking, the gimbal's stick and the app/web joystick slide the framing instead of moving the gimbal.
        val g = buttons.stick()
        (g.first + framingJoyX).coerceIn(-1f, 1f) to (g.second + framingJoyY).coerceIn(-1f, 1f)
    })
    @Volatile private var framingJoyX = 0f
    @Volatile private var framingJoyY = 0f
    private val dolly = DollyZoom(engine)
    val thermal = ThermalWatch(app)

    /** Holds the gimbal still for a moment before a photo (beats tracking and scripts, loses to the joystick). */
    private val photoHold = object : GimbalController.SpeedSource {
        override val name = "photo"
        override val priority = 60
        @Volatile var on = false
        override fun speed(nowNs: Long): FloatArray? = if (on) floatArrayOf(0f, 0f) else null
    }

    /** Guided setup of the gimbal's buttons in Gimbal Lab: what to do now, and afterwards what was found. */
    data class ButtonSetup(val prompt: String, val running: Boolean = true, val results: List<String> = emptyList())

    data class UiState(
        val mode: CaptureMode = CaptureMode.VIDEO,
        val lensFacing: Int = CameraSelector.LENS_FACING_BACK,
        val lensKey: String? = null,
        val showSettings: Boolean = false,
        val showPro: Boolean = false,
        val showJoystick: Boolean = false,
        val showFind: Boolean = false,
        val adjustFraming: Boolean = false,
        val tracking: Boolean = false,
        val countdown: Int = 0,
        val message: String? = null,
        val busyText: String? = null,
        val buttonSetup: ButtonSetup? = null,
        val axisPrompt: String? = null,
        /** Yes/no question after a Gimbal Lab diagnostic move; the answer goes into the log. */
        val diagQuestion: String? = null,
        val crashed: Boolean = false,
    )

    private val _ui = MutableStateFlow(UiState(crashed = appRef.crashFile.exists()))
    val ui: StateFlow<UiState> = _ui
    private var previewRef: WeakReference<PreviewView>? = null
    private var automationJob: Job? = null
    private var countdownJob: Job? = null
    private var lastNudge: Pair<Float, Float>? = null

    /** Wi-Fi live view: a page any browser on the same Wi-Fi/hotspot can open, with remote buttons. */
    val liveView = com.lochan.omtracker.stream.LiveView(app, engine.processor, { x, y -> setJoystick(x, y, mirrored = false) }) { cmd ->
        android.os.Handler(android.os.Looper.getMainLooper()).post {
            AppLog.i("LiveView", "Remote: $cmd")
            when (cmd) {
                "shutter" -> onShutter()
                "track" -> toggleTracking()
                "zoomin" -> engine.setZoom(engine.currentZoom() * 1.25f)
                "zoomout" -> engine.setZoom(engine.currentZoom() / 1.25f)
                "flip" -> switchCamera()
            }
        }
    }

    /** Webcam output: the picture as plain H.264 on a TCP port, for a computer (USB or Wi-Fi). */
    val webcam = com.lochan.omtracker.stream.WebcamStream(engine.processor)

    init {
        engine.processor.analysisSink = tracker
        tracker.headingAt = { t -> gimbal.headingAt(t) }
        tracker.tanHalfLong = { engine.tanHalfLong() }
        tracker.thermalLevel = { thermal.level }
        gimbal.addSource(trackingCtl)
        gimbal.addSource(joystick)
        gimbal.addSource(script)
        gimbal.addSource(photoHold)
        link.onReady = { addr -> settings.update { it.copy(lastDevice = addr) } }
        trackingCtl.onRunaway = { reason ->
            tracker.setEnabled(false)
            settings.update { it.copy(directionChecked = false) }
            _ui.update { it.copy(tracking = false) }
            toast("Tracking stopped. $reason. Tap Track to try again (it re-checks directions first).")
        }
        viewModelScope.launch { buttons.events.collect { onGimbalPress(it) } }
        viewModelScope.launch { gimbalButtonLoop() }
        viewModelScope.launch { tracker.gestures.collect { onGesture(it) } }
        viewModelScope.launch(Dispatchers.Default) { tracker.state.collect { dolly.onTarget(it) } }
        viewModelScope.launch { engine.state.map { it.recording }.distinctUntilChanged().collect { rec -> if (!rec) dolly.stop() } }
        viewModelScope.launch {
            tracker.state.map { it.status }.distinctUntilChanged().collect { s ->
                _ui.update { it.copy(tracking = tracker.enabled) }
                if (s == TrackStatus.LOST) AppLog.d("UI", "Tracking lost")
            }
        }
        viewModelScope.launch {
            gimbal.status.map { it.motorsOff }.distinctUntilChanged().collect { off ->
                if (off) toast("The gimbal switched its motors off (overloaded or asleep). Press its switch button; if it keeps happening, rebalance the phone.")
            }
        }
        viewModelScope.launch { watchHeat() }
        viewModelScope.launch { meterOnSubject() }
        engine.onLensWanted = { key, _ -> _ui.update { it.copy(lensKey = key) } }
        mirageRecovery()
        viewModelScope.launch { settings.flow.collect { com.lochan.omtracker.tracking.Detectors.preferYolo = it.yolo } }
        viewModelScope.launch {
            settings.flow.collect { s ->
                if (s.liveView && !liveView.state.value.running) liveView.start(maxKbps = if (s.liveViewHd) 6000 else 3000, width = if (s.liveViewHd) 1080 else 720, height = if (s.liveViewHd) 1920 else 1280)
                else if (!s.liveView && liveView.state.value.running) kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Default) { liveView.stop() }
            }
        }
        viewModelScope.launch {
            settings.flow.map { it.webcam to it.webcamHd }.distinctUntilChanged().collect { (on, hd) ->
                kotlinx.coroutines.withContext(Dispatchers.Default) {
                    if (on && !webcam.state.value.running) { if (hd) webcam.start(1920, 1080, 12_000) else webcam.start(1280, 720, 6_000) }
                    else if (!on && webcam.state.value.running) webcam.stop()
                }
            }
        }
        viewModelScope.launch {
            while (true) {
                val c = engine.state.value
                liveView.status = listOfNotNull(
                    if (c.recording) "● REC" else null,
                    if (_ui.value.tracking) "Tracking" else null,
                    "%.1f×".format(c.zoom),
                    c.videoLabel.takeIf { it.isNotEmpty() },
                ).joinToString(" · ")
                kotlinx.coroutines.delay(500)
            }
        }
        autoConnect()
    }

    /** Heat: checked every 5 s; logged when the level changes, and every 10 s while tracking or recording. */
    private suspend fun watchHeat() {
        var lastLog = 0L
        while (true) {
            val changed = thermal.poll()
            val now = SystemClock.uptimeMillis()
            val busy = tracker.enabled || engine.state.value.recording
            if (changed || (busy && now - lastLog >= 10_000)) {
                AppLog.i("Heat", thermal.describe())
                lastLog = now
            }
            delay(5_000)
        }
    }

    /**
     * Keeps focus and exposure on the subject while tracking: its face (or the top of its body box), updated at
     * most twice a second and only when it moved. Back to the camera's own choice when tracking stops.
     */
    private suspend fun meterOnSubject() {
        var last: NRect? = null
        var offSince = 0L
        while (true) {
            delay(500)
            val t = tracker.state.value
            val b = t.box
            val region = if (tracker.enabled && t.status == TrackStatus.TRACKING && t.follow == FollowMode.FOLLOW && b != null) {
                if (t.label == "face") b else NRect(b.l + 0.15f * b.w, b.t, b.r - 0.15f * b.w, b.t + 0.45f * b.h).clamp()
            } else null
            if (region == null) {
                if (last != null && SystemClock.uptimeMillis() - offSince > 1_000) {
                    engine.meterSubject(null)
                    last = null
                }
                if (offSince == 0L) offSince = SystemClock.uptimeMillis()
                continue
            }
            offSince = 0L
            val l = last
            val moved = l == null || kotlin.math.abs(region.cx - l.cx) > 0.04f || kotlin.math.abs(region.cy - l.cy) > 0.04f ||
                kotlin.math.abs(region.h - l.h) > 0.2f * l.h
            if (moved) {
                engine.meterSubject(region)
                last = region
            }
        }
    }

    // ---------------------------------------------------------------- camera

    private var lastOwner: WeakReference<LifecycleOwner>? = null

    fun bindCamera(owner: LifecycleOwner, pv: PreviewView) {
        lastOwner = WeakReference(owner)
        previewRef = WeakReference(pv)
        engine.meterSubject(null)
        gimbal.frontCamera = _ui.value.lensFacing == CameraSelector.LENS_FACING_FRONT
        tracker.selfieCamera = gimbal.frontCamera
        engine.bind(owner, pv, _ui.value.mode, _ui.value.lensFacing, _ui.value.lensKey)
    }

    fun onDisplayRotation(rotation: Int) = engine.setDisplayRotation(rotation)

    fun setMode(m: CaptureMode) {
        if (engine.state.value.recording) { toast("Stop recording first"); return }
        if (automationJob?.isActive == true) { toast("Wait for the current shot to finish"); return }
        _ui.update { it.copy(mode = m) }
    }

    fun switchCamera() {
        if (engine.state.value.recording) { toast("Stop recording first"); return }
        _ui.update {
            it.copy(lensKey = null, lensFacing = if (it.lensFacing == CameraSelector.LENS_FACING_BACK) CameraSelector.LENS_FACING_FRONT else CameraSelector.LENS_FACING_BACK)
        }
    }

    /** Next lens on the camera in use (several lenses only if the phone offers them to apps). */
    fun cycleLens() {
        if (engine.state.value.recording) { toast("Stop recording first"); return }
        val same = engine.lenses().filter { it.facing == _ui.value.lensFacing }
        if (same.size < 2) { toast("This phone gives apps only one lens per side"); return }
        val i = same.indexOfFirst { it.key == _ui.value.lensKey }.let { if (it < 0) 0 else it }
        val next = same[(i + 1) % same.size]
        toast(next.label)
        _ui.update { it.copy(lensKey = next.key) }
    }

    fun onShutter() {
        if (countdownJob?.isActive == true) {
            countdownJob?.cancel()
            _ui.update { it.copy(countdown = 0) }
            return
        }
        val cs = engine.state.value
        when (val m = _ui.value.mode) {
            CaptureMode.PHOTO -> withCountdown(settings.value.countdownS) { takePhotoSteady() }
            CaptureMode.PANO -> if (automationJob?.isActive == true) cancelAutomation("Pano stopped") else withCountdown(settings.value.countdownS) { startPano() }
            CaptureMode.VIDEO, CaptureMode.DYNAMIC_ZOOM ->
                if (cs.recording) stopRecording() else withCountdown(settings.value.countdownS) { startVideo() }
            CaptureMode.TIMELAPSE, CaptureMode.HYPERLAPSE, CaptureMode.MOTIONLAPSE ->
                if (cs.recording) stopRecording() else withCountdown(settings.value.countdownS) { startLapse(m) }
        }
    }

    private fun withCountdown(seconds: Int, action: () -> Unit) {
        if (seconds <= 0) { action(); return }
        countdownJob = viewModelScope.launch {
            for (i in seconds downTo 1) {
                _ui.update { it.copy(countdown = i) }
                delay(1000)
            }
            _ui.update { it.copy(countdown = 0) }
            action()
        }
    }

    private fun startVideo() {
        if (!engine.startVideo()) { toast("Camera not ready"); return }
        if (_ui.value.mode == CaptureMode.DYNAMIC_ZOOM) {
            if (dolly.start(tracker.state.value)) toast("DynamicZoom on: walk toward or away from your subject")
            else toast("DynamicZoom needs a tracked subject. Long-press one first.")
        }
    }

    private fun startLapse(m: CaptureMode) {
        val cfg = settings.value
        val intervalNs = when (m) {
            CaptureMode.HYPERLAPSE -> cfg.hyperlapseFactor * 1_000_000_000L / 30L
            else -> (cfg.lapseIntervalS * 1_000_000_000L).toLong()
        }
        val err = engine.startLapse(intervalNs)
        if (err != null) { toast(err); return }
        if (m == CaptureMode.MOTIONLAPSE) startMotionlapse(cfg)
    }

    fun stopRecording() {
        cancelAutomation(null)
        dolly.stop()
        engine.stopRecording()
    }

    private fun startMotionlapse(cfg: AppSettings) {
        if (!link.isReady) { toast("Gimbal not connected: recording a static timelapse"); return }
        val durMs = (cfg.motionDurationMin * 60_000f).toLong().coerceAtLeast(10_000L)
        val speed = cfg.motionAngleDeg / (durMs / 1000f) * cfg.motionDirection
        automationJob = viewModelScope.launch {
            script.run(speed, 0f, durMs)
            val start = SystemClock.elapsedRealtime()
            while (isActive) {
                val left = (durMs - (SystemClock.elapsedRealtime() - start)) / 1000
                if (left <= 0) break
                _ui.update { it.copy(busyText = "Motionlapse: ${left}s left") }
                delay(1000)
            }
            _ui.update { it.copy(busyText = null) }
            if (isActive) engine.stopRecording()
        }
    }

    private fun startPano() {
        val cfg = settings.value
        if (!link.isReady) { toast("Pano needs the gimbal connected"); return }
        val shots = cfg.panoShots.coerceIn(3, 15)
        val total = cfg.panoAngleDeg.coerceIn(30f, 300f)
        val step = total / (shots - 1)
        val speed = 30f
        automationJob = viewModelScope.launch {
            val folder = "Pictures/OMTracker/Pano_" + SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
            suspend fun move(deg: Float) {
                val ms = (abs(deg) / speed * 1000f).toLong()
                script.run(sign(deg) * speed, 0f, ms)
                delay(ms + 150)
                script.stop()
                delay(700)
            }
            try {
                _ui.update { it.copy(busyText = "Pano: moving to the start") }
                move(-total / 2f)
                for (i in 0 until shots) {
                    _ui.update { it.copy(busyText = "Pano: photo ${i + 1} of $shots") }
                    if (!photo(folder)) { toast("Pano: a photo failed"); break }
                    if (i < shots - 1) move(step)
                }
                _ui.update { it.copy(busyText = "Pano: returning") }
                move(-total / 2f)
                toast("Pano photos saved in $folder. Stitch them in Google Photos, Snapseed or Hugin.")
            } finally {
                script.stop()
                _ui.update { it.copy(busyText = null) }
            }
        }
    }

    private suspend fun photo(folder: String): Boolean = suspendCancellableCoroutine { cont ->
        engine.takePhoto(folder) { uri -> if (cont.isActive) cont.resume(uri != null) }
    }

    private fun cancelAutomation(msg: String?) {
        automationJob?.cancel()
        automationJob = null
        script.stop()
        _ui.update { it.copy(busyText = null) }
        if (msg != null) toast(msg)
    }

    // ---------------------------------------------------------------- tracking

    // ---------------------------------------------------------------- Mirage: find and track things by name

    val mirage = com.lochan.omtracker.tracking.Mirage(app)
    /** What was asked for by name; Mirage looks for it again whenever tracking loses it. */
    @Volatile private var mirageName: String? = null
    private val main = android.os.Handler(android.os.Looper.getMainLooper())

    fun showFind(on: Boolean) = _ui.update { it.copy(showFind = on) }

    /** "Track the red mug": Mirage finds it in the current picture, then the fast trackers take over. */
    fun trackByName(name: String) {
        val wanted = name.trim()
        if (wanted.isEmpty()) return
        showFind(false)
        val bmp = tracker.snapshot() ?: run { toast("No camera picture yet"); return }
        if (!mirage.available) { toast("Mirage isn't in this build: ${mirage.state}"); return }
        toast("Looking for \"$wanted\"…")
        mirage.find(bmp, listOf(wanted)) { found ->
            main.post {
                if (found == null) { toast("Mirage failed: ${mirage.state}"); return@post }
                val hit = com.lochan.omtracker.tracking.Mirage.pick(found, wanted)
                AppLog.i("Mirage", "Find \"$wanted\" in ${mirage.lastMs} ms: ${found.joinToString { it.name }} → ${hit?.name ?: "none"}")
                if (hit == null) {
                    toast(if (found.isEmpty()) "Didn't find \"$wanted\"" else "No \"$wanted\". I see: ${found.take(5).joinToString { it.name }}")
                    return@post
                }
                mirageName = wanted
                tracker.boxAt(hit.box.l, hit.box.t, hit.box.r, hit.box.b)
                _ui.update { it.copy(tracking = true) }
                toast("Tracking ${hit.name} (found in ${mirage.lastMs} ms)")
            }
        }
    }

    /** Lab test: what Mirage sees in the current picture, and how long it takes. */
    fun mirageTest() {
        val bmp = tracker.snapshot() ?: run { toast("No camera picture yet"); return }
        if (!mirage.available) { toast("Mirage isn't in this build: ${mirage.state}"); AppLog.w("Mirage", "Test: ${mirage.state}"); return }
        toast("Mirage test running…")
        mirage.find(bmp) { found ->
            val msg = if (found == null) "Mirage test failed: ${mirage.state}"
            else "Mirage test: ${mirage.lastMs} ms on ${bmp.width}x${bmp.height}, ${found.size} things: " + found.joinToString { "%s (%.2f,%.2f %.2fx%.2f)".format(it.name, it.box.cx, it.box.cy, it.box.w, it.box.h) }
            AppLog.i("Mirage", msg)
            main.post { toast(if (found == null) msg else "Mirage: ${mirage.lastMs} ms, saw ${found.take(4).joinToString { it.name }}") }
        }
    }

    /** While tracking something found by name: if it's lost, Mirage looks for it every couple of seconds. */
    private fun mirageRecovery() = viewModelScope.launch {
        while (true) {
            kotlinx.coroutines.delay(2500)
            val name = mirageName ?: continue
            if (!_ui.value.tracking) { mirageName = null; continue }
            val st = tracker.state.value.status
            if (st != TrackStatus.LOST && st != TrackStatus.SEARCHING) continue
            val bmp = tracker.snapshot() ?: continue
            if (mirage.busy) continue
            mirage.find(bmp, listOf(name)) { found ->
                val hit = found?.let { com.lochan.omtracker.tracking.Mirage.pick(it, name) } ?: return@find
                main.post {
                    if (mirageName == name && tracker.state.value.status != TrackStatus.TRACKING) {
                        AppLog.i("Mirage", "Found \"$name\" again in ${mirage.lastMs} ms")
                        tracker.boxAt(hit.box.l, hit.box.t, hit.box.r, hit.box.b)
                    }
                }
            }
        }
    }

    fun toggleTracking() {
        val on = !tracker.enabled
        if (on && link.isReady && !settings.value.directionChecked && !directionCheckFailedThisSession) {
            // First time with this gimbal: learn which way is right/up from the camera, then start tracking.
            autoDirectionCheck(thenTrack = true)
            return
        }
        tracker.setEnabled(on)
        _ui.update { it.copy(tracking = on) }
        if (on) {
            toast(if (settings.value.subject == SubjectType.OBJECT) "Tracking on: long-press the subject" else "Tracking on: looking for a ${settings.value.subject.label.lowercase()}")
            if (!link.isReady) toast("Tracking on, but the gimbal isn't connected")
        } else {
            toast("Tracking off")
        }
    }

    fun onPreviewTap(nx: Float, ny: Float, viewX: Float, viewY: Float) {
        if (_ui.value.adjustFraming) { setFraming(nx, ny); return }
        if (tracker.enabled) {
            tracker.tapAt(nx, ny)
            _ui.update { it.copy(tracking = true) }
        } else {
            previewRef?.get()?.let { engine.focusAt(it, viewX, viewY, lock = false) }
        }
    }

    /** A box dragged on the preview: track that area (frame coordinates, 0–1). */
    fun onPreviewBox(l: Float, t: Float, r: Float, b: Float) {
        tracker.boxAt(l, t, r, b)
        _ui.update { it.copy(tracking = true) }
        toast("Tracking the area you drew")
    }

    fun onPreviewLongPress(nx: Float, ny: Float) {
        tracker.tapAt(nx, ny)
        _ui.update { it.copy(tracking = true) }
        toast("Tracking this subject")
    }

    /** While a face is followed, this sets where the eyes go (selfie framing); otherwise the body's spot. */
    fun setFraming(x: Float, y: Float) = settings.update {
        if (tracker.state.value.label == "face") it.copy(framingX = x.coerceIn(0.1f, 0.9f), faceFramingY = y.coerceIn(0.1f, 0.9f))
        else it.copy(framingX = x.coerceIn(0.1f, 0.9f), framingY = y.coerceIn(0.1f, 0.9f))
    }

    /** While tracking: hold the gimbal still for a moment (sharper), then shoot with focus on the subject. */
    private fun takePhotoSteady() {
        if (!tracker.enabled || !link.isReady) {
            engine.takePhoto()
            return
        }
        photoHold.on = true
        viewModelScope.launch {
            delay(150)
            engine.takePhoto { photoHold.on = false }
            delay(4_000)
            photoHold.on = false
        }
    }

    fun toggleAdjustFraming() = _ui.update { it.copy(adjustFraming = !it.adjustFraming) }

    // ---------------------------------------------------------------- gimbal

    /**
     * [mirrored]: the stick sits over a mirrored picture (the phone's own selfie preview), so left/right is
     * flipped to match what you see. The web page shows the true, unmirrored picture: no flip there.
     */
    fun setJoystick(x: Float, y: Float, mirrored: Boolean = true) {
        val flip = mirrored && _ui.value.lensFacing == CameraSelector.LENS_FACING_FRONT
        val fx = if (flip) -x else x
        if (_ui.value.tracking && tracker.state.value.status != TrackStatus.IDLE) {
            framingJoyX = fx
            framingJoyY = y
            joystick.x = 0f
            joystick.y = 0f
            return
        }
        framingJoyX = 0f
        framingJoyY = 0f
        joystick.x = fx
        joystick.y = y
    }

    fun toggleJoystick() {
        _ui.update { it.copy(showJoystick = !it.showJoystick) }
        setJoystick(0f, 0f)
    }

    private var recenterJob: Job? = null

    /**
     * Recentre with speed commands (the OM 7 ignores the relative-angle command): turn the pan joint back to 0
     * using its angle from the status push, and tilt back to level using the gimbal's own attitude. The status only
     * updates about once a second, so it moves, re-checks, and corrects up to three times.
     */
    fun recenter() {
        if (!link.isReady) { toast("Connect the gimbal first"); return }
        if (recenterJob?.isActive == true) return
        recenterJob = viewModelScope.launch { toast(recenterBySpeed()) }
    }

    private suspend fun recenterBySpeed(): String {
        if (settings.value.panMotorSign == 0) return "Do one pan test move in Gimbal Lab first, or double-press the trigger to recentre."
        repeat(3) { pass ->
            val a = freshAttitude() ?: return "No status from the gimbal. Double-press the trigger to recentre."
            val pm = a.panMotor ?: return "Pan angle not available. Double-press the trigger to recentre."
            if (abs(pm) > 150f) return "Pan angle looks odd (%.0f°). Double-press the trigger to recentre.".format(pm)
            // In gimbal terms, pre-multiplied by the view signs that sendSpeed applies again (they cancel out).
            val (ps, ts) = gimbal.viewSigns()
            val yaw = -pm * settings.value.panMotorSign * ps // degrees to turn, + = right
            val pitch = (if (a.fromQuat) -a.pitch else 0f) * ts // degrees to tilt, + = up, back to level
            if (abs(yaw) < 2f && abs(pitch) < 2f) return if (pass == 0) "Already centred" else "Centred"
            val secs = (maxOf(abs(yaw), abs(pitch)) / 40f).coerceAtLeast(0.4f)
            AppLog.i("Gimbal", "Recentre pass %d: turn %+.1f°, tilt %+.1f° over %.1f s (pan joint %.1f, pitch %.1f)".format(pass + 1, yaw, pitch, secs, pm, a.pitch))
            gimbal.nudge(yaw / secs, pitch / secs, (secs * 1000).toLong())
            delay((secs * 1000).toLong() + 300)
        }
        return "Centred (roughly)"
    }

    /** Waits for a status push that arrives after now (they come about once a second). */
    private suspend fun freshAttitude(maxWaitMs: Long = 1800): Attitude? {
        val since = SystemClock.uptimeMillis()
        while (SystemClock.uptimeMillis() - since < maxWaitMs) {
            val a = gimbal.attitude
            if (a != null && a.atMs >= since) return a
            delay(50)
        }
        return null
    }

    /**
     * The gimbal's buttons, as Mimo uses them. Double/triple presses of the trigger (recentre, turn around) and a
     * double press of the switch button (portrait/landscape) are done by the gimbal itself, so the app ignores them.
     */
    private fun onGimbalPress(p: ButtonMatcher.Press) {
        if (_ui.value.buttonSetup?.running == true) return
        when (p.button) {
            GimbalButton.RECORD -> if (p.count == 1) onShutter()
            GimbalButton.TRIGGER -> if (p.count == 1) toggleTracking()
            GimbalButton.SWITCH -> when (p.count) {
                1 -> switchCamera()
                3 -> setMode(if (_ui.value.mode == CaptureMode.PHOTO) CaptureMode.VIDEO else CaptureMode.PHOTO)
                else -> Unit
            }
            GimbalButton.ZOOM_IN, GimbalButton.ZOOM_OUT -> Unit // zooms smoothly in gimbalButtonLoop
        }
    }

    /**
     * Finishes button press counts, and runs the zoom slider like DJI Mimo: a quick push glides to the next zoom
     * stop (1× ↔ 2×); holding zooms smoothly, starting at about 1.4× a second and building up to 2.5× a second
     * after holding for 1.5 s, easing in and out.
     */
    private suspend fun gimbalButtonLoop() {
        val zc = ZoomControl()
        var speed = 0f
        var last = SystemClock.uptimeMillis()
        var zoomFrom = 0f
        var goal: Float? = null
        var goalAt = 0L
        while (true) {
            delay(33)
            val now = SystemClock.uptimeMillis()
            val nowNs = now * 1_000_000L
            val dt = ((now - last) / 1000f).coerceIn(0f, 0.2f)
            last = now
            buttons.tick()
            // DynamicZoom drives the zoom itself; a setup or test uses the buttons for something else.
            val off = _ui.value.buttonSetup?.running == true || dolly.active
            while (true) {
                val ev = buttons.pollZoomEvent() ?: break
                if (off) continue
                when (ev) {
                    ZoomEvent.IN_START -> zc.holdStart(1, nowNs)
                    ZoomEvent.IN_END -> zc.holdEnd(1)
                    ZoomEvent.IN_CLICK -> zc.click(1)
                    ZoomEvent.OUT_START -> zc.holdStart(-1, nowNs)
                    ZoomEvent.OUT_END -> zc.holdEnd(-1)
                    ZoomEvent.OUT_CLICK -> zc.click(-1)
                }
            }
            if (off || (buttons.om7.value && !buttons.handleFresh())) zc.stop()
            else if (!buttons.om7.value) zc.level(buttons.zoomLevel(), nowNs)
            val out = zc.tick(nowNs)
            if (out.jump != 0) {
                val cam = engine.state.value
                val from = goal ?: engine.zoomNow()
                ZoomStops.next(ZoomStops.stops(cam.minZoom, cam.maxZoom, engine.sideLenses().map { it.factor }), from, out.jump > 0)?.let {
                    AppLog.d("Buttons", "Zoom slider quick push: %.2f× → %.2f×".format(from, it))
                    if (engine.switchFor(it)) goal = null else { goal = it; goalAt = now }
                }
            }
            if (out.speed != 0f) goal = null // holding: back to smooth zooming
            val g = goal
            if (g != null) {
                // Glide to the stop in about 0.2 s instead of cutting to it.
                val cur = engine.zoomNow()
                val next = cur * (g / cur).pow((dt / 0.07f).coerceAtMost(1f))
                if (abs(ln(g / next)) < 0.01f || now - goalAt > 1000) {
                    engine.setZoom(g)
                    goal = null
                } else {
                    engine.setZoom(next)
                }
                continue
            }
            speed += (out.speed - speed) * (dt / 0.12f).coerceAtMost(1f)
            if (abs(speed) > 0.02f) {
                if (zoomFrom == 0f) zoomFrom = engine.currentZoom()
                engine.zoomBy(exp(speed * ZOOM_RATE_LN * dt))
            } else if (out.speed == 0f) {
                speed = 0f
                if (zoomFrom != 0f) {
                    AppLog.d("Buttons", "Zoom slider hold: %.2f× → %.2f×".format(zoomFrom, engine.currentZoom()))
                    zoomFrom = 0f
                }
            }
        }
    }

    private fun onGesture(g: GestureEvent) {
        when (g) {
            is GestureEvent.Palm -> {
                if (tracker.enabled && tracker.state.value.status == TrackStatus.TRACKING) {
                    tracker.setEnabled(false)
                    _ui.update { it.copy(tracking = false) }
                    toast("Palm: tracking off")
                } else if (link.isReady && !settings.value.directionChecked && !directionCheckFailedThisSession) {
                    // Same as the Track button: learn the directions first, then lock on.
                    autoDirectionCheck(thenTrack = true, lockAt = g.x to g.y)
                } else {
                    tracker.lockOnPersonAt(g.x, g.y)
                    _ui.update { it.copy(tracking = true) }
                    toast("Palm: tracking you")
                }
            }
            GestureEvent.Victory -> {
                if (!settings.value.gestureRecord) return
                if (engine.state.value.recording) stopRecording()
                else withCountdown(3) {
                    when (val m = _ui.value.mode) {
                        CaptureMode.PHOTO -> engine.takePhoto()
                        CaptureMode.VIDEO, CaptureMode.DYNAMIC_ZOOM -> startVideo()
                        CaptureMode.TIMELAPSE, CaptureMode.HYPERLAPSE, CaptureMode.MOTIONLAPSE -> startLapse(m)
                        CaptureMode.PANO -> startPano()
                    }
                }
            }
        }
    }

    /** Hardware keys (incl. a gimbal acting as a Bluetooth keyboard). Returns true if consumed. */
    fun onKeyDown(keyCode: Int): Boolean {
        if (monitor.onKeyDuringCapture(keyCode)) return true
        // Between button-setup steps, a stray shutter press shouldn't start a recording.
        if (_ui.value.buttonSetup?.running == true && keyCode != KeyEvent.KEYCODE_BACK) return true
        if (buttons.onKey(keyCode)) return true
        if (settings.value.volumeKeyShutter &&
            (keyCode == KeyEvent.KEYCODE_VOLUME_UP || keyCode == KeyEvent.KEYCODE_VOLUME_DOWN || keyCode == KeyEvent.KEYCODE_CAMERA)
        ) {
            onShutter()
            return true
        }
        return false
    }

    // ---------------------------------------------------------------- Gimbal Lab

    fun hasBtPermissions(): Boolean {
        val ctx = getApplication<Application>()
        val perms = if (Build.VERSION.SDK_INT >= 31) listOf(Manifest.permission.BLUETOOTH_SCAN, Manifest.permission.BLUETOOTH_CONNECT)
        else listOf(Manifest.permission.ACCESS_FINE_LOCATION)
        return perms.all { ContextCompat.checkSelfPermission(ctx, it) == PackageManager.PERMISSION_GRANTED }
    }

    fun onPermissionsChanged() = autoConnect()

    private fun autoConnect() {
        val addr = settings.value.lastDevice ?: return
        if (hasBtPermissions() && !link.isReady) link.connect(addr)
    }

    fun scan() {
        if (!hasBtPermissions()) { toast("Allow Bluetooth permission first"); return }
        if (!link.bluetoothOn) { toast("Turn Bluetooth on"); return }
        link.startScan()
    }

    fun connect(address: String) {
        if (!hasBtPermissions()) { toast("Allow Bluetooth permission first"); return }
        link.connect(address)
    }

    fun disconnect(forget: Boolean) {
        link.disconnect(forget)
        if (forget) settings.update { it.copy(lastDevice = null) }
    }

    fun nudge(yawDps: Float, pitchDps: Float) {
        if (!link.isReady) { toast("Connect the gimbal first"); return }
        val before = gimbal.attitude
        val snap = monitor.snapshot()
        val cfg = settings.value
        val (ps, ts) = gimbal.viewSigns(cfg)
        lastNudge = yawDps to pitchDps
        AppLog.i("Lab", "Nudge: yaw %.0f, pitch %.0f °/s for 0.6 s (invert pan %b, tilt %b, selfie camera %b)".format(yawDps, pitchDps, cfg.invertPan, cfg.invertTilt, gimbal.frontCamera))
        gimbal.nudge(yawDps, pitchDps, 600)
        viewModelScope.launch {
            // Wait for a status push that arrived after the move settled (they come about once a second).
            val settledAt = SystemClock.uptimeMillis() + 900
            val deadline = settledAt + 2500
            var after = gimbal.attitude
            while (SystemClock.uptimeMillis() < deadline) {
                after = gimbal.attitude
                if (after != null && after.atMs >= settledAt) break
                delay(100)
            }
            logNudgeResult(before, after, snap)
            learnMotorSign(before, after, yawDps * ps, pitchDps * ts)
            val q = when {
                yawDps > 0 -> "Did the camera turn RIGHT?"
                yawDps < 0 -> "Did the camera turn LEFT?"
                pitchDps > 0 -> "Did the camera tilt UP?"
                else -> "Did the camera tilt DOWN?"
            }
            _ui.update { it.copy(axisPrompt = q) }
        }
    }

    private fun logNudgeResult(before: Attitude?, after: Attitude?, snap: Map<Long, ByteArray>) {
        if (before == null || after == null || after.atMs == before.atMs) {
            AppLog.w("Lab", "No fresh gimbal status to compare (before ${before != null}, after ${after != null})")
        } else {
            AppLog.i(
                "Lab",
                "Gimbal reports: yaw %+.1f°, pitch %+.1f°, roll %+.1f° (%s); b8 %s → %s, b20 %s → %s".format(
                    StatusPush.angleDiff(after.yaw, before.yaw), after.pitch - before.pitch, after.roll - before.roll,
                    if (after.fromQuat) "quaternion" else "bytes 0-5",
                    before.panMotor, after.panMotor, before.tiltMotor, after.tiltMotor,
                ),
            )
        }
        monitor.diffSince(snap).forEach { AppLog.d("Lab", it) }
    }

    /** [raw] yaw/pitch = the speeds the gimbal actually got (after the view signs). */
    private fun learnMotorSign(before: Attitude?, after: Attitude?, rawYaw: Float, rawPitch: Float) {
        if (before == null || after == null) return
        val bp = before.panMotor
        val ap = after.panMotor
        if (rawYaw != 0f && bp != null && ap != null) {
            val d = ap - bp
            if (abs(d) > 2f) {
                val raw = rawYaw
                val s = if (d * raw > 0) 1 else -1
                settings.update { it.copy(panMotorSign = s) }
                AppLog.i("Lab", "Pan motor moved %.1f° for raw yaw %.0f → sign %d".format(d, raw, s))
            }
        }
        val bt = before.tiltMotor
        val at = after.tiltMotor
        if (rawPitch != 0f && bt != null && at != null) {
            val d = at - bt
            if (abs(d) > 2f) {
                val raw = rawPitch
                val s = if (d * raw > 0) 1 else -1
                settings.update { it.copy(tiltMotorSign = s) }
                AppLog.i("Lab", "Tilt motor moved %.1f° for raw pitch %.0f → sign %d".format(d, raw, s))
            }
        }
    }

    // ---------------------------------------------------------------- Gimbal Lab diagnostics

    /** Test 1: does the gimbal read what we write? Asks its version (read-only) and for a reply to a stop command. */
    fun diagHearing() {
        if (!link.isReady) { toast("Connect the gimbal first"); return }
        viewModelScope.launch {
            val v = gimbal.request(GimbalCmd.GENERAL, GimbalCmd.VERSION, ByteArray(0))
            val vText = v.frame?.let { "answered (${describeReply(it)})" } ?: (v.error ?: "no answer")
            AppLog.i("Diag", "Version question: $vText")
            val z = gimbal.request(GimbalCmd.SET, GimbalCmd.SPEED, GimbalCmd.speed(0f, 0f, 0f, 0.1f))
            val zText = z.frame?.let { "answered (${describeReply(it)})" } ?: (z.error ?: "no answer")
            AppLog.i("Diag", "Stop command with reply requested: $zText")
            toast("Version question: $vText. Stop command: $zText.")
        }
    }

    private fun describeReply(f: com.lochan.omtracker.gimbal.DumlFrame): String {
        val p = f.payload
        val code = p.firstOrNull()?.let { "%02X".format(it.toInt() and 0xFF) } ?: "-"
        val text = String(p.drop(1).filter { it.toInt() in 32..126 }.toByteArray()).trim()
        return "code $code, ${p.size} bytes" + if (text.length >= 3) ", \"${text.take(40)}\"" else ""
    }

    /**
     * Test 2: one big pan move sent exactly the way the open-source project that moves an OM 7P does it —
     * a single 1-second speed command at 60°/s, then a stop. No direction settings applied.
     */
    fun diagStrongPan(right: Boolean) {
        if (!link.isReady) { toast("Connect the gimbal first"); return }
        viewModelScope.launch {
            val before = gimbal.attitude
            val snap = monitor.snapshot()
            val dps = if (right) 60f else -60f
            AppLog.i("Diag", "Strong pan test: yaw %+.0f°/s, one 1 s command, stop after 0.8 s".format(dps))
            val err = gimbal.send(GimbalCmd.SET, GimbalCmd.SPEED, GimbalCmd.speed(dps, 0f, 0f, 1.0f))
            if (err != null) { toast(err); return@launch }
            delay(800)
            gimbal.send(GimbalCmd.SET, GimbalCmd.SPEED, GimbalCmd.speed(0f, 0f, 0f, 1.0f))
            val settledAt = SystemClock.uptimeMillis() + 400
            val deadline = settledAt + 2500
            var after = gimbal.attitude
            while (SystemClock.uptimeMillis() < deadline) {
                after = gimbal.attitude
                if (after != null && after.atMs >= settledAt) break
                delay(100)
            }
            logNudgeResult(before, after, snap)
            _ui.update { it.copy(diagQuestion = "Did the phone swing ${if (right) "right" else "left"} by a lot (about 45°)?") }
        }
    }

    fun answerDiag(moved: Boolean) {
        AppLog.i("Diag", "User says: ${_ui.value.diagQuestion} → ${if (moved) "YES, it moved" else "NO, it did not move"}")
        _ui.update { it.copy(diagQuestion = null) }
    }

    @Volatile private var directionCheckRunning = false
    /** After one failed automatic check, don't block tracking with it again until the app restarts. */
    @Volatile private var directionCheckFailedThisSession = false

    /**
     * Moves the gimbal a little right, left, up and down while watching the whole picture slide. When the camera
     * turns right the scene slides left, so this tells us the real directions without asking. It also shows
     * whether the gimbal moves at all, and roughly how far compared with what we asked for.
     */
    fun autoDirectionCheck(thenTrack: Boolean = false, lockAt: Pair<Float, Float>? = null) {
        if (!link.isReady) { toast("Connect the gimbal first"); return }
        if (directionCheckRunning) return
        directionCheckRunning = true
        viewModelScope.launch {
            try {
                toast("Checking directions — the gimbal will move a little each way")
                AppLog.i("Check", "Direction check started (invert pan ${settings.value.invertPan}, tilt ${settings.value.invertTilt})")
                val r1 = probeMove(PROBE_YAW, 0f)
                val r2 = probeMove(-PROBE_YAW, 0f)
                val t1 = probeMove(0f, PROBE_PITCH)
                val t2 = probeMove(0f, -PROBE_PITCH)
                val st = tracker.state.value
                val (thX, thY) = TrackingController.tanHalves(st, engine.tanHalfLong())
                val fovX = 2f * Math.toDegrees(kotlin.math.atan(thX.toDouble())).toFloat()
                val fovY = 2f * Math.toDegrees(kotlin.math.atan(thY.toDouble())).toFloat()
                // Camera turned right ⇒ scene moved left (dx < 0). Camera tilted up ⇒ scene moved down (dy > 0).
                val right1 = -r1.dx * fovX
                val right2 = -r2.dx * fovX
                val up1 = t1.dy * fovY
                val up2 = t2.dy * fovY
                val expectPan = PROBE_YAW * PROBE_MS / 1000f
                val expectTilt = PROBE_PITCH * PROBE_MS / 1000f
                AppLog.i(
                    "Check",
                    "Pan moves seen: %+.1f° then %+.1f° (asked ±%.0f°, frames %d/%d usable). Tilt: %+.1f° then %+.1f° (asked ±%.0f°, frames %d/%d)".format(
                        right1, right2, expectPan, r1.usable + r2.usable, r1.frames + r2.frames,
                        up1, up2, expectTilt, t1.usable + t2.usable, t1.frames + t2.frames,
                    ),
                )
                val frames = r1.frames + r2.frames + t1.frames + t2.frames
                if (frames < 8) {
                    directionCheckFailedThisSession = true
                    toast("Couldn't see the camera picture. Do the check from the camera screen.")
                    AppLog.w("Check", "Too few frames ($frames) — camera not running?")
                    return@launch
                }
                val panScore = right1 - right2 // positive if "+yaw" turns right
                val tiltScore = up1 - up2
                val msgs = ArrayList<String>()
                var ok = true
                fun axis(name: String, score: Float, expect: Float, flip: () -> Unit) {
                    when {
                        abs(score) < expect * 0.5f -> {
                            ok = false
                            msgs += "$name: no movement seen"
                        }
                        score > 0 -> msgs += "$name OK"
                        else -> { flip(); msgs += "$name was reversed (fixed)" }
                    }
                }
                axis("Pan", panScore, expectPan * 2) { settings.update { it.copy(invertPan = !it.invertPan) } }
                axis("Tilt", tiltScore, expectTilt * 2) { settings.update { it.copy(invertTilt = !it.invertTilt) } }
                if (ok) settings.update { it.copy(directionChecked = true) }
                val summary = msgs.joinToString(" · ")
                AppLog.i("Check", "$summary → invert pan ${settings.value.invertPan}, tilt ${settings.value.invertTilt}")
                if (!ok) directionCheckFailedThisSession = true
                when {
                    thenTrack -> {
                        if (lockAt != null) tracker.lockOnPersonAt(lockAt.first, lockAt.second) else tracker.setEnabled(true)
                        _ui.update { it.copy(tracking = true) }
                        toast(
                            if (ok) "$summary. Tracking on: looking for a ${settings.value.subject.label.lowercase()}"
                            else "$summary — tracking anyway. Is DJI Mimo closed? Point at something with detail and re-run the check in Gimbal Lab.",
                        )
                    }
                    !ok -> toast("$summary. Is DJI Mimo closed? Point the camera at something with detail (not a blank wall).")
                    else -> toast(summary)
                }
            } finally {
                directionCheckRunning = false
            }
        }
    }

    private suspend fun probeMove(yawDps: Float, pitchDps: Float): com.lochan.omtracker.tracking.MotionProbe.Result {
        tracker.probe.start()
        delay(200)
        gimbal.nudge(yawDps, pitchDps, PROBE_MS)
        delay(PROBE_MS + 600)
        return tracker.probe.stop()
    }

    fun answerAxis(correct: Boolean) {
        val (y, p) = lastNudge ?: return
        AppLog.i("Lab", "Answer for nudge yaw %.0f / pitch %.0f: %s".format(y, p, if (correct) "moved the right way" else "moved the OPPOSITE way"))
        if (!correct) {
            if (y != 0f) settings.update { it.copy(invertPan = !it.invertPan) } else settings.update { it.copy(invertTilt = !it.invertTilt) }
            toast("Direction flipped. Nudge again to confirm.")
        } else {
            toast("Direction confirmed")
        }
        _ui.update { it.copy(axisPrompt = null) }
    }

    fun emergencyStop() {
        setJoystick(0f, 0f)
        cancelAutomation(null)
        tracker.setEnabled(false)
        _ui.update { it.copy(tracking = false) }
        gimbal.emergencyStop()
        toast("Stopped")
    }

    fun sendRaw(setHex: String, idHex: String, payloadHex: String): String {
        val set = setHex.trim().removePrefix("0x").toIntOrNull(16) ?: return "Bad command set"
        val id = idHex.trim().removePrefix("0x").toIntOrNull(16) ?: return "Bad command id"
        val payload = parseHex(payloadHex) ?: return "Bad payload hex"
        return gimbal.send(set, id, payload) ?: "Sent"
    }

    fun sendMode(mode: Int) = toast(gimbal.send(GimbalCmd.SET, GimbalCmd.MODE, GimbalCmd.mode(mode)) ?: "Mode $mode sent")

    fun sendOrientation(portrait: Boolean) =
        toast(gimbal.send(GimbalCmd.SET, GimbalCmd.ORIENT, GimbalCmd.orientation(portrait)) ?: if (portrait) "Portrait sent" else "Landscape sent")

    private val setupSteps = listOf(
        GimbalButton.RECORD to "Press the RECORD button once, wait a second. 3 times.",
        GimbalButton.TRIGGER to "Press the TRIGGER (under the handle) once, wait a second. 3 times.",
        GimbalButton.SWITCH to "Press the SWITCH button once, wait a second. 3 times.",
        GimbalButton.ZOOM_IN to "Push the ZOOM slider UP and let go. 3 times.",
        GimbalButton.ZOOM_OUT to "Push the ZOOM slider DOWN and let go. 3 times.",
    )

    /**
     * Guided setup: a hands-off moment, then one control at a time, and the app works out what each one sends.
     * With [only], just that control (checked against the hands-off moment and the other mapped controls).
     * Ends with a short joystick move, only so the log shows what the stick sends.
     */
    fun setupButtons(only: GimbalButton? = null) {
        if (_ui.value.buttonSetup?.running == true) return
        if (buttons.om7.value) {
            toast("Osmo Mobile 7: its buttons are built in, no setup needed")
            return
        }
        if (!link.isReady) toast("Gimbal not connected: only buttons that work like a keyboard can be found")
        viewModelScope.launch {
            val todo = setupSteps.filter { only == null || it.first == only }
            fun show(text: String) = _ui.update { it.copy(buttonSetup = ButtonSetup(text)) }
            AppLog.i("Lab", "Button setup started" + (only?.let { " ($it only)" } ?: ""))
            show("Hands off the gimbal for 3 seconds…")
            monitor.startCapture()
            delay(3000)
            val base = monitor.stopCapture()?.frames().orEmpty()
            val steps = ArrayList<ButtonAnalysis.Step>()
            for ((b, text) in todo) {
                for (n in 2 downTo 1) {
                    show("Next: $text\nStarting in $n…")
                    delay(1000)
                }
                show("Now: $text")
                AppLog.i("Lab", "Button setup: now ${b.name}")
                monitor.startCapture()
                delay(6500)
                val cap = monitor.stopCapture()
                val frames = cap?.frames().orEmpty()
                val keys = cap?.keys().orEmpty()
                val cands = ButtonAnalysis.analyze(base, frames, keys)
                AppLog.i(
                    "Lab",
                    "Button setup ${b.name}: " + cands.joinToString { "${it.sig.describe(::keyName)} (score ${it.score.toInt()}, ${it.hits}×)" }.ifEmpty { "nothing changed" },
                )
                steps += ButtonAnalysis.Step(b, cands, frames, keys)
            }
            if (only == null) {
                show("Last one: move the JOYSTICK right and let go, then up and let go.")
                AppLog.i("Lab", "Button setup: joystick right, then up (for the log)")
                delay(5000)
            }
            val taken = if (only == null) emptyList() else buttons.sigs.value.filterKeys { it != only }.values
            val picked = ButtonAnalysis.choose(steps, taken)
            if (only == null) GimbalButton.entries.forEach { buttons.clear(it) } else buttons.clear(only)
            buttons.setAll(picked)
            val results = todo.map { (b, _) ->
                "${b.label}: " + (picked[b]?.describe(::keyName) ?: "not found")
            }
            results.forEach { AppLog.i("Lab", "Button setup result: $it") }
            val missing = todo.map { it.first }.filter { it !in picked }
            val hint = when {
                missing.isEmpty() -> "All set. The buttons work on the camera screen now."
                GimbalButton.RECORD in missing -> "Some buttons sent nothing the app could see. Export the log and send it, so they can be added by hand."
                else -> "Some weren't found. Try those again with Redo, or export the log and send it."
            }
            _ui.update { it.copy(buttonSetup = ButtonSetup(hint, running = false, results = results)) }
        }
    }

    fun closeButtonSetup() = _ui.update { it.copy(buttonSetup = null) }

    /**
     * Osmo Mobile 7: records exactly what the zoom slider sends while it's held a little or all the way, each
     * way, and for quick pushes, with markers in the log (the slider seems to send short blips, not a steady
     * "held" state, so holding didn't zoom continuously).
     */
    /** Tries to open the lenses the phone hides from apps (ids 2–4 on this phone), logs the result, rebinds. */
    fun lensTest() {
        if (engine.state.value.recording) { toast("Stop recording first"); return }
        toast("Testing hidden lenses…")
        AppLog.i("Lab", "Lens test start")
        engine.checkExtras()
        engine.probeHiddenLenses(listOf("2", "3", "4")) {
            AppLog.i("Lab", "Lens test done")
            toast("Lens test done, save the log")
            _ui.update { it.copy(lensKey = null) }
            _ui.update { it.copy(mode = it.mode) }
            lastOwner?.get()?.let { o -> previewRef?.get()?.let { bindCamera(o, it) } }
        }
    }

    fun zoomSliderTest() {
        if (_ui.value.buttonSetup?.running == true) return
        if (!link.isReady) { toast("Connect the gimbal first"); return }
        viewModelScope.launch {
            fun show(text: String) = _ui.update { it.copy(buttonSetup = ButtonSetup(text)) }
            buttons.startTrace(70)
            AppLog.i("Lab", "Zoom slider test started")
            show("Hands off the zoom slider…")
            delay(2000)
            for (how in listOf("UP a little", "UP all the way", "DOWN a little", "DOWN all the way")) {
                for (n in 2 downTo 1) {
                    show("Next: push the zoom slider $how and HOLD it\nStarting in $n…")
                    delay(1000)
                }
                AppLog.i("Lab", "Zoom test: push $how and hold - now")
                for (n in 3 downTo 1) {
                    show("HOLD it $how… $n")
                    delay(1000)
                }
                AppLog.i("Lab", "Zoom test: $how - let go now")
                show("LET GO")
                delay(2000)
            }
            for (way in listOf("UP", "DOWN")) {
                AppLog.i("Lab", "Zoom test: quick pushes $way - now")
                show("Quick pushes: push $way all the way and let go at once. 3 times.")
                delay(5000)
            }
            AppLog.i("Lab", "Zoom slider test done")
            buttons.stopTrace()
            _ui.update { it.copy(buttonSetup = ButtonSetup("Done. Save or share the log (card 9) and send it.", running = false)) }
        }
    }

    /** Saves the log to Download/OM Tracker, so it can be attached to any chat (sharing to Claude opens a new one). */
    fun saveLog(context: Context) = logAction("Save") {
        val name = AppLog.saveToDownloads(context, logHeader())
        toast("Saved to Download/OM Tracker/$name. In the chat, tap + and attach it.")
    }

    fun copyLog(context: Context) = logAction("Copy") {
        val cm = context.getSystemService(ClipboardManager::class.java) ?: error("No clipboard")
        cm.setPrimaryClip(ClipData.newPlainText("OM Tracker log", AppLog.text(logHeader(), maxLines = 1500)))
        toast("Log copied. Paste it into the chat.")
    }

    fun exportLog(context: Context) = logAction("Share") {
        val file = AppLog.export(context, logHeader())
        val uri = FileProvider.getUriForFile(context, "${context.packageName}.files", file)
        val send = Intent(Intent.ACTION_SEND).apply {
            type = "text/plain"
            putExtra(Intent.EXTRA_STREAM, uri)
            putExtra(Intent.EXTRA_SUBJECT, file.name)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        context.startActivity(Intent.createChooser(send, "Share the log"))
    }

    /** Runs a log export; once the log (which includes any crash report) is out, the crash report is cleared. */
    private fun logAction(what: String, block: () -> Unit) {
        try {
            block()
            appRef.crashFile.let { if (it.exists()) it.delete() }
            _ui.update { it.copy(crashed = false) }
        } catch (t: Throwable) {
            AppLog.e("Lab", "$what failed", t)
            toast("$what failed: ${t.message}")
        }
    }

    private fun logHeader(): String {
        val crash = appRef.crashFile
        return buildString {
            appendLine("OM Tracker ${BuildConfig.VERSION_NAME}")
            appendLine("Device: ${Build.MANUFACTURER} ${Build.MODEL}, Android ${Build.VERSION.RELEASE} (SDK ${Build.VERSION.SDK_INT})")
            appendLine()
            appendLine("== Settings ==")
            appendLine(settings.value.toString())
            appendLine()
            appendLine("== Buttons ==")
            if (buttons.om7.value) appendLine("Osmo Mobile 7 layout (built in), zoom slider by its own decoder")
            buttons.active().forEach { (k, v) -> appendLine("$k: ${v.describe(::keyName)}") }
            if (buttons.om7.value && buttons.sigs.value.isNotEmpty()) appendLine("(learned, not used: ${buttons.sigs.value.size})")
            appendLine()
            appendLine("== Gimbal ==")
            appendLine(gimbal.status.value.toString())
            appendLine("Writes ${link.writes.get()}, write failures ${link.writeFailures.get()}, notifications ${link.notifications.get()}")
            appendLine("Camera: ${if (gimbal.frontCamera) "selfie (tilt flipped)" else "back"}")
            appendLine()
            appendLine("== Packets ==")
            monitor.rows().forEach { appendLine(it.describe()) }
            appendLine()
            appendLine("== Camera ==")
            appendLine(engine.report())
            appendLine()
            appendLine("== Tracker ==")
            appendLine(tracker.modelStatus.value)
            appendLine(tracker.state.value.toString())
            appendLine(trackingCtl.debug)
            if (crash.exists()) {
                appendLine()
                appendLine("== LAST CRASH ==")
                appendLine(crash.readText())
            }
        }
    }

    // ---------------------------------------------------------------- UI bits

    fun showSettings(show: Boolean) = _ui.update { it.copy(showSettings = show) }
    fun togglePro() = _ui.update { it.copy(showPro = !it.showPro) }
    fun applyManual(m: ManualControls) = engine.applyManual(m)
    fun updateSettings(block: (AppSettings) -> AppSettings) {
        val before = settings.value
        settings.update(block)
        val after = settings.value
        if (before.analysisRotationOffset != after.analysisRotationOffset) engine.updateUprightRotation()
        if (before.colorEffect != after.colorEffect) engine.applyManual(engine.state.value.manual)
    }

    fun toast(msg: String) = _ui.update { it.copy(message = msg) }
    fun clearMessage() = _ui.update { it.copy(message = null) }

    companion object {
        private const val PROBE_YAW = 20f
        private const val PROBE_PITCH = 15f
        private const val PROBE_MS = 600L
        /** ln of the zoom slider's full rate: 2.5× a second (it starts at about 1.4×: ZoomControl.SLOW). */
        private val ZOOM_RATE_LN = ln(2.5f)
    }

    override fun onCleared() {
        liveView.stop()
        webcam.stop()
        gimbal.removeSource(trackingCtl)
        gimbal.removeSource(joystick)
        gimbal.removeSource(script)
        engine.release()
        tracker.release()
        super.onCleared()
    }
}
