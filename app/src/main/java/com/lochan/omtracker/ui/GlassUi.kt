package com.lochan.omtracker.ui

import android.view.HapticFeedbackConstants
import android.view.View
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.scale
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

// ---------------------------------------------------------------- glass look

val GlassFill = Color(0x99121619)
val GlassFillStrong = Color(0xCC121619)
val GlassStroke = Color(0x24FFFFFF)
val GlassChip = Color(0x29FFFFFF)
val RecRed = Color(0xFFFF3B30)
val Ok = Color(0xFF34D399)

fun Modifier.glass(shape: Shape = RoundedCornerShape(28.dp), fill: Color = GlassFill): Modifier =
    this.clip(shape).background(fill, shape).border(1.dp, GlassStroke, shape)

// ---------------------------------------------------------------- feel: light ticks for taps, firmer for record

object Feel {
    fun tick(v: View) { v.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK) }
    fun tap(v: View) { v.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY) }
    fun confirm(v: View) {
        if (android.os.Build.VERSION.SDK_INT >= 30) v.performHapticFeedback(HapticFeedbackConstants.CONFIRM)
        else v.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
    }
    fun reject(v: View) {
        if (android.os.Build.VERSION.SDK_INT >= 30) v.performHapticFeedback(HapticFeedbackConstants.REJECT)
        else v.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
    }
}

/** Clickable that shrinks a little while pressed and ticks on tap, so every control feels physical. */
@Composable
fun Modifier.pressable(label: String?, role: Role = Role.Button, selected: Boolean? = null, haptic: (View) -> Unit = Feel::tap, onClick: () -> Unit): Modifier {
    val view = LocalView.current
    val src = remember { MutableInteractionSource() }
    val pressed by src.collectIsPressedAsState()
    val s by animateFloatAsState(if (pressed) 0.92f else 1f, spring(dampingRatio = 0.55f, stiffness = 900f), label = "press")
    val base = this.scale(s).let { if (label != null) it.semantics { contentDescription = label } else it }
    val click = { haptic(view); onClick() }
    return if (selected != null) base.selectable(selected, interactionSource = src, indication = null, role = role, onClick = click)
    else base.clickable(interactionSource = src, indication = null, role = role, onClick = click)
}

// ---------------------------------------------------------------- building blocks

/** Round glass button holding an icon; [active] fills it with the accent. */
@Composable
fun GlassIconButton(label: String, active: Boolean = false, size: Dp = 48.dp, onClick: () -> Unit, icon: DrawScope.(Color) -> Unit) {
    val bg by animateColorAsState(if (active) Accent else GlassFill, label = "bg")
    val fg = if (active) Color(0xFF0B1220) else Color.White
    Box(
        Modifier.size(size).pressable(label, onClick = onClick).clip(CircleShape).background(bg, CircleShape).border(1.dp, GlassStroke, CircleShape),
        contentAlignment = Alignment.Center,
    ) {
        Canvas(Modifier.size(22.dp)) { icon(fg) }
    }
}

/** Chip in the status bar: a coloured dot, short text, optional tap. */
@Composable
fun StatusChip(text: String, dot: Color? = null, fill: Color = GlassFill, textColor: Color = Color.White, onClick: (() -> Unit)? = null, desc: String? = null) {
    val m = Modifier.height(36.dp).glass(RoundedCornerShape(18.dp), fill)
    Row(
        (if (onClick != null) m.pressable(desc ?: text, onClick = onClick) else m).padding(horizontal = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(7.dp),
    ) {
        if (dot != null) Box(Modifier.size(8.dp).background(dot, CircleShape))
        Text(text, color = textColor, fontSize = 13.sp, fontWeight = FontWeight.SemiBold, maxLines = 1)
    }
}

/** A labelled tool tile (Track, Pro, Frame…): icon over a short word, accent when on. */
@Composable
fun ToolTile(text: String, active: Boolean, modifier: Modifier = Modifier, desc: String = text, onClick: () -> Unit, icon: DrawScope.(Color) -> Unit) {
    val bg by animateColorAsState(if (active) Accent else GlassChip, label = "tile")
    val fg = if (active) Color(0xFF0B1220) else Color.White
    Row(
        modifier.height(48.dp).pressable(desc, selected = active, role = Role.Switch) { onClick() }.clip(RoundedCornerShape(16.dp)).background(bg),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.Center,
    ) {
        Canvas(Modifier.size(18.dp)) { icon(fg) }
        if (text.isNotEmpty()) {
            Spacer(Modifier.width(6.dp))
            Text(text, color = fg, fontSize = 12.sp, fontWeight = FontWeight.SemiBold, maxLines = 1)
        }
    }
}

/** The shutter: white ring; red dot for video that turns into a rounded square while recording, white for photo. */
@Composable
fun GlassShutter(photo: Boolean, recording: Boolean, busy: Boolean, size: Dp = 80.dp, onClick: () -> Unit) {
    val stop = recording || busy
    val inner by animateDpAsState(if (stop) size * 0.36f else size - 18.dp, spring(dampingRatio = 0.6f, stiffness = 500f), label = "inner")
    val corner by animateDpAsState(if (stop) 8.dp else size / 2, label = "corner")
    val color by animateColorAsState(if (photo && !stop) Color.White else RecRed, label = "c")
    Box(
        Modifier.size(size).pressable(
            if (stop) "Stop" else if (photo) "Take photo" else "Record",
            haptic = Feel::confirm,
            onClick = onClick,
        ).border(4.dp, Color.White, CircleShape),
        contentAlignment = Alignment.Center,
    ) {
        Box(Modifier.size(inner).background(color, RoundedCornerShape(corner)))
    }
}

/** Segmented glass bar of choices; the selected one is a white pill. */
@Composable
fun Segmented(items: List<String>, selected: Int, vertical: Boolean, descs: List<String> = items, onPick: (Int) -> Unit) {
    val content: @Composable () -> Unit = {
        items.forEachIndexed { i, t ->
            val on = i == selected
            val bg by animateColorAsState(if (on) Color.White else Color.Transparent, label = "seg")
            Box(
                Modifier.size(width = if (on) 54.dp else 46.dp, height = 40.dp).pressable(descs[i], selected = on, role = Role.RadioButton, haptic = Feel::tick) { onPick(i) }
                    .clip(RoundedCornerShape(20.dp)).background(bg),
                contentAlignment = Alignment.Center,
            ) {
                Text(t, color = if (on) Color(0xFF111111) else Color.White, fontSize = 13.sp, fontWeight = if (on) FontWeight.Bold else FontWeight.SemiBold)
            }
        }
    }
    val m = Modifier.glass(RoundedCornerShape(24.dp)).padding(4.dp)
    if (vertical) Column(m, verticalArrangement = Arrangement.spacedBy(2.dp)) { content() }
    else Row(m, horizontalArrangement = Arrangement.spacedBy(2.dp)) { content() }
}

// ---------------------------------------------------------------- icons (drawn, so they scale and tint cleanly)

private fun DrawScope.sw() = size.minDimension * 0.1f

fun DrawScope.iconTarget(c: Color) {
    drawCircle(c, size.minDimension * 0.4f, style = Stroke(sw()))
    drawCircle(c, size.minDimension * 0.13f)
}

fun DrawScope.iconSliders(c: Color) {
    val w = size.width; val h = size.height; val s = sw()
    listOf(0.22f to 0.65f, 0.5f to 0.3f, 0.78f to 0.55f).forEach { (y, x) ->
        drawLine(c, Offset(w * 0.08f, h * y), Offset(w * 0.92f, h * y), s, StrokeCap.Round)
        drawCircle(c, s * 1.5f, Offset(w * x, h * y))
    }
}

fun DrawScope.iconFrame(c: Color) {
    val w = size.width; val h = size.height; val s = sw(); val k = 0.3f
    fun l(a: Offset, b: Offset) = drawLine(c, a, b, s, StrokeCap.Round)
    val p = 0.1f
    l(Offset(w * p, h * p), Offset(w * (p + k), h * p)); l(Offset(w * p, h * p), Offset(w * p, h * (p + k)))
    l(Offset(w * (1 - p), h * p), Offset(w * (1 - p - k), h * p)); l(Offset(w * (1 - p), h * p), Offset(w * (1 - p), h * (p + k)))
    l(Offset(w * p, h * (1 - p)), Offset(w * (p + k), h * (1 - p))); l(Offset(w * p, h * (1 - p)), Offset(w * p, h * (1 - p - k)))
    l(Offset(w * (1 - p), h * (1 - p)), Offset(w * (1 - p - k), h * (1 - p))); l(Offset(w * (1 - p), h * (1 - p)), Offset(w * (1 - p), h * (1 - p - k)))
    drawCircle(c, s * 1.2f, Offset(w / 2, h / 2))
}

fun DrawScope.iconMore(c: Color) {
    val r = size.minDimension * 0.09f
    listOf(0.2f, 0.5f, 0.8f).forEach { drawCircle(c, r, Offset(size.width * it, size.height / 2)) }
}

fun DrawScope.iconFlip(c: Color) {
    val s = sw()
    drawArc(c, 200f, 140f, false, Offset(size.width * 0.12f, size.height * 0.12f), Size(size.width * 0.76f, size.height * 0.76f), style = Stroke(s, cap = StrokeCap.Round))
    drawArc(c, 20f, 140f, false, Offset(size.width * 0.12f, size.height * 0.12f), Size(size.width * 0.76f, size.height * 0.76f), style = Stroke(s, cap = StrokeCap.Round))
    val w = size.width; val h = size.height
    drawLine(c, Offset(w * 0.86f, h * 0.18f), Offset(w * 0.86f, h * 0.4f), s, StrokeCap.Round)
    drawLine(c, Offset(w * 0.86f, h * 0.4f), Offset(w * 0.64f, h * 0.4f), s, StrokeCap.Round)
    drawLine(c, Offset(w * 0.14f, h * 0.82f), Offset(w * 0.14f, h * 0.6f), s, StrokeCap.Round)
    drawLine(c, Offset(w * 0.14f, h * 0.6f), Offset(w * 0.36f, h * 0.6f), s, StrokeCap.Round)
}

fun DrawScope.iconCentre(c: Color) {
    val w = size.width; val h = size.height; val s = sw()
    drawCircle(c, size.minDimension * 0.3f, style = Stroke(s))
    drawLine(c, Offset(w / 2, 0f), Offset(w / 2, h * 0.25f), s, StrokeCap.Round)
    drawLine(c, Offset(w / 2, h * 0.75f), Offset(w / 2, h), s, StrokeCap.Round)
    drawLine(c, Offset(0f, h / 2), Offset(w * 0.25f, h / 2), s, StrokeCap.Round)
    drawLine(c, Offset(w * 0.75f, h / 2), Offset(w, h / 2), s, StrokeCap.Round)
}

fun DrawScope.iconStick(c: Color) {
    val w = size.width; val h = size.height; val s = sw()
    drawCircle(c, size.minDimension * 0.42f, style = Stroke(s))
    drawCircle(c, size.minDimension * 0.18f, Offset(w * 0.6f, h * 0.42f))
}

fun DrawScope.iconLens(c: Color) {
    val s = sw()
    drawCircle(c, size.minDimension * 0.42f, style = Stroke(s))
    drawCircle(c, size.minDimension * 0.22f, style = Stroke(s))
}

fun DrawScope.iconGear(c: Color) {
    val s = sw(); val cx = size.width / 2; val cy = size.height / 2; val r = size.minDimension * 0.28f
    drawCircle(c, r, style = Stroke(s))
    drawCircle(c, r * 0.4f, style = Stroke(s))
    for (i in 0 until 8) {
        val a = Math.toRadians(i * 45.0)
        val x0 = cx + (r * 1.05f) * Math.cos(a).toFloat(); val y0 = cy + (r * 1.05f) * Math.sin(a).toFloat()
        val x1 = cx + (r * 1.55f) * Math.cos(a).toFloat(); val y1 = cy + (r * 1.55f) * Math.sin(a).toFloat()
        drawLine(c, Offset(x0, y0), Offset(x1, y1), s * 1.4f, StrokeCap.Round)
    }
}

fun DrawScope.iconWrench(c: Color) {
    val w = size.width; val h = size.height; val s = sw() * 1.2f
    drawLine(c, Offset(w * 0.2f, h * 0.8f), Offset(w * 0.6f, h * 0.4f), s * 1.3f, StrokeCap.Round)
    drawArc(c, 135f, 270f, false, Offset(w * 0.5f, h * 0.1f), Size(w * 0.4f, h * 0.4f), style = Stroke(s, cap = StrokeCap.Round))
}

fun DrawScope.iconClose(c: Color) {
    val w = size.width; val h = size.height; val s = sw()
    drawLine(c, Offset(w * 0.2f, h * 0.2f), Offset(w * 0.8f, h * 0.8f), s, StrokeCap.Round)
    drawLine(c, Offset(w * 0.8f, h * 0.2f), Offset(w * 0.2f, h * 0.8f), s, StrokeCap.Round)
}

@Composable
fun Dot(color: Color, size: Dp = 8.dp) = Box(Modifier.size(size).background(color, CircleShape))

@Composable
fun FillBox(content: @Composable () -> Unit) = Box(Modifier.fillMaxSize()) { content() }

fun DrawScope.iconQr(c: Color) {
    val w = size.width; val s = w * 0.36f; val sw = w * 0.09f
    listOf(Offset(0f, 0f), Offset(w - s, 0f), Offset(0f, w - s)).forEach { o ->
        drawRect(c, o + Offset(sw / 2, sw / 2), Size(s - sw, s - sw), style = Stroke(sw))
        drawRect(c, o + Offset(s * 0.35f, s * 0.35f), Size(s * 0.3f, s * 0.3f))
    }
    drawRect(c, Offset(w * 0.62f, w * 0.62f), Size(w * 0.14f, w * 0.14f))
    drawRect(c, Offset(w * 0.86f, w * 0.86f), Size(w * 0.14f, w * 0.14f))
    drawRect(c, Offset(w * 0.86f, w * 0.62f), Size(w * 0.14f, w * 0.14f))
}
