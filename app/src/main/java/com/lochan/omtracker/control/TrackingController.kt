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
            offCentreTurn = 0f
            lastGuardNs = 0L
            return easeToZero(sp.accel * dt)
        }

        val (thX, thY) = tanHalves(t, tanHalfLong())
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
            dYaw = 0.6f * dYaw + 0.4f * ((eYaw - prevErrYaw) / fdt)
            dPitch = 0.6f * dPitch + 0.4f * ((ePitch - prevErrPitch) / fdt)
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
     * Runaway check on each new frame: if an axis turns away from the subject, stop tracking (the gimbal must not
     * keep spinning away) and let the app re-run the direction check. Returns true if it stopped.
     */
    private fun guard(t: TargetState, thX: Float, thY: Float): Boolean {
        val f = t.frameNanos
        yawGuard.add(f, atanDeg((2f * t.aimX - 1f) * thX))
        pitchGuard.add(f, -atanDeg((2f * t.aimY - 1f) * thY))
        val lag = 150_000_000L // the gimbal starts moving a little after we command it
        val now = gimbal.rotationSince(f - lag)
        fun turned(ref: Long, axis: Int) = gimbal.rotationSince(ref - lag)[axis] - now[axis]
        var why: String? = null
        yawGuard.reference(f)?.let { (rt, rc) ->
            val drift = yawGuard.driftSince(rc)
            val u = turned(rt, 0)
            if (yawGuard.check(drift, u)) why = "Pan: turned %.0f° but the subject drifted %.0f° the same way".format(u, drift)
        }
        if (why == null && settings.value.trackTilt) pitchGuard.reference(f)?.let { (rt, rc) ->
            val drift = pitchGuard.driftSince(rc)
            val u = turned(rt, 1)
            if (pitchGuard.check(drift, u)) why = "Tilt: turned %.0f° but the subject drifted %.0f° the same way".format(u, drift)
        }
        // Second net: lots of panning while the subject never gets near the centre means something is off
        // (a reversed axis whose subject is stuck at the frame edge, or a latch onto something that can't be centred).
        val ax = atanDeg((2f * t.aimX - 1f) * thX)
        if (lastGuardNs != 0L) {
            val step = gimbal.rotationSince(lastGuardNs)[0] - gimbal.rotationSince(f)[0]
            offCentreTurn = if (abs(ax) < 15f) 0f else offCentreTurn + step
        }
        lastGuardNs = f
        if (why == null && abs(offCentreTurn) > 150f) why = "Pan: turned %.0f° without the subject getting near the centre".format(offCentreTurn)
        val reason = why ?: return false
        AppLog.w("Track", "Stopping: $reason")
        yawGuard.reset()
        pitchGuard.reset()
        offCentreTurn = 0f
        lastGuardNs = 0L
        cmdYaw = 0f
        cmdPitch = 0f
        onRunaway?.invoke(reason)
        return true
    }

    private fun easeToZero(step: Float): FloatArray? {
        if (abs(cmdYaw) < 0.01f && abs(cmdPitch) < 0.01f) {
            cmdYaw = 0f
            cmdPitch = 0f
            lastFrameNs = 0L
            dYaw = 0f
            dPitch = 0f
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
