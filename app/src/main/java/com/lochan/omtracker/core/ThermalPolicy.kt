package com.lochan.omtracker.core

import kotlin.math.max

/**
 * How hard the tracker may work at each heat level (pure Kotlin, unit-tested). As the phone warms up, the
 * optional work slows first: gestures, then fingerprint checks, then the detector rate. Recording is never
 * touched.
 */
object ThermalPolicy {
    /** Minimum gap between runs in ms; -1 = off. */
    data class Rates(val gestureMs: Long, val embedMs: Long, val detectMs: Long, val poseMs: Long)

    /**
     * 0 = cool … 3 = hot. [headroom] from PowerManager.getThermalHeadroom (1.0 = severe throttling starts; NaN
     * if unknown) and [status] from getCurrentThermalStatus (0 none, 1 light, 2 moderate, 3 severe, 4+ critical).
     */
    fun level(headroom: Float, status: Int): Int {
        // Headroom 1.0 = severe throttling starts. "Light" status is normal for a phone that's simply warm.
        val fromHeadroom = when {
            headroom.isNaN() || headroom < 0.85f -> 0
            headroom < 0.92f -> 1
            headroom < 0.97f -> 2
            else -> 3
        }
        val fromStatus = when {
            status >= 4 -> 3
            status == 3 -> 2
            status == 2 -> 1
            else -> 0
        }
        return max(fromHeadroom, fromStatus)
    }

    fun rates(level: Int): Rates = when {
        level <= 0 -> Rates(gestureMs = 300, embedMs = 900, detectMs = 100, poseMs = 600)
        level == 1 -> Rates(gestureMs = 600, embedMs = 1500, detectMs = 150, poseMs = 1200)
        level == 2 -> Rates(gestureMs = -1, embedMs = 2500, detectMs = 250, poseMs = -1)
        else -> Rates(gestureMs = -1, embedMs = 5000, detectMs = 400, poseMs = -1)
    }
}
