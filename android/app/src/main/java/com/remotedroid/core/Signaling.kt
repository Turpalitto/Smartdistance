package com.remotedroid.core

import io.ktor.server.application.install
import io.ktor.server.cio.CIO
import io.ktor.server.engine.ApplicationEngine
import io.ktor.server.engine.embeddedServer
import io.ktor.server.routing.routing
import io.ktor.server.websocket.WebSockets
import io.ktor.server.websocket.webSocket
import io.ktor.websocket.Frame
import io.ktor.websocket.readText
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.launch
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import kotlin.time.Duration.Companion.seconds

/**
 * Единый формат сигнальных сообщений для ВСЕХ способов подключения
 * (облачный сервер, LAN, хотспот, QR, ссылка).
 *
 * type:
 *   register / registered   — Host получает ID на облачном сервере
 *   connect                 — Controller просит доступ (pass = одноразовый пароль)
 *   accepted / rejected     — решение владельца Host
 *   offer / answer / ice    — WebRTC
 *   bye                     — завершить сессию
 *   error                   — reason: bad_pass | busy | not_found | rate_limited | network
 *   open                    — локальное событие: соединение с сигнальным каналом установлено
 */
@Serializable
data class Sig(
    val type: String,
    val id: String? = null,
    val to: String? = null,
    val from: String? = null,
    val pass: String? = null,
    val name: String? = null,
    val sdp: String? = null,
    val mid: String? = null,
    val idx: Int? = null,
    val cand: String? = null,
    val reason: String? = null,
    val voice: Boolean = false,
    val av1: Boolean = false,
    val hevc: Boolean = false,
)

interface Signaling {
    val inbox: SharedFlow<Sig>
    fun send(sig: Sig)
    fun close()
}

private val sigJson = ProtocolJson

/** Клиент WebSocket (облачный сервер или LAN-Host). Автопереподключение с экспоненциальной паузой. */
class WsSignaling(private val url: String, private val autoReconnect: Boolean = true) : Signaling {
    private val _inbox = MutableSharedFlow<Sig>(extraBufferCapacity = 256)
    override val inbox: SharedFlow<Sig> = _inbox.asSharedFlow()

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val client = OkHttpClient.Builder()
        .followRedirects(false)
        .pingInterval(15, TimeUnit.SECONDS)
        .connectTimeout(6, TimeUnit.SECONDS)
        .build()

    @Volatile private var ws: WebSocket? = null
    @Volatile private var closed = false
    private var backoff = 1

    fun open() {
        if (closed) return
        ws = client.newWebSocket(Request.Builder().url(url).build(), object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                backoff = 1
                _inbox.tryEmit(Sig("open"))
            }

            override fun onMessage(webSocket: WebSocket, text: String) {
                runCatching { sigJson.decodeFromString(Sig.serializer(), text) }
                    .onSuccess { _inbox.tryEmit(it) }
            }

            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) = lost()
            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) = lost()
        })
    }

    private fun lost() {
        if (closed) return
        _inbox.tryEmit(Sig("error", reason = "network"))
        if (autoReconnect) scope.launch {
            delay(backoff.seconds)
            backoff = (backoff * 2).coerceAtMost(15)
            open()
        }
    }

    override fun send(sig: Sig) {
        ws?.send(sigJson.encodeToString(Sig.serializer(), sig))
    }

    override fun close() {
        closed = true
        scope.coroutineContext[kotlinx.coroutines.Job]?.cancel()
        ws?.close(1000, null)
        client.dispatcher.executorService.shutdown()
    }
}

/**
 * LAN-сигналинг: Host сам поднимает WebSocket-сервер. Интернет не нужен.
 * Работает в одной Wi-Fi сети, в хотспоте и в Wi-Fi Direct группе (адрес владельца группы).
 */
class LanServer(private val port: Int = DEFAULT_PORT) : Signaling {
    companion object { const val DEFAULT_PORT = 48620 }

    private val _inbox = MutableSharedFlow<Sig>(extraBufferCapacity = 256)
    override val inbox: SharedFlow<Sig> = _inbox.asSharedFlow()
    private val peers = ConcurrentHashMap<String, io.ktor.server.websocket.DefaultWebSocketServerSession>()
    private var engine: ApplicationEngine? = null

    fun start(): Int {
        engine = embeddedServer(CIO, port = port) {
            install(WebSockets) { pingPeriodMillis = 15_000; maxFrameSize = 65536 }
            routing {
                webSocket("/ws") {
                    val sid = UUID.randomUUID().toString().take(8)
                    peers[sid] = this
                    try {
                        for (frame in incoming) {
                            if (frame !is Frame.Text) continue
                            runCatching { sigJson.decodeFromString(Sig.serializer(), frame.readText()) }
                                .onSuccess { _inbox.tryEmit(it.copy(from = sid)) } // from подставляем сами: клиенту не верим
                        }
                    } finally {
                        peers.remove(sid)
                        _inbox.tryEmit(Sig("bye", from = sid))
                    }
                }
            }
        }.start(wait = false)
        return port
    }

    override fun send(sig: Sig) {
        peers[sig.to]?.outgoing?.trySend(Frame.Text(sigJson.encodeToString(Sig.serializer(), sig)))
    }

    override fun close() {
        engine?.stop(200, 500)
        peers.clear()
    }
}
