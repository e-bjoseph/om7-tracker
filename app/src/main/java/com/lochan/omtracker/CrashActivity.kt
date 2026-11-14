package com.lochan.omtracker

import android.app.Activity
import android.content.Intent
import android.graphics.Color
import android.graphics.Typeface
import android.os.Bundle
import android.os.Process
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.core.content.FileProvider
import java.io.File

/**
 * Shown instead of the app silently closing. Runs in its own process (":crash"), so it still works when the
 * main app crashes while starting. Plain Android views only, nothing that could crash again.
 */
class CrashActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val report = try { File(filesDir, "last_crash.txt").readText() } catch (_: Throwable) { "No crash details were saved." }
        val pad = (16 * resources.displayMetrics.density).toInt()

        val title = TextView(this).apply {
            text = "OM Tracker crashed"
            textSize = 22f
            setTextColor(Color.WHITE)
            setPadding(pad, pad, pad, pad / 3)
        }
        val hint = TextView(this).apply {
            text = "Tap Share and send this report so it can be fixed."
            textSize = 14f
            setTextColor(Color.rgb(0xB0, 0xB6, 0xC0))
            setPadding(pad, 0, pad, pad / 2)
        }
        val share = Button(this).apply {
            text = "Share crash report"
            setOnClickListener { share(report) }
        }
        val restart = Button(this).apply {
            text = "Restart app"
            setOnClickListener {
                startActivity(Intent(this@CrashActivity, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK))
                finish()
                Process.killProcess(Process.myPid())
            }
        }
        val buttons = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(pad, 0, pad, 0)
            addView(share)
            addView(restart)
        }
        val body = TextView(this).apply {
            text = report
            typeface = Typeface.MONOSPACE
            textSize = 10f
            setTextColor(Color.rgb(0xD0, 0xD6, 0xE0))
            setTextIsSelectable(true)
            setPadding(pad, pad / 2, pad, pad)
        }
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.rgb(0x0B, 0x0D, 0x10))
            fitsSystemWindows = true
            addView(title)
            addView(hint)
            addView(buttons)
            addView(ScrollView(this@CrashActivity).apply { addView(body) }, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f))
        }
        setContentView(root)
    }

    private fun share(report: String) {
        try {
            val dir = File(cacheDir, "logs").apply { mkdirs() }
            val file = File(dir, "om-tracker-crash.txt").apply { writeText(report) }
            val uri = FileProvider.getUriForFile(this, "$packageName.files", file)
            val send = Intent(Intent.ACTION_SEND).apply {
                type = "text/plain"
                putExtra(Intent.EXTRA_STREAM, uri)
                putExtra(Intent.EXTRA_SUBJECT, file.name)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            startActivity(Intent.createChooser(send, "Share the crash report"))
        } catch (_: Throwable) {
            // Fall back to plain text (long reports may be cut off by some apps).
            val send = Intent(Intent.ACTION_SEND).apply {
                type = "text/plain"
                putExtra(Intent.EXTRA_TEXT, report.take(60_000))
            }
            startActivity(Intent.createChooser(send, "Share the crash report"))
        }
    }
}
