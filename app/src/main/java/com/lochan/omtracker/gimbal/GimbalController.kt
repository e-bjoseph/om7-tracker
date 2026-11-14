package com.lochan.omtracker.gimbal

import android.os.SystemClock
import com.lochan.omtracker.control.CommandHistory
import com.lochan.omtracker.core.AppLog
import com.lochan.omtracker.core.AppSettings
import com.lochan.omtracker.core.SettingsStore
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.abs

/**
 * Drives the gimbal at a steady 25 Hz. Several speed sources compete (joystick > scripts > tracking);
 * the highest-priority active one wins each tick. Commands carry a 0.2 s duration so the gimbal
 * stops on its own if the app stalls.
 */
class GimbalController(
    private val link: GimbalLink,
    private val settings: SettingsStore,
    private val monitor: PacketMonitor,
    private val buttons: ButtonMapper,
) {
    /** Our convention: yaw + = camera turns right, pitch + = camera tilts up, both in deg/s. */
    interface SpeedSource {
        val name: String
        val priority: Int
        fun speed(nowNs: Long): FloatArray?
    }

    data class Attitude(
        val pitch: Float,
        val roll: Float,
        val yaw: Float,
        val modeByte: Int?,
        val panMotor: Float?,
        val limitFlags: Int?,
        val tiltMotor: Float?,
        val payloadSize: Int,
        val atMs: Long,
    )

    data class Status(
        val link: GimbalLink.Info = GimbalLink.Info(),
        val attitude: Attitude? = null,
        val pushHz: Float = 0f,
        val source: String? = null,
        val yawCmd: Float = 0f,
        val pitchCmd: Float = 0f,
        val rxFrames: Long = 0,
        val txFrames: Long = 0,
        val crcErrors: Long = 0,
        val writeFailures: Long = 0,
    )

    private val sources = CopyOnWriteArrayList<SpeedSource>()
    private val parser = DumlParser()
    private val history = CommandHistory(512)
    private var seq = 1
    private val exec = Executors.newSingleThreadScheduledExecutor { r -> Thread(r, "gimbal-tick").apply { priority = Thread.MAX_PRIORITY - 1 } }
    private val _status = MutableStateFlow(Status())
    val status: StateFlow<Status> = _status
    val frames = MutableSharedFlow<DumlFrame>(extraBufferCapacity = 512)

    @Volatile var attitude: Attitude? = null
        private set
    private var pushCount = 0
    private var pushWindowStart = SystemClock.uptimeMillis()
    @Volatile private var pushHz = 0f
    private val rx = AtomicLong()
    private val tx = AtomicLong()
    private var lastWasZero = true
    private var tickN = 0L
    @Volatile private var activeName: String? = null
    @Volatile private var lastYaw = 0f
    @Volatile private var lastPitch = 0f

    init {
        link.onBytes = { onBytes(it) }
        exec.scheduleAtFixedRate({ tick() }, 100, 40, TimeUnit.MILLISECONDS)
    }

    fun addSource(s: SpeedSource) { if (!sources.contains(s)) sources.add(s) }
    fun removeSource(s: SpeedSource) { sources.remove(s) }

    /** Rotation [yawDeg, pitchDeg] we commanded since [fromNs] (System.nanoTime base). */
    fun rotationSince(fromNs: Long): FloatArray = history.integrate(fromNs, System.nanoTime())

    private fun tick() {
        try {
            val now = System.nanoTime()
            var best: SpeedSource? = null
            var v: FloatArray? = null
            for (s in sources) {
                val sp = try { s.speed(now) } catch (t: Throwable) { AppLog.e("Gimbal", "Source ${s.name} failed", t); null } ?: continue
                if (best == null || s.priority > best.priority) { best = s; v = sp }
            }
            val cfg = settings.value
            val ready = link.isReady
            if (v != null) {
                val yaw = v[0].coerceIn(-cfg.maxSpeedDps, cfg.maxSpeedDps)
                val pitch = v[1].coerceIn(-cfg.maxSpeedDps, cfg.maxSpeedDps)
                val isZero = abs(yaw) < 0.05f && abs(pitch) < 0.05f
                if (ready && (!isZero || !lastWasZero)) sendSpeed(yaw, pitch, cfg)
                history.add(now, if (ready) yaw else 0f, if (ready) pitch else 0f)
                lastWasZero = isZero
                activeName = best?.name
                lastYaw = yaw
                lastPitch = pitch
            } else {
                if (ready && !lastWasZero) sendSpeed(0f, 0f, cfg)
                history.add(now, 0f, 0f)
                lastWasZero = true
                activeName = null
                lastYaw = 0f
                lastPitch = 0f
            }
            if (++tickN % 5 == 0L) publish()
        } catch (t: Throwable) {
            AppLog.e("Gimbal", "Tick failed", t)
        }
    }

    private fun sendSpeed(yaw: Float, pitch: Float, cfg: AppSettings) {
        val y = if (cfg.invertPan) -yaw else yaw
        val p = if (cfg.invertTilt) -pitch else pitch
        send(GimbalCmd.SET, GimbalCmd.SPEED, GimbalCmd.speed(y, 0f, p, 0.2f), checked = false)
    }

    /** Sends a command. Returns null on success, or a reason it wasn't sent. */
    fun send(cmdSet: Int, cmdId: Int, payload: ByteArray, flags: Int = 0, checked: Boolean = true): String? {
        if (checked) {
            val c = GimbalCmd.check(cmdSet, cmdId, payload)
            if (!c.ok) return c.reason
        }
        if (!link.isReady) return "Gimbal not connected"
        val frame = synchronized(this) {
            val s = seq
            seq = (seq + 1) and 0xFFFF
            Duml.build(cmdSet, cmdId, payload, seq = s, flags = flags)
        }
        if (checked) AppLog.d("Gimbal", "TX %02X/%02X [%s]".format(cmdSet, cmdId, payload.toHex()))
        return if (link.write(frame)) { tx.incrementAndGet(); null } else "Write failed"
    }

    /** Short timed move used by Gimbal Lab tests. Highest priority. */
    fun nudge(yawDps: Float, pitchDps: Float, ms: Long) {
        val until = System.nanoTime() + ms * 1_000_000L
        val src = object : SpeedSource {
            override val name = "test"
            override val priority = 200
            override fun speed(nowNs: Long): FloatArray? = if (nowNs < until) floatArrayOf(yawDps, pitchDps) else null
        }
        addSource(src)
        exec.schedule(Runnable { removeSource(src) }, ms + 300, TimeUnit.MILLISECONDS)
    }

    fun emergencyStop() {
        sources.filter { it.name == "test" }.forEach { removeSource(it) }
        if (link.isReady) send(GimbalCmd.SET, GimbalCmd.SPEED, GimbalCmd.speed(0f, 0f, 0f, 0.1f), checked = false)
    }

    /** Recentres pan using the pan-motor angle from the status push. Falls back to advice when unavailable. */
    fun recenter(): String {
        val a = attitude ?: return "No status from the gimbal yet. Double-press the trigger to recentre."
        val pm = a.panMotor ?: return "Pan angle not available. Double-press the trigger to recentre."
        val sign = settings.value.panMotorSign
        if (sign == 0) return "Run the direction check in Gimbal Lab first, or double-press the trigger."
        if (SystemClock.uptimeMillis() - a.atMs > 3000) return "Gimbal status is stale. Double-press the trigger."
        val rawYaw = (-pm * sign).coerceIn(-170f, 170f)
        if (abs(rawYaw) < 1f) return "Already centred"
        val err = send(GimbalCmd.SET, GimbalCmd.ANGLE, GimbalCmd.angle(rawYaw, 0f, 0f, relative = true, durationS = (abs(rawYaw) / 45f).coerceIn(0.3f, 4f)))
        return err ?: "Recentring…"
    }

    private fun onBytes(bytes: ByteArray) {
        val list = synchronized(parser) { parser.feed(bytes) }
        for (f in list) {
            rx.incrementAndGet()
            monitor.onFrame(f)
            buttons.onFrame(f)
            frames.tryEmit(f)
            if (f.cmdSet == GimbalCmd.SET && f.cmdId == GimbalCmd.PUSH && f.sender == Duml.GIMBAL && f.payload.size >= 6) parseAttitude(f.payload)
        }
    }

    private fun i16(p: ByteArray, at: Int): Int = (p[at].toInt() and 0xFF) or (p[at + 1].toInt() shl 8)

    private fun parseAttitude(p: ByteArray) {
        val now = SystemClock.uptimeMillis()
        attitude = Attitude(
            pitch = i16(p, 0) / 10f,
            roll = i16(p, 2) / 10f,
            yaw = i16(p, 4) / 10f,
            modeByte = p.getOrNull(6)?.toInt()?.and(0xFF),
            panMotor = if (p.size >= 10) i16(p, 8) / 10f else null,
            limitFlags = p.getOrNull(10)?.toInt()?.and(0xFF),
            tiltMotor = if (p.size >= 22) i16(p, 20) / 10f else null,
            payloadSize = p.size,
            atMs = now,
        )
        pushCount++
        val span = now - pushWindowStart
        if (span >= 2000) {
            pushHz = pushCount * 1000f / span
            pushCount = 0
            pushWindowStart = now
        }
    }

    private fun publish() {
        _status.value = Status(
            link = link.info.value,
            attitude = attitude,
            pushHz = pushHz,
            source = activeName,
            yawCmd = lastYaw,
            pitchCmd = lastPitch,
            rxFrames = rx.get(),
            txFrames = tx.get(),
            crcErrors = parser.crcErrors,
            writeFailures = link.writeFailures.get(),
        )
    }
}
