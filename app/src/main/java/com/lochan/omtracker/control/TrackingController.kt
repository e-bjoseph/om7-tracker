package com.lochan.omtracker.control

import com.lochan.omtracker.core.AppLog
import com.lochan.omtracker.core.SettingsStore
import com.lochan.omtracker.core.TrackSpeed
import com.lochan.omtracker.gimbal.GimbalController
import com.lochan.omtracker.tracking.SubjectTracker
import com.lochan.omtracker.tracking.FollowMode
import com.lochan.omtracker.tracking.TargetState
import com.lochan.omtracker.tracking.TrackStatus
import kotlin.math.abs

/**
 * Turns the tracked subject into smooth pan/tilt speeds, 25 times a second.
 *
 * speed = the subject's own angular speed (feedforward, so the gimbal moves WITH it instead of lagging and
 * catching up) + a correction for what's left of the error. The error is predicted for a moment ahead (camera,
 * detector and gimbal delays) using what we already turned since the frame and the subject's speed. The result
 * goes through a jerk-limited shaper: soft starts, soft stops, no snapping. While the subject is out of sight
 * the tracker "coasts" on its predicted position, then "holds" (we ease to a stop).
 */
class TrackingController(
    private val tracker: SubjectTracker,
    private val gimbal: GimbalController,
    private val settings: SettingsStore,
    private val tanHalfLong: () -> Float,
    private val stick: () -> Pair<Float, Float> = { 0f to 0f },
) : GimbalController.SpeedSource {
    val nudge = FramingNudge()
    override val name = "tracking"
    override val priority = 10

    private val shapeYaw = MotionShaper()
    private val shapePitch = MotionShaper()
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
    private val strikes = ArrayDeque<Long>()
    private var primeD = true // skip the derivative on the first frame after a (re)start: no kick
    // Pan commanded since the subject was last near the centre (second safety net, see guard()).
    private var offCentreTurn = 0f
    private var lastGuardNs = 0L

    override fun speed(nowNs: Long): FloatArray? {
        val cfg = settings.value
        val prof = cfg.trackSpeed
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
            nudge.reset()
            return easeToStop(dt, prof)
        }

        val (thX, thY) = tanHalves(t, tanHalfLong())
        if (pause.active) return holdForCheck(t, thX, thY)
        val face = t.label == "face"
        val selfie = tracker.selfieCamera && face
        if (cfg.stickFraming) stick().let { nudge.update(it.first, it.second, dt) } else nudge.reset()
        val fy = (if (face) cfg.faceFramingY else cfg.framingY) + nudge.offY
        val fx = cfg.framingX + nudge.offX
        val angX = atanDeg((2f * t.aimX - 1f) * thX) - atanDeg((2f * fx - 1f) * thX)
        val angY = atanDeg((2f * t.aimY - 1f) * thY) - atanDeg((2f * fy - 1f) * thY)
        // What the camera has actually turned since the frame (commands take ~0.1 s to show), and where the
        // subject will be a moment from now.
        val lag = GimbalController.HEAD_LAG_NS
        val turned = gimbal.rotationBetween(t.frameNanos - lag, nowNs - lag)
        val ahead = (nowNs - t.frameNanos) / 1e9f + 0.15f * cfg.latencyFactor
        val vx = deadband(t.vx, 1.5f)
        val vy = if (cfg.trackTilt) deadband(t.vy, 1.5f) else 0f
        var eYaw = angX - turned[0] + vx * ahead
        var ePitch = if (cfg.trackTilt) -angY - turned[1] + vy * ahead else 0f
        val dz = cfg.deadzoneDeg * prof.deadzoneScale * (if (selfie) 1.5f else 1f)
        eYaw = softDeadzone(eYaw, dz)
        ePitch = softDeadzone(ePitch, dz * 1.3f)

        if (t.frameNanos != lastFrameNs) {
            if (t.follow == FollowMode.FOLLOW) {
                if (guard(t, thX, thY)) {
                    lastFrameNs = t.frameNanos
                    shapeYaw.reset()
                    shapePitch.reset()
                    return floatArrayOf(0f, 0f)
                }
            } else {
                // Coasting on a prediction: nothing real to judge the directions by.
                yawGuard.reset()
                pitchGuard.reset()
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

        // Selfies: calmer (Cinematic speed) unless Sport is chosen.
        val cap = minOf(prof.maxDps, cfg.maxSpeedDps, if (selfie && prof != TrackSpeed.SPORT) 30f else Float.MAX_VALUE)
        val wantYaw = (prof.ff * vx + prof.kp * eYaw + prof.kd * dYaw).coerceIn(-cap, cap)
        val wantPitch = (prof.ff * vy + prof.kp * ePitch + prof.kd * dPitch).coerceIn(-cap, cap)
        val cmdYaw = shapeYaw.step(wantYaw, dt, prof.accel, prof.jerk)
        val cmdPitch = shapePitch.step(wantPitch, dt, prof.accel, prof.jerk)
        debug = "%s err %.1f° / %.1f°, subject %+.0f / %+.0f °/s  →  %.1f / %.1f °/s".format(t.follow, eYaw, ePitch, vx, vy, cmdYaw, cmdPitch)
        return floatArrayOf(cmdYaw, cmdPitch)
    }

    /** Smooth stop (jerk-limited); null once stopped so lower-priority sources can run. */
    private fun easeToStop(dt: Float, prof: TrackSpeed): FloatArray? {
        val y = shapeYaw.step(0f, dt, prof.accel * 1.5f, prof.jerk * 1.5f)
        val p = shapePitch.step(0f, dt, prof.accel * 1.5f, prof.jerk * 1.5f)
        if (abs(y) < 0.05f && abs(p) < 0.05f) {
            shapeYaw.reset()
            shapePitch.reset()
            lastFrameNs = 0L
            dYaw = 0f
            dPitch = 0f
            primeD = true
            debug = ""
            return null
        }
        return floatArrayOf(y, p)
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
        shapeYaw.reset()
        shapePitch.reset()
        if (t.frameNanos == lastFrameNs) return floatArrayOf(0f, 0f)
        lastFrameNs = t.frameNanos
        val deg = if (pauseAxis == 0) atanDeg((2f * t.aimX - 1f) * thX) else -atanDeg((2f * t.aimY - 1f) * thY)
        when (pause.onFrame(t.frameNanos, deg)) {
            RunawayCheck.Verdict.OURS -> {
                // With the directions already checked, one of these is far more likely the gimbal being turned by
                // hand (selfies, walking) than a reversed axis. Stop only if it keeps happening.
                val now = t.frameNanos
                while (strikes.isNotEmpty() && now - strikes.first() > 30_000_000_000L) strikes.removeFirst()
                strikes.addLast(now)
                if (settings.value.directionChecked && strikes.size < 3) {
                    AppLog.i("Track", "$pauseWhy. Directions were checked, so probably the gimbal moved by hand: carrying on (${strikes.size} of 3 in 30 s)")
                    yawGuard.reset()
                    pitchGuard.reset()
                    primeD = true
                } else {
                    strikes.clear()
                    stop("$pauseWhy, and it stayed put while the gimbal held still")
                }
            }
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
        shapeYaw.reset()
        shapePitch.reset()
        onRunaway?.invoke(reason.substringBefore(", and it"))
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
