package com.lochan.omtracker.tracking

/** What the gimbal does with the chosen subject. */
enum class FollowMode {
    /** Seen recently: follow it. */
    FOLLOW,
    /** Just went out of sight: keep turning at its predicted speed for a moment. */
    COAST,
    /** Out of sight for longer: hold still and look for it. */
    HOLD,
}

/**
 * Follow / coast / hold timing and the re-acquire decision (pure Kotlin, unit-tested).
 * Re-acquiring needs the best-looking candidate to be clearly better than the rest, twice in a row (once if it's
 * very clear). If there's only one person around and they keep matching reasonably, they're accepted after a few
 * checks, so a lone vlogger walking back into the frame is picked up even if the lighting changed.
 */
class FollowLogic(private val freshNs: Long = 300_000_000L, private val coastNs: Long = 700_000_000L) {
    data class Candidate(val id: Int, val score: Float)

    private var pendingId = -1
    private var pendingCount = 0
    private var loneId = -1
    private var loneCount = 0

    fun mode(nowNs: Long, lastSeenNs: Long): FollowMode = when {
        nowNs - lastSeenNs <= freshNs -> FollowMode.FOLLOW
        nowNs - lastSeenNs <= freshNs + coastNs -> FollowMode.COAST
        else -> FollowMode.HOLD
    }

    fun reset() {
        pendingId = -1
        pendingCount = 0
        loneId = -1
        loneCount = 0
    }

    /** Returns the id to follow again, or null to keep looking. [others] = people in view who aren't candidates. */
    fun reacquire(cands: List<Candidate>, others: Int = 0, accept: Float = 0.55f, margin: Float = 0.1f): Int? {
        val sorted = cands.sortedByDescending { it.score }
        val best = sorted.firstOrNull() ?: run { reset(); return null }
        val next = sorted.getOrNull(1)?.score ?: 0f

        // Alone in view and a fair match a few checks running.
        if (sorted.size == 1 && others == 0 && best.score >= LONE_ACCEPT) {
            if (best.id == loneId) loneCount++ else { loneId = best.id; loneCount = 1 }
            if (loneCount >= 3) return best.id.also { reset() }
        } else {
            loneId = -1
            loneCount = 0
        }

        val clear = best.score >= accept && best.score - next >= margin
        if (!clear) {
            pendingId = -1
            pendingCount = 0
            return null
        }
        val veryClear = best.score >= accept + 0.2f && best.score - next >= 2f * margin
        if (best.id == pendingId) pendingCount++ else { pendingId = best.id; pendingCount = 1 }
        return if (veryClear || pendingCount >= 2) best.id.also { reset() } else null
    }

    companion object {
        const val LONE_ACCEPT = 0.4f
    }
}
