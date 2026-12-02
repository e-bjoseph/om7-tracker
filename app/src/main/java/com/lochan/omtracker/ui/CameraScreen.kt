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
import androidx.compose.foundation.gestures.calculateZoom
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.awaitEachGesture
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
import androidx.compose.foundation.layout.widthIn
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
import androidx.compose.ui.draw.clip
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.ui.graphics.asImageBitmap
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

        var showLive by remember { mutableStateOf(false) }
        TopBar(vm, ui, cam, gimbal, target, settings, onOpenLab, Modifier.align(Alignment.TopCenter)) {
            if (!settings.liveView) vm.settings.update { it.copy(liveView = true) }
            showLive = true
        }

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
        if (ui.showPro) ProPanel(vm, cam, Modifier.align(if (landscape) Alignment.BottomCenter else Alignment.Center).padding(horizontal = 12.dp, vertical = 8.dp))
        if (settings.showTrackerView) TrackerView(vm, Modifier.align(Alignment.BottomEnd).padding(end = if (landscape) 120.dp else 8.dp, bottom = if (landscape) 8.dp else 380.dp))
        if (settings.histogram) Histogram(vm, Modifier.align(Alignment.TopEnd).padding(top = 52.dp, end = if (landscape) 120.dp else 12.dp))

        if (ui.countdown > 0) {
            Text("${ui.countdown}", fontSize = 110.sp, color = Color.White, fontWeight = FontWeight.Bold, modifier = Modifier.align(Alignment.Center))
        }
        ui.busyText?.let { Box(Modifier.align(Alignment.Center).offset(y = 90.dp)) { StatusChip(it, dot = Warn) } }
        ui.message?.let { Box(Modifier.align(if (landscape) Alignment.BottomCenter else Alignment.Center).padding(bottom = if (landscape) 24.dp else 0.dp).offset(y = if (landscape) 0.dp else 150.dp)) { StatusChip(it, fill = GlassFillStrong) } }
        if (showLive) LiveSheet(vm, Modifier.align(Alignment.Center)) { showLive = false }
        if (ui.showFind) FindSheet(vm, Modifier.align(Alignment.Center))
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
        var sel by remember { mutableStateOf<androidx.compose.ui.geometry.Rect?>(null) }
        val view = androidx.compose.ui.platform.LocalView.current
        Canvas(
            Modifier
                .fillMaxSize()
                // One finger dragged: draw a box to track (like DJI Mimo). Two fingers: pinch to zoom.
                .pointerInput(mapper, adjust) {
                    if (adjust) return@pointerInput
                    awaitEachGesture {
                        val down = awaitFirstDown(requireUnconsumed = false)
                        val start = down.position
                        var drawing = false
                        var pinched = false
                        do {
                            val ev = awaitPointerEvent()
                            val pressed = ev.changes.filter { it.pressed }
                            if (pressed.size >= 2) {
                                pinched = true
                                drawing = false
                                sel = null
                                val z = ev.calculateZoom()
                                if (z != 1f) vm.engine.zoomBy(z)
                                ev.changes.forEach { it.consume() }
                            } else if (pressed.size == 1 && !pinched) {
                                val p = pressed[0].position
                                if (!drawing && (p - start).getDistance() > viewConfiguration.touchSlop * 2f) {
                                    drawing = true
                                    Feel.tick(view)
                                }
                                if (drawing) {
                                    sel = androidx.compose.ui.geometry.Rect(minOf(start.x, p.x), minOf(start.y, p.y), maxOf(start.x, p.x), maxOf(start.y, p.y))
                                    pressed[0].consume()
                                }
                            }
                        } while (ev.changes.any { it.pressed })
                        val box = sel
                        sel = null
                        if (drawing && box != null && box.width > 24f && box.height > 24f) {
                            val rr = mapper.rect
                            fun inside(o: Offset) = Offset(o.x.coerceIn(rr.left, rr.right - 1f), o.y.coerceIn(rr.top, rr.bottom - 1f))
                            val a = mapper.toFrame(inside(box.topLeft))
                            val b = mapper.toFrame(inside(box.bottomRight))
                            if (a != null && b != null) {
                                Feel.confirm(view)
                                vm.onPreviewBox(minOf(a.x, b.x), minOf(a.y, b.y), maxOf(a.x, b.x), maxOf(a.y, b.y))
                            }
                        }
                    }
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
            sel?.let { b ->
                drawRect(Accent.copy(alpha = 0.18f), b.topLeft, b.size)
                drawRect(Accent, b.topLeft, b.size, style = Stroke(2.dp.toPx(), pathEffect = androidx.compose.ui.graphics.PathEffect.dashPathEffect(floatArrayOf(14f, 10f))))
            }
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
    onLive: () -> Unit = {},
) {
    Column(modifier.fillMaxWidth().statusBarsPadding().padding(horizontal = 12.dp, vertical = 8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            val (gText, gDot) = when (gimbal.link.state) {
                GimbalLink.State.READY -> if (gimbal.motorsOff) "Motors off" to Danger else "OM 7" to Ok
                GimbalLink.State.CONNECTING, GimbalLink.State.SETTING_UP -> "Connecting" to Warn
                else -> "No gimbal" to Color(0xFF9CA3AF)
            }
            StatusChip(gText, dot = gDot, onClick = onOpenLab, desc = "Gimbal: $gText. Open Gimbal Lab")
            if (cam.recording) RecordingPill(cam, vm)
            else StatusChip(cam.videoLabel.ifEmpty { "…" }, onClick = { vm.showSettings(true) }, desc = "Quality ${cam.videoLabel}. Change in settings")
            Spacer(Modifier.weight(1f))
            val liveOn by vm.liveView.state.collectAsStateWithLifecycle()
            GlassIconButton("Live view: show the QR code to watch from another device", active = liveOn.running, size = 44.dp, onClick = onLive) { iconQr(it) }
            GlassIconButton("Gimbal Lab", size = 44.dp, onClick = onOpenLab) { iconWrench(it) }
            GlassIconButton("Settings", size = 44.dp, onClick = { vm.showSettings(true) }) { iconGear(it) }
        }
        // Second line only when there's something to say: tracking state, an error, a crash log.
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.CenterHorizontally)) {
            if (ui.tracking) {
                val (label, dot) = when (target.status) {
                    TrackStatus.TRACKING -> (if (target.follow == FollowMode.COAST) "Following · out of sight" else "Tracking ${target.label}") to Accent
                    TrackStatus.LOST -> "Holding · looking for it" to Warn
                    TrackStatus.SEARCHING -> "Looking for a subject" to Warn
                    TrackStatus.IDLE -> "Tracking on" to Accent
                }
                StatusChip(label, dot = dot)
            }
            if (gimbal.motorsOff) StatusChip("Gimbal motors are off · press its switch button", fill = Danger.copy(alpha = 0.85f))
            if (ui.adjustFraming) StatusChip("Drag to set where the subject sits", dot = Accent)
            val live by vm.liveView.state.collectAsStateWithLifecycle()
            if (live.running) StatusChip("Live · ${live.url?.removePrefix("http://")}" + if (live.viewers > 0) " · ${live.viewers} watching" else "", dot = if (live.viewers > 0) RecRed else Ok)
            live.error?.let { StatusChip(it, fill = Danger.copy(alpha = 0.85f)) }
            val webcam by vm.webcam.state.collectAsStateWithLifecycle()
            if (webcam.running) StatusChip(if (webcam.clients > 0) "Webcam · on air" else "Webcam · waiting for the computer", dot = if (webcam.clients > 0) RecRed else Ok)
            webcam.error?.let { StatusChip(it, fill = Danger.copy(alpha = 0.85f)) }
            cam.error?.let { StatusChip(it, fill = Danger.copy(alpha = 0.85f)) }
            if (ui.crashed) StatusChip("Crash log ready", fill = Danger.copy(alpha = 0.85f), onClick = onOpenLab)
        }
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
    val blink = (now / 500) % 2 == 0L
    val text = if (cam.lapse) {
        val frames = vm.engine.processor.lapseFrames
        "%d:%02d · %d frames · %.1fs".format(secs / 60, secs % 60, frames, frames / 30f)
    } else {
        "%d:%02d".format(secs / 60, secs % 60)
    }
    StatusChip(text, dot = if (blink) Color.White else Color.White.copy(alpha = 0.3f), fill = RecRed.copy(alpha = 0.9f))
}

// ---------------------------------------------------------------- controls

private fun modeName(m: CaptureMode) = when (m) {
    CaptureMode.PANO -> "Pano"
    CaptureMode.PHOTO -> "Photo"
    CaptureMode.VIDEO -> "Video"
    CaptureMode.DYNAMIC_ZOOM -> "Dolly zoom"
    CaptureMode.TIMELAPSE -> "Timelapse"
    CaptureMode.HYPERLAPSE -> "Hyperlapse"
    CaptureMode.MOTIONLAPSE -> "Motionlapse"
}

@Composable
private fun ZoomChips(vm: MainViewModel, cam: CameraUiState, vertical: Boolean) {
    val factors = remember(cam.direct, cam.lensFactor) { vm.engine.sideLenses().map { it.factor } }
    val stops = ZoomStops.stops(cam.minZoom, cam.maxZoom, factors) // the same stops a quick push of the zoom slider jumps between
    val sel = stops.indexOfFirst { abs(cam.zoom - it) < 0.05f }
    val labels = stops.mapIndexed { i, z ->
        when {
            i == sel -> if (z < 1f) "%.1f×".format(z) else "${z.roundToInt()}×"
            sel < 0 && i == stops.indexOfLast { it <= cam.zoom } -> "%.1f×".format(cam.zoom) // between stops: show the real zoom here
            z < 1f -> ".%d".format((z * 10).roundToInt())
            else -> "${z.roundToInt()}"
        }
    }
    val hl = if (sel >= 0) sel else stops.indexOfLast { it <= cam.zoom }.coerceAtLeast(0)
    Segmented(labels, hl, vertical, stops.map { "Zoom %.1f times".format(it) }) { i -> vm.engine.setZoom(stops[i], switchLens = true) }
}

@Composable
private fun ModeStrip(vm: MainViewModel, ui: MainViewModel.UiState, vertical: Boolean, modifier: Modifier = Modifier) {
    val modes = CaptureMode.entries.toList()
    val idx = modes.indexOf(ui.mode)
    val state = androidx.compose.foundation.lazy.rememberLazyListState()
    LaunchedEffect(idx) { state.animateScrollToItem((idx - 1).coerceAtLeast(0)) }
    val item: @Composable (CaptureMode) -> Unit = { m ->
        val on = m == ui.mode
        val bg by androidx.compose.animation.animateColorAsState(if (on) GlassChip else Color.Transparent, label = "mode")
        Box(
            Modifier.height(40.dp).pressable("${modeName(m)} mode", selected = on, role = androidx.compose.ui.semantics.Role.Tab, haptic = Feel::tick) { vm.setMode(m) }
                .clip(RoundedCornerShape(20.dp)).background(bg).padding(horizontal = 14.dp),
            contentAlignment = Alignment.Center,
        ) {
            Text(modeName(m), color = if (on) Color.White else Color.White.copy(alpha = 0.7f), fontSize = 14.sp, fontWeight = if (on) FontWeight.Bold else FontWeight.Medium, maxLines = 1)
        }
    }
    if (vertical) LazyColumn(modifier, state = state, horizontalAlignment = Alignment.CenterHorizontally) { items(modes) { item(it) } }
    else LazyRow(modifier, state = state, horizontalArrangement = Arrangement.spacedBy(2.dp)) { items(modes) { item(it) } }
}

/** Last photo or clip as a small rounded thumbnail; tap to open it. */
@Composable
private fun GalleryButton(cam: CameraUiState, onGallery: () -> Unit) {
    val context = LocalContext.current
    var thumb by remember { mutableStateOf<androidx.compose.ui.graphics.ImageBitmap?>(null) }
    LaunchedEffect(cam.lastMedia) {
        val uri = cam.lastMedia ?: return@LaunchedEffect
        thumb = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
            try { context.contentResolver.loadThumbnail(uri, android.util.Size(160, 160), null).asImageBitmap() } catch (t: Throwable) { null }
        }
    }
    Box(
        Modifier.size(52.dp).pressable("Open last photo or video", onClick = onGallery).clip(RoundedCornerShape(14.dp))
            .background(Color(0xFF3A434C)).border(2.dp, Color.White.copy(alpha = 0.85f), RoundedCornerShape(14.dp)),
    ) {
        thumb?.let { androidx.compose.foundation.Image(it, null, Modifier.fillMaxSize(), contentScale = androidx.compose.ui.layout.ContentScale.Crop) }
    }
}

@Composable
private fun FlipButton(vm: MainViewModel) {
    GlassIconButton("Switch front or back camera", size = 52.dp, onClick = { vm.switchCamera() }) { iconFlip(it) }
}

/** Main tools: Track, Pro, Frame and More (Centre, Stick, Lens live in More). */
@Composable
private fun Tools(vm: MainViewModel, ui: MainViewModel.UiState, more: Boolean, onMore: () -> Unit, vertical: Boolean) {
    if (vertical) {
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            ToolTile("Track", ui.tracking, Modifier.width(96.dp), "Tracking", onClick = { vm.toggleTracking() }) { iconTarget(it) }
            ToolTile("Pro", ui.showPro, Modifier.width(96.dp), "Pro controls", onClick = { vm.togglePro() }) { iconSliders(it) }
            ToolTile("Frame", ui.adjustFraming, Modifier.width(96.dp), "Set framing", onClick = { vm.toggleAdjustFraming() }) { iconFrame(it) }
            ToolTile("More", more, Modifier.width(96.dp), "More tools", onClick = onMore) { iconMore(it) }
        }
    } else {
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            ToolTile("Track", ui.tracking, Modifier.weight(1.25f), "Tracking", onClick = { vm.toggleTracking() }) { iconTarget(it) }
            ToolTile("Pro", ui.showPro, Modifier.weight(1f), "Pro controls", onClick = { vm.togglePro() }) { iconSliders(it) }
            ToolTile("Frame", ui.adjustFraming, Modifier.weight(1f), "Set framing", onClick = { vm.toggleAdjustFraming() }) { iconFrame(it) }
            ToolTile("", more, Modifier.weight(0.6f), "More tools", onClick = onMore) { iconMore(it) }
        }
    }
}

/** The "More" tray: the less-used tools, each with its name. */
@Composable
private fun MoreTray(vm: MainViewModel, ui: MainViewModel.UiState, vertical: Boolean) {
    val items: List<@Composable (Modifier) -> Unit> = listOf(
        { m -> ToolTile("Centre", false, m, "Recentre the gimbal", onClick = { vm.recenter() }) { iconCentre(it) } },
        { m -> ToolTile("Stick", ui.showJoystick, m, "On-screen joystick", onClick = { vm.toggleJoystick() }) { iconStick(it) } },
        { m -> ToolTile("Lens", false, m, "Next lens", onClick = { vm.cycleLens() }) { iconLens(it) } },
        { m -> ToolTile("Find", ui.showFind, m, "Find and track something by name", onClick = { vm.showFind(true) }) { iconTarget(it) } },
    )
    if (vertical) Column(Modifier.glass(RoundedCornerShape(22.dp)).padding(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) { items.forEach { it(Modifier.width(96.dp)) } }
    else Row(Modifier.fillMaxWidth().glass(RoundedCornerShape(22.dp)).padding(8.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) { items.forEach { it(Modifier.weight(1f)) } }
}

@Composable
private fun LeftControls(vm: MainViewModel, ui: MainViewModel.UiState, cam: CameraUiState, modifier: Modifier) {
    var more by remember { mutableStateOf(false) }
    Row(modifier.navigationBarsPadding(), horizontalArrangement = Arrangement.spacedBy(10.dp), verticalAlignment = Alignment.CenterVertically) {
        ZoomChips(vm, cam, vertical = true)
        Column(Modifier.glass(RoundedCornerShape(24.dp)).padding(8.dp)) { Tools(vm, ui, more, { more = !more }, vertical = true) }
        androidx.compose.animation.AnimatedVisibility(more) { MoreTray(vm, ui, vertical = true) }
    }
}

@Composable
private fun RightControls(vm: MainViewModel, ui: MainViewModel.UiState, cam: CameraUiState, modifier: Modifier, onGallery: () -> Unit) {
    Column(
        modifier.navigationBarsPadding().width(132.dp).glass(RoundedCornerShape(28.dp)).padding(vertical = 12.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        ModeStrip(vm, ui, vertical = true, modifier = Modifier.height(150.dp))
        GlassShutter(ui.mode.isPhoto, cam.recording, ui.busyText != null) { vm.onShutter() }
        Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            GalleryButton(cam, onGallery)
            FlipButton(vm)
        }
    }
}

@Composable
private fun PortraitControls(vm: MainViewModel, ui: MainViewModel.UiState, cam: CameraUiState, modifier: Modifier, onGallery: () -> Unit) {
    var more by remember { mutableStateOf(false) }
    Column(modifier.fillMaxWidth().navigationBarsPadding().padding(horizontal = 12.dp), horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(12.dp)) {
        ZoomChips(vm, cam, vertical = false)
        androidx.compose.animation.AnimatedVisibility(more) { MoreTray(vm, ui, vertical = false) }
        Column(
            Modifier.fillMaxWidth().glass(RoundedCornerShape(30.dp), GlassFillStrong).padding(start = 10.dp, end = 10.dp, top = 10.dp, bottom = 12.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            ModeStrip(vm, ui, vertical = false)
            Row(Modifier.fillMaxWidth().padding(horizontal = 14.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.SpaceBetween) {
                GalleryButton(cam, onGallery)
                GlassShutter(ui.mode.isPhoto, cam.recording, ui.busyText != null) { vm.onShutter() }
                FlipButton(vm)
            }
            Tools(vm, ui, more, { more = !more }, vertical = false)
        }
    }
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


/** Live view card: QR code of the page's link, the link, who's watching, and a stop button. */
/** "Track by name": type what to follow; Mirage finds it in the picture. */
@Composable
private fun FindSheet(vm: MainViewModel, modifier: Modifier) {
    var text by remember { mutableStateOf("") }
    Column(
        modifier.padding(16.dp).widthIn(max = 420.dp).fillMaxWidth().glass(RoundedCornerShape(24.dp), GlassFillStrong).padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Text("Track by name", color = Color.White, fontSize = 18.sp, fontWeight = FontWeight.Bold)
        Text("Type what to follow, like \"red mug\", \"guitar\" or \"dog\". Mirage finds it, then tracking takes over and looks for it again if it's lost.", color = Color.White.copy(alpha = 0.75f), fontSize = 13.sp)
        androidx.compose.material3.OutlinedTextField(
            value = text, onValueChange = { text = it }, singleLine = true, label = { Text("What to track") },
            modifier = Modifier.fillMaxWidth(),
            keyboardOptions = androidx.compose.foundation.text.KeyboardOptions(imeAction = androidx.compose.ui.text.input.ImeAction.Search),
            keyboardActions = androidx.compose.foundation.text.KeyboardActions(onSearch = { vm.trackByName(text) }),
        )
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            ToolTile("Cancel", false, Modifier.weight(1f), onClick = { vm.showFind(false) }) { iconClose(it) }
            ToolTile("Find", true, Modifier.weight(1f), "Find and track", onClick = { vm.trackByName(text) }) { iconTarget(it) }
        }
    }
}

@Composable
private fun LiveSheet(vm: MainViewModel, modifier: Modifier, onClose: () -> Unit) {
    val live by vm.liveView.state.collectAsStateWithLifecycle()
    val qr = remember(live.url) { live.url?.let { com.lochan.omtracker.stream.Qr.bitmap(it, 600)?.asImageBitmap() } }
    Column(
        modifier.padding(24.dp).glass(RoundedCornerShape(28.dp), GlassFillStrong).padding(20.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text("Live view", color = Color.White, fontSize = 18.sp, fontWeight = FontWeight.Bold, modifier = Modifier.weight(1f))
            GlassIconButton("Close", size = 40.dp, onClick = onClose) { iconClose(it) }
        }
        when {
            live.error != null -> Text(live.error!!, color = Color.White)
            !live.running || qr == null -> Text("Starting…", color = Color.White)
            else -> {
                androidx.compose.foundation.Image(qr, "QR code for ${live.url}", Modifier.size(240.dp).clip(RoundedCornerShape(16.dp)))
                Text(live.url ?: "", color = Color.White, fontSize = 16.sp, fontWeight = FontWeight.SemiBold)
                Text(
                    if (live.viewers > 0) "${live.viewers} watching" else "Scan with a phone on the same Wi-Fi or this phone's hotspot",
                    color = Color.White.copy(alpha = 0.75f), fontSize = 13.sp, textAlign = TextAlign.Center,
                )
            }
        }
        ToolTile("Stop live view", false, Modifier.fillMaxWidth(), onClick = {
            vm.settings.update { it.copy(liveView = false) }
            onClose()
        }) { iconClose(it) }
    }
}
