package com.remotedroid.core

import android.content.Context
import com.remotedroid.BuildConfig
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import org.webrtc.DataChannel
import org.webrtc.DefaultVideoDecoderFactory
import org.webrtc.DefaultVideoEncoderFactory
import org.webrtc.EglBase
import org.webrtc.IceCandidate
import org.webrtc.MediaConstraints
import org.webrtc.MediaStream
import org.webrtc.MediaStreamTrack
import org.webrtc.PeerConnection
import org.webrtc.PeerConnectionFactory
import org.webrtc.RtpParameters
import org.webrtc.RtpReceiver
import org.webrtc.RtpTransceiver
import org.webrtc.SdpObserver
import org.webrtc.SessionDescription
import org.webrtc.VideoTrack
import java.nio.ByteBuffer
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlin.coroutines.suspendCoroutine

/** Общая фабрика WebRTC: аппаратные H.264/VP8 кодеки на одном EGL-контексте. */
object Rtc {
    val eglBase: EglBase by lazy { EglBase.create() }

    @Volatile private var cached: PeerConnectionFactory? = null

    fun factory(ctx: Context): PeerConnectionFactory = cached ?: synchronized(this) {
        cached ?: build(ctx.applicationContext).also { cached = it }
    }

    private fun build(ctx: Context): PeerConnectionFactory {
        PeerConnectionFactory.initialize(
            PeerConnectionFactory.InitializationOptions.builder(ctx)
                .setEnableInternalTracer(false)
                .createInitializationOptions()
        )
        return PeerConnectionFactory.builder()
            // (eglContext, enableIntelVp8Encoder, enableH264HighProfile)
            .setVideoEncoderFactory(DefaultVideoEncoderFactory(eglBase.eglBaseContext, true, true))
            .setVideoDecoderFactory(DefaultVideoDecoderFactory(eglBase.eglBaseContext))
            .createPeerConnectionFactory()
    }

    fun iceServers(): List<PeerConnection.IceServer> = listOf(
        PeerConnection.IceServer.builder(BuildConfig.STUN_URL).createIceServer(),
        // TURN (coturn) для симметричных NAT — добавьте свои учётные данные:
        // PeerConnection.IceServer.builder("turn:turn.example.com:3478").setUsername("u").setPassword("p").createIceServer(),
    )
}

data class LinkStats(
    val rttMs: Int = 0,
    val fps: Int = 0,
    val kbps: Int = 0,
    val lossPct: Float = 0f,
    val route: String = "",
    val packets: Long = 0,
)

/**
 * Один WebRTC-линк. Controller создаёт offer и принимает видео,
 * Host отвечает и отдаёт видеотрек экрана. Весь ввод идёт по DataChannel.
 */
class RtcPeer(
    private val ctx: Context,
    private val signaling: Signaling,
    private val remoteId: String,
    private val isHost: Boolean,
    private val lanOnly: Boolean,
    private val listener: Listener,
) {
    interface Listener {
        fun onConnection(state: PeerConnection.PeerConnectionState)
        fun onChannelOpen()
        fun onMessage(msg: Msg)
        fun onVideo(track: VideoTrack)
    }

    private val factory = Rtc.factory(ctx)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val sigQueue = Channel<Sig>(Channel.UNLIMITED) // строгий порядок обработки offer/ice
    private val pendingIce = ArrayList<IceCandidate>()
    private var remoteSet = false

    private var input: DataChannel? = null
    private var pointer: DataChannel? = null
    private var statsJob: Job? = null
    private var lastBytes = 0L
    private var lastTime = 0L
    private var lastReceived = 0L
    private var lastLost = 0L

    private val pc: PeerConnection

    init {
        val cfg = PeerConnection.RTCConfiguration(if (lanOnly) emptyList() else Rtc.iceServers()).apply {
            sdpSemantics = PeerConnection.SdpSemantics.UNIFIED_PLAN
            continualGatheringPolicy = PeerConnection.ContinualGatheringPolicy.GATHER_CONTINUALLY
            bundlePolicy = PeerConnection.BundlePolicy.MAXBUNDLE
            rtcpMuxPolicy = PeerConnection.RtcpMuxPolicy.REQUIRE
        }
        pc = factory.createPeerConnection(cfg, observer())!!
        scope.launch { for (s in sigQueue) runCatching { handle(s) } }
    }

    // ───────── публичный API ─────────

    fun addVideoTrack(track: VideoTrack) {
        pc.addTrack(track, listOf("screen"))
    }

    /** Только Controller. */
    suspend fun startOffer() {
        input = pc.createDataChannel("input", DataChannel.Init().apply { ordered = true }).also(::attach)
        pointer = pc.createDataChannel("pointer", DataChannel.Init().apply { ordered = false; maxRetransmits = 0 }).also(::attach)
        val tr = pc.addTransceiver(
            MediaStreamTrack.MediaType.MEDIA_TYPE_VIDEO,
            RtpTransceiver.RtpTransceiverInit(RtpTransceiver.RtpTransceiverDirection.RECV_ONLY),
        )
        preferH264(tr)
        val offer = pc.offer()
        pc.setLocal(offer)
        signaling.send(Sig("offer", to = remoteId, sdp = offer.description))
    }

    fun onSignal(sig: Sig) { sigQueue.trySend(sig) }

    /** fast=true → канал `pointer` (MOVE), иначе надёжный `input`. */
    fun send(msg: Msg, fast: Boolean = false) {
        val ch = (if (fast) pointer else null)?.takeIf { it.state() == DataChannel.State.OPEN } ?: input ?: return
        if (ch.state() != DataChannel.State.OPEN) return
        // backpressure: не копим устаревшие MOVE, если канал забит
        if (fast && ch.bufferedAmount() > 64 * 1024) return
        ch.send(DataChannel.Buffer(ByteBuffer.wrap(msg.encode().toByteArray()), false))
    }

    /** Host применяет профиль качества к исходящему видео. */
    fun applyQuality(q: Quality) {
        val sender = pc.senders.firstOrNull { it.track()?.kind() == "video" } ?: return
        val p = sender.parameters
        p.degradationPreference = RtpParameters.DegradationPreference.MAINTAIN_FRAMERATE
        p.encodings.forEach {
            it.maxBitrateBps = q.kbps * 1000
            it.maxFramerate = q.fps
            it.scaleResolutionDownBy = q.scale.toDouble()
        }
        sender.setParameters(p)
    }

    fun startStats(onStats: (LinkStats) -> Unit) {
        statsJob?.cancel()
        statsJob = scope.launch {
            while (isActive) {
                delay(1000)
                pc.getStats { report ->
                    val cands = HashMap<String, String>()
                    var rtt = 0; var fps = 0; var bytes = 0L; var lost = 0L; var pkts = 0L; var localId = ""
                    for (s in report.statsMap.values) {
                        val m = s.members
                        when (s.type) {
                            "local-candidate" -> cands[s.id] = m["candidateType"] as? String ?: ""
                            "candidate-pair" -> if (m["nominated"] == true && m["state"] == "succeeded") {
                                rtt = (((m["currentRoundTripTime"] as? Number)?.toDouble() ?: 0.0) * 1000).toInt()
                                localId = m["localCandidateId"] as? String ?: ""
                            }
                            "inbound-rtp", "outbound-rtp" -> if (m["kind"] == "video") {
                                fps = (m["framesPerSecond"] as? Number)?.toInt() ?: 0
                                bytes = ((m["bytesReceived"] ?: m["bytesSent"]) as? Number)?.toLong() ?: 0
                                lost = (m["packetsLost"] as? Number)?.toLong() ?: 0
                                pkts = (m["packetsReceived"] as? Number)?.toLong() ?: 0
                            }
                        }
                    }
                    val now = android.os.SystemClock.elapsedRealtime()
                    val elapsed = now - lastTime
                    val kbps = if (lastTime == 0L || elapsed <= 0) 0 else
                        ((bytes - lastBytes).coerceAtLeast(0) * 8 / elapsed).toInt()
                    val received = if (lastTime == 0L) 0L else (pkts - lastReceived).coerceAtLeast(0)
                    val dropped = if (lastTime == 0L) 0L else (lost - lastLost).coerceAtLeast(0)
                    lastTime = now
                    lastBytes = bytes
                    lastReceived = pkts
                    lastLost = lost
                    val route = when (cands[localId]) { "host" -> "LAN/P2P"; "srflx", "prflx" -> "P2P"; "relay" -> "TURN"; else -> "" }
                    val loss = if (received + dropped > 0) dropped * 100f / (received + dropped) else 0f
                    onStats(LinkStats(rtt, fps, kbps, loss, route, received + dropped))
                }
            }
        }
    }

    fun close() {
        statsJob?.cancel()
        sigQueue.close()
        runCatching { input?.close(); pointer?.close() }
        runCatching { pc.close() }
        scope.cancel()
    }

    // ───────── внутреннее ─────────

    private suspend fun handle(s: Sig) {
        when (s.type) {
            "offer" -> {
                pc.setRemote(SessionDescription(SessionDescription.Type.OFFER, s.sdp))
                flushIce()
                val answer = pc.answer()
                pc.setLocal(answer)
                signaling.send(Sig("answer", to = remoteId, sdp = answer.description))
            }
            "answer" -> {
                pc.setRemote(SessionDescription(SessionDescription.Type.ANSWER, s.sdp))
                flushIce()
            }
            "ice" -> {
                val c = IceCandidate(s.mid, s.idx ?: 0, s.cand)
                if (remoteSet) pc.addIceCandidate(c) else pendingIce += c
            }
        }
    }

    private fun flushIce() {
        remoteSet = true
        pendingIce.forEach { pc.addIceCandidate(it) }
        pendingIce.clear()
    }

    private fun preferH264(t: RtpTransceiver) {
        runCatching {
            val codecs = factory.getRtpReceiverCapabilities(MediaStreamTrack.MediaType.MEDIA_TYPE_VIDEO).codecs
            t.setCodecPreferences(codecs.sortedBy { if (it.name.equals("H264", true)) 0 else 1 })
        }
    }

    private fun attach(dc: DataChannel) {
        dc.registerObserver(object : DataChannel.Observer {
            override fun onBufferedAmountChange(previous: Long) {}
            override fun onStateChange() {
                if (dc.label() == "input" && dc.state() == DataChannel.State.OPEN) listener.onChannelOpen()
            }
            override fun onMessage(buffer: DataChannel.Buffer) {
                if (buffer.data.remaining() > 8192) return
                val bytes = ByteArray(buffer.data.remaining()).also { buffer.data.get(it) }
                decodeMsg(String(bytes))?.let(listener::onMessage)
            }
        })
    }

    private fun observer() = object : PeerConnection.Observer {
        override fun onIceCandidate(c: IceCandidate) {
            signaling.send(Sig("ice", to = remoteId, mid = c.sdpMid, idx = c.sdpMLineIndex, cand = c.sdp))
        }
        override fun onConnectionChange(s: PeerConnection.PeerConnectionState) = listener.onConnection(s)
        override fun onDataChannel(dc: DataChannel) {
            if (!isHost) return
            when {
                dc.label() == "input" && input == null -> input = dc
                dc.label() == "pointer" && pointer == null -> pointer = dc
                else -> return
            }
            attach(dc)
            if (dc === input && dc.state() == DataChannel.State.OPEN) listener.onChannelOpen()
        }
        override fun onTrack(t: RtpTransceiver) {
            (t.receiver.track() as? VideoTrack)?.let(listener::onVideo)
        }
        override fun onSignalingChange(s: PeerConnection.SignalingState) {}
        override fun onIceConnectionChange(s: PeerConnection.IceConnectionState) {}
        override fun onIceConnectionReceivingChange(b: Boolean) {}
        override fun onIceGatheringChange(s: PeerConnection.IceGatheringState) {}
        override fun onIceCandidatesRemoved(c: Array<out IceCandidate>) {}
        override fun onAddStream(s: MediaStream) {}
        override fun onRemoveStream(s: MediaStream) {}
        override fun onRenegotiationNeeded() {}
        override fun onAddTrack(r: RtpReceiver, s: Array<out MediaStream>) {}
    }
}

// ───────── suspend-обёртки над SdpObserver ─────────

private open class SdpObs : SdpObserver {
    override fun onCreateSuccess(d: SessionDescription) {}
    override fun onSetSuccess() {}
    override fun onCreateFailure(e: String?) {}
    override fun onSetFailure(e: String?) {}
}

private suspend fun PeerConnection.offer(): SessionDescription = suspendCoroutine { c ->
    createOffer(object : SdpObs() {
        override fun onCreateSuccess(d: SessionDescription) = c.resume(d)
        override fun onCreateFailure(e: String?) = c.resumeWithException(IllegalStateException(e))
    }, MediaConstraints())
}

private suspend fun PeerConnection.answer(): SessionDescription = suspendCoroutine { c ->
    createAnswer(object : SdpObs() {
        override fun onCreateSuccess(d: SessionDescription) = c.resume(d)
        override fun onCreateFailure(e: String?) = c.resumeWithException(IllegalStateException(e))
    }, MediaConstraints())
}

private suspend fun PeerConnection.setLocal(d: SessionDescription) = suspendCoroutine<Unit> { c ->
    setLocalDescription(object : SdpObs() {
        override fun onSetSuccess() = c.resume(Unit)
        override fun onSetFailure(e: String?) = c.resumeWithException(IllegalStateException(e))
    }, d)
}

private suspend fun PeerConnection.setRemote(d: SessionDescription) = suspendCoroutine<Unit> { c ->
    setRemoteDescription(object : SdpObs() {
        override fun onSetSuccess() = c.resume(Unit)
        override fun onSetFailure(e: String?) = c.resumeWithException(IllegalStateException(e))
    }, d)
}
