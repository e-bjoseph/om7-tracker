package com.lochan.omtracker.core

import android.content.Context
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import org.json.JSONObject

enum class VideoPreset(val label: String, val uhd: Boolean, val fps: Int) {
    UHD30("4K 30", true, 30),
    FHD30("1080p 30", false, 30),
    FHD60("1080p 60", false, 60),
}

/**
 * Motion styles: gain (deg/s per deg of error), damping, top speed (deg/s), acceleration (deg/s²), jerk
 * (deg/s³, how quickly acceleration builds: soft starts and stops), how much of the subject's own speed is
 * added straight away (feedforward), and a deadzone multiplier.
 */
enum class TrackSpeed(
    val label: String, val kp: Float, val kd: Float, val maxDps: Float, val accel: Float, val jerk: Float, val ff: Float, val deadzoneScale: Float,
) {
    CINEMATIC("Cinematic", 1.5f, 0.06f, 30f, 60f, 240f, 0.6f, 1.6f),
    NORMAL("Normal", 2.4f, 0.10f, 60f, 150f, 900f, 0.7f, 1.0f),
    SPORT("Sport", 3.4f, 0.15f, 90f, 320f, 2500f, 0.8f, 0.8f),
}

enum class SubjectType(val label: String) {
    PERSON("Person"),
    FACE("Face"),
    PET("Pet"),
    OBJECT("Tapped object"),
}

data class AppSettings(
    // Video
    val video: VideoPreset = VideoPreset.UHD30,
    val highBitrate: Boolean = false,
    val audio: Boolean = true,
    val countdownS: Int = 0,
    val colorEffect: Int = 0,
    // Display
    val grid: Boolean = true,
    val histogram: Boolean = false,
    val showDetections: Boolean = true,
    val showTrackerView: Boolean = false,
    // Tracking
    val trackSpeed: TrackSpeed = TrackSpeed.NORMAL,
    val subject: SubjectType = SubjectType.PERSON,
    val deadzoneDeg: Float = 2.5f,
    val trackTilt: Boolean = true,
    val stickFraming: Boolean = true,
    val nightPhoto: Boolean = false,
    val yolo: Boolean = true,
    val hevc: Boolean = true,
    val liveView: Boolean = false,
    val liveViewHd: Boolean = false,
    val webcam: Boolean = false,
    val webcamHd: Boolean = true,
    val framingX: Float = 0.5f,
    val framingY: Float = 0.42f,
    /** Where the eyes sit when a face is followed (selfies): about a third of the way down. */
    val faceFramingY: Float = 0.38f,
    val latencyFactor: Float = 0.8f,
    val gestures: Boolean = false,
    val gestureRecord: Boolean = true,
    // Gimbal
    val invertPan: Boolean = false,
    val invertTilt: Boolean = false,
    val maxSpeedDps: Float = 120f,
    val joystickSpeedDps: Float = 40f,
    val volumeKeyShutter: Boolean = true,
    val lastDevice: String? = null,
    val panMotorSign: Int = 0,
    /** True once the automatic direction check (or the Lab test) has set invertPan/invertTilt. */
    val directionChecked: Boolean = false,
    /** Experimental: also subscribe to FFF3. Off by default — working OM 7P projects only use FFF4. */
    val listenFff3: Boolean = false,
    val tiltMotorSign: Int = 0,
    val analysisRotationOffset: Int = 0,
    // Lapse & pano
    val lapseIntervalS: Float = 1f,
    val hyperlapseFactor: Int = 10,
    val motionAngleDeg: Float = 90f,
    val motionDurationMin: Float = 2f,
    val motionDirection: Int = 1,
    val panoAngleDeg: Float = 180f,
    val panoShots: Int = 7,
    // Teleprompter
    val teleprompter: Boolean = false,
    val teleprompterText: String = "Type or paste your script in Settings → Teleprompter.",
    val teleprompterSpeed: Float = 1f,
)

class SettingsStore(context: Context) {
    private val prefs = context.getSharedPreferences("settings", Context.MODE_PRIVATE)
    private val _flow = MutableStateFlow(load())
    val flow: StateFlow<AppSettings> = _flow
    val value: AppSettings get() = _flow.value

    @Synchronized
    fun update(block: (AppSettings) -> AppSettings) {
        val next = block(_flow.value)
        if (next == _flow.value) return
        _flow.value = next
        prefs.edit().putString("json", toJson(next).toString()).apply()
    }

    private fun load(): AppSettings = try {
        prefs.getString("json", null)?.let { fromJson(JSONObject(it)) } ?: AppSettings()
    } catch (e: Exception) {
        AppLog.w("Settings", "Could not read settings, using defaults", e)
        AppSettings()
    }

    private fun toJson(s: AppSettings) = JSONObject().apply {
        put("video", s.video.name); put("highBitrate", s.highBitrate); put("audio", s.audio)
        put("countdownS", s.countdownS); put("colorEffect", s.colorEffect)
        put("grid", s.grid); put("histogram", s.histogram); put("showDetections", s.showDetections)
        put("showTrackerView", s.showTrackerView)
        put("trackSpeed", s.trackSpeed.name); put("subject", s.subject.name); put("deadzoneDeg", s.deadzoneDeg.toDouble())
        put("trackTilt", s.trackTilt); put("stickFraming", s.stickFraming); put("nightPhoto", s.nightPhoto); put("yolo", s.yolo); put("hevc", s.hevc); put("liveView", s.liveView); put("liveViewHd", s.liveViewHd); put("webcam", s.webcam); put("webcamHd", s.webcamHd); put("framingX", s.framingX.toDouble()); put("framingY", s.framingY.toDouble())
        put("faceFramingY", s.faceFramingY.toDouble())
        put("latencyFactor", s.latencyFactor.toDouble())
        put("gestures", s.gestures); put("gestureRecord", s.gestureRecord)
        put("invertPan", s.invertPan); put("invertTilt", s.invertTilt); put("maxSpeedDps", s.maxSpeedDps.toDouble())
        put("joystickSpeedDps", s.joystickSpeedDps.toDouble()); put("volumeKeyShutter", s.volumeKeyShutter)
        put("lastDevice", s.lastDevice ?: JSONObject.NULL); put("panMotorSign", s.panMotorSign)
        put("directionChecked", s.directionChecked)
        put("listenFff3", s.listenFff3)
        put("tiltMotorSign", s.tiltMotorSign); put("analysisRotationOffset", s.analysisRotationOffset)
        put("lapseIntervalS", s.lapseIntervalS.toDouble()); put("hyperlapseFactor", s.hyperlapseFactor)
        put("motionAngleDeg", s.motionAngleDeg.toDouble()); put("motionDurationMin", s.motionDurationMin.toDouble())
        put("motionDirection", s.motionDirection); put("panoAngleDeg", s.panoAngleDeg.toDouble()); put("panoShots", s.panoShots)
        put("teleprompter", s.teleprompter); put("teleprompterText", s.teleprompterText)
        put("teleprompterSpeed", s.teleprompterSpeed.toDouble())
    }

    private fun fromJson(j: JSONObject): AppSettings {
        val d = AppSettings()
        fun f(key: String, def: Float) = j.optDouble(key, def.toDouble()).toFloat()
        return AppSettings(
            video = enumOr(j.optString("video"), d.video),
            highBitrate = j.optBoolean("highBitrate", d.highBitrate),
            audio = j.optBoolean("audio", d.audio),
            countdownS = j.optInt("countdownS", d.countdownS),
            colorEffect = j.optInt("colorEffect", d.colorEffect),
            grid = j.optBoolean("grid", d.grid),
            histogram = j.optBoolean("histogram", d.histogram),
            showDetections = j.optBoolean("showDetections", d.showDetections),
            showTrackerView = j.optBoolean("showTrackerView", d.showTrackerView),
            trackSpeed = when (j.optString("trackSpeed")) {
                "SLOW" -> TrackSpeed.CINEMATIC
                "FAST" -> TrackSpeed.SPORT
                else -> enumOr(j.optString("trackSpeed"), d.trackSpeed)
            },
            subject = enumOr(j.optString("subject"), d.subject),
            deadzoneDeg = f("deadzoneDeg", d.deadzoneDeg),
            trackTilt = j.optBoolean("trackTilt", d.trackTilt),
            stickFraming = j.optBoolean("stickFraming", d.stickFraming),
            nightPhoto = j.optBoolean("nightPhoto", d.nightPhoto),
            yolo = j.optBoolean("yolo", d.yolo),
            hevc = j.optBoolean("hevc", d.hevc),
            liveView = j.optBoolean("liveView", d.liveView),
            liveViewHd = j.optBoolean("liveViewHd", d.liveViewHd),
            webcam = j.optBoolean("webcam", d.webcam),
            webcamHd = j.optBoolean("webcamHd", d.webcamHd),
            framingX = f("framingX", d.framingX),
            framingY = f("framingY", d.framingY),
            faceFramingY = f("faceFramingY", d.faceFramingY),
            latencyFactor = f("latencyFactor", d.latencyFactor),
            gestures = j.optBoolean("gestures", d.gestures),
            gestureRecord = j.optBoolean("gestureRecord", d.gestureRecord),
            invertPan = j.optBoolean("invertPan", d.invertPan),
            invertTilt = j.optBoolean("invertTilt", d.invertTilt),
            maxSpeedDps = f("maxSpeedDps", d.maxSpeedDps),
            joystickSpeedDps = f("joystickSpeedDps", d.joystickSpeedDps),
            volumeKeyShutter = j.optBoolean("volumeKeyShutter", d.volumeKeyShutter),
            lastDevice = if (j.has("lastDevice") && !j.isNull("lastDevice")) j.getString("lastDevice") else null,
            panMotorSign = j.optInt("panMotorSign", d.panMotorSign),
            directionChecked = j.optBoolean("directionChecked", d.directionChecked),
            listenFff3 = j.optBoolean("listenFff3", d.listenFff3),
            tiltMotorSign = j.optInt("tiltMotorSign", d.tiltMotorSign),
            analysisRotationOffset = j.optInt("analysisRotationOffset", d.analysisRotationOffset),
            lapseIntervalS = f("lapseIntervalS", d.lapseIntervalS),
            hyperlapseFactor = j.optInt("hyperlapseFactor", d.hyperlapseFactor),
            motionAngleDeg = f("motionAngleDeg", d.motionAngleDeg),
            motionDurationMin = f("motionDurationMin", d.motionDurationMin),
            motionDirection = j.optInt("motionDirection", d.motionDirection),
            panoAngleDeg = f("panoAngleDeg", d.panoAngleDeg),
            panoShots = j.optInt("panoShots", d.panoShots),
            teleprompter = j.optBoolean("teleprompter", d.teleprompter),
            teleprompterText = j.optString("teleprompterText", d.teleprompterText),
            teleprompterSpeed = f("teleprompterSpeed", d.teleprompterSpeed),
        )
    }

    private inline fun <reified T : Enum<T>> enumOr(name: String?, def: T): T =
        if (name.isNullOrEmpty()) def else runCatching { enumValueOf<T>(name) }.getOrDefault(def)
}
