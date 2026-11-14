package com.lochan.omtracker.ui

import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect

/**
 * Maps between view pixels and normalized upright frame coordinates for a FIT_CENTER preview.
 * [aspect] is the upright frame's width / height. Front-camera previews are mirrored.
 */
class PreviewMapper(viewW: Float, viewH: Float, aspect: Float, private val mirror: Boolean) {
    val rect: Rect

    init {
        val viewAspect = if (viewH > 0f) viewW / viewH else 1f
        val w: Float
        val h: Float
        if (viewAspect > aspect) { h = viewH; w = viewH * aspect } else { w = viewW; h = if (aspect > 0f) viewW / aspect else viewH }
        rect = Rect((viewW - w) / 2f, (viewH - h) / 2f, (viewW + w) / 2f, (viewH + h) / 2f)
    }

    fun toView(nx: Float, ny: Float): Offset {
        val x = if (mirror) 1f - nx else nx
        return Offset(rect.left + x * rect.width, rect.top + ny * rect.height)
    }

    fun toFrame(p: Offset): Offset? {
        if (!rect.contains(p)) return null
        val nx = (p.x - rect.left) / rect.width
        val ny = (p.y - rect.top) / rect.height
        return Offset(if (mirror) 1f - nx else nx, ny)
    }
}
