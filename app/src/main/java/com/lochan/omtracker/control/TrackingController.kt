package com.lochan.omtracker.control

import com.lochan.omtracker.core.AppLog
import com.lochan.omtracker.core.SettingsStore
import com.lochan.omtracker.gimbal.GimbalController
import com.lochan.omtracker.tracking.SubjectTracker
import com.lochan.omtracker.tracking.TargetState
import com.lochan.omtracker.tracking.TrackStatus
import kotlin.math.abs

/**
 * Turns the tracked subject's position into smooth pan/tilt speeds, 25 times a second:
 * angle error → subtract rotation already commanded since the frame (latency fix) → soft deadzone →
 * PD → acceleration limit → clamp.
 */
class TrackingController(
    private val tracker: SubjectTracker,
    private val gimbal: GimbalController,
    private val settings: SettingsStore,
    private val tanHalfLong: () -> Float,
) : GimbalController.SpeedSource {
    override val name = "tracking"
    override val priority = 10

    private var cmdYaw = 0f
    private var cmdPitch = 0f
    private var lastTickNs = 0L
    private var lastFrameNs = 0L
    private var prevErrYaw = 0f
    private var prevErrPitch = 0f
    private var dYaw = 0f
    private var dPitch = 0f

    @Volatile var debug: String = ""
        private set

    /** Called (with the reason) when tracking had to stop because the gimbal turned away from the subject. */
    @Volatile var onRunaway: ((String) -> Unit)? = null

    private val yawGuard = RunawayGuard()
    private val pitchGuard = RunawayGuard()
    private val pause = RunawayCheck()
    private var pauseAxis = 0
    private var pauseWhy = ""
    private var primeD = true // skip the derivative on the first frame after a (re)start: no kick
    // Pan commanded since the subject was last near the centre (second safety net, see guard()).
    private var offCentreTurn = 0f
    private var lastGuardNs = 0L

    override fun speed(nowNs: Long): FloatArray? {
        val cfg = settings.value
        val sp = cfg.trackSpeed
        val dt = if (lastTickNs == 0L) 0.04f else ((nowNs - lastTickNs) / 1e9f).coerceIn(0.005f, 0.2f)
        lastTickNs = nowNs
        val t = tracker.state.value
        val fresh = nowNs - t.frameNanos < 500_000_000L
        if (!tracker.enabled || t.status != TrackStatus.TRACKING || t.box == null || !fresh || t.frameW <= 0 || t.frameH <= 0) {
            yawGuard.reset()
            pitchGuard.reset()
            pause.cancel()
            offCentreTurn = 0f
            lastGuardNs = 0L
            return easeToZero(sp.accel * dt)
        }

        val (thX, thY) = tanHalves(t, tanHalfLong())
        if (pause.active) return holdForCheck(t, thX, thY)
        val angX = atanDeg((2f * t.aimX - 1f) * thX) - atanDeg((2f * cfg.framingX - 1f) * thX)
        val angY = atanDeg((2f * t.aimY - 1f) * thY) - atanDeg((2f * cfg.framingY - 1f) * thY)
        val turned = gimbal.rotationSince(t.frameNanos)
        var eYaw = angX - cfg.latencyFactor * turned[0]
        var ePitch = if (cfg.trackTilt) -angY - cfg.latencyFactor * turned[1] else 0f
        eYaw = softDeadzone(eYaw, cfg.deadzoneDeg)
        ePitch = softDeadzone(ePitch, cfg.deadzoneDeg * 1.3f)

        if (t.frameNanos != lastFrameNs) {
            if (guard(t, thX, thY)) {
                lastFrameNs = t.frameNanos
                return floatArrayOf(0f, 0f)
            }
            val fdt = if (lastFrameNs == 0L) 0.033f else ((t.frameNanos - lastFrameNs) / 1e9f).coerceIn(0.01f, 0.3f)
            if (primeD) {
                primeD = false
                dYaw = 0f
                dPitch = 0f
            } else {
                dYaw = 0.6f * dYaw + 0.4f * ((eYaw - prevErrYaw) / fdt)
                dPitch = 0.6f * dPitch + 0.4f * ((ePitch - prevErrPitch) / fdt)
            }
            prevErrYaw = eYaw
            prevErrPitch = ePitch
            lastFrameNs = t.frameNanos
        }

        val maxDps = minOf(sp.maxDps, cfg.maxSpeedDps)
        val targetYaw = (sp.kp * eYaw + sp.kd * dYaw).coerceIn(-maxDps, maxDps)
        val targetPitch = (sp.kp * ePitch + sp.kd * dPitch).coerceIn(-maxDps, maxDps)
        val step = sp.accel * dt
        cmdYaw += (targetYaw - cmdYaw).coerceIn(-step, step)
        cmdPitch += (targetPitch - cmdPitch).coerceIn(-step, step)
        debug = "err %.1f° / %.1f°  →  %.1f / %.1f °/s".format(eYaw, ePitch, cmdYaw, cmdPitch)
        return floatArrayOf(cmdYaw, cmdPitch)
    }

    /**
     * Runaway check on each new frame: if an axis seems to turn away from the subject, hold still and check
     * (see RunawayCheck); a confirmed runaway stops tracking so the app can re-run the direction check.
     * Returns true if it stopped or started a check.
     */
    private fun guard(t: TargetState, thX: Float, thY: Float): Boolean {
        val f = t.frameNanos
        // A box cut off by the frame grows or shrinks as we turn (more of the body comes into view), which looks
        // exactly like drift. Don't judge an axis while the box touches that axis's frame edges.
        t.box?.let { bx ->
            if (bx.l < 0.01f || bx.r > 0.99f) yawGuard.reset()
            if (bx.t < 0.01f || bx.b > 0.99f) pitchGuard.reset()
        }
        yawGuard.add(f, atanDeg((2f * t.aimX - 1f) * thX))
        pitchGuard.add(f, -atanDeg((2f * t.aimY - 1f) * thY))
        val lag = 150_000_000L // the gimbal starts moving a little after we command it
        val now = gimbal.rotationSince(f - lag)
        fun turned(ref: Long, axis: Int) = gimbal.rotationSince(ref - lag)[axis] - now[axis]
        var why: String? = null
        var axis = -1
        yawGuard.reference(f)?.let { (rt, rc) ->
            val drift = yawGuard.driftSince(rc)
            val u = turned(rt, 0)
            if (yawGuard.check(drift, u)) { why = "Pan: turned %.0f° but the subject drifted %.0f° the same way".format(u, drift); axis = 0 }
        }
        if (why == null && settings.value.trackTilt) pitchGuard.reference(f)?.let { (rt, rc) ->
            val drift = pitchGuard.driftSince(rc)
            val u = turned(rt, 1)
            if (pitchGuard.check(drift, u)) { why = "Tilt: turned %.0f° but the subject drifted %.0f° the same way".format(u, drift); axis = 1 }
        }
        why?.let {
            AppLog.i("Track", "Check: $it. Holding still for a moment to see whether the subject keeps moving")
            pauseAxis = axis
            pauseWhy = it
            pause.start(f)
            cmdYaw = 0f
            cmdPitch = 0f
            return true
        }
        // Second net: lots of panning while the subject never gets near the centre means something is off
        // (a reversed axis whose subject is stuck at the frame edge, or a latch onto something that can't be centred).
        val ax = atanDeg((2f * t.aimX - 1f) * thX)
        if (lastGuardNs != 0L) {
            val step = gimbal.rotationSince(lastGuardNs)[0] - gimbal.rotationSince(f)[0]
            offCentreTurn = if (abs(ax) < 15f) 0f else offCentreTurn + step
        }
        lastGuardNs = f
        if (abs(offCentreTurn) <= 150f) return false
        stop("Pan: turned %.0f° without the subject getting near the centre".format(offCentreTurn))
        return true
    }

    /** While RunawayCheck watches: keep the gimbal still, then stop (really reversed) or carry on (just fast). */
    private fun holdForCheck(t: TargetState, thX: Float, thY: Float): FloatArray {
        cmdYaw = 0f
        cmdPitch = 0f
        if (t.frameNanos == lastFrameNs) return floatArrayOf(0f, 0f)
        lastFrameNs = t.frameNanos
        val deg = if (pauseAxis == 0) atanDeg((2f * t.aimX - 1f) * thX) else -atanDeg((2f * t.aimY - 1f) * thY)
        when (pause.onFrame(t.frameNanos, deg)) {
            RunawayCheck.Verdict.OURS -> stop("$pauseWhy, and it stayed put while the gimbal held still")
            RunawayCheck.Verdict.SUBJECT_MOVED -> {
                AppLog.i("Track", "False alarm: the subject kept moving (%.0f° while we held still), it was just fast. Carrying on".format(pause.moved))
                yawGuard.reset()
                pitchGuard.reset()
                primeD = true
            }
            RunawayCheck.Verdict.WATCHING -> Unit
        }
        return floatArrayOf(0f, 0f)
    }

    private fun stop(reason: String) {
        AppLog.w("Track", "Stopping: $reason")
        yawGuard.reset()
        pitchGuard.reset()
        pause.cancel()
        offCentreTurn = 0f
        lastGuardNs = 0L
        cmdYaw = 0f
        cmdPitch = 0f
        onRunaway?.invoke(reason.substringBefore(", and it"))
    }

    private fun easeToZero(step: Float): FloatArray? {
        if (abs(cmdYaw) < 0.01f && abs(cmdPitch) < 0.01f) {
            cmdYaw = 0f
            cmdPitch = 0f
            lastFrameNs = 0L
            dYaw = 0f
            dPitch = 0f
            primeD = true
            debug = ""
            return null
        }
        cmdYaw = towardZero(cmdYaw, step)
        cmdPitch = towardZero(cmdPitch, step)
        return floatArrayOf(cmdYaw, cmdPitch)
    }

    companion object {
        /** tan(half FOV) along the upright image's x and y axes. */
        fun tanHalves(t: TargetState, tanHalfLong: Float): Pair<Float, Float> {
            val landscape = t.frameW >= t.frameH
            val ratio = minOf(t.frameW, t.frameH).toFloat() / maxOf(t.frameW, t.frameH).toFloat()
            return if (landscape) tanHalfLong to tanHalfLong * ratio else tanHalfLong * ratio to tanHalfLong
        }
    }
}

/** On-screen joystick. Highest priority while held. Quadratic response for fine control near the centre. */
class JoystickSource(private val settings: SettingsStore) : GimbalController.SpeedSource {
    override val name = "joystick"
    override val priority = 100
    @Volatile var x = 0f
    @Volatile var y = 0f

    override fun speed(nowNs: Long): FloatArray? {
        if (abs(x) < 0.04f && abs(y) < 0.04f) return null
        val s = settings.value.joystickSpeedDps
        return floatArrayOf(x * abs(x) * s, y * abs(y) * s)
    }
}

/** Timed constant-speed moves for motionlapse and pano. Beats tracking, loses to the joystick. */
class ScriptSource : GimbalController.SpeedSource {
    override val name = "script"
    override val priority = 50
    @Volatile private var yaw = 0f
    @Volatile private var pitch = 0f
    @Volatile private var untilNs = 0L

    fun run(yawDps: Float, pitchDps: Float, durationMs: Long) {
        yaw = yawDps
        pitch = pitchDps
        untilNs = System.nanoTime() + durationMs * 1_000_000L
    }

    fun stop() { untilNs = 0L }

    override fun speed(nowNs: Long): FloatArray? = if (nowNs < untilNs) floatArrayOf(yaw, pitch) else null
}
