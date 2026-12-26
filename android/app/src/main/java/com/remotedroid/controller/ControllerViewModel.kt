package com.remotedroid.controller

import com.remotedroid.core.AutoQuality
import com.remotedroid.core.Access
import android.app.Application
import android.os.Build
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.remotedroid.BuildConfig
import com.remotedroid.core.DisplayInfo
import com.remotedroid.core.ErrorMsg
import com.remotedroid.core.Global
import com.remotedroid.core.GlobalAction
import com.remotedroid.core.Hello
import com.remotedroid.core.LinkStats
import com.remotedroid.core.Msg
import com.remotedroid.core.Pinch
import com.remotedroid.core.Profile
import com.remotedroid.core.Quality
import com.remotedroid.core.RtcPeer
import com.remotedroid.core.Scroll
import com.remotedroid.core.Sig
import com.remotedroid.core.Signaling
import com.remotedroid.core.Touch
import com.remotedroid.core.TouchAction
import com.remotedroid.core.WsSignaling
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.launchIn
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import org.webrtc.PeerConnection
import org.webrtc.VideoTrack

/** Куда подключаемся. QR, ссылка и ввод ID сводятся к Cloud; NSD, IP:порт и хотспот — к Lan. */
sealed interface Target {
    data class Cloud(val id: String, val pass: String) : Target
    data class Lan(val host: String, val port: Int, val pass: String) : Target
}

enum class Phase { IDLE, CONNECTING, WAITING_CONSENT, NEGOTIATING, LIVE, ERROR }

data class CtlUi(
    val tools: com.remotedroid.core.Collaboration? = null,
    val phase: Phase = Phase.IDLE,
    val message: String? = null,
    val device: String = "",
    val remoteW: Int = 0,
    val remoteH: Int = 0,
    val stats: LinkStats = LinkStats(),
    val automatic: Boolean = true,
    val profile: Profile = Profile.ULTRA,
    val ceilingKbps: Int = Profile.ULTRA.kbps,
    val access: Access = Access(),
    val reconnecting: Boolean = false,
)

class ControllerViewModel(app: Application) : AndroidViewModel(app) {
    val ui = MutableStateFlow(CtlUi())
    val video = MutableStateFlow<VideoTrack?>(null)

    private val adaptation = AutoQuality()
    private val rate = com.remotedroid.core.RateCeiling()
    private var sig: Signaling? = null
    private var peer: RtcPeer? = null
    private var remote = ""
    private var pass = ""
    private var lanOnly = false
    private var dropJob: Job? = null
    private var signals: Job? = null
    private var generation = 0

    // ───────── подключение ─────────

    private var requestedVoice = false
    fun connect(t: Target) = connect(t, false)
    fun connect(t: Target, voice: Boolean) {
        if (ui.value.phase !in listOf(Phase.IDLE, Phase.ERROR)) return
        if (t is Target.Lan && (!BuildConfig.DEBUG || !com.remotedroid.core.validLan(t.host, t.port))) {
            return fail("Для локального теста нужен частный IPv4-адрес и debug-сборка")
        }
        if (t is Target.Cloud && BuildConfig.SIGNALING_URL.isBlank()) return fail("Сервер по ID не настроен")
        disconnect(silent = true)
        requestedVoice = voice
        ui.value = CtlUi(phase = Phase.CONNECTING, message = "Подключаемся…")
        val (s, to, pw) = when (t) {
            is Target.Cloud -> Triple<WsSignaling, String, String>(WsSignaling(BuildConfig.SIGNALING_URL), t.id.filter(Char::isDigit), t.pass)
            is Target.Lan -> Triple<WsSignaling, String, String>(WsSignaling("ws://${t.host}:${t.port}/ws", autoReconnect = false), "host", t.pass)
        }
        sig = s; remote = to; pass = pw
        lanOnly = t is Target.Lan // в LAN не обращаемся к STUN — работает без интернета
        signals = s.inbox.onEach { if (sig === s) onSignal(it) }.launchIn(viewModelScope)
        s.open()
        // таймаут ожидания решения владельца
        viewModelScope.launch {
            delay(45_000)
            if (sig === s && ui.value.phase in listOf(Phase.CONNECTING, Phase.WAITING_CONSENT)) fail("Нет ответа от устройства")
        }
    }

    private fun onSignal(s: Sig) {
        if (!lanOnly && s.from != null && s.from != remote) return
        when (s.type) {
            "open" -> {
                if (ui.value.phase == Phase.CONNECTING) {
                    this.sig?.send(Sig("connect", to = remote, pass = pass, name = Build.MODEL, voice = requestedVoice))
                    ui.update { it.copy(phase = Phase.WAITING_CONSENT, message = "Ждём разрешения владельца…") }
                }
            }
            "accepted" -> if (ui.value.phase == Phase.WAITING_CONSENT) startPeer(requestedVoice && s.voice, s.av1, s.hevc)
            "rejected" -> fail("Владелец отклонил запрос")
            "error" -> when (s.reason) {
                "bad_pass" -> fail("Неверный пароль")
                "busy" -> fail("Устройство занято другой сессией")
                "not_found" -> fail("Устройство с таким ID не найдено или не в сети")
                "rate_limited" -> fail("Слишком много попыток. Подождите")
                "network" -> fail("Нет связи с сервером")
                else -> fail("Ошибка: ${s.reason}")
            }
            "answer", "ice" -> peer?.onSignal(s)
            "bye" -> { disconnect(silent = true); ui.value = CtlUi(phase = Phase.ERROR, message = "Сессия завершена владельцем") }
        }
    }

    private fun startPeer(voice: Boolean, av1: Boolean, hevc: Boolean) {
        ui.update { it.copy(phase = Phase.NEGOTIATING, message = "Устанавливаем защищённый канал…") }
        val p = RtcPeer(getApplication(), sig!!, remote, isHost = false, lanOnly = lanOnly, listener = listener(generation), voice = voice)
        peer = p
        viewModelScope.launch {
            delay(25_000)
            if (peer === p && ui.value.phase == Phase.NEGOTIATING) fail("Не удалось согласовать видеоканал")
        }
        viewModelScope.launch { runCatching { p.startOffer(av1, hevc) }.onFailure { if (peer === p) fail("Не удалось начать сессию") } }
    }

    private fun listener(token: Int) = object : RtcPeer.Listener {
        private var timing: com.remotedroid.core.EncoderTiming? = null
        override fun onConnection(state: PeerConnection.PeerConnectionState) {
            viewModelScope.launch {
                if (token != generation) return@launch
                when (state) {
                    PeerConnection.PeerConnectionState.DISCONNECTED,
                    PeerConnection.PeerConnectionState.FAILED -> {
                        if (dropJob?.isActive == true) return@launch
                        timing = null
                        adaptation.reset()
                        ui.value.tools?.microphone(false)
                        ui.update { it.copy(reconnecting = true, access = Access()) }
                        dropJob?.cancel()
                        dropJob = viewModelScope.launch {
                            delay(1800)
                            if (token == generation && ui.value.phase == Phase.LIVE) peer?.recoverRoute()
                            delay(10200)
                            if (token == generation) fail("Соединение потеряно")
                        }
                    }
                    PeerConnection.PeerConnectionState.CONNECTED -> {
                        dropJob?.cancel()
                        val resuming = ui.value.reconnecting
                        ui.update { it.copy(reconnecting = false) }
                        if (resuming && ui.value.phase == Phase.LIVE) setProfile(ui.value.profile)
                    }
                    else -> Unit
                }
            }
        }

        override fun onChannelOpen() {
            viewModelScope.launch {
                if (token != generation) return@launch
                val p = peer ?: return@launch
                if (ui.value.tools != null) return@launch
                ui.update { it.copy(phase = Phase.LIVE, message = null, tools = p.collaboration()) }
                setProfile(ui.value.profile)
                p.startStats { st ->
                    viewModelScope.launch {
                        if (peer === p) {
                            val sample = st.copy(encodeMs = timing?.encodeMs, sendQueueMs = timing?.queueMs)
                            timing = null
                            ui.update { it.copy(stats = sample) }
                            val state = ui.value
                            if (state.automatic && !state.reconnecting) {
                                val next = adaptation.sample(state.profile, sample)
                                if (next != state.profile) setProfile(next)
                                else {
                                    val limit = rate.sample(next, sample)
                                    if (limit != state.ceilingKbps) sendQuality(next, limit)
                                }
                            }
                        }
                    }
                }
            }
        }

        override fun onMessage(msg: Msg) {
            viewModelScope.launch {
                if (token != generation) return@launch
                when (msg) {
                    is Access -> if (BuildConfig.ASSISTED) ui.update { it.copy(access = msg) }
                    is com.remotedroid.core.Share -> ui.value.tools?.receive(msg)
                    is Hello -> {
                        if ("share-v1" in msg.caps) {
                            val large = "files-32" in msg.caps && com.remotedroid.core.canExtendFiles()
                            val streaming = "bulk-v2" in msg.caps
                            val resume = streaming && "resume-v1" in msg.caps
                            val mode = if (resume) "resume-v1" else if (streaming) "bulk-v2" else ""
                            ui.value.tools?.enable(large, streaming, resume)
                            peer?.send(com.remotedroid.core.Share("ready", "v1", if (large) 32 else 0, mode))
                        }
                        ui.update { it.copy(device = msg.device, remoteW = msg.w, remoteH = msg.h) }
                    }
                    is com.remotedroid.core.EncoderTiming -> if (!ui.value.reconnecting &&
                        msg.encodeMs in 0..5000 && (msg.queueMs ?: 0) in 0..5000) timing = msg
                    is DisplayInfo -> ui.update { it.copy(remoteW = msg.w, remoteH = msg.h) }
                    is ErrorMsg -> ui.update { it.copy(message = msg.text) }
                    else -> Unit
                }
            }
        }

        override fun onVideo(track: VideoTrack) {
            viewModelScope.launch { if (token == generation) video.value = track }
        }
    }

    private fun fail(text: String) {
        disconnect(silent = true)
        ui.value = CtlUi(phase = Phase.ERROR, message = text)
    }

    fun disconnect(silent: Boolean = false) {
        generation++
        signals?.cancel()
        signals = null
        adaptation.reset()
        dropJob?.cancel()
        remote.takeIf { it.isNotEmpty() }?.let { sig?.send(Sig("bye", to = it)) }
        ui.value.tools?.close()
        peer?.close(); peer = null
        video.value = null
        sig?.close(); sig = null
        remote = ""
        if (!silent) ui.value = CtlUi()
    }

    override fun onCleared() = disconnect(silent = true)

    // ───────── ввод ─────────

    private var sequence = 0L

    private fun input(command: (String) -> Msg) {
        val state = ui.value
        if (!BuildConfig.ASSISTED || state.reconnecting || state.access.seconds <= 0) return
        val msg = command(state.access.grant)
        peer?.send(msg, fast = msg is Touch && msg.a == TouchAction.MOVE)
    }

    fun touch(action: Int, nx: Float, ny: Float) = input { Touch(action, nx, ny, it, ++sequence) }
    fun pinch(cx: Float, cy: Float, from: Float, to: Float) = input { Pinch(cx, cy, from, to, grant = it) }
    fun scroll(x: Float, y: Float, dx: Float, dy: Float) = input { Scroll(x, y, dx, dy, it) }
    fun global(a: GlobalAction) = input { Global(a, it) }

    fun chooseQuality(profile: Profile?) {
        if (ui.value.phase != Phase.LIVE) return
        adaptation.reset()
        ui.update { it.copy(automatic = profile == null) }
        setProfile(profile ?: ui.value.profile.automaticStart())
    }

    private fun setProfile(p: Profile) {
        rate.reset(p)
        sendQuality(p, p.kbps)
    }

    private fun sendQuality(p: Profile, limit: Int) {
        ui.update { it.copy(profile = p, ceilingKbps = limit) }
        peer?.send(Quality(limit, p.fps, p.scale))
    }

}
