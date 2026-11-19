package com.lochan.omtracker.ui

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.lochan.omtracker.core.AppLog
import com.lochan.omtracker.gimbal.GimbalButton
import com.lochan.omtracker.gimbal.keyName
import com.lochan.omtracker.gimbal.GimbalLink
import com.lochan.omtracker.gimbal.PacketMonitor
import kotlinx.coroutines.delay

/** Phase 1 tools on the phone: connect, test moves, watch packets, set up the gimbal's buttons, export a log. */
@Composable
fun LabScreen(vm: MainViewModel, onBack: () -> Unit) {
    BackHandler(onBack = onBack)
    val context = LocalContext.current
    val ui by vm.ui.collectAsStateWithLifecycle()
    val status by vm.gimbal.status.collectAsStateWithLifecycle()
    val found by vm.link.found.collectAsStateWithLifecycle()
    val sigs by vm.buttons.sigs.collectAsStateWithLifecycle()
    val om7 by vm.buttons.om7.collectAsStateWithLifecycle()
    val settings by vm.settings.flow.collectAsStateWithLifecycle()
    var rows by remember { mutableStateOf(emptyList<PacketMonitor.Row>()) }
    var logLines by remember { mutableStateOf(emptyList<String>()) }
    var lastEvent by remember { mutableStateOf("") }
    LaunchedEffect(Unit) {
        while (true) {
            rows = vm.monitor.rows()
            logLines = AppLog.snapshot(60)
            delay(500)
        }
    }
    LaunchedEffect(Unit) { vm.buttons.events.collect { lastEvent = it.button.label + if (it.count > 1) " ×${it.count}" else "" } }

    Surface(Modifier.fillMaxSize(), color = Color(0xFF0B0D10)) {
        LazyColumn(Modifier.fillMaxSize().padding(horizontal = 16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            item {
                Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.padding(top = 8.dp)) {
                    IconButton(onClick = onBack) { Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "Back", tint = Color.White) }
                    Text("Gimbal Lab", color = Color.White, fontSize = 22.sp, fontWeight = FontWeight.Bold, modifier = Modifier.weight(1f))
                    Button(onClick = { vm.emergencyStop() }, colors = ButtonDefaults.buttonColors(containerColor = Danger)) { Text("STOP", color = Color.White) }
                }
            }

            ui.message?.let { m ->
                item {
                    LaunchedEffect(m) {
                        delay(6000)
                        vm.clearMessage()
                    }
                    Text(
                        m, color = Color.Black, fontSize = 14.sp, fontWeight = FontWeight.Bold,
                        modifier = Modifier.fillMaxWidth().background(Accent, RoundedCornerShape(10.dp)).padding(10.dp),
                    )
                }
            }

            if (ui.crashed) item {
                Card("The app crashed last time") {
                    Text("Export the log below and send it so the bug can be fixed.", color = Color.White, fontSize = 13.sp)
                }
            }

            item {
                Card("0 · Gimbal not moving? Do this first") {
                    listOf(
                        "1. Force-stop DJI Mimo: phone Settings → Apps → DJI Mimo → Force stop.",
                        "2. Phone Settings → Bluetooth: if the gimbal is listed there, tap it → Forget.",
                        "3. Reset the gimbal's Bluetooth: hold the switch button, shutter button and trigger together for 1 second.",
                        "4. Below: Scan → Connect. Then run Test 1 and Test 2 and answer the question.",
                    ).forEach { Text(it, color = Color.White, fontSize = 13.sp) }
                    val info = status.link
                    Mono(
                        "Paired in phone settings: ${info.bonded?.let { if (it) "YES (do step 2)" else "no" } ?: "-"}   " +
                            "Another app connected: ${if (info.sharedWithOtherApp) "YES (do step 1)" else "no"}",
                    )
                    Button(onClick = { vm.diagHearing() }) { Text("Test 1: does the gimbal hear us?") }
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Button(onClick = { vm.diagStrongPan(false) }) { Text("Test 2: big pan ◀") }
                        Button(onClick = { vm.diagStrongPan(true) }) { Text("Test 2: big pan ▶") }
                    }
                    ui.diagQuestion?.let { q ->
                        Text(q, color = Warn, fontSize = 14.sp, fontWeight = FontWeight.Bold)
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            Button(onClick = { vm.answerDiag(true) }) { Text("Yes, it moved") }
                            OutlinedButton(onClick = { vm.answerDiag(false) }) { Text("No") }
                        }
                    }
                }
            }

            item {
                Card("1 · Connect") {
                    val info = status.link
                    val stateText = when (info.state) {
                        GimbalLink.State.READY -> "Connected ✓ — no need to tap Connect again"
                        GimbalLink.State.CONNECTING, GimbalLink.State.SETTING_UP -> "Connecting…"
                        GimbalLink.State.SCANNING -> "Scanning…"
                        else -> info.state.name.lowercase().replaceFirstChar { it.uppercase() }
                    }
                    Text(
                        "State: $stateText${info.message?.let { " — $it" } ?: ""}",
                        color = if (info.state == GimbalLink.State.READY) Accent else Color.White, fontSize = 13.sp,
                    )
                    Text("Device: ${info.name ?: "-"} ${info.address ?: ""}   MTU ${info.mtu}", color = Color.Gray, fontSize = 12.sp)
                    Text("Close DJI Mimo first. Only one app can control the gimbal.", color = Warn, fontSize = 12.sp)
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Button(onClick = { vm.scan() }) { Text("Scan") }
                        OutlinedButton(onClick = { vm.disconnect(false) }) { Text("Disconnect") }
                        OutlinedButton(onClick = { vm.disconnect(true) }) { Text("Forget") }
                    }
                    found.take(8).forEach { f ->
                        Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth()) {
                            Column(Modifier.weight(1f)) {
                                Text(f.name + if (f.likelyGimbal) "  ← likely the gimbal" else "", color = if (f.likelyGimbal) Accent else Color.White, fontSize = 14.sp)
                                Text("${f.address}  ${f.rssi} dBm${if (f.hasGimbalService) "  FFF0" else ""}", color = Color.Gray, fontSize = 11.sp)
                            }
                            if (f.address == info.address && info.state == GimbalLink.State.READY) {
                                Text("Connected", color = Accent, fontSize = 13.sp, modifier = Modifier.padding(horizontal = 12.dp))
                            } else {
                                TextButton(onClick = { vm.connect(f.address) }) { Text("Connect") }
                            }
                        }
                    }
                }
            }

            item {
                Card("2 · Test moves (slow)") {
                    Text(
                        "Easiest: Auto check. The gimbal moves a little right, left, up and down while the camera watches, " +
                            "then fixes the directions by itself. Point the camera at something with detail first.",
                        color = Color.Gray, fontSize = 12.sp,
                    )
                    Button(onClick = { vm.autoDirectionCheck() }) { Text("Auto direction check") }
                    Text(
                        "Direction checked: ${if (settings.directionChecked) "yes" else "not yet"}",
                        color = if (settings.directionChecked) Accent else Warn, fontSize = 12.sp,
                    )
                    Text("Or test by hand: each tap moves for 0.6 s, then answers a question.", color = Color.Gray, fontSize = 12.sp)
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        listOf(10, 20).forEach { v ->
                            OutlinedButton(onClick = { vm.nudge(-v.toFloat(), 0f) }) { Text("◀ $v°/s") }
                            OutlinedButton(onClick = { vm.nudge(v.toFloat(), 0f) }) { Text("$v°/s ▶") }
                        }
                    }
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        OutlinedButton(onClick = { vm.nudge(0f, 10f) }) { Text("▲ tilt up") }
                        OutlinedButton(onClick = { vm.nudge(0f, -10f) }) { Text("▼ tilt down") }
                        OutlinedButton(onClick = { vm.recenter() }) { Text("Recentre") }
                    }
                    ui.axisPrompt?.let { q ->
                        Text(q, color = Warn, fontSize = 14.sp, fontWeight = FontWeight.Bold)
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            Button(onClick = { vm.answerAxis(true) }) { Text("Yes") }
                            OutlinedButton(onClick = { vm.answerAxis(false) }) { Text("No, opposite way") }
                        }
                    }
                    Text(
                        "Invert pan: ${settings.invertPan}, invert tilt: ${settings.invertTilt}, pan sign: ${settings.panMotorSign}, tilt sign: ${settings.tiltMotorSign}",
                        color = Color.Gray, fontSize = 11.sp,
                    )
                }
            }

            item {
                Card("3 · Gimbal status") {
                    val a = status.attitude
                    if (a == null) {
                        Text("No status messages yet (expected: command set 04, id 05).", color = Color.Gray, fontSize = 12.sp)
                    } else {
                        Mono("yaw %.1f  pitch %.1f  roll %.1f  (%s)".format(a.yaw, a.pitch, a.roll, if (a.fromQuat) "from quaternion" else "bytes 0-5"))
                        Mono("b8 ${a.panMotor ?: "-"}  b20 ${a.tiltMotor ?: "-"}  flags ${a.limitFlags ?: "-"}  mode ${a.modeByte?.let { "0x%02X".format(it) } ?: "-"}")
                        if (((a.limitFlags ?: 0) and 0x80) != 0) {
                            Text(
                                "Status flag 0x80 is on. The time it was on, the gimbal ignored every move. Is it asleep or folded? Press any button on it.",
                                color = Warn, fontSize = 12.sp,
                            )
                        }
                        Text("Move the gimbal around and watch which numbers change. Updates about once a second.", color = Color.Gray, fontSize = 11.sp)
                        Mono("payload ${a.payloadSize} bytes, %.1f Hz".format(status.pushHz))
                    }
                    Mono("rx ${status.rxFrames}  tx ${status.txFrames}  crc errors ${status.crcErrors}  write fails ${status.writeFailures}")
                    Mono("source: ${status.source ?: "-"}  cmd %.1f / %.1f °/s".format(status.yawCmd, status.pitchCmd))
                }
            }

            item {
                Card("4 · Gimbal buttons") {
                    if (om7) {
                        Text(
                            "Osmo Mobile 7: its record button, trigger, switch button and zoom slider work without setup. " +
                                "Zoom slider: a quick push jumps 1× ↔ 2× ↔ 5×; hold it to zoom smoothly (it speeds up the longer you hold).",
                            color = Accent, fontSize = 12.sp,
                        )
                    } else {
                        Text(
                            "Lets the record button, trigger, switch button and zoom slider work in this app. Tap Set up and do what it says: about a minute.",
                            color = Color.Gray, fontSize = 12.sp,
                        )
                    }
                    if (lastEvent.isNotEmpty()) Text("Last button: $lastEvent", color = Accent, fontSize = 12.sp)
                    val setup = ui.buttonSetup
                    if (!om7 && setup?.running != true) TextButton(onClick = { vm.setupButtons() }) { Text("Set up buttons") }
                    if (om7 && setup?.running != true) TextButton(onClick = { vm.zoomSliderTest() }) { Text("Zoom slider test (40 s)") }
                    TextButton(onClick = { vm.mirageTest() }) { Text("Mirage test") }
                    TextButton(onClick = { vm.lensTest() }) { Text("Lens + HDR test") }
                    setup?.let { st ->
                        Text(st.prompt, color = Warn, fontSize = 15.sp, fontWeight = FontWeight.Bold)
                        st.results.forEach { Text(it, color = Color.White, fontSize = 12.sp) }
                        if (!st.running) TextButton(onClick = { vm.closeButtonSetup() }) { Text("OK") }
                    }
                    if (!om7) GimbalButton.entries.forEach { b ->
                        Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth()) {
                            Column(Modifier.weight(1f)) {
                                Text(b.label, color = Color.White, fontSize = 14.sp)
                                Text(sigs[b]?.describe(::keyName) ?: "not set up", color = if (sigs[b] != null) Accent else Color.Gray, fontSize = 11.sp)
                            }
                            if (setup?.running != true) TextButton(onClick = { vm.setupButtons(b) }) { Text("Redo") }
                            if (sigs[b] != null) TextButton(onClick = { vm.buttons.clear(b) }) { Text("Clear") }
                        }
                    }
                }
            }

            item {
                Card("5 · Live packets") {
                    Text("Changed bytes are highlighted. Press a gimbal button and watch which row changes.", color = Color.Gray, fontSize = 12.sp)
                    Row { TextButton(onClick = { vm.monitor.clear() }) { Text("Clear") } }
                    rows.forEach { r -> PacketRow(r) }
                }
            }

            item { RawSender(vm) }

            item {
                Card("7 · Experimental (from other models, unconfirmed on OM 7)") {
                    Text("Follow mode via command 4C. Only 0–2 are allowed (3 may start auto-calibration).", color = Color.Gray, fontSize = 12.sp)
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        (0..2).forEach { m -> OutlinedButton(onClick = { vm.sendMode(m) }) { Text("Mode $m") } }
                    }
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        OutlinedButton(onClick = { vm.sendOrientation(true) }) { Text("Portrait") }
                        OutlinedButton(onClick = { vm.sendOrientation(false) }) { Text("Landscape") }
                    }
                    Text("Tracker image rotation fix (if boxes look rotated in Tracker view):", color = Color.Gray, fontSize = 12.sp)
                    Choice("Extra rotation", listOf(0, 90, 180, 270), settings.analysisRotationOffset, { "$it°" }) { v ->
                        vm.updateSettings { it.copy(analysisRotationOffset = v) }
                    }
                }
            }

            item {
                Card("8 · Camera") {
                    Mono(vm.engine.report())
                }
            }

            item {
                Card("9 · Log") {
                    Text(
                        "To add the log to a chat you already have open, Save (or Copy) it and attach it there. Sharing to Claude opens a new chat.",
                        color = Color(0xFFB0B6C0), fontSize = 12.sp,
                    )
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Button(onClick = { vm.saveLog(context) }) { Text("Save to Downloads") }
                        OutlinedButton(onClick = { vm.copyLog(context) }) { Text("Copy") }
                    }
                    OutlinedButton(onClick = { vm.exportLog(context) }) { Text("Share…") }
                    Spacer(Modifier.height(6.dp))
                    logLines.takeLast(40).forEach { Text(it, color = Color(0xFFB0B6C0), fontSize = 10.sp, fontFamily = FontFamily.Monospace) }
                }
            }
            item { Spacer(Modifier.height(40.dp)) }
        }
    }
}

@Composable
private fun Card(title: String, content: @Composable () -> Unit) {
    Column(
        Modifier.fillMaxWidth().background(Color(0xFF15181D), RoundedCornerShape(12.dp)).padding(12.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Text(title, color = Color.White, fontWeight = FontWeight.Bold, fontSize = 16.sp)
        content()
    }
}

@Composable
private fun Mono(text: String) {
    Text(text, color = Color(0xFFD0D6E0), fontSize = 11.sp, fontFamily = FontFamily.Monospace)
}

@Composable
private fun PacketRow(r: PacketMonitor.Row) {
    val head = "%02X→%02X %02X/%02X f%02X  n=%d  %.1fHz  ".format(r.sender, r.receiver, r.cmdSet, r.cmdId, r.flags, r.count, r.hz)
    val text = buildAnnotatedString {
        withStyle(SpanStyle(color = Color.Gray)) { append(head) }
        r.payload.forEachIndexed { i, b ->
            val changed = i < r.changed.size && r.changed[i]
            withStyle(SpanStyle(color = if (changed) Warn else Color(0xFFD0D6E0), fontWeight = if (changed) FontWeight.Bold else FontWeight.Normal)) {
                append("%02X ".format(b.toInt() and 0xFF))
            }
        }
    }
    Row(Modifier.horizontalScroll(rememberScrollState())) {
        Text(text, fontSize = 11.sp, fontFamily = FontFamily.Monospace)
    }
}

@Composable
private fun RawSender(vm: MainViewModel) {
    var set by remember { mutableStateOf("04") }
    var id by remember { mutableStateOf("0C") }
    var payload by remember { mutableStateOf("64 00 00 00 00 00 80 05") }
    var result by remember { mutableStateOf("") }
    Card("6 · Send a command (safe list only)") {
        Text("Only motion commands in set 04 are allowed. Default: pan right 10°/s for 0.5 s.", color = Color.Gray, fontSize = 12.sp)
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            OutlinedTextField(set, { set = it }, label = { Text("Set") }, modifier = Modifier.width(80.dp), singleLine = true)
            OutlinedTextField(id, { id = it }, label = { Text("ID") }, modifier = Modifier.width(80.dp), singleLine = true)
        }
        OutlinedTextField(payload, { payload = it }, label = { Text("Payload (hex)") }, modifier = Modifier.fillMaxWidth(), singleLine = true)
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Button(onClick = { result = vm.sendRaw(set, id, payload) }) { Text("Send") }
            Text(result, color = if (result == "Sent") Accent else Warn, fontSize = 12.sp)
        }
    }
}
