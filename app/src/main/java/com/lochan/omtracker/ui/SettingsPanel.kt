package com.lochan.omtracker.ui

import android.hardware.camera2.CaptureRequest
import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Slider
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.lochan.omtracker.camera.CameraUiState
import com.lochan.omtracker.core.AppSettings
import com.lochan.omtracker.core.SubjectType
import com.lochan.omtracker.core.TrackSpeed
import com.lochan.omtracker.core.VideoPreset
import kotlin.math.ln
import kotlin.math.exp
import kotlin.math.roundToInt
import kotlin.math.roundToLong

@Composable
fun SettingsPanel(vm: MainViewModel, s: AppSettings, onClose: () -> Unit) {
    val set: ((AppSettings) -> AppSettings) -> Unit = { vm.updateSettings(it) }
    Surface(Modifier.fillMaxSize(), color = Color(0xF20E1013)) {
        LazyColumn(Modifier.fillMaxSize().padding(horizontal = 20.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            item {
                Row(Modifier.fillMaxWidth().padding(top = 12.dp), verticalAlignment = Alignment.CenterVertically) {
                    Text("Settings", color = Color.White, fontSize = 22.sp, fontWeight = FontWeight.Bold, modifier = Modifier.weight(1f))
                    IconButton(onClick = onClose) { Icon(Icons.Default.Close, contentDescription = "Close", tint = Color.White) }
                }
            }

            item { Section("Video") }
            item { Choice("Resolution", VideoPreset.entries.toList(), s.video, { it.label }) { v -> set { it.copy(video = v) } } }
            item { Toggle("Live view over Wi-Fi", "Watch and control from another phone or laptop: open the link shown on the camera screen in any browser on the same Wi-Fi or this phone's hotspot", s.liveView) { v -> set { it.copy(liveView = v) } } }
            item { Toggle("Live view in 1080p", "Sharper, a little more delay and heat (off = 720p)", s.liveViewHd) { v -> set { it.copy(liveViewHd = v, liveView = false) } } }
            item { Toggle("Webcam output", "Use this phone as a computer's webcam, over the USB cable or Wi-Fi: a plain H.264 stream on port 8081 (see the README)", s.webcam) { v -> set { it.copy(webcam = v) } } }
            item { Toggle("Webcam in 1080p", "Off = 720p: less heat, softer picture", s.webcamHd) { v -> set { it.copy(webcamHd = v, webcam = false) } } }
            item { Toggle("Better object detection (YOLO11n)", "Newer detector for things that aren't people. Runs on the GPU; off = the old EfficientDet", s.yolo) { v -> set { it.copy(yolo = v) } } }
            item { Toggle("HEVC video (H.265)", "Sharper video at the same file size. Records through the direct camera path", s.hevc) { v -> set { it.copy(hevc = v) } } }
            item { Toggle("Night photo", "Phone's own Night mode in Photo (main lens). Tracking pauses while it's on.", s.nightPhoto) { v -> set { it.copy(nightPhoto = v) } } }
            item { Toggle("High bitrate", "Bigger files, more detail", s.highBitrate) { v -> set { it.copy(highBitrate = v) } } }
            item { Toggle("Record audio", null, s.audio) { v -> set { it.copy(audio = v) } } }
            item { Choice("Countdown", listOf(0, 3, 5, 10), s.countdownS, { if (it == 0) "Off" else "${it}s" }) { v -> set { it.copy(countdownS = v) } } }
            item {
                Choice(
                    "Colour effect",
                    listOf(CaptureRequest.CONTROL_EFFECT_MODE_OFF, CaptureRequest.CONTROL_EFFECT_MODE_MONO, CaptureRequest.CONTROL_EFFECT_MODE_SEPIA, CaptureRequest.CONTROL_EFFECT_MODE_NEGATIVE, CaptureRequest.CONTROL_EFFECT_MODE_AQUA),
                    s.colorEffect,
                    { when (it) { CaptureRequest.CONTROL_EFFECT_MODE_MONO -> "Mono"; CaptureRequest.CONTROL_EFFECT_MODE_SEPIA -> "Sepia"; CaptureRequest.CONTROL_EFFECT_MODE_NEGATIVE -> "Negative"; CaptureRequest.CONTROL_EFFECT_MODE_AQUA -> "Aqua"; else -> "None" } },
                ) { v -> set { it.copy(colorEffect = v) } }
            }
            item { Toggle("Volume keys take the shot", "Also works with a Bluetooth shutter remote", s.volumeKeyShutter) { v -> set { it.copy(volumeKeyShutter = v) } } }

            item { Section("Tracking") }
            item { Choice("Subject", SubjectType.entries.toList(), s.subject, { it.label }) { v -> set { it.copy(subject = v) } } }
            item { Choice("Motion style", TrackSpeed.entries.toList(), s.trackSpeed, { it.label }) { v -> set { it.copy(trackSpeed = v) } } }
            item { Text("Cinematic: slow, soft, up to 30°/s. Normal: up to 60°/s. Sport: up to 90°/s (raise Top speed below to allow it).", color = Color.Gray, fontSize = 12.sp) }
            item { SliderRow("Deadzone", s.deadzoneDeg, 0.5f..8f, "%.1f°") { v -> set { it.copy(deadzoneDeg = v) } } }
            item { Toggle("Follow up/down (tilt)", null, s.trackTilt) { v -> set { it.copy(trackTilt = v) } } }
            item { SliderRow("Look-ahead (prediction)", s.latencyFactor, 0f..1.2f, "%.2f") { v -> set { it.copy(latencyFactor = v) } } }
            item { Toggle("Show detected objects", null, s.showDetections) { v -> set { it.copy(showDetections = v) } } }
            item { Toggle("Gesture control", "Palm = start/stop tracking, V sign = record. Uses more battery.", s.gestures) { v -> set { it.copy(gestures = v) } } }
            item { Toggle("V sign starts recording", null, s.gestureRecord) { v -> set { it.copy(gestureRecord = v) } } }
            item { Toggle("Joystick framing", "OM 7 stick slides where the subject sits in the frame while tracking", s.stickFraming) { v -> set { it.copy(stickFraming = v) } } }
            item { Text("Framing point: (%.2f, %.2f), eyes for faces at %.2f. Use the Frame button while tracking to drag it.".format(s.framingX, s.framingY, s.faceFramingY), color = Color.Gray, fontSize = 12.sp) }

            item { Section("Gimbal") }
            item { SliderRow("Top speed", s.maxSpeedDps, 20f..120f, "%.0f°/s") { v -> set { it.copy(maxSpeedDps = v) } } }
            item { SliderRow("Joystick speed", s.joystickSpeedDps, 5f..120f, "%.0f°/s") { v -> set { it.copy(joystickSpeedDps = v) } } }
            item { Toggle("Invert pan", "Set automatically by the direction check in Gimbal Lab", s.invertPan) { v -> set { it.copy(invertPan = v) } } }
            item { Toggle("Invert tilt", "For the back camera. The selfie camera flips tilt by itself", s.invertTilt) { v -> set { it.copy(invertTilt = v) } } }

            item { Section("Timelapse, Motionlapse, Pano") }
            item { Choice("Timelapse interval", listOf(0.5f, 1f, 2f, 3f, 5f, 10f), s.lapseIntervalS, { "${it}s" }) { v -> set { it.copy(lapseIntervalS = v) } } }
            item { Choice("Hyperlapse speed", listOf(2, 5, 10, 15, 30), s.hyperlapseFactor, { "${it}x" }) { v -> set { it.copy(hyperlapseFactor = v) } } }
            item { Choice("Motionlapse direction", listOf(-1, 1), s.motionDirection, { if (it < 0) "Left" else "Right" }) { v -> set { it.copy(motionDirection = v) } } }
            item { SliderRow("Motionlapse angle", s.motionAngleDeg, 10f..300f, "%.0f°") { v -> set { it.copy(motionAngleDeg = v) } } }
            item { SliderRow("Motionlapse duration", s.motionDurationMin, 0.5f..30f, "%.1f min") { v -> set { it.copy(motionDurationMin = v) } } }
            item { SliderRow("Pano sweep", s.panoAngleDeg, 60f..300f, "%.0f°") { v -> set { it.copy(panoAngleDeg = v) } } }
            item { Choice("Pano photos", listOf(3, 5, 7, 9, 12), s.panoShots, { "$it" }) { v -> set { it.copy(panoShots = v) } } }

            item { Section("Display") }
            item { Toggle("Grid", null, s.grid) { v -> set { it.copy(grid = v) } } }
            item { Toggle("Histogram", null, s.histogram) { v -> set { it.copy(histogram = v) } } }
            item { Toggle("Tracker view (debug)", "Shows the small image the tracker sees", s.showTrackerView) { v -> set { it.copy(showTrackerView = v) } } }

            item { Section("Teleprompter") }
            item { Toggle("Show teleprompter", "Scrolls while recording", s.teleprompter) { v -> set { it.copy(teleprompter = v) } } }
            item { SliderRow("Scroll speed", s.teleprompterSpeed, 0.3f..4f, "%.1fx") { v -> set { it.copy(teleprompterSpeed = v) } } }
            item {
                OutlinedTextField(
                    value = s.teleprompterText,
                    onValueChange = { t -> set { it.copy(teleprompterText = t) } },
                    label = { Text("Script") },
                    modifier = Modifier.fillMaxWidth().height(160.dp),
                )
            }
            item { Spacer(Modifier.height(40.dp)) }
        }
    }
}

@Composable
private fun Section(title: String) {
    Column(Modifier.padding(top = 18.dp, bottom = 4.dp)) {
        Text(title.uppercase(), color = Accent, fontSize = 12.sp, fontWeight = FontWeight.Bold)
        HorizontalDivider(color = Color.White.copy(alpha = 0.1f), modifier = Modifier.padding(top = 4.dp))
    }
}

@Composable
fun Toggle(title: String, subtitle: String?, checked: Boolean, onChange: (Boolean) -> Unit) {
    Row(Modifier.fillMaxWidth().padding(vertical = 4.dp), verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            Text(title, color = Color.White, fontSize = 15.sp)
            if (subtitle != null) Text(subtitle, color = Color.Gray, fontSize = 12.sp)
        }
        Switch(checked = checked, onCheckedChange = onChange)
    }
}

@Composable
fun <T> Choice(title: String, options: List<T>, selected: T, label: (T) -> String, onSelect: (T) -> Unit) {
    Column(Modifier.fillMaxWidth().padding(vertical = 4.dp)) {
        Text(title, color = Color.White, fontSize = 15.sp)
        Row(Modifier.horizontalScroll(rememberScrollState()).padding(top = 4.dp), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            options.forEach { o ->
                val on = o == selected
                Pill(label(o), color = if (on) Accent else Color(0xFF2A2D33), textColor = if (on) Color.Black else Color.White, onClick = { onSelect(o) })
            }
        }
    }
}

@Composable
fun SliderRow(title: String, value: Float, range: ClosedFloatingPointRange<Float>, format: String, onChange: (Float) -> Unit) {
    Column(Modifier.fillMaxWidth().padding(vertical = 2.dp)) {
        Row {
            Text(title, color = Color.White, fontSize = 15.sp, modifier = Modifier.weight(1f))
            Text(format.format(value), color = Color.Gray, fontSize = 13.sp)
        }
        Slider(value = value.coerceIn(range.start, range.endInclusive), onValueChange = onChange, valueRange = range)
    }
}

// ---------------------------------------------------------------- pro controls

@Composable
fun ProPanel(vm: MainViewModel, cam: CameraUiState, modifier: Modifier) {
    val m = cam.manual
    val caps = cam.caps
    Column(
        modifier.widthIn(max = 440.dp).fillMaxWidth().glass(RoundedCornerShape(24.dp), GlassFillStrong).padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(2.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text("Pro", color = Color.White, fontWeight = FontWeight.Bold, modifier = Modifier.weight(1f))
            TextButton(onClick = { vm.applyManual(com.lochan.omtracker.camera.ManualControls()); vm.engine.setEv(0) }) { Text("All auto") }
        }
        if (cam.evMax > cam.evMin) {
            SliderRow("Exposure", cam.evIndex.toFloat(), cam.evMin.toFloat()..cam.evMax.toFloat(), "%+.0f") { v -> vm.engine.setEv(v.roundToInt()) }
        }
        if (caps != null) {
            val iso = m.iso
            Row(verticalAlignment = Alignment.CenterVertically) {
                Box(Modifier.weight(1f)) {
                    SliderRow("ISO", (iso ?: caps.isoMin).toFloat(), caps.isoMin.toFloat()..caps.isoMax.toFloat(), if (iso == null) "Auto" else "%.0f") { v ->
                        vm.applyManual(m.copy(iso = v.roundToInt(), shutterNs = m.shutterNs ?: 16_666_667L))
                    }
                }
            }
            val minS = caps.expMinNs.coerceAtLeast(125_000L).toDouble()
            val maxS = minOf(caps.expMaxNs, 33_333_333L).toDouble()
            val cur = (m.shutterNs ?: 16_666_667L).toDouble().coerceIn(minS, maxS)
            val pos = ((ln(cur) - ln(minS)) / (ln(maxS) - ln(minS))).toFloat()
            SliderRow("Shutter", pos, 0f..1f, if (m.shutterNs == null) "Auto" else "1/" + (1e9 / cur).roundToInt()) { p ->
                val ns = exp(ln(minS) + p * (ln(maxS) - ln(minS))).roundToLong()
                vm.applyManual(m.copy(shutterNs = ns, iso = m.iso ?: 200))
            }
            if (caps.minFocusDiopters > 0f) {
                SliderRow("Focus", m.focusDiopters ?: 0f, 0f..caps.minFocusDiopters, if (m.focusDiopters == null) "Auto" else "%.1f D") { v ->
                    vm.applyManual(m.copy(focusDiopters = v))
                }
            }
        }
        Choice(
            "White balance",
            listOf(
                CaptureRequest.CONTROL_AWB_MODE_AUTO,
                CaptureRequest.CONTROL_AWB_MODE_DAYLIGHT,
                CaptureRequest.CONTROL_AWB_MODE_CLOUDY_DAYLIGHT,
                CaptureRequest.CONTROL_AWB_MODE_INCANDESCENT,
                CaptureRequest.CONTROL_AWB_MODE_FLUORESCENT,
            ),
            m.awbMode,
            {
                when (it) {
                    CaptureRequest.CONTROL_AWB_MODE_DAYLIGHT -> "Sun"
                    CaptureRequest.CONTROL_AWB_MODE_CLOUDY_DAYLIGHT -> "Cloud"
                    CaptureRequest.CONTROL_AWB_MODE_INCANDESCENT -> "Bulb"
                    CaptureRequest.CONTROL_AWB_MODE_FLUORESCENT -> "Tube"
                    else -> "Auto"
                }
            },
        ) { v -> vm.applyManual(m.copy(awbMode = v)) }
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            if (m.iso != null || m.shutterNs != null) Pill("Exposure auto", onClick = { vm.applyManual(m.copy(iso = null, shutterNs = null)) })
            if (m.focusDiopters != null) Pill("Focus auto", onClick = { vm.applyManual(m.copy(focusDiopters = null)) })
        }
    }
}
