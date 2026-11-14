package com.lochan.omtracker.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

val Accent = Color(0xFF7DD3FC)
val Warn = Color(0xFFFBBF24)
val Danger = Color(0xFFEF4444)
val Panel = Color(0x99121619)
val PanelSolid = Color(0xFF15171B)

@Composable
fun OMTheme(content: @Composable () -> Unit) {
    MaterialTheme(
        colorScheme = darkColorScheme(
            primary = Accent,
            onPrimary = Color.Black,
            secondary = Color(0xFF60A5FA),
            background = Color.Black,
            surface = PanelSolid,
            onSurface = Color.White,
        ),
        content = content,
    )
}

/** Small rounded label used for status chips. */
@Composable
fun Pill(text: String, modifier: Modifier = Modifier, color: Color = Panel, textColor: Color = Color.White, onClick: (() -> Unit)? = null) {
    val shape = RoundedCornerShape(50)
    if (onClick != null) {
        Surface(onClick = onClick, shape = shape, color = color, modifier = modifier) {
            Text(text, color = textColor, fontSize = 12.sp, fontWeight = FontWeight.Medium, modifier = Modifier.padding(horizontal = 10.dp, vertical = 5.dp))
        }
    } else {
        Box(modifier.background(color, shape)) {
            Text(text, color = textColor, fontSize = 12.sp, fontWeight = FontWeight.Medium, modifier = Modifier.padding(horizontal = 10.dp, vertical = 5.dp))
        }
    }
}
