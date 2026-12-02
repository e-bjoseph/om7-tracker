package com.lochan.omtracker.stream

import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.os.Bundle
import android.view.Surface
import com.lochan.omtracker.camera.FrameProcessor
import com.lochan.omtracker.core.AppLog
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

/**
 * Webcam output: the camera picture as a plain H.264 stream (Annex B, no container) on TCP port 8081, for a
 * computer to turn into a webcam. Over USB: `adb forward tcp:8081 tcp:8081`, then read tcp://127.0.0.1:8081
 * (e.g. `ffplay -f h264 tcp://127.0.0.1:8081`); over Wi-Fi: tcp://phone-ip:8081.
 *
 * Unlike the browser live view this is a fixed landscape picture at full bitrate: the size never changes, so a
 * virtual camera on the computer can stay open. A phone held upright gets black bars left and right.
 * The picture is its own stream drawn by [FrameProcessor], and only while a computer is connected.
 */
class WebcamStream(private val processor: FrameProcessor) {
    data class State(val running: Boolean = false, val size: String = "", val clients: Int = 0, val error: String? = null)

    private val _state = MutableStateFlow(State())
    val state: StateFlow<State> = _state

    private class Client(val socket: Socket) {
        val queue = ArrayBlockingQueue<ByteArray>(QUEUE)
        @Volatile var started = false // nothing is sent before a keyframe: a decoder can't start mid-picture
        @Volatile var dead = false
    }

    private var server: ServerSocket? = null
    private var codec: MediaCodec? = null
    private var surface: Surface? = null
    private val clients = CopyOnWriteArrayList<Client>()
    @Volatile private var running = false
    @Volatile private var header: ByteArray? = null // SPS + PPS, sent to each computer first

    @Synchronized
    fun start(width: Int = 1920, height: Int = 1080, kbps: Int = 12_000) {
        if (running) return
        try {
            val format = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, width, height).apply {
                setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
                setInteger(MediaFormat.KEY_BIT_RATE, kbps * 1000)
                setInteger(MediaFormat.KEY_FRAME_RATE, 30)
                setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1)
                setInteger(MediaFormat.KEY_MAX_B_FRAMES, 0) // no reordering: every frame can be shown as it arrives
                setInteger(MediaFormat.KEY_PREPEND_HEADER_TO_SYNC_FRAMES, 1)
                setInteger(MediaFormat.KEY_PRIORITY, 0)
            }
            val c = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)
            codec = c
            c.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            val sf = c.createInputSurface()
            surface = sf
            c.start()
            running = true
            processor.setWebcamOutput(sf, width, height)

            val ss = ServerSocket(PORT)
            server = ss
            thread(name = "webcam-encoder", isDaemon = true) { drain(c) }
            thread(name = "webcam-accept", isDaemon = true) { accept(ss) }
            _state.value = State(true, "${width}x$height")
            AppLog.i(TAG, "Webcam output on port $PORT (${width}x$height, $kbps kbps)")
        } catch (t: Throwable) {
            AppLog.e(TAG, "Webcam output didn't start", t)
            stop()
            _state.value = State(error = "Webcam output didn't start: ${t.message}")
        }
    }

    /** Safe from any thread. */
    @Synchronized
    fun stop() {
        val was = running
        running = false
        try { server?.close() } catch (_: Throwable) {}
        server = null
        processor.webcamActive = false
        // The camera stops drawing into the encoder's surface (waits for the GL thread) before the encoder goes.
        processor.setWebcamOutput(null, 0, 0)
        clients.forEach { drop(it) }
        try { codec?.stop() } catch (_: Throwable) {}
        try { codec?.release() } catch (_: Throwable) {}
        try { surface?.release() } catch (_: Throwable) {}
        codec = null; surface = null; header = null
        if (was) AppLog.i(TAG, "Webcam output stopped")
        _state.value = State()
    }

    private fun accept(ss: ServerSocket) {
        while (!ss.isClosed) {
            val s = try { ss.accept() } catch (t: Throwable) { break }
            if (clients.size >= MAX_CLIENTS) { try { s.close() } catch (_: Throwable) {}; continue }
            try { s.tcpNoDelay = true; s.sendBufferSize = 256 * 1024 } catch (_: Throwable) {}
            val cl = Client(s)
            clients += cl
            thread(name = "webcam-send", isDaemon = true) { send(cl) }
            // A computer that hangs up sends nothing but an end-of-stream: notice it without waiting for a write to fail.
            thread(name = "webcam-watch", isDaemon = true) {
                try { val inp = s.getInputStream(); while (inp.read() >= 0) { /* nothing is expected */ } } catch (_: Throwable) {}
                drop(cl)
            }
            AppLog.i(TAG, "Computer connected (${s.inetAddress.hostAddress})")
            count()
            keyframe()
        }
    }

    private fun send(cl: Client) {
        try {
            val out = cl.socket.getOutputStream()
            while (running && !cl.dead) {
                val b = cl.queue.poll(500, TimeUnit.MILLISECONDS) ?: continue
                out.write(b)
                if (cl.queue.isEmpty()) out.flush()
            }
        } catch (_: Throwable) {
        } finally { drop(cl) }
    }

    private fun drop(cl: Client) {
        if (cl.dead) return
        cl.dead = true
        try { cl.socket.close() } catch (_: Throwable) {}
        if (clients.remove(cl)) { AppLog.i(TAG, "Computer disconnected"); count() }
    }

    private fun count() {
        val n = clients.size
        processor.webcamActive = n > 0 && running
        _state.value = _state.value.copy(clients = n)
    }

    private fun keyframe() {
        try { codec?.setParameters(Bundle().apply { putInt(MediaCodec.PARAMETER_KEY_REQUEST_SYNC_FRAME, 0) }) } catch (_: Throwable) {}
    }

    private fun drain(c: MediaCodec) {
        val info = MediaCodec.BufferInfo()
        while (running) {
            val i = try { c.dequeueOutputBuffer(info, 100_000) } catch (t: IllegalStateException) { break }
            if (i < 0) continue
            try {
                val buf = c.getOutputBuffer(i)
                if (buf != null && info.size > 0) {
                    val bytes = ByteArray(info.size)
                    buf.position(info.offset)
                    buf.get(bytes)
                    if (info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG != 0) header = bytes
                    else deliver(bytes, info.flags and MediaCodec.BUFFER_FLAG_KEY_FRAME != 0)
                }
            } catch (t: Throwable) {
                AppLog.w(TAG, "Webcam frame lost: ${t.message}")
            } finally {
                try { c.releaseOutputBuffer(i, false) } catch (_: Throwable) {}
            }
        }
    }

    private fun deliver(frame: ByteArray, key: Boolean) {
        for (cl in clients) {
            if (!cl.started) {
                if (!key) continue
                cl.started = true
                header?.let { cl.queue.offer(it) }
            }
            // A computer that can't keep up (3 s behind) is cut off rather than shown an ever older picture.
            if (!cl.queue.offer(frame)) { AppLog.w(TAG, "Computer too slow, disconnecting it"); drop(cl) }
        }
    }

    companion object {
        private const val TAG = "Webcam"
        const val PORT = 8081
        private const val MAX_CLIENTS = 2
        private const val QUEUE = 90
    }
}
