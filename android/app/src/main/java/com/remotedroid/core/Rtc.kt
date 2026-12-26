package com.remotedroid.core

import android.content.Context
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

    // Inspect the actual WebRTC factory instead of relying on the Android version alone.
    private val hardwareEncoders by lazy {
        runCatching {
            org.webrtc.HardwareVideoEncoderFactory(eglBase.eglBaseContext, true, true)
                .supportedCodecs.map { it.name.uppercase() }.toSet()
        }.getOrDefault(emptySet())
    }
    private val hardwareDecoders by lazy {
        runCatching {
            org.webrtc.HardwareVideoDecoderFactory(eglBase.eglBaseContext)
                .supportedCodecs.map { it.name.uppercase() }.toSet()
        }.getOrDefault(emptySet())
    }
    val av1Encoder get() = android.os.Build.VERSION.SDK_INT >= 29 && "AV1" in hardwareEncoders
    val av1Decoder get() = android.os.Build.VERSION.SDK_INT >= 29 && "AV1" in hardwareDecoders
    val hevcEncoder get() = hardwareEncoders.any(::isHevc)
    val hevcDecoder get() = hardwareDecoders.any(::isHevc)

    fun iceServers() = RelayAccess.servers()
}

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
    val voice: Boolean = false,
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
    @Volatile private var bulkChannel: DataChannel? = null
    @Volatile private var sharing: Collaboration? = null
    private val bulk = BulkPipe { bytes ->
        val channel = bulkChannel
        !closed && channel != null && channel.state() == DataChannel.State.OPEN &&
            channel.send(DataChannel.Buffer(ByteBuffer.wrap(bytes), true))
    }
    private var statsJob: Job? = null

    private val pc: PeerConnection
    private var audioSource: org.webrtc.AudioSource? = null
    private var audio: org.webrtc.AudioTrack? = null
    @Volatile private var closed = false
    private val sdpLock = Any()
    private val localIce = mutableListOf<Sig>()
    private var holdingIce = true

    private fun publishSdp(description: Sig) = synchronized(sdpLock) {
        if (closed) return@synchronized
        signaling.send(description)
        localIce.forEach(signaling::send)
        localIce.clear()
        holdingIce = false
    }

    fun microphone(enabled: Boolean): Boolean {
        val track = audio ?: return false
        if (closed) return false
        val allowed = enabled && ctx.checkSelfPermission(android.Manifest.permission.RECORD_AUDIO) ==
            android.content.pm.PackageManager.PERMISSION_GRANTED
        pc.setAudioRecording(allowed)
        return track.setEnabled(allowed) && allowed
    }

    init {
        val cfg = PeerConnection.RTCConfiguration(if (lanOnly) emptyList() else Rtc.iceServers()).apply {
            enableCpuOveruseDetection = true
            sdpSemantics = PeerConnection.SdpSemantics.UNIFIED_PLAN
            continualGatheringPolicy = PeerConnection.ContinualGatheringPolicy.GATHER_CONTINUALLY
            bundlePolicy = PeerConnection.BundlePolicy.MAXBUNDLE
            rtcpMuxPolicy = PeerConnection.RtcpMuxPolicy.REQUIRE
        }
        pc = factory.createPeerConnection(cfg, observer())!!
        pc.setAudioPlayout(voice)
        pc.setAudioRecording(false)
        if (voice) {
            val src = factory.createAudioSource(MediaConstraints())
            audioSource = src
            audio = factory.createAudioTrack("voice0", src).also {
                it.setEnabled(false)
                pc.addTrack(it, listOf("conversation"))
            }
        }
        scope.launch { for (s in sigQueue) runCatching { handle(s) } }
    }

    // ───────── публичный API ─────────

    fun collaboration(video: ((Boolean) -> Boolean)? = null, changed: () -> Unit = {}) =
        Collaboration(voice, ::microphone, changed, { send(it) }, video = video, bulk = bulk)
            .also { sharing = it }

    fun addVideoTrack(track: VideoTrack) {
        pc.addTrack(track, listOf("screen"))
    }

    /** Только Controller. */
    suspend fun startOffer(senderAv1: Boolean, senderHevc: Boolean = false) {
        input = pc.createDataChannel("input", DataChannel.Init().apply { ordered = true }).also(::attach)
        pointer = pc.createDataChannel("pointer", DataChannel.Init().apply { ordered = false; maxRetransmits = 0 }).also(::attach)
        bulkChannel = pc.createDataChannel("bulk-v2", DataChannel.Init().apply { ordered = true }).also(::attach)
        val tr = pc.addTransceiver(
            MediaStreamTrack.MediaType.MEDIA_TYPE_VIDEO,
            RtpTransceiver.RtpTransceiverInit(RtpTransceiver.RtpTransceiverDirection.RECV_ONLY),
        )
        preferVideo(tr, senderAv1 && Rtc.av1Decoder, senderHevc && Rtc.hevcDecoder)
        val offer = pc.offer()
        pc.setLocal(offer)
        publishSdp(Sig("offer", to = remoteId, sdp = offer.description))
    }

    fun onSignal(sig: Sig) {
        if (sig.type in setOf("offer", "answer", "ice")) sigQueue.trySend(sig)
    }

    fun recoverRoute() {
        if (!isHost && !closed) sigQueue.trySend(Sig("local-restart"))
    }

    /** fast=true → канал `pointer` (MOVE), иначе надёжный `input`. */
    fun send(msg: Msg, fast: Boolean = false) {
        val ch = (if (fast) pointer else null)?.takeIf { it.state() == DataChannel.State.OPEN } ?: input ?: return
        if (ch.state() != DataChannel.State.OPEN) return
        // backpressure: не копим устаревшие MOVE, если канал забит
        if (fast && ch.bufferedAmount() > 64 * 1024) return
        ch.send(DataChannel.Buffer(ByteBuffer.wrap(msg.encode().toByteArray()), false))
    }

    /** Host применяет профиль качества к исходящему видео. */
    fun applyQuality(q: Quality): Boolean {
        val sender = pc.senders.firstOrNull { it.track()?.kind() == "video" } ?: return false
        val p = sender.parameters
        if (p.encodings.isEmpty()) return false
        // Keep 60 fps as the ceiling for both motion profiles. Reduce scale first.
        p.degradationPreference = when {
            q.fps >= 60 -> RtpParameters.DegradationPreference.MAINTAIN_FRAMERATE
            q.scale > 1f -> RtpParameters.DegradationPreference.BALANCED
            else -> RtpParameters.DegradationPreference.MAINTAIN_RESOLUTION
        }
        p.encodings.forEach {
            it.maxBitrateBps = q.kbps * 1000
            it.maxFramerate = q.fps
            it.scaleResolutionDownBy = q.scale.toDouble()
        }
        return sender.setParameters(p)
    }

    fun startStats(onStats: (LinkStats) -> Unit) {
        statsJob?.cancel()
        statsJob = scope.launch {
            val meter = VideoMeter(sending = isHost)
            while (isActive) {
                delay(1000)
                pc.getStats { report ->
                    if (isActive) onStats(meter.read(report))
                }
            }
        }
    }

    fun close() {
        statsJob?.cancel()
        if (closed) return
        microphone(false)
        closed = true
        sharing = null
        bulk.close()
        bulkChannel?.close()
        sigQueue.close()
        runCatching { input?.close(); pointer?.close() }
        runCatching { pc.close() }
        audio?.dispose()
        audioSource?.dispose()
        scope.cancel()
    }

    // ───────── внутреннее ─────────

    private suspend fun handle(s: Sig) {
        if (closed) return
        when (s.type) {
            "local-restart" -> {
                if (isHost || !remoteSet || pc.signalingState() != PeerConnection.SignalingState.STABLE ||
                    pc.connectionState() == PeerConnection.PeerConnectionState.CONNECTED) return
                synchronized(sdpLock) { holdingIce = true }
                remoteSet = false
                pc.restartIce()
                val offer = pc.offer()
                pc.setLocal(offer)
                publishSdp(Sig("offer", to = remoteId, sdp = offer.description))
            }
            "offer" -> {
                synchronized(sdpLock) { holdingIce = true }
                pc.setRemote(SessionDescription(SessionDescription.Type.OFFER, s.sdp))
                flushIce()
                val answer = pc.answer()
                pc.setLocal(answer)
                publishSdp(Sig("answer", to = remoteId, sdp = answer.description))
            }
            "answer" -> {
                pc.setRemote(SessionDescription(SessionDescription.Type.ANSWER, s.sdp))
                flushIce()
            }
            "ice" -> {
                val c = IceCandidate(s.mid, s.idx ?: 0, s.cand)
                if (remoteSet) pc.addIceCandidate(c) else if (pendingIce.size < 128) pendingIce += c
            }
        }
    }

    private fun flushIce() {
        remoteSet = true
        pendingIce.forEach { pc.addIceCandidate(it) }
        pendingIce.clear()
    }

    private fun preferVideo(t: RtpTransceiver, av1: Boolean, hevc: Boolean) {
        runCatching {
            val codecs = factory.getRtpReceiverCapabilities(MediaStreamTrack.MediaType.MEDIA_TYPE_VIDEO).codecs
            t.setCodecPreferences(codecs.sortedBy { codecRank(it.name, av1, hevc) })
        }
    }

    private fun attach(dc: DataChannel) {
        dc.registerObserver(object : DataChannel.Observer {
            override fun onBufferedAmountChange(previous: Long) {}
            override fun onStateChange() {
                if (dc.label() == "input" && dc.state() == DataChannel.State.OPEN) listener.onChannelOpen()
            }
            override fun onMessage(buffer: DataChannel.Buffer) {
                if (dc.label() == "bulk-v2") {
                    if (sharing?.streaming == true && buffer.binary && buffer.data.remaining() <= 16384) {
                        bulk.receive(ByteArray(buffer.data.remaining()).also { buffer.data.get(it) })
                    }
                    return
                }
                if (buffer.data.remaining() > 8192) return
                val bytes = ByteArray(buffer.data.remaining()).also { buffer.data.get(it) }
                decodeMsg(String(bytes))?.let(listener::onMessage)
            }
        })
    }

    private fun observer() = object : PeerConnection.Observer {
        override fun onIceCandidate(c: IceCandidate) {
            val message = Sig("ice", to = remoteId, mid = c.sdpMid, idx = c.sdpMLineIndex, cand = c.sdp)
            synchronized(sdpLock) {
                if (closed) return
                if (!holdingIce) signaling.send(message)
                else if (localIce.size < 128) localIce.add(message)
            }
        }
        override fun onConnectionChange(s: PeerConnection.PeerConnectionState) = listener.onConnection(s)
        override fun onDataChannel(dc: DataChannel) {
            if (!isHost) return
            when {
                dc.label() == "input" && input == null -> input = dc
                dc.label() == "pointer" && pointer == null -> pointer = dc
                dc.label() == "bulk-v2" && bulkChannel == null -> bulkChannel = dc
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
