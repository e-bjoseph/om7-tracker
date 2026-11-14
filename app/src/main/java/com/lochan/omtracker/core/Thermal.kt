package com.lochan.omtracker.core

import android.content.Context
import android.os.Build
import android.os.PowerManager

/**
 * Reads how close the phone is to slowing itself down because of heat. getThermalHeadroom (Android 11+)
 * predicts it 10 s ahead: 1.0 means throttling starts. Polled every few seconds; the tracker reads [level].
 */
class ThermalWatch(context: Context) {
    private val pm = context.getSystemService(PowerManager::class.java)

    @Volatile var headroom = Float.NaN
        private set
    @Volatile var status = 0
        private set
    @Volatile var level = 0
        private set

    /** Refreshes the readings; returns true if the heat level changed. */
    fun poll(): Boolean {
        headroom = if (Build.VERSION.SDK_INT >= 30) {
            try { pm?.getThermalHeadroom(10) ?: Float.NaN } catch (t: Throwable) { Float.NaN }
        } else Float.NaN
        status = try { pm?.currentThermalStatus ?: 0 } catch (t: Throwable) { 0 }
        val l = ThermalPolicy.level(headroom, status)
        val changed = l != level
        level = l
        return changed
    }

    fun describe(): String =
        "Heat level $level (headroom ${if (headroom.isNaN()) "n/a" else "%.2f".format(headroom)}, status $status)"
}
