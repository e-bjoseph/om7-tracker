package com.lochan.omtracker

import android.app.Application
import android.util.Log
import com.lochan.omtracker.core.AppLog
import com.lochan.omtracker.core.SettingsStore
import com.lochan.omtracker.gimbal.ButtonMapper
import com.lochan.omtracker.gimbal.GimbalController
import com.lochan.omtracker.gimbal.GimbalLink
import com.lochan.omtracker.gimbal.PacketMonitor
import java.io.File

class App : Application() {
    lateinit var settings: SettingsStore
        private set
    lateinit var monitor: PacketMonitor
        private set
    lateinit var buttons: ButtonMapper
        private set
    lateinit var link: GimbalLink
        private set
    lateinit var gimbal: GimbalController
        private set

    val crashFile: File get() = File(filesDir, "last_crash.txt")

    override fun onCreate() {
        super.onCreate()
        instance = this
        installCrashLogger()
        settings = SettingsStore(this)
        monitor = PacketMonitor()
        buttons = ButtonMapper(this)
        link = GimbalLink(this)
        gimbal = GimbalController(link, settings, monitor, buttons)
        AppLog.i("App", "Started ${BuildConfig.VERSION_NAME}")
    }

    /** Saves the crash and the recent log, so the next launch can offer to export it. */
    private fun installCrashLogger() {
        val previous = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { t, e ->
            try {
                crashFile.writeText(
                    "Thread: ${t.name}\n${Log.getStackTraceString(e)}\n\nRecent log:\n" + AppLog.snapshot(300).joinToString("\n"),
                )
            } catch (_: Throwable) {
            }
            previous?.uncaughtException(t, e)
        }
    }

    companion object {
        lateinit var instance: App
            private set
    }
}
