package com.lochan.omtracker.gimbal

import android.os.SystemClock
import com.lochan.omtracker.control.CommandHistory
import com.lochan.omtracker.core.AppLog
import com.lochan.omtracker.core.AppSettings
import com.lochan.omtracker.core.SettingsStore
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.ConcurrentHashMap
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
private const val ACK_NEEDED = 0x40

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
        /** The gimbal has switched its motors off (overload cut-out, or put to sleep): it ignores commands until a button on it is pressed. */
        val motorsOff: Boolean = false,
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

    // Replies to commands sent with "please acknowledge", by sequence number.
    private val waiters = ConcurrentHashMap<Int, CompletableDeferred<DumlFrame>>()
    // First sighting of each message type (incl. its flags byte), and how many replies of each we've logged.
    private val seenKinds = ConcurrentHashMap.newKeySet<Long>()
    private val replyCounts = ConcurrentHashMap<Long, Int>()

    // Movement summary for the log: one line per stretch of movement from one source.
    private var moveName: String? = null
    private var moveStartNs = 0L
    private var moveFrames = 0
    private var movePeakYaw = 0f
    private var movePeakPitch = 0f
    private var moveStartAtt: Attitude? = null

    init {
        link.onBytes = { onBytes(it) }
        exec.scheduleAtFixedRate({ tick() }, 100, 40, TimeUnit.MILLISECONDS)
    }

    fun addSource(s: SpeedSource) { if (!sources.contains(s)) sources.add(s) }
    fun removeSource(s: SpeedSource) { sources.remove(s) }

    /** Rotation [yawDeg, pitchDeg] we commanded since [fromNs] (System.nanoTime base). */
    fun rotationSince(fromNs: Long): FloatArray = history.integrate(fromNs, System.nanoTime())

    /** Rotation [yawDeg, pitchDeg] we commanded between two System.nanoTime moments. */
    fun rotationBetween(fromNs: Long, toNs: Long): FloatArray = history.integrate(fromNs, toNs)

    // ---- Camera heading model (camera-view terms), for the tracker's world angles: the rotation we commanded,
    // delayed a little (the gimbal starts moving a moment after the command), plus a slow correction toward
    // the gimbal's own attitude, which also sees the handle being turned.
    private val headLock = Any()
    private val headT = LongArray(HEAD_N)
    private val headY = FloatArray(HEAD_N)
    private val headP = FloatArray(HEAD_N)
    private var headI = 0
    private var headCount = 0
    private var headYaw = 0f
    private var headPitch = 0f
    private var lastTickNs = 0L
    @Volatile private var corrRateYaw = 0f
    @Volatile private var corrRatePitch = 0f
    @Volatile private var lastPushNs = 0L
    private var attOffYaw = Float.NaN
    private var attOffPitch = Float.NaN
    private var corrLogs = 0

    /** Where the camera pointed [yaw, pitch] (degrees from where we started) at a System.nanoTime. */
    fun headingAt(tNs: Long): FloatArray = synchronized(headLock) {
        if (headCount == 0) return floatArrayOf(0f, 0f)
        val t = tNs - HEAD_LAG_NS
        var i = (headI - 1 + HEAD_N) % HEAD_N
        if (t >= headT[i]) return floatArrayOf(headY[i], headP[i])
        for (k in 1 until headCount) {
            val prev = (i - 1 + HEAD_N) % HEAD_N
            if (headT[prev] <= t) {
                val f = (t - headT[prev]).toFloat() / (headT[i] - headT[prev]).coerceAtLeast(1L)
                return floatArrayOf(headY[prev] + f * (headY[i] - headY[prev]), headP[prev] + f * (headP[i] - headP[prev]))
            }
            i = prev
        }
        floatArrayOf(headY[i], headP[i])
    }

    private fun advanceHeading(now: Long, yaw: Float, pitch: Float) {
        val dt = if (lastTickNs == 0L) 0f else ((now - lastTickNs) / 1e9f).coerceIn(0f, 0.2f)
        lastTickNs = now
        val corr = now - lastPushNs < 1_500_000_000L
        synchronized(headLock) {
            headYaw += (yaw + if (corr) corrRateYaw else 0f) * dt
            headPitch += (pitch + if (corr) corrRatePitch else 0f) * dt
            headT[headI] = now
            headY[headI] = headYaw
            headP[headI] = headPitch
            headI = (headI + 1) % HEAD_N
            if (headCount < HEAD_N) headCount++
        }
    }

    /** Nudges the heading model toward the gimbal's measured attitude, spread over the next second. */
    private fun correctHeading(a: Attitude) {
        if (!a.fromQuat) return
        val (ps, ts) = viewSigns()
        val atNs = a.atMs * 1_000_000L // uptimeMillis and System.nanoTime share the same clock
        val model = headingAt(atNs + HEAD_LAG_NS)
        val my = a.yaw * ps
        val mp = a.pitch * ts
        if (attOffYaw.isNaN() || attOffPitch.isNaN()) {
            attOffYaw = my - model[0]
            attOffPitch = mp - model[1]
        }
        val ey = StatusPush.angleDiff(my - attOffYaw, model[0])
        val ep = (mp - attOffPitch) - model[1]
        if (abs(ey) > 45f || abs(ep) > 45f) {
            // A big jump (gimbal flipped or recentred by its own buttons): start the comparison afresh
            // rather than sliding the whole picture of the world for seconds.
            AppLog.d("Gimbal", "Heading model off by %+.0f° / %+.0f°: re-anchored to the gimbal's attitude".format(ey, ep))
            attOffYaw = my - model[0]
            attOffPitch = mp - model[1]
            corrRateYaw = 0f
            corrRatePitch = 0f
        } else {
            corrRateYaw = (0.5f * ey).coerceIn(-15f, 15f)
            corrRatePitch = (0.5f * ep).coerceIn(-15f, 15f)
        }
        if (++corrLogs % 15 == 0) AppLog.d("Gimbal", "Heading model vs gimbal: %+.1f° yaw, %+.1f° pitch".format(ey, ep))
        lastPushNs = System.nanoTime()
    }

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
                val sent = ready && (!isZero || !lastWasZero)
                if (sent) sendSpeed(yaw, pitch, cfg)
                trackMove(best?.name, yaw, pitch, sent, now)
                history.add(now, if (ready) yaw else 0f, if (ready) pitch else 0f)
                advanceHeading(now, if (ready) yaw else 0f, if (ready) pitch else 0f)
                lastWasZero = isZero
                activeName = best?.name
                lastYaw = yaw
                lastPitch = pitch
            } else {
                if (ready && !lastWasZero) sendSpeed(0f, 0f, cfg)
                trackMove(null, 0f, 0f, false, now)
                history.add(now, 0f, 0f)
                advanceHeading(now, 0f, 0f)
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

    private fun trackMove(name: String?, yaw: Float, pitch: Float, sent: Boolean, now: Long) {
        if (name != moveName) {
            moveName?.let { n ->
                val ms = (now - moveStartNs) / 1_000_000
                val a0 = moveStartAtt
                val a1 = attitude
                val turned = if (a0 != null && a1 != null && a1.atMs != a0.atMs)
                    ", gimbal yaw change so far %+.1f° pitch %+.1f°".format(StatusPush.angleDiff(a1.yaw, a0.yaw), a1.pitch - a0.pitch) else ""
                AppLog.d("Gimbal", "Moved by %s for %d ms: %d frames, peak %.1f / %.1f °/s%s".format(n, ms, moveFrames, movePeakYaw, movePeakPitch, turned))
            }
            moveName = name
            moveStartNs = now
            moveFrames = 0
            movePeakYaw = 0f
            movePeakPitch = 0f
            moveStartAtt = attitude
        }
        if (name != null) {
            if (sent) moveFrames++
            if (abs(yaw) > abs(movePeakYaw)) movePeakYaw = yaw
            if (abs(pitch) > abs(movePeakPitch)) movePeakPitch = pitch
        }
    }

    /** True while the selfie camera is in use. Every source speaks in camera-view terms; see GimbalCmd.viewSigns. */
    @Volatile var frontCamera = false
        set(v) {
            if (v != field) {
                AppLog.i("Gimbal", if (v) "Selfie camera: tilt flipped (it faces the other way)" else "Back camera: normal tilt")
                attOffYaw = Float.NaN
                attOffPitch = Float.NaN
            }
            field = v
        }

    /** (pan, tilt) multipliers from camera-view speeds to gimbal speeds right now. */
    fun viewSigns(cfg: AppSettings = settings.value) = GimbalCmd.viewSigns(cfg.invertPan, cfg.invertTilt, frontCamera)

    private fun sendSpeed(yaw: Float, pitch: Float, cfg: AppSettings) {
        val (ps, ts) = viewSigns(cfg)
        send(GimbalCmd.SET, GimbalCmd.SPEED, GimbalCmd.speed(yaw * ps, 0f, pitch * ts, 0.2f), checked = false)
    }

    /** Sends a command. Returns null on success, or a reason it wasn't sent. */
    fun send(cmdSet: Int, cmdId: Int, payload: ByteArray, flags: Int = 0, checked: Boolean = true): String? {
        if (checked) {
            val c = GimbalCmd.check(cmdSet, cmdId, payload)
            if (!c.ok) return c.reason
        }
        if (!link.isReady) return "Gimbal not connected"
        val frame = Duml.build(cmdSet, cmdId, payload, seq = nextSeq(), flags = flags)
        if (checked) AppLog.d("Gimbal", "TX %02X/%02X flags %02X [%s]".format(cmdSet, cmdId, flags, payload.toHex()))
        return if (link.write(frame)) { tx.incrementAndGet(); null } else "Write failed"
    }

    private fun nextSeq(): Int = synchronized(this) {
        val s = seq
        seq = (seq + 1) and 0xFFFF
        if (seq == 0) seq = 1
        s
    }

    data class Reply(val error: String?, val frame: DumlFrame?)

    /**
     * Sends a (safe-listed) command with the "please acknowledge" flag and waits for the gimbal's reply.
     * A reply proves the gimbal reads what we write; its first payload byte is usually a result code (0 = OK).
     */
    suspend fun request(cmdSet: Int, cmdId: Int, payload: ByteArray, timeoutMs: Long = 1500): Reply {
        val c = GimbalCmd.check(cmdSet, cmdId, payload)
        if (!c.ok) return Reply(c.reason, null)
        if (!link.isReady) return Reply("Gimbal not connected", null)
        val s = nextSeq()
        val wait = CompletableDeferred<DumlFrame>()
        waiters[s] = wait
        AppLog.d("Gimbal", "TX %02X/%02X seq %d asking for a reply [%s]".format(cmdSet, cmdId, s, payload.toHex()))
        if (!link.write(Duml.build(cmdSet, cmdId, payload, seq = s, flags = ACK_NEEDED))) {
            waiters.remove(s)
            return Reply("Write failed", null)
        }
        tx.incrementAndGet()
        val got = withTimeoutOrNull(timeoutMs) { wait.await() }
        waiters.remove(s)
        return Reply(if (got == null) "No reply within $timeoutMs ms" else null, got)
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

    private val rawLast = HashMap<Long, String>()

    // OM 7, seen on one unit (3 Dec 2026): bit 0x80 of the status mode byte is set while the motors hold the phone
    // (86) and clear while they are off and the phone hangs limp (06). It cut out by itself about 35 s after a
    // motor started straining (phone out of balance, a cable pulling). Two statuses in a row, so one odd byte doesn't warn.
    @Volatile private var motorsOff = false
    private var motorsOffSeen = 0

    private fun onBytes(bytes: ByteArray) {
        val list = synchronized(parser) { parser.feed(bytes) }
        for (f in list) {
            rx.incrementAndGet()
            noteKind(f)
            if ((f.flags and 0x80) != 0) {
                waiters.remove(f.seq)?.complete(f)
                logReply(f)
            }
            // Debug (logcat only): every message whose content changed, except the 1 Hz status (logged as OMT/Stat).
            if (!(f.cmdSet == GimbalCmd.SET && f.cmdId == GimbalCmd.PUSH)) {
                val hex = f.payload.take(48).toByteArray().toHex()
                if (rawLast.put(kindKey(f), hex) != hex) android.util.Log.d("OMT/Raw", "%02X→%02X %02X/%02X flags %02X seq %d [%s]".format(f.sender, f.receiver, f.cmdSet, f.cmdId, f.flags, f.seq, hex))
            }
            monitor.onFrame(f)
            buttons.onFrame(f)
            frames.tryEmit(f)
            if (f.cmdSet == GimbalCmd.SET && f.cmdId == GimbalCmd.PUSH && f.sender == Duml.GIMBAL && f.payload.size >= 6) parseAttitude(f.payload)
        }
    }

    private fun kindKey(f: DumlFrame) = f.key or (f.flags.toLong() shl 32)

    /** Logs the first frame of every message type, with its flags (request / reply / push) and payload. */
    private fun noteKind(f: DumlFrame) {
        if (!seenKinds.add(kindKey(f))) return
        AppLog.d(
            "Gimbal",
            "New message %02X→%02X %02X/%02X flags %02X seq %d, %d bytes [%s]".format(
                f.sender, f.receiver, f.cmdSet, f.cmdId, f.flags, f.seq, f.payload.size, f.payload.take(64).toByteArray().toHex(),
            ),
        )
    }

    /** Replies from the gimbal: the first few of each kind in full, then every 100th. */
    private fun logReply(f: DumlFrame) {
        val n = replyCounts.merge(kindKey(f), 1, Int::plus) ?: 1
        if (n <= 5 || n % 100 == 0) {
            AppLog.i("Gimbal", "Reply %02X/%02X seq %d flags %02X (#%d) [%s]".format(f.cmdSet, f.cmdId, f.seq, f.flags, n, f.payload.take(64).toByteArray().toHex()))
        }
    }

    private fun parseAttitude(p: ByteArray) {
        val now = SystemClock.uptimeMillis()
        val a = StatusPush.parse(p, now) ?: return
        val prev = attitude
        if (prev == null) AppLog.i("Gimbal", "First status: ${a.describe()}, flags %02X".format(a.limitFlags ?: 0))
        val wasFlag = ((prev?.limitFlags ?: 0) and 0x80) != 0
        val isFlag = ((a.limitFlags ?: 0) and 0x80) != 0
        if (prev != null && wasFlag != isFlag) AppLog.w("Gimbal", "Status flag 0x80 turned ${if (isFlag) "ON (gimbal asleep/folded?)" else "off"}")
        if (prev != null && prev.modeByte != a.modeByte) AppLog.d("Gimbal", "Status mode byte %02X → %02X".format(prev.modeByte ?: 0, a.modeByte ?: 0))
        if (a.fromQuat && a.modeByte != null) {
            motorsOffSeen = if ((a.modeByte and 0x80) == 0) motorsOffSeen + 1 else 0
            val off = motorsOffSeen >= 2
            if (off != motorsOff) {
                motorsOff = off
                if (off) AppLog.w("Gimbal", "Motors are off (mode byte %02X): the gimbal ignores commands until its switch button is pressed".format(a.modeByte))
                else AppLog.i("Gimbal", "Motors are back on")
            }
        }
        attitude = a
        // Debug (logcat only, not the in-app log): every status push in full, to study what the gimbal does by itself.
        android.util.Log.d("OMT/Stat", "cmd %+.1f/%+.1f yaw %.1f pitch %.1f roll %.1f mode %02X flags %02X b8 %s b20 %s raw %s".format(
            lastYaw, lastPitch, a.yaw, a.pitch, a.roll, a.modeByte ?: 0, a.limitFlags ?: 0, a.panMotor, a.tiltMotor, p.take(24).toByteArray().toHex()))
        correctHeading(a)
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
            motorsOff = motorsOff && link.isReady,
        )
    }

    companion object {
        private const val HEAD_N = 512
        /** The camera's actual heading lags the commanded one by about this much. */
        const val HEAD_LAG_NS = 100_000_000L
    }
}
