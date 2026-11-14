package com.lochan.omtracker.core

import android.content.ContentValues
import android.content.Context
import android.os.Environment
import android.provider.MediaStore
import android.util.Log
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** In-app log ring buffer. Everything here can be exported from Gimbal Lab and sent for debugging. */
object AppLog {
    private const val MAX_LINES = 4000
    private val lines = ArrayDeque<String>(MAX_LINES)
    private val timeFmt = SimpleDateFormat("HH:mm:ss.SSS", Locale.US)
    private val _version = MutableStateFlow(0L)
    val version: StateFlow<Long> = _version

    fun d(tag: String, msg: String) = add('D', tag, msg, null)
    fun i(tag: String, msg: String) = add('I', tag, msg, null)
    fun w(tag: String, msg: String, t: Throwable? = null) = add('W', tag, msg, t)
    fun e(tag: String, msg: String, t: Throwable? = null) = add('E', tag, msg, t)

    private fun add(level: Char, tag: String, msg: String, t: Throwable?) {
        val text = if (t == null) msg else "$msg | ${t.javaClass.simpleName}: ${t.message}"
        when (level) {
            'E' -> Log.e("OMT/$tag", text, t)
            'W' -> Log.w("OMT/$tag", text, t)
            'I' -> Log.i("OMT/$tag", text)
            else -> Log.d("OMT/$tag", text)
        }
        synchronized(lines) {
            lines.addLast("${timeFmt.format(Date())} $level/$tag: $text")
            while (lines.size > MAX_LINES) lines.removeFirst()
        }
        _version.update { it + 1 }
    }

    fun snapshot(maxLines: Int = MAX_LINES): List<String> = synchronized(lines) { lines.toList().takeLast(maxLines) }

    /** The header plus the log as one text. */
    fun text(header: String, maxLines: Int = MAX_LINES): String =
        header + "\n\n===== LOG =====\n" + snapshot(maxLines).joinToString("\n")

    private fun fileName() = "omtracker-" + SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(Date()) + ".txt"

    /** A private copy for the share sheet. */
    fun export(context: Context, header: String): File {
        val dir = File(context.cacheDir, "logs").apply { mkdirs() }
        return File(dir, fileName()).apply { writeText(text(header)) }
    }

    /** Saves into Download/OM Tracker (no permission needed on Android 10+) and returns the file name. */
    fun saveToDownloads(context: Context, header: String): String {
        val name = fileName()
        val values = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, name)
            put(MediaStore.MediaColumns.MIME_TYPE, "text/plain")
            put(MediaStore.MediaColumns.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS + "/OM Tracker")
        }
        val r = context.contentResolver
        val uri = r.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values) ?: error("Downloads isn't available")
        (r.openOutputStream(uri) ?: error("Can't write to Downloads")).use { it.write(text(header).toByteArray()) }
        return name
    }
}
