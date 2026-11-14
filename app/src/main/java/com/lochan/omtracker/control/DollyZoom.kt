package com.lochan.omtracker.control

import com.lochan.omtracker.camera.CameraEngine
import com.lochan.omtracker.tracking.TargetState
import com.lochan.omtracker.tracking.TrackStatus

/**
 * DynamicZoom (dolly zoom): keeps the tracked subject the same size while you walk toward or away,
 * so the background stretches or squeezes. Zoom stays between 1x and 1.95x so the phone doesn't
 * switch lenses mid-shot.
 */
class DollyZoom(private val engine: CameraEngine) {
    @Volatile var active = false
        private set
    private var refH = 0f
    private var zoom = 1f
    private var lastApplyNs = 0L

    fun start(t: TargetState): Boolean {
        val b = t.box ?: return false
        if (t.status != TrackStatus.TRACKING || b.h < 0.05f) return false
        refH = b.h
        zoom = engine.currentZoom().coerceIn(MIN_ZOOM, MAX_ZOOM)
        active = true
        return true
    }

    fun stop() { active = false }

    fun onTarget(t: TargetState) {
        if (!active) return
        val b = t.box ?: return
        if (t.status != TrackStatus.TRACKING || b.h < 0.02f) return
        val desired = (zoom * refH / b.h).coerceIn(MIN_ZOOM, MAX_ZOOM)
        zoom += (desired - zoom) * 0.2f
        if (t.frameNanos - lastApplyNs > 60_000_000L) {
            engine.setZoom(zoom)
            lastApplyNs = t.frameNanos
        }
    }

    companion object {
        const val MIN_ZOOM = 1.0f
        const val MAX_ZOOM = 1.95f
    }
}
