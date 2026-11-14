package com.lochan.omtracker.core

import kotlin.math.max

/**
 * How hard the tracker may work at each heat level (pure Kotlin, unit-tested). As the phone warms up, the
 * optional work slows first: gestures, then fingerprint checks, then the detector rate. Recording is never
 * touched.
 */
object ThermalPolicy {
    /** Minimum gap between runs in ms; -1 = off. detectMs 0 = as often as the worker can. */
    data class Rates(val gestureMs: Long, val embedMs: Long, val detectMs: Long, val poseMs: Long)

    /**
     * 0 = cool … 3 = hot. [headroom] from PowerManager.getThermalHeadroom (1.0 = throttling starts; NaN if
     * unknown) and [status] from getCurrentThermalStatus (0 none, 1 light, 2 moderate, 3+ severe).
     */
    fun level(headroom: Float, status: Int): Int {
        val fromHeadroom = when {
            headroom.isNaN() || headroom < 0.75f -> 0
            headroom < 0.85f -> 1
            headroom < 0.95f -> 2
            else -> 3
        }
        val fromStatus = when {
            status >= 3 -> 3
            status == 2 -> 2
            status == 1 -> 1
            else -> 0
        }
        return max(fromHeadroom, fromStatus)
    }

    fun rates(level: Int): Rates = when {
        level <= 0 -> Rates(gestureMs = 300, embedMs = 700, detectMs = 0, poseMs = 250)
        level == 1 -> Rates(gestureMs = 600, embedMs = 1200, detectMs = 100, poseMs = 500)
        level == 2 -> Rates(gestureMs = -1, embedMs = 2500, detectMs = 180, poseMs = 1000)
        else -> Rates(gestureMs = -1, embedMs = 5000, detectMs = 300, poseMs = -1)
    }
}
