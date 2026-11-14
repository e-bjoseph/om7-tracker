package com.lochan.omtracker.tracking

import kotlin.math.sqrt

/**
 * What someone (or something) looks like: an image embedding from MediaPipe's embedder (when available) and
 * colour histograms of the top and bottom half of their box (clothes). Pure Kotlin, unit-tested.
 */
class Fingerprint(val emb: FloatArray?, val hist: FloatArray?)

object Appearance {
    /** 4 grey/brightness bins + 12 hues x 3 saturations. */
    const val BINS = 40

    /**
     * Colour histogram of a region of an ARGB image ([px] row-major, [width] wide). Returns BINS values summing
     * to 1, or null if the region is empty. Pixels are sampled every [step] in both directions.
     */
    fun histogram(px: IntArray, width: Int, x0: Int, y0: Int, x1: Int, y1: Int, step: Int = 2): FloatArray? {
        val height = px.size / width
        val ax = x0.coerceIn(0, width)
        val bx = x1.coerceIn(0, width)
        val ay = y0.coerceIn(0, height)
        val by = y1.coerceIn(0, height)
        if (bx - ax < 2 || by - ay < 2) return null
        val h = FloatArray(BINS)
        var n = 0
        var y = ay
        while (y < by) {
            var x = ax
            val row = y * width
            while (x < bx) {
                h[bin(px[row + x])] += 1f
                n++
                x += step
            }
            y += step
        }
        if (n == 0) return null
        for (i in h.indices) h[i] /= n
        return h
    }

    /** Bin index for one ARGB pixel. */
    fun bin(c: Int): Int {
        val r = (c shr 16) and 0xFF
        val g = (c shr 8) and 0xFF
        val b = c and 0xFF
        val mx = maxOf(r, g, b)
        val mn = minOf(r, g, b)
        val v = mx / 255f
        val s = if (mx == 0) 0f else (mx - mn) / mx.toFloat()
        if (s < 0.2f || v < 0.15f) return (v * 3.999f).toInt()
        val d = (mx - mn).toFloat()
        var hue = when (mx) {
            r -> 60f * (((g - b) / d) % 6f)
            g -> 60f * ((b - r) / d + 2f)
            else -> 60f * ((r - g) / d + 4f)
        }
        if (hue < 0f) hue += 360f
        val hb = (hue / 30f).toInt().coerceIn(0, 11)
        val sb = ((s - 0.2f) / 0.8f * 3f).toInt().coerceIn(0, 2)
        return 4 + hb * 3 + sb
    }

    /** Two histograms side by side (top and bottom half), each weighted half. */
    fun join(a: FloatArray?, b: FloatArray?): FloatArray? = when {
        a != null && b != null -> FloatArray(a.size + b.size) { i -> if (i < a.size) a[i] * 0.5f else b[i - a.size] * 0.5f }
        else -> a ?: b
    }

    fun cosine(a: FloatArray, b: FloatArray): Float {
        if (a.size != b.size || a.isEmpty()) return 0f
        var dot = 0.0
        var na = 0.0
        var nb = 0.0
        for (i in a.indices) {
            dot += a[i] * b[i]
            na += a[i] * a[i]
            nb += b[i] * b[i]
        }
        return if (na <= 0.0 || nb <= 0.0) 0f else (dot / sqrt(na * nb)).toFloat()
    }

    /** Bhattacharyya coefficient of two histograms that each sum to 1: 1 = identical, 0 = nothing in common. */
    fun overlap(a: FloatArray, b: FloatArray): Float {
        if (a.size != b.size) return 0f
        var s = 0.0
        for (i in a.indices) s += sqrt((a[i] * b[i]).toDouble().coerceAtLeast(0.0))
        return s.toFloat().coerceIn(0f, 1f)
    }

    /**
     * 0..1 similarity. Embeddings of two different people still look fairly alike (cosine around 0.5–0.7), so
     * that range is stretched before mixing with the colours.
     */
    fun similarity(a: Fingerprint, b: Fingerprint): Float {
        val ae = a.emb
        val be = b.emb
        val ah = a.hist
        val bh = b.hist
        val e = if (ae != null && be != null && ae.size == be.size) ((cosine(ae, be) - 0.5f) / 0.45f).coerceIn(0f, 1f) else null
        val h = if (ah != null && bh != null && ah.size == bh.size) overlap(ah, bh) else null
        return when {
            e != null && h != null -> 0.6f * e + 0.4f * h
            e != null -> e
            h != null -> h
            else -> 0f
        }
    }
}

/**
 * A few views of the followed subject (front, side, back…). New views are added only when they aren't
 * near-copies; when full, a new view replaces the one most like it, and the very first view is always kept.
 */
class Gallery(private val capacity: Int = 8) {
    private val items = ArrayList<Fingerprint>()
    val size: Int get() = items.size

    fun clear() = items.clear()

    /** How well [f] matches the best view (0..1); 0 if the gallery is empty. */
    fun best(f: Fingerprint): Float = items.maxOfOrNull { Appearance.similarity(it, f) } ?: 0f

    fun add(f: Fingerprint): Boolean {
        if (items.isEmpty()) {
            items += f
            return true
        }
        val sims = items.map { Appearance.similarity(it, f) }
        if (sims.max() > 0.97f) return false
        if (items.size < capacity) {
            items += f
            return true
        }
        var idx = 1
        for (i in 2 until items.size) if (sims[i] > sims[idx]) idx = i
        items[idx] = f
        return true
    }
}
