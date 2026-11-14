package com.lochan.omtracker

import android.app.Application
import android.content.Intent
import android.os.Build
import android.os.Process
import android.util.Log
import com.lochan.omtracker.core.AppLog
import com.lochan.omtracker.core.SettingsStore
import com.lochan.omtracker.gimbal.ButtonMapper
import com.lochan.omtracker.gimbal.GimbalController
import com.lochan.omtracker.gimbal.GimbalLink
import com.lochan.omtracker.gimbal.PacketMonitor
import java.io.File
import kotlin.system.exitProcess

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
        // The crash screen runs in its own small process and needs none of the app's machinery.
        if (Application.getProcessName().endsWith(":crash")) return
        installCrashLogger()
        settings = SettingsStore(this)
        monitor = PacketMonitor()
        buttons = ButtonMapper(this)
        link = GimbalLink(this) { settings.value.listenFff3 }
        gimbal = GimbalController(link, settings, monitor, buttons)
        AppLog.i("App", "Started ${BuildConfig.VERSION_NAME}")
    }

    /**
     * Saves the crash and the recent log, then shows [CrashActivity] (with a Share button) instead of the app just
     * closing. Gimbal Lab also offers the saved report on the next launch.
     */
    private fun installCrashLogger() {
        val previous = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { t, e ->
            try {
                crashFile.writeText(
                    "OM Tracker ${BuildConfig.VERSION_NAME} on ${Build.MANUFACTURER} ${Build.MODEL}, Android ${Build.VERSION.RELEASE}\n" +
                        "Thread: ${t.name}\n${Log.getStackTraceString(e)}\n\nRecent log:\n" + AppLog.snapshot(300).joinToString("\n"),
                )
            } catch (_: Throwable) {
            }
            val shown = try {
                startActivity(Intent(this, CrashActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK))
                true
            } catch (_: Throwable) {
                false
            }
            if (shown) {
                Process.killProcess(Process.myPid())
                exitProcess(10)
            } else {
                previous?.uncaughtException(t, e)
            }
        }
    }

    companion object {
        lateinit var instance: App
            private set
    }
}
