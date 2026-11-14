package com.lochan.omtracker.core

import android.content.Context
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

    fun export(context: Context, header: String): File {
        val dir = File(context.cacheDir, "logs").apply { mkdirs() }
        val stamp = SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(Date())
        val file = File(dir, "omtracker-$stamp.txt")
        file.writeText(header + "\n\n===== LOG =====\n" + snapshot().joinToString("\n"))
        return file
    }
}
