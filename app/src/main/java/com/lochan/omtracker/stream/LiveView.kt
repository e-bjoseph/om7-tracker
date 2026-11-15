package com.lochan.omtracker.stream

import android.content.Context
import android.view.Surface
import com.lochan.omtracker.camera.FrameProcessor
import com.lochan.omtracker.core.AppLog
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import org.webrtc.DefaultVideoDecoderFactory
import org.webrtc.DefaultVideoEncoderFactory
import org.webrtc.EglBase
import org.webrtc.IceCandidate
import org.webrtc.MediaConstraints
import org.webrtc.MediaStreamTrack
import org.webrtc.PeerConnection
import org.webrtc.PeerConnectionFactory
import org.webrtc.RtpTransceiver
import org.webrtc.SdpObserver
import org.webrtc.SessionDescription
import org.webrtc.SurfaceTextureHelper
import org.webrtc.VideoSource
import org.webrtc.VideoTrack
import java.io.BufferedReader
import java.io.InputStreamReader
import java.io.OutputStream
import java.net.Inet4Address
import java.net.NetworkInterface
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

/**
 * Wi-Fi live view: the phone serves a small web page on port 8080; any browser on the same Wi-Fi or hotspot
 * opens it and gets the camera picture over WebRTC (hardware H.264, about 0.1–0.2 s behind), plus buttons
 * that send commands back. The picture is a separate 720p stream drawn by [FrameProcessor], so the 4K
 * recording is untouched.
 */
class LiveView(private val context: Context, private val processor: FrameProcessor, private val onCommand: (String) -> Unit) {
    data class State(val running: Boolean = false, val url: String? = null, val viewers: Int = 0, val error: String? = null)

    private val _state = MutableStateFlow(State())
    val state: StateFlow<State> = _state

    /** Text the page shows under the picture (recording, tracking…), updated by the app. */
    @Volatile var status: String = ""

    private var server: ServerSocket? = null
    private var egl: EglBase? = null
    private var factory: PeerConnectionFactory? = null
    private var helper: SurfaceTextureHelper? = null
    private var source: VideoSource? = null
    private var track: VideoTrack? = null
    private var surface: Surface? = null
    private val peers = ArrayList<PeerConnection>()

    fun start(width: Int = 720, height: Int = 1280, maxKbps: Int = 4000) {
        if (_state.value.running) return
        try {
            PeerConnectionFactory.initialize(PeerConnectionFactory.InitializationOptions.builder(context).createInitializationOptions())
            val e = EglBase.create()
            egl = e
            val f = PeerConnectionFactory.builder()
                .setVideoEncoderFactory(DefaultVideoEncoderFactory(e.eglBaseContext, true, true))
                .setVideoDecoderFactory(DefaultVideoDecoderFactory(e.eglBaseContext))
                .createPeerConnectionFactory()
            factory = f
            val src = f.createVideoSource(false)
            source = src
            val h = SurfaceTextureHelper.create("live-view", e.eglBaseContext)
            helper = h
            h.setTextureSize(width, height)
            src.capturerObserver.onCapturerStarted(true)
            h.startListening { frame -> src.capturerObserver.onFrameCaptured(frame) }
            val sf = Surface(h.surfaceTexture)
            surface = sf
            processor.setStreamOutput(sf, width, height)
            track = f.createVideoTrack("camera", src)
            this.maxKbps = maxKbps

            val ss = ServerSocket(PORT)
            server = ss
            thread(name = "live-view-http", isDaemon = true) { serve(ss) }
            val url = "http://${localIp() ?: "phone-ip"}:$PORT"
            _state.value = State(true, url, 0)
            AppLog.i(TAG, "Live view on $url (${width}x$height, up to $maxKbps kbps)")
        } catch (t: Throwable) {
            AppLog.e(TAG, "Live view didn't start", t)
            stop()
            _state.value = State(error = "Live view didn't start: ${t.message}")
        }
    }

    private var maxKbps = 4000

    fun stop() {
        try { server?.close() } catch (_: Throwable) {}
        server = null
        processor.setStreamOutput(null, 0, 0)
        synchronized(peers) { peers.forEach { try { it.dispose() } catch (_: Throwable) {} }; peers.clear() }
        try { helper?.stopListening() } catch (_: Throwable) {}
        try { track?.dispose() } catch (_: Throwable) {}
        try { source?.dispose() } catch (_: Throwable) {}
        try { helper?.dispose() } catch (_: Throwable) {}
        try { surface?.release() } catch (_: Throwable) {}
        try { factory?.dispose() } catch (_: Throwable) {}
        try { egl?.release() } catch (_: Throwable) {}
        track = null; source = null; helper = null; surface = null; factory = null; egl = null
        if (_state.value.running) AppLog.i(TAG, "Live view stopped")
        _state.value = State()
    }

    // ---------------------------------------------------------------- tiny HTTP server

    private fun serve(ss: ServerSocket) {
        while (!ss.isClosed) {
            val s = try { ss.accept() } catch (t: Throwable) { break }
            thread(isDaemon = true) { try { handle(s) } catch (t: Throwable) { AppLog.w(TAG, "Request failed: ${t.message}") } finally { try { s.close() } catch (_: Throwable) {} } }
        }
    }

    private fun handle(s: Socket) {
        s.soTimeout = 15_000
        val inp = BufferedReader(InputStreamReader(s.getInputStream()))
        val first = inp.readLine() ?: return
        val parts = first.split(" ")
        if (parts.size < 2) return
        val method = parts[0]
        val path = parts[1]
        var len = 0
        while (true) {
            val line = inp.readLine() ?: break
            if (line.isEmpty()) break
            if (line.startsWith("Content-Length:", ignoreCase = true)) len = line.substringAfter(":").trim().toIntOrNull() ?: 0
        }
        val body = if (len > 0) CharArray(len).let { buf -> var n = 0; while (n < len) { val r = inp.read(buf, n, len - n); if (r < 0) break; n += r }; String(buf, 0, n) } else ""
        val out = s.getOutputStream()
        when {
            method == "GET" && (path == "/" || path.startsWith("/?")) -> reply(out, "text/html; charset=utf-8", PAGE)
            method == "POST" && path == "/offer" -> {
                val answer = answer(body)
                if (answer == null) reply(out, "text/plain", "busy", 503) else reply(out, "application/sdp", answer)
            }
            method == "POST" && path.startsWith("/cmd/") -> {
                val c = path.removePrefix("/cmd/").take(20)
                onCommand(c)
                reply(out, "text/plain", "ok")
            }
            method == "GET" && path == "/status" -> reply(out, "text/plain; charset=utf-8", status)
            else -> reply(out, "text/plain", "not found", 404)
        }
    }

    private fun reply(out: OutputStream, type: String, text: String, code: Int = 200) {
        val bytes = text.toByteArray()
        out.write("HTTP/1.1 $code OK\r\nContent-Type: $type\r\nContent-Length: ${bytes.size}\r\nCache-Control: no-store\r\nConnection: close\r\n\r\n".toByteArray())
        out.write(bytes)
        out.flush()
    }

    // ---------------------------------------------------------------- WebRTC: one peer per viewer, no ICE servers (same network)

    private fun answer(offerSdp: String): String? {
        val f = factory ?: return null
        val t = track ?: return null
        synchronized(peers) {
            // Drop viewers that went away; at most 3 at once.
            peers.removeAll { p -> (p.connectionState() in setOf(PeerConnection.PeerConnectionState.CLOSED, PeerConnection.PeerConnectionState.FAILED, PeerConnection.PeerConnectionState.DISCONNECTED)).also { if (it) p.dispose() } }
            if (peers.size >= 3) return null
        }
        val done = CountDownLatch(1)
        val cfg = PeerConnection.RTCConfiguration(emptyList()).apply { sdpSemantics = PeerConnection.SdpSemantics.UNIFIED_PLAN }
        val pc = f.createPeerConnection(cfg, object : PeerConnection.Observer {
            override fun onIceGatheringChange(s: PeerConnection.IceGatheringState) { if (s == PeerConnection.IceGatheringState.COMPLETE) done.countDown() }
            override fun onConnectionChange(s: PeerConnection.PeerConnectionState) { AppLog.d(TAG, "Viewer: $s"); countViewers() }
            override fun onSignalingChange(s: PeerConnection.SignalingState) {}
            override fun onIceConnectionChange(s: PeerConnection.IceConnectionState) {}
            override fun onIceConnectionReceivingChange(b: Boolean) {}
            override fun onIceCandidate(c: IceCandidate) {}
            override fun onIceCandidatesRemoved(c: Array<out IceCandidate>) {}
            override fun onAddStream(s: org.webrtc.MediaStream) {}
            override fun onRemoveStream(s: org.webrtc.MediaStream) {}
            override fun onDataChannel(d: org.webrtc.DataChannel) {}
            override fun onRenegotiationNeeded() {}
            override fun onAddTrack(r: org.webrtc.RtpReceiver, s: Array<out org.webrtc.MediaStream>) {}
        }) ?: return null
        val tr = pc.addTransceiver(t, RtpTransceiver.RtpTransceiverInit(RtpTransceiver.RtpTransceiverDirection.SEND_ONLY, listOf("cam")))
        // Cap the bitrate and keep the frame rate (drop sharpness first when Wi-Fi is weak): smooth beats sharp for a monitor.
        tr.sender.parameters.let { p ->
            p.encodings.forEach { it.maxBitrateBps = maxKbps * 1000; it.maxFramerate = 30 }
            p.degradationPreference = org.webrtc.RtpParameters.DegradationPreference.MAINTAIN_FRAMERATE
            tr.sender.parameters = p
        }
        if (!await { obs -> pc.setRemoteDescription(obs, SessionDescription(SessionDescription.Type.OFFER, offerSdp)) }) { pc.dispose(); return null }
        var ans: SessionDescription? = null
        val got = CountDownLatch(1)
        pc.createAnswer(object : Sdp() {
            override fun onCreateSuccess(d: SessionDescription) { ans = d; got.countDown() }
            override fun onCreateFailure(e: String) { AppLog.w(TAG, "Answer failed: $e"); got.countDown() }
        }, MediaConstraints())
        got.await(5, TimeUnit.SECONDS)
        val a = ans ?: run { pc.dispose(); return null }
        if (!await { obs -> pc.setLocalDescription(obs, a) }) { pc.dispose(); return null }
        done.await(3, TimeUnit.SECONDS) // all local addresses gathered (no trickle: one round trip)
        synchronized(peers) { peers += pc }
        AppLog.i(TAG, "Viewer joined")
        return pc.localDescription?.description
    }

    private fun countViewers() {
        val n = synchronized(peers) { peers.count { it.connectionState() == PeerConnection.PeerConnectionState.CONNECTED } }
        _state.value = _state.value.copy(viewers = n)
    }

    private fun await(op: (SdpObserver) -> Unit): Boolean {
        val l = CountDownLatch(1)
        var ok = false
        op(object : Sdp() {
            override fun onSetSuccess() { ok = true; l.countDown() }
            override fun onSetFailure(e: String) { AppLog.w(TAG, "SDP: $e"); l.countDown() }
        })
        l.await(5, TimeUnit.SECONDS)
        return ok
    }

    private open class Sdp : SdpObserver {
        override fun onCreateSuccess(d: SessionDescription) {}
        override fun onSetSuccess() {}
        override fun onCreateFailure(e: String) {}
        override fun onSetFailure(e: String) {}
    }

    companion object {
        private const val TAG = "LiveView"
        const val PORT = 8080

        /** The phone's address on Wi-Fi or its own hotspot (private IPv4), for the link. */
        fun localIp(): String? = try {
            NetworkInterface.getNetworkInterfaces().toList()
                .filter { it.isUp && !it.isLoopback }
                .sortedBy { if (it.name.startsWith("wlan") || it.name.startsWith("ap") || it.name.startsWith("swlan")) 0 else 1 }
                .flatMap { it.inetAddresses.toList() }
                .firstOrNull { it is Inet4Address && it.isSiteLocalAddress }?.hostAddress
        } catch (t: Throwable) { null }

        @Suppress("unused") private val keepKind = MediaStreamTrack.VIDEO_TRACK_KIND

        private val PAGE = """<!doctype html>
<html lang="en"><head><meta charset="utf-8"><meta name="viewport" content="width=device-width,initial-scale=1,viewport-fit=cover">
<title>OM Tracker · Live</title>
<style>
html,body{margin:0;height:100%;background:#0b0d10;color:#fff;font-family:system-ui,-apple-system,Segoe UI,Roboto,sans-serif}
.wrap{position:fixed;inset:0;display:flex;align-items:center;justify-content:center}
video{max-width:100%;max-height:100%;background:#000}
.bar{position:fixed;left:50%;bottom:16px;transform:translateX(-50%);display:flex;gap:8px;padding:8px;border-radius:24px;background:rgba(18,22,25,.7);border:1px solid rgba(255,255,255,.14);backdrop-filter:blur(16px)}
button{min-width:56px;height:44px;padding:0 14px;border:0;border-radius:16px;background:rgba(255,255,255,.14);color:#fff;font:600 14px system-ui;cursor:pointer}
button:active{transform:scale(.94)}
#rec{background:#ff3b30}
.top{position:fixed;top:12px;left:12px;right:12px;display:flex;justify-content:space-between;gap:8px;font:600 13px system-ui}
.chip{padding:8px 12px;border-radius:18px;background:rgba(18,22,25,.7);border:1px solid rgba(255,255,255,.14)}
#tap{position:fixed;inset:0;display:none;align-items:center;justify-content:center;background:rgba(0,0,0,.5);font:600 18px system-ui}
</style></head><body>
<div class="wrap"><video id="v" autoplay playsinline muted></video></div>
<div class="top"><span class="chip" id="conn">Connecting…</span><span class="chip" id="st"></span></div>
<div class="bar">
<button id="rec" aria-label="Record or take photo">Rec</button>
<button data-c="track">Track</button>
<button data-c="zoomout" aria-label="Zoom out">−</button>
<button data-c="zoomin" aria-label="Zoom in">+</button>
<button data-c="flip">Flip</button>
<button id="fs">Full</button>
</div>
<div id="tap">Tap to start</div>
<script>
const v=document.getElementById('v'),conn=document.getElementById('conn');
async function go(){
  conn.textContent='Connecting…';
  const pc=new RTCPeerConnection();
  pc.addTransceiver('video',{direction:'recvonly'});
  pc.ontrack=e=>{try{e.receiver.playoutDelayHint=0;e.receiver.jitterBufferTarget=0}catch(_){} v.srcObject=e.streams[0]||new MediaStream([e.track]);v.play().catch(()=>{document.getElementById('tap').style.display='flex'})};
  pc.onconnectionstatechange=()=>{conn.textContent={connected:'Live',connecting:'Connecting…',disconnected:'Reconnecting…',failed:'Lost',closed:'Closed'}[pc.connectionState]||pc.connectionState;
    if(pc.connectionState==='failed'||pc.connectionState==='disconnected'){pc.close();setTimeout(go,1500)}};
  await pc.setLocalDescription(await pc.createOffer());
  await new Promise(r=>{if(pc.iceGatheringState==='complete')return r();pc.onicegatheringstatechange=()=>{if(pc.iceGatheringState==='complete')r()};setTimeout(r,1500)});
  const res=await fetch('/offer',{method:'POST',body:pc.localDescription.sdp});
  if(!res.ok){conn.textContent='Phone busy (3 viewers max)';return}
  await pc.setRemoteDescription({type:'answer',sdp:await res.text()});
}
document.getElementById('tap').onclick=e=>{e.currentTarget.style.display='none';v.play()};
document.querySelectorAll('[data-c]').forEach(b=>b.onclick=()=>fetch('/cmd/'+b.dataset.c,{method:'POST'}));
document.getElementById('rec').onclick=()=>fetch('/cmd/shutter',{method:'POST'});
document.getElementById('fs').onclick=()=>{(document.fullscreenElement?document.exitFullscreen():document.documentElement.requestFullscreen()).catch(()=>{})};
setInterval(()=>fetch('/status').then(r=>r.text()).then(t=>document.getElementById('st').textContent=t).catch(()=>{}),1000);
go().catch(e=>conn.textContent='Error: '+e);
</script></body></html>"""
    }
}
