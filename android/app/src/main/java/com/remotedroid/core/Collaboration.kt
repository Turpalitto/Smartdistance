package com.remotedroid.core

import androidx.compose.runtime.*
import kotlinx.coroutines.*
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import java.security.MessageDigest
import java.util.Base64
import java.util.UUID

@Serializable @SerialName("share-v1")
data class Share(val op: String, val id: String, val n: Int = 0, val data: String = "") : Msg

enum class Stage { REQUEST, WAIT, SEND, RECEIVE, READY, BOARD }
data class Transfer(val id: String, val name: String, val size: Int, val board: Boolean,
                    val stage: Stage, val offset: Int = 0)
data class Line(val points: List<Int>, val mine: Boolean)

const val FILE_LIMIT = 8 * 1024 * 1024
const val EXTENDED_LIMIT = 32 * 1024 * 1024
internal fun canExtendFiles() = Runtime.getRuntime().maxMemory() >= 256L * 1024 * 1024
private const val CHUNK = 4096
private const val WINDOW = 8 * CHUNK

// One transfer per session, on the main dispatcher. Acknowledgements bound the SCTP queue.
class Collaboration(
    val voice: Boolean,
    private val setMic: (Boolean) -> Boolean,
    private val changed: () -> Unit,
    private val send: (Share) -> Unit,
    dispatcher: CoroutineDispatcher = Dispatchers.Main.immediate,
    private val video: ((Boolean) -> Boolean)? = null,
    val bulk: BulkPipe? = null,
) {
    val scope = CoroutineScope(SupervisorJob() + dispatcher)
    var mic by mutableStateOf(false)
        private set
    var enabled by mutableStateOf(false)
        private set
    var transfer by mutableStateOf<Transfer?>(null)
        private set
    var notice by mutableStateOf("")
    val lines = mutableStateListOf<Line>()
    private var bytes: ByteArray? = null
    private var acknowledged = 0
    private var digest = MessageDigest.getInstance("SHA-256")
    private var timer: Job? = null
    private var closed = false

    val canPause get() = video != null
    var paused by mutableStateOf(false)
        private set
    fun pause(value: Boolean): Boolean {
        if (closed) return false
        if (video == null || paused == value) return true
        if (!video.invoke(!value)) {
            notice = "Не удалось изменить показ"
            return false
        }
        paused = value
        changed()
        return true
    }
    var extended by mutableStateOf(false)
        private set
    val limit get() = if (extended) EXTENDED_LIMIT else FILE_LIMIT
    var held by mutableStateOf(false)
        private set
    @Volatile var streaming = false
        private set
    fun enable(large: Boolean = false, stream: Boolean = false, resume: Boolean = false) {
        if (closed || enabled) return
        bulk?.allowResume = stream && resume
        streaming = stream && bulk != null
        extended = large
        enabled = true
    }
    fun hold(value: Boolean) {
        val t = transfer ?: return
        if (!extended || held == value || t.stage != Stage.SEND || t.offset == t.size) return
        held = value
        send(Share(if (held) "hold" else "resume", t.id))
        if (held) deadline() else pump(t)
    }
    fun microphone(on: Boolean) {
        if (closed || !voice) return
        mic = setMic(on)
        changed()
    }
    fun close() {
        if (closed) return
        microphone(false)
        streaming = false
        bulk?.close()
        closed = true
        enabled = false
        clear("")
        scope.cancel()
    }
    private fun deadline() {
        timer?.cancel()
        timer = scope.launch { delay(if (held) 300000L else 60000L); cancelTransfer("Время ожидания истекло") }
    }
    private fun clear(text: String) {
        timer?.cancel()
        val hadRequest = transfer?.stage == Stage.REQUEST
        transfer = null
        if (hadRequest) changed()
        lines.clear()
        bytes = null
        digest.reset()
        held = false
        acknowledged = 0
        notice = text
    }
    fun cancelTransfer(reason: String = "") {
        transfer?.let { send(Share("cancel", it.id)) }
        clear(reason)
    }
    private fun safe(s: String) = s.replace(Regex("[^\\p{L}\\p{N}_. ()-]"), "_")
        .trim(' ', '.').take(100).ifBlank { "document.bin" }

    fun offer(name: String, content: ByteArray, board: Boolean = false) {
        if (!enabled || transfer != null || content.size !in 1..(if (board) FILE_LIMIT else limit)) return
        val id = UUID.randomUUID().toString()
        bytes = content
        notice = ""
        transfer = Transfer(id, safe(name), content.size, board, Stage.WAIT)
        deadline()
        send(Share(if (board) "frame" else "offer", id, content.size, safe(name)))
    }
    fun accept(id: String) {
        val t = transfer?.takeIf { it.id == id && it.stage == Stage.REQUEST } ?: return
        bytes = ByteArray(t.size)
        transfer = t.copy(stage = Stage.RECEIVE)
        changed()
        deadline()
        send(Share("accept", id))
    }
    fun content(id: String): ByteArray? = bytes?.takeIf {
        transfer?.let { t -> t.id == id && t.stage in listOf(Stage.READY, Stage.BOARD) } == true
    }
    private fun pump(t: Transfer) {
        val data = bytes ?: return
        var pos = t.offset
        while (pos < t.size && pos < acknowledged + WINDOW) {
            val end = minOf(t.size, pos + CHUNK)
            val chunk = data.copyOfRange(pos, end)
            digest.update(chunk)
            send(Share("part", t.id, pos, Base64.getEncoder().encodeToString(chunk)))
            pos = end
        }
        transfer = t.copy(stage = Stage.SEND, offset = pos)
        if (pos == t.size) send(Share("end", t.id, pos, Base64.getEncoder().encodeToString(digest.digest())))
        deadline()
    }
    fun receive(m: Share) {
        if (!enabled || m.id.length != 36 || m.data.length > 5600) return
        val t = transfer
        if (m.op == "offer" || m.op == "frame") {
            if (t != null || m.n !in 1..(if (m.op == "frame") FILE_LIMIT else limit) || m.data.length > 100) {
                send(Share("cancel", m.id))
                return
            }
            transfer = Transfer(m.id, safe(m.data), m.n, m.op == "frame", Stage.REQUEST)
            changed()
            notice = ""
            deadline()
            return
        }
        if (t == null || m.id != t.id) return
        if (m.op == "cancel") {
            if (t.stage != Stage.READY) clear("Обмен завершён")
            return
        }
        when (t.stage) {
            Stage.WAIT -> if (m.op == "accept") pump(t)
            Stage.SEND -> when {
                m.op == "ack" && m.n > acknowledged && m.n <= t.offset && t.offset < t.size -> {
                    acknowledged = m.n
                    if (!held) pump(t)
                }
                m.op == "done" && t.offset == t.size -> {
                    timer?.cancel()
                    if (t.board) transfer = t.copy(stage = Stage.BOARD) else clear("Доставка подтверждена")
                }
            }
            Stage.RECEIVE -> {
                if (extended && (m.op == "hold" || m.op == "resume")) {
                    held = m.op == "hold"
                    deadline()
                    return
                }
                fun bad() = cancelTransfer("Ошибка проверки данных")
                if (m.n != t.offset) return bad()
                if (m.op == "end") {
                    if (t.offset != t.size || m.data != Base64.getEncoder().encodeToString(digest.digest())) return bad()
                    timer?.cancel()
                    transfer = t.copy(stage = if (t.board) Stage.BOARD else Stage.READY)
                    send(Share("done", t.id))
                } else if (m.op == "part") {
                    val part = runCatching { Base64.getDecoder().decode(m.data) }.getOrNull() ?: return bad()
                    if (part.isEmpty() || part.size != minOf(t.size - m.n, CHUNK)) return bad()
                    part.copyInto(bytes ?: return bad(), m.n)
                    digest.update(part)
                    val next = t.offset + part.size
                    transfer = t.copy(offset = next)
                    if (next % (WINDOW / 2) == 0) send(Share("ack", t.id, next))
                    deadline()
                } else bad()
            }
            Stage.BOARD -> when (m.op) {
                "line" -> if (m.data.length <= 1600) {
                    val points = m.data.split(',').map { it.toIntOrNull() ?: return }
                    line(points, false)
                }
                "undo" -> undo(false)
            }
            else -> Unit
        }
    }
    fun line(points: List<Int>, mine: Boolean = true) {
        val t = transfer?.takeIf { it.stage == Stage.BOARD } ?: return
        if (points.size !in 4..256 || points.size % 2 != 0 || points.any { it !in 0..10000 }) return
        if (lines.count { it.mine == mine } >= 64) return
        lines.add(Line(points.toList(), mine))
        if (mine) send(Share("line", t.id, data = points.joinToString(",")))
    }
    fun undo(mine: Boolean = true) {
        val t = transfer ?: return
        val index = lines.indexOfLast { it.mine == mine }
        if (index >= 0) {
            lines.removeAt(index)
            if (mine) send(Share("undo", t.id))
        }
    }
}
