package com.lochan.omtracker.tracking

import android.content.Context
import android.graphics.Bitmap
import android.os.SystemClock
import com.lochan.omtracker.core.AppLog
import org.json.JSONObject
import java.util.concurrent.Executors

/**
 * Mirage (Cactus Compute): a small vision-language model that finds objects by any name, not just YOLO's 80.
 * Too slow for every frame (it's a "brain", not an eye), so it runs on demand on its own thread: find a thing
 * by name, or look for a lost subject now and then. Boxes come back as 0–1000 of the image; we return 0–1.
 */
class Mirage(private val context: Context) {
    data class Found(val name: String, val box: NRect, val score: Float)

    private val exec = Executors.newSingleThreadExecutor { r -> Thread(r, "mirage").apply { priority = Thread.NORM_PRIORITY - 1 } }
    @Volatile var state = "not loaded"; private set
    @Volatile var lastMs = -1L; private set
    @Volatile private var loaded = false
    @Volatile var busy = false; private set

    val available: Boolean get() = libOk && hasModel()

    private fun hasModel() = try { context.assets.list("models")?.contains(MODEL) == true } catch (t: Throwable) { false }

    private fun ensureLoaded(): Boolean {
        if (loaded) return true
        if (!libOk) { state = "engine not in this build"; return false }
        if (!hasModel()) { state = "model not in this build"; return false }
        val t0 = SystemClock.uptimeMillis()
        val data = context.assets.open("models/$MODEL").use { it.readBytes() }
        val r = nativeLoad(data, 4)
        if (r < 0) {
            state = "load failed ($r): ${nativeError()}"
            AppLog.e(TAG, "Mirage $state")
            return false
        }
        loaded = true
        state = "ready"
        AppLog.i(TAG, "Mirage loaded in ${SystemClock.uptimeMillis() - t0} ms (${data.size / 1_000_000} MB)")
        return true
    }

    /** Looks at [bmp] (on Mirage's thread) for objects, favouring [names] if given; [done] gets them (or null on failure). */
    fun find(bmp: Bitmap, names: List<String> = emptyList(), maxObjects: Int = 12, done: (List<Found>?) -> Unit) {
        if (busy) return
        busy = true
        val img = bmp.copy(Bitmap.Config.ARGB_8888, false)
        exec.execute {
            try {
                if (!ensureLoaded()) { done(null); return@execute }
                val w = img.width
                val h = img.height
                val px = IntArray(w * h)
                img.getPixels(px, 0, w, 0, 0, w, h)
                val rgb = ByteArray(w * h * 3)
                var o = 0
                for (p in px) {
                    rgb[o++] = (p shr 16).toByte(); rgb[o++] = (p shr 8).toByte(); rgb[o++] = p.toByte()
                }
                val opts = JSONObject().put("sections", org.json.JSONArray().put("objects")).put("fields", org.json.JSONArray().put("bbox")).put("max_objects", maxObjects).toString()
                val t0 = SystemClock.uptimeMillis()
                val json = nativeDescribe(rgb, w, h, opts, names.joinToString("\n").ifEmpty { null })
                lastMs = SystemClock.uptimeMillis() - t0
                if (json == null) {
                    AppLog.w(TAG, "Mirage failed: ${nativeError()}")
                    done(null)
                    return@execute
                }
                done(parse(json))
            } catch (t: Throwable) {
                AppLog.e(TAG, "Mirage error", t)
                done(null)
            } finally {
                img.recycle()
                busy = false
            }
        }
    }

    companion object {
        private const val TAG = "Mirage"
        const val MODEL = "mirage.cact"

        private val libOk: Boolean = try {
            System.loadLibrary("mirage_jni")
            nativeAvailable()
        } catch (t: Throwable) {
            AppLog.w(TAG, "Mirage library didn't load: ${t.message}")
            false
        }

        /** Mirage's JSON → objects with 0–1 boxes. Format: {"objects":[{"id","name","bbox":[x0,y0,x1,y1] (0–1000),"score"?}]} */
        fun parse(json: String): List<Found> {
            val arr = JSONObject(json).optJSONArray("objects") ?: return emptyList()
            return (0 until arr.length()).mapNotNull { i ->
                val o = arr.optJSONObject(i) ?: return@mapNotNull null
                val b = o.optJSONArray("bbox") ?: return@mapNotNull null
                if (b.length() < 4) return@mapNotNull null
                val k = 1f / 1000f
                Found(
                    o.optString("name", "object"),
                    NRect(b.getDouble(0).toFloat() * k, b.getDouble(1).toFloat() * k, b.getDouble(2).toFloat() * k, b.getDouble(3).toFloat() * k).clamp(),
                    o.optDouble("score", 0.5).toFloat(),
                )
            }
        }

        /** The object best matching a name someone typed ("red mug" → "mug"), else null. */
        fun pick(found: List<Found>, wanted: String): Found? {
            val words = wanted.lowercase().split(" ", ",").filter { it.length > 1 }
            fun score(f: Found): Int {
                val n = f.name.lowercase()
                return when {
                    n == wanted.lowercase() -> 100
                    words.any { n == it } -> 80
                    words.any { n.contains(it) || it.contains(n) } -> 60
                    else -> 0
                }
            }
            return found.filter { score(it) > 0 }.maxWithOrNull(compareBy<Found> { score(it) }.thenBy { it.box.w * it.box.h })
        }

        @JvmStatic private external fun nativeAvailable(): Boolean
        @JvmStatic private external fun nativeLoad(data: ByteArray, threads: Int): Int
        @JvmStatic private external fun nativeError(): String
        @JvmStatic private external fun nativeDescribe(rgb: ByteArray, w: Int, h: Int, options: String?, keywords: String?): String?
    }
}
