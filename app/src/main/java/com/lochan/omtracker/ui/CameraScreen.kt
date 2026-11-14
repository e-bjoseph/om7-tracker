package com.lochan.omtracker.ui

import android.content.Intent
import android.content.res.Configuration
import android.os.SystemClock
import androidx.camera.core.CameraSelector
import androidx.camera.view.PreviewView
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.detectTransformGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Build
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material3.Button
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.lochan.omtracker.camera.CameraUiState
import com.lochan.omtracker.camera.CaptureMode
import com.lochan.omtracker.control.ZoomStops
import com.lochan.omtracker.core.AppSettings
import com.lochan.omtracker.gimbal.GimbalController
import com.lochan.omtracker.gimbal.GimbalLink
import com.lochan.omtracker.tracking.NRect
import com.lochan.omtracker.tracking.TargetState
import com.lochan.omtracker.tracking.FollowMode
import com.lochan.omtracker.tracking.TrackStatus
import kotlinx.coroutines.delay
import kotlin.math.abs
import kotlin.math.roundToInt

@Composable
fun CameraScreen(vm: MainViewModel, hasCamera: Boolean, onRequestPermissions: () -> Unit, onOpenLab: () -> Unit) {
    val context = LocalContext.current
    val owner = LocalLifecycleOwner.current
    val ui by vm.ui.collectAsStateWithLifecycle()
    val cam by vm.engine.state.collectAsStateWithLifecycle()
    val target by vm.tracker.state.collectAsStateWithLifecycle()
    val settings by vm.settings.flow.collectAsStateWithLifecycle()
    val gimbal by vm.gimbal.status.collectAsStateWithLifecycle()
    val landscape = LocalConfiguration.current.orientation == Configuration.ORIENTATION_LANDSCAPE
    val previewView = remember {
        PreviewView(context).apply {
            scaleType = PreviewView.ScaleType.FIT_CENTER
            implementationMode = PreviewView.ImplementationMode.COMPATIBLE
        }
    }

    if (hasCamera) {
        LaunchedEffect(ui.mode, ui.lensFacing, ui.lensKey, settings.nightPhoto, settings.video, settings.highBitrate) { vm.bindCamera(owner, previewView) }
    }
    LaunchedEffect(ui.message) {
        if (ui.message != null) {
            delay(2500)
            vm.clearMessage()
        }
    }

    Box(Modifier.fillMaxSize().background(Color.Black)) {
        if (hasCamera) {
            AndroidView(factory = { previewView }, modifier = Modifier.fillMaxSize())
            if (cam.direct) AndroidView(factory = { ctx ->
                android.view.SurfaceView(ctx).apply {
                    holder.addCallback(object : android.view.SurfaceHolder.Callback {
                        override fun surfaceCreated(h: android.view.SurfaceHolder) {}
                        override fun surfaceChanged(h: android.view.SurfaceHolder, f: Int, w: Int, hh: Int) = vm.engine.setDirectSurface(h.surface, w, hh)
                        override fun surfaceDestroyed(h: android.view.SurfaceHolder) = vm.engine.setDirectSurface(null, 0, 0)
                    })
                }
            }, modifier = Modifier.fillMaxSize())
        } else {
            Column(Modifier.align(Alignment.Center).padding(24.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                Text("Camera, microphone and Bluetooth access are needed.", color = Color.White, textAlign = TextAlign.Center)
                Spacer(Modifier.height(12.dp))
                Button(onClick = onRequestPermissions) { Text("Grant access") }
            }
        }

        val aspect = frameAspect(target, ui.mode, landscape)
        PreviewOverlay(vm, ui, target, settings, aspect, mirror = ui.lensFacing == CameraSelector.LENS_FACING_FRONT)

        if (settings.teleprompter) Teleprompter(settings, cam.recording, Modifier.align(Alignment.TopCenter).padding(top = 52.dp))

        TopBar(vm, ui, cam, gimbal, target, settings, onOpenLab, Modifier.align(Alignment.TopCenter))

        if (landscape) {
            LeftControls(vm, ui, cam, Modifier.align(Alignment.CenterStart).padding(start = 12.dp))
            RightControls(vm, ui, cam, Modifier.align(Alignment.CenterEnd).padding(end = 12.dp)) { openMedia(context, cam) }
        } else {
            PortraitControls(vm, ui, cam, Modifier.align(Alignment.BottomCenter).padding(bottom = 16.dp)) { openMedia(context, cam) }
        }

        if (ui.showJoystick) {
            Joystick(
                onMove = { x, y -> vm.setJoystick(x, y) },
                modifier = Modifier.align(if (landscape) Alignment.BottomStart else Alignment.CenterStart)
                    .padding(start = if (landscape) 96.dp else 16.dp, bottom = if (landscape) 16.dp else 0.dp),
            )
        }
        if (ui.showPro) ProPanel(vm, cam, Modifier.align(Alignment.BottomCenter).padding(bottom = if (landscape) 8.dp else 200.dp))
        if (settings.showTrackerView) TrackerView(vm, Modifier.align(Alignment.BottomEnd).padding(end = if (landscape) 120.dp else 8.dp, bottom = if (landscape) 8.dp else 220.dp))
        if (settings.histogram) Histogram(vm, Modifier.align(Alignment.TopEnd).padding(top = 52.dp, end = if (landscape) 120.dp else 12.dp))

        if (ui.countdown > 0) {
            Text("${ui.countdown}", fontSize = 110.sp, color = Color.White, fontWeight = FontWeight.Bold, modifier = Modifier.align(Alignment.Center))
        }
        ui.busyText?.let { Pill(it, Modifier.align(Alignment.Center).offset(y = 90.dp)) }
        ui.message?.let { Pill(it, Modifier.align(Alignment.BottomCenter).padding(bottom = if (landscape) 24.dp else 210.dp)) }
        if (ui.showSettings) SettingsPanel(vm, settings, onClose = { vm.showSettings(false) })
    }
}

private fun openMedia(context: android.content.Context, cam: CameraUiState) {
    val uri = cam.lastMedia ?: return
    try {
        context.startActivity(Intent(Intent.ACTION_VIEW, uri).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION))
    } catch (_: Exception) {
    }
}

private fun frameAspect(t: TargetState, mode: CaptureMode, landscape: Boolean): Float {
    if (t.frameW > 0 && t.frameH > 0) return t.frameW.toFloat() / t.frameH
    val base = if (mode.isPhoto) 4f / 3f else 16f / 9f
    return if (landscape) base else 1f / base
}

// ---------------------------------------------------------------- overlay

@Composable
private fun PreviewOverlay(vm: MainViewModel, ui: MainViewModel.UiState, target: TargetState, settings: AppSettings, aspect: Float, mirror: Boolean) {
    BoxWithConstraints(Modifier.fillMaxSize()) {
        val wPx = constraints.maxWidth.toFloat()
        val hPx = constraints.maxHeight.toFloat()
        val mapper = remember(wPx, hPx, aspect, mirror) { PreviewMapper(wPx, hPx, aspect, mirror) }
        val adjust = ui.adjustFraming
        Canvas(
            Modifier
                .fillMaxSize()
                .pointerInput(mapper) {
                    detectTransformGestures { _, _, zoom, _ -> if (zoom != 1f) vm.engine.zoomBy(zoom) }
                }
                .pointerInput(mapper, adjust) {
                    if (adjust) {
                        detectDragGestures { change, _ ->
                            mapper.toFrame(change.position)?.let { vm.setFraming(it.x, it.y) }
                        }
                    } else {
                        detectTapGestures(
                            onTap = { o -> mapper.toFrame(o)?.let { vm.onPreviewTap(it.x, it.y, o.x, o.y) } },
                            onLongPress = { o -> mapper.toFrame(o)?.let { vm.onPreviewLongPress(it.x, it.y) } },
                        )
                    }
                },
        ) {
            val r = mapper.rect
            val thin = 1.dp.toPx()
            if (settings.grid) {
                for (i in 1..2) {
                    val x = r.left + r.width * i / 3f
                    val y = r.top + r.height * i / 3f
                    drawLine(Color.White.copy(alpha = 0.3f), Offset(x, r.top), Offset(x, r.bottom), thin)
                    drawLine(Color.White.copy(alpha = 0.3f), Offset(r.left, y), Offset(r.right, y), thin)
                }
            }
            for (d in target.detections) {
                if (d.box != target.box) drawBox(mapper, d.box, Color.White.copy(alpha = 0.45f), 1.5.dp.toPx())
            }
            target.box?.let { b ->
                val color = when (target.status) {
                    TrackStatus.TRACKING -> Accent
                    TrackStatus.LOST -> Warn
                    else -> Color.White
                }
                drawBox(mapper, b, color, 3.dp.toPx())
                drawCircle(color, 5.dp.toPx(), mapper.toView(target.aimX, target.aimY))
            }
            if (ui.tracking || adjust) {
                val f = mapper.toView(settings.framingX + vm.trackingCtl.nudge.offX, (if (target.label == "face") settings.faceFramingY else settings.framingY) + vm.trackingCtl.nudge.offY)
                val s = if (adjust) 22.dp.toPx() else 10.dp.toPx()
                val c = Accent.copy(alpha = if (adjust) 1f else 0.7f)
                drawLine(c, Offset(f.x - s, f.y), Offset(f.x + s, f.y), 2.dp.toPx())
                drawLine(c, Offset(f.x, f.y - s), Offset(f.x, f.y + s), 2.dp.toPx())
                if (adjust) drawCircle(c, s, f, style = Stroke(2.dp.toPx()))
            }
        }
        if (adjust) {
            Pill("Drag to set where your subject sits in the frame. Tap Frame again when done.", Modifier.align(Alignment.BottomCenter).padding(bottom = 120.dp))
        }
        target.note?.let { if (ui.tracking) Pill(it, Modifier.align(Alignment.TopCenter).padding(top = 52.dp)) }
    }
}

private fun DrawScope.drawBox(m: PreviewMapper, b: NRect, c: Color, stroke: Float) {
    val p1 = m.toView(b.l, b.t)
    val p2 = m.toView(b.r, b.b)
    drawRect(c, Offset(minOf(p1.x, p2.x), minOf(p1.y, p2.y)), Size(abs(p2.x - p1.x), abs(p2.y - p1.y)), style = Stroke(stroke))
}

// ---------------------------------------------------------------- top bar

@Composable
private fun TopBar(
    vm: MainViewModel,
    ui: MainViewModel.UiState,
    cam: CameraUiState,
    gimbal: GimbalController.Status,
    target: TargetState,
    settings: AppSettings,
    onOpenLab: () -> Unit,
    modifier: Modifier,
) {
    Row(modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 8.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        val (gText, gColor) = when (gimbal.link.state) {
            GimbalLink.State.READY -> "Gimbal ✓" to Accent.copy(alpha = 0.85f)
            GimbalLink.State.CONNECTING, GimbalLink.State.SETTING_UP -> "Gimbal…" to Warn.copy(alpha = 0.85f)
            else -> "No gimbal" to Panel
        }
        Pill(gText, color = gColor, textColor = if (gColor == Panel) Color.White else Color.Black, onClick = onOpenLab)
        if (ui.tracking) {
            val label = when (target.status) {
                TrackStatus.TRACKING -> if (target.follow == FollowMode.COAST) "Following (out of sight)" else "Tracking ${target.label} · ${target.fps.roundToInt()} fps"
                TrackStatus.LOST -> "Holding · looking for it"
                TrackStatus.SEARCHING -> "Searching"
                TrackStatus.IDLE -> "Tracking on"
            }
            Pill(label, color = if (target.status == TrackStatus.TRACKING) Accent.copy(alpha = 0.85f) else Panel, textColor = if (target.status == TrackStatus.TRACKING) Color.Black else Color.White)
        }
        if (cam.recording) RecordingPill(cam, vm)
        Pill(cam.videoLabel.ifEmpty { "…" })
        if (cam.error != null) Pill(cam.error, color = Danger)
        Spacer(Modifier.weight(1f))
        if (ui.crashed) Pill("Crash log ready", color = Danger, onClick = onOpenLab)
        IconButton(onClick = onOpenLab) { Icon(Icons.Default.Build, contentDescription = "Gimbal Lab", tint = Color.White) }
        IconButton(onClick = { vm.showSettings(true) }) { Icon(Icons.Default.Settings, contentDescription = "Settings", tint = Color.White) }
    }
}

@Composable
private fun RecordingPill(cam: CameraUiState, vm: MainViewModel) {
    var now by remember { mutableLongStateOf(SystemClock.elapsedRealtime()) }
    LaunchedEffect(cam.recordStartMs) {
        while (true) {
            now = SystemClock.elapsedRealtime()
            delay(500)
        }
    }
    val secs = ((now - cam.recordStartMs) / 1000).coerceAtLeast(0)
    val text = if (cam.lapse) {
        val frames = vm.engine.processor.lapseFrames
        "● %d:%02d · %d frames (%.1fs)".format(secs / 60, secs % 60, frames, frames / 30f)
    } else {
        "● %d:%02d".format(secs / 60, secs % 60)
    }
    Pill(text, color = Danger)
}

// ---------------------------------------------------------------- controls

@Composable
private fun RoundButton(text: String, active: Boolean = false, onClick: () -> Unit) {
    Box(
        Modifier.size(52.dp).background(if (active) Accent else Panel, CircleShape).clickable(onClick = onClick),
        contentAlignment = Alignment.Center,
    ) {
        Text(text, color = if (active) Color.Black else Color.White, fontSize = 11.sp, fontWeight = FontWeight.SemiBold, textAlign = TextAlign.Center)
    }
}

@Composable
private fun ShutterButton(mode: CaptureMode, recording: Boolean, busy: Boolean, onClick: () -> Unit) {
    Box(
        Modifier.size(76.dp).border(4.dp, Color.White, CircleShape).padding(8.dp).clickable(onClick = onClick),
        contentAlignment = Alignment.Center,
    ) {
        when {
            recording || busy -> Box(Modifier.size(26.dp).background(Danger, RoundedCornerShape(6.dp)))
            mode.isPhoto -> Box(Modifier.fillMaxSize().background(Color.White, CircleShape))
            else -> Box(Modifier.fillMaxSize().background(Danger, CircleShape))
        }
    }
}

@Composable
private fun ZoomChips(vm: MainViewModel, cam: CameraUiState, vertical: Boolean) {
    val factors = remember(cam.direct, cam.lensFactor) { vm.engine.sideLenses().map { it.factor } }
    val stops = ZoomStops.stops(cam.minZoom, cam.maxZoom, factors) // the same stops a quick push of the zoom slider jumps between
    val content: @Composable () -> Unit = {
        stops.forEach { z ->
            val active = abs(cam.zoom - z) < 0.05f
            Pill(
                if (z < 1f) "%.1fx".format(z) else "${z.roundToInt()}x",
                color = if (active) Color.White else Panel,
                textColor = if (active) Color.Black else Color.White,
                onClick = { vm.engine.setZoom(z, switchLens = true) },
            )
        }
        if (stops.none { abs(cam.zoom - it) < 0.05f }) Pill("%.1fx".format(cam.zoom), color = Color.White, textColor = Color.Black)
    }
    if (vertical) Column(verticalArrangement = Arrangement.spacedBy(6.dp)) { content() } else Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) { content() }
}

@Composable
private fun LeftControls(vm: MainViewModel, ui: MainViewModel.UiState, cam: CameraUiState, modifier: Modifier) {
    Column(modifier, verticalArrangement = Arrangement.spacedBy(10.dp), horizontalAlignment = Alignment.CenterHorizontally) {
        ZoomChips(vm, cam, vertical = true)
        Spacer(Modifier.height(4.dp))
        RoundButton("Track", ui.tracking) { vm.toggleTracking() }
        RoundButton("Centre") { vm.recenter() }
        RoundButton("Stick", ui.showJoystick) { vm.toggleJoystick() }
        RoundButton("Lens") { vm.cycleLens() }
        RoundButton("Pro", ui.showPro) { vm.togglePro() }
        RoundButton("Frame", ui.adjustFraming) { vm.toggleAdjustFraming() }
    }
}

@Composable
private fun RightControls(vm: MainViewModel, ui: MainViewModel.UiState, cam: CameraUiState, modifier: Modifier, onGallery: () -> Unit) {
    Column(modifier.width(120.dp), horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(10.dp)) {
        LazyColumn(Modifier.height(170.dp), horizontalAlignment = Alignment.CenterHorizontally) {
            items(CaptureMode.entries.toList()) { m -> ModeLabel(m, ui.mode == m) { vm.setMode(m) } }
        }
        ShutterButton(ui.mode, cam.recording, ui.busyText != null) { vm.onShutter() }
        Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            RoundButton("View", false, onGallery)
            Box(Modifier.size(52.dp).background(Panel, CircleShape).clickable { vm.switchCamera() }, contentAlignment = Alignment.Center) {
                Icon(Icons.Default.Refresh, contentDescription = "Switch camera", tint = Color.White)
            }
        }
    }
}

@Composable
private fun PortraitControls(vm: MainViewModel, ui: MainViewModel.UiState, cam: CameraUiState, modifier: Modifier, onGallery: () -> Unit) {
    Column(modifier.fillMaxWidth(), horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(10.dp)) {
        ZoomChips(vm, cam, vertical = false)
        Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            RoundButton("Track", ui.tracking) { vm.toggleTracking() }
            RoundButton("Centre") { vm.recenter() }
            RoundButton("Stick", ui.showJoystick) { vm.toggleJoystick() }
            RoundButton("Lens") { vm.cycleLens() }
            RoundButton("Pro", ui.showPro) { vm.togglePro() }
            RoundButton("Frame", ui.adjustFraming) { vm.toggleAdjustFraming() }
        }
        LazyRow(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
            items(CaptureMode.entries.toList()) { m -> ModeLabel(m, ui.mode == m) { vm.setMode(m) } }
        }
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(36.dp)) {
            RoundButton("View", false, onGallery)
            ShutterButton(ui.mode, cam.recording, ui.busyText != null) { vm.onShutter() }
            Box(Modifier.size(52.dp).background(Panel, CircleShape).clickable { vm.switchCamera() }, contentAlignment = Alignment.Center) {
                Icon(Icons.Default.Refresh, contentDescription = "Switch camera", tint = Color.White)
            }
        }
    }
}

@Composable
private fun ModeLabel(m: CaptureMode, selected: Boolean, onClick: () -> Unit) {
    Text(
        m.label,
        color = if (selected) Warn else Color.White.copy(alpha = 0.85f),
        fontSize = 12.sp,
        fontWeight = if (selected) FontWeight.Bold else FontWeight.Normal,
        modifier = Modifier.clickable(onClick = onClick).padding(horizontal = 8.dp, vertical = 6.dp),
    )
}

// ---------------------------------------------------------------- joystick, tracker view, histogram, teleprompter

@Composable
fun Joystick(onMove: (Float, Float) -> Unit, modifier: Modifier = Modifier) {
    var knob by remember { mutableStateOf(Offset.Zero) }
    Box(
        modifier
            .size(128.dp)
            .background(Panel, CircleShape)
            .pointerInput(Unit) {
                val r = size.width / 2f
                detectDragGestures(
                    onDragEnd = { knob = Offset.Zero; onMove(0f, 0f) },
                    onDragCancel = { knob = Offset.Zero; onMove(0f, 0f) },
                ) { change, drag ->
                    change.consume()
                    val n = knob + drag
                    val len = n.getDistance()
                    knob = if (len > r) n * (r / len) else n
                    onMove(knob.x / r, -knob.y / r)
                }
            },
        contentAlignment = Alignment.Center,
    ) {
        Box(Modifier.offset { IntOffset(knob.x.roundToInt(), knob.y.roundToInt()) }.size(44.dp).background(Color.White.copy(alpha = 0.85f), CircleShape))
    }
}

@Composable
private fun TrackerView(vm: MainViewModel, modifier: Modifier) {
    val frame by vm.tracker.debugFrame.collectAsStateWithLifecycle()
    val status by vm.tracker.modelStatus.collectAsStateWithLifecycle()
    Column(modifier.background(Panel, RoundedCornerShape(8.dp)).padding(6.dp)) {
        Text("Tracker view", color = Color.White, fontSize = 10.sp)
        frame?.let { Image(it.asImageBitmap(), contentDescription = "What the tracker sees", modifier = Modifier.size(160.dp)) }
        Text(status, color = Color.White.copy(alpha = 0.7f), fontSize = 9.sp, modifier = Modifier.width(160.dp))
        Text(vm.trackingCtl.debug, color = Accent, fontSize = 9.sp)
    }
}

@Composable
private fun Histogram(vm: MainViewModel, modifier: Modifier) {
    val bins by vm.tracker.histogram.collectAsStateWithLifecycle()
    val data = bins ?: return
    Canvas(modifier.size(width = 128.dp, height = 56.dp).background(Panel, RoundedCornerShape(6.dp))) {
        val max = (data.maxOrNull() ?: 1).coerceAtLeast(1).toFloat()
        val bw = size.width / data.size
        data.forEachIndexed { i, v ->
            val h = size.height * v / max
            drawRect(Color.White.copy(alpha = 0.8f), Offset(i * bw, size.height - h), Size(bw, h))
        }
    }
}

@Composable
private fun Teleprompter(settings: AppSettings, recording: Boolean, modifier: Modifier) {
    val scroll = rememberScrollState()
    LaunchedEffect(recording, settings.teleprompterSpeed, settings.teleprompterText) {
        if (!recording) {
            scroll.scrollTo(0)
            return@LaunchedEffect
        }
        while (true) {
            delay(50)
            scroll.scrollTo((scroll.value + (2 * settings.teleprompterSpeed).roundToInt().coerceAtLeast(1)).coerceAtMost(scroll.maxValue))
        }
    }
    Box(modifier.fillMaxWidth(0.6f).height(140.dp).background(Color.Black.copy(alpha = 0.55f), RoundedCornerShape(10.dp)).padding(12.dp)) {
        Text(
            settings.teleprompterText,
            color = Color.White,
            fontSize = 22.sp,
            lineHeight = 30.sp,
            textAlign = TextAlign.Center,
            modifier = Modifier.fillMaxWidth().verticalScroll(scroll),
        )
    }
}
