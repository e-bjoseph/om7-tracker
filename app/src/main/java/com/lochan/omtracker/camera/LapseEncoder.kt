package com.lochan.omtracker.camera

import android.content.ContentValues
import android.content.Context
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaCodecList
import android.media.MediaFormat
import android.media.MediaMuxer
import android.net.Uri
import android.os.Handler
import android.os.HandlerThread
import android.os.ParcelFileDescriptor
import android.provider.MediaStore
import android.view.Surface
import com.lochan.omtracker.core.AppLog
import java.io.IOException
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Video-only encoder for timelapse / hyperlapse / motionlapse. Frames arrive from [FrameProcessor]
 * with synthetic 30 fps timestamps, so N captured frames play back in N/30 seconds.
 */
class LapseEncoder(context: Context, val width: Int, val height: Int, bitRate: Int) {
    private val resolver = context.contentResolver
    private val thread = HandlerThread("lapse-encoder").apply { start() }
    private val handler = Handler(thread.looper)
    private var track = -1
    private var muxerStarted = false
    private var samples = 0
    private var finished = false
    private var onDone: ((Uri?) -> Unit)? = null

    private val callback = object : MediaCodec.Callback() {
        override fun onInputBufferAvailable(codec: MediaCodec, index: Int) {}

        override fun onOutputFormatChanged(codec: MediaCodec, format: MediaFormat) {
            if (muxerStarted) return
            track = muxer.addTrack(format)
            muxer.start()
            muxerStarted = true
        }

        override fun onOutputBufferAvailable(codec: MediaCodec, index: Int, info: MediaCodec.BufferInfo) {
            try {
                val buf = codec.getOutputBuffer(index)
                val isConfig = (info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0
                if (buf != null && info.size > 0 && !isConfig && muxerStarted) {
                    buf.position(info.offset)
                    buf.limit(info.offset + info.size)
                    muxer.writeSampleData(track, buf, info)
                    samples++
                }
                codec.releaseOutputBuffer(index, false)
            } catch (t: Throwable) {
                AppLog.e("Lapse", "Writing a frame failed", t)
            }
            if ((info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) finish()
        }

        override fun onError(codec: MediaCodec, e: MediaCodec.CodecException) {
            AppLog.e("Lapse", "Encoder error", e)
            finish()
        }
    }

    val mime: String = if (supports(MediaFormat.MIMETYPE_VIDEO_HEVC, width, height)) MediaFormat.MIMETYPE_VIDEO_HEVC else MediaFormat.MIMETYPE_VIDEO_AVC
    val uri: Uri
    private val pfd: ParcelFileDescriptor
    private val muxer: MediaMuxer
    private val codec: MediaCodec
    val inputSurface: Surface

    init {
        val values = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, "OMT_LAPSE_" + SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date()) + ".mp4")
            put(MediaStore.MediaColumns.MIME_TYPE, "video/mp4")
            put(MediaStore.MediaColumns.RELATIVE_PATH, "Movies/OMTracker")
            put(MediaStore.MediaColumns.IS_PENDING, 1)
        }
        uri = resolver.insert(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, values) ?: throw IOException("Could not create the video file")
        pfd = resolver.openFileDescriptor(uri, "rw") ?: throw IOException("Could not open the video file")
        muxer = MediaMuxer(pfd.fileDescriptor, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
        val format = MediaFormat.createVideoFormat(mime, width, height).apply {
            setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
            setInteger(MediaFormat.KEY_BIT_RATE, bitRate)
            setInteger(MediaFormat.KEY_FRAME_RATE, 30)
            setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1)
        }
        codec = MediaCodec.createEncoderByType(mime)
        codec.setCallback(callback, handler)
        codec.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
        inputSurface = codec.createInputSurface()
        codec.start()
        AppLog.i("Lapse", "Encoder $mime ${width}x$height @ ${bitRate / 1_000_000} Mbps")
    }

    /** Ends the stream; [done] gets the saved video's Uri, or null if nothing was recorded. */
    fun stop(done: (Uri?) -> Unit) {
        handler.post {
            onDone = done
            try { codec.signalEndOfInputStream() } catch (t: Throwable) { AppLog.w("Lapse", "End of stream failed", t); finish() }
            handler.postDelayed({ if (!finished) { AppLog.w("Lapse", "Encoder did not finish in time"); finish() } }, 3000)
        }
    }

    private fun finish() {
        if (finished) return
        finished = true
        try { codec.stop() } catch (_: Throwable) {}
        try { codec.release() } catch (_: Throwable) {}
        var ok = false
        try {
            if (muxerStarted && samples > 0) { muxer.stop(); ok = true }
        } catch (t: Throwable) {
            AppLog.e("Lapse", "Finishing the file failed", t)
        }
        try { muxer.release() } catch (_: Throwable) {}
        try { pfd.close() } catch (_: Throwable) {}
        try { inputSurface.release() } catch (_: Throwable) {}
        try {
            if (ok) resolver.update(uri, ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) }, null, null)
            else resolver.delete(uri, null, null)
        } catch (t: Throwable) {
            AppLog.w("Lapse", "MediaStore update failed", t)
        }
        AppLog.i("Lapse", "Finished: $samples frames, saved=$ok")
        val cb = onDone
        onDone = null
        thread.quitSafely()
        cb?.invoke(if (ok) uri else null)
    }

    companion object {
        fun supports(mime: String, w: Int, h: Int): Boolean = try {
            MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos.any { info ->
                info.isEncoder && info.supportedTypes.any { it.equals(mime, ignoreCase = true) } &&
                    info.getCapabilitiesForType(mime).videoCapabilities?.isSizeSupported(w, h) == true
            }
        } catch (t: Throwable) {
            false
        }

        /** Picks an encodable size with the same orientation, stepping down from the requested one. */
        fun encodableSize(w: Int, h: Int): Pair<Int, Int> {
            val landscape = w >= h
            val candidates = listOf(w to h, (if (landscape) 3840 to 2160 else 2160 to 3840), (if (landscape) 1920 to 1080 else 1080 to 1920), (if (landscape) 1280 to 720 else 720 to 1280))
            for ((cw, ch) in candidates) {
                if (cw > w || ch > h) continue
                if (supports(MediaFormat.MIMETYPE_VIDEO_HEVC, cw, ch) || supports(MediaFormat.MIMETYPE_VIDEO_AVC, cw, ch)) return cw to ch
            }
            return if (landscape) 1280 to 720 else 720 to 1280
        }
    }
}
