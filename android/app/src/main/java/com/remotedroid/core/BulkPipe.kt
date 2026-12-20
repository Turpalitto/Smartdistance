package com.remotedroid.core

import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.io.*
import java.nio.ByteBuffer
import java.security.MessageDigest
import java.util.UUID

const val BULK_MAX = 16L * 1024 * 1024 * 1024
private const val BLOCK = 15 * 1024
private const val WINDOW = 12L * BLOCK
private const val HEADER = 25
private const val OFFER = 1
private const val ACCEPT = 2
private const val PART = 3
private const val ACK = 4
private const val END = 5
private const val DONE = 6
private const val CANCEL = 7
private const val HOLD = 8

enum class BulkPhase { IDLE, ASK, WAIT, SEND, RECEIVE, VERIFY }
data class BulkState(
    val phase: BulkPhase = BulkPhase.IDLE,
    val id: UUID = UUID(0, 0), val name: String = "", val size: Long = 0,
    val offset: Long = 0, val held: Boolean = false, val notice: String = "",
)

// One serial IO worker per session. A bounded mailbox and ACK window keep heap usage
// independent of file size. All provider access happens away from the UI thread.
class BulkPipe(private val transmit: (ByteArray) -> Boolean) {
    private val current = MutableStateFlow(BulkState())
    val state = current.asStateFlow()
    private var s: BulkState
        get() = current.value
        set(value) { current.value = value }
    private val jobs = Channel<() -> Unit>(48)
    private var source: (() -> InputStream)? = null
    private var input: DataInputStream? = null
    private var output: OutputStream? = null
    private val digest = MessageDigest.getInstance("SHA-256")
    private var confirmed = 0L
    private val worker = CoroutineScope(Dispatchers.IO + SupervisorJob()).launch {
        try {
            while (isActive) {
                val task = if (s.phase == BulkPhase.IDLE) jobs.receive()
                    else withTimeoutOrNull(if (s.held) 300000L else 90000L) { jobs.receive() }
                try {
                    if (task == null) stop("Время ожидания истекло") else task()
                } catch (e: CancellationException) { throw e }
                catch (_: Exception) { stop("Передача прервана. Проверьте соединение и место на диске.") }
            }
        } finally {
            jobs.cancel()
            clear("Канал закрыт")
        }
    }

    private fun enqueue(task: () -> Unit) {
        if (!jobs.trySend(task).isSuccess) close()
    }
    fun close() { worker.cancel() }
    fun cancel(id: UUID) = enqueue { if (id == s.id) stop("Передача отменена") }
    private fun clear(text: String) {
        runCatching { input?.close() }
        runCatching { output?.close() }
        input = null
        source = null
        output = null
        digest.reset()
        confirmed = 0L
        s = BulkState(notice = text)
    }
    private fun stop(reason: String) {
        if (s.phase != BulkPhase.IDLE) runCatching { send(CANCEL) }
        val partial = if (output != null) " Удалите незавершённый файл." else ""
        clear(reason + partial)
    }
    private fun safe(name: String) = name.replace(Regex("[^\\p{L}\\p{N}_. ()-]"), "_")
        .trim(' ', '.').take(100).ifBlank { "file.bin" }

    private fun send(op: Int, n: Long = 0, data: ByteArray = byteArrayOf(), id: UUID = s.id) {
        val frame = ByteBuffer.allocate(HEADER + data.size).put(op.toByte())
            .putLong(id.mostSignificantBits).putLong(id.leastSignificantBits).putLong(n).put(data)
        check(transmit(frame.array()))
    }

    fun offer(name: String, length: Long, open: () -> InputStream) = enqueue {
        if (s.phase != BulkPhase.IDLE || length !in 1..BULK_MAX) return@enqueue
        source = open
        s = BulkState(BulkPhase.WAIT, UUID.randomUUID(), safe(name), length)
        send(OFFER, length, s.name.toByteArray())
    }
    fun accept(id: UUID, open: () -> OutputStream) = enqueue {
        if (s.phase != BulkPhase.ASK || s.id != id) return@enqueue
        output = BufferedOutputStream(open(), 65536)
        s = s.copy(phase = BulkPhase.RECEIVE)
        send(ACCEPT)
    }
    fun pause(id: UUID, value: Boolean) = enqueue {
        if (s.phase != BulkPhase.SEND || s.id != id || s.held == value) return@enqueue
        s = s.copy(held = value)
        send(HOLD, if (value) 1 else 0)
        if (!value) pump()
    }

    private fun pump() {
        val reader = requireNotNull(input)
        var pos = s.offset
        while (pos < s.size && pos - confirmed < WINDOW && !s.held) {
            val part = ByteArray(minOf(BLOCK.toLong(), s.size - pos).toInt())
            reader.readFully(part)
            digest.update(part)
            send(PART, pos, part)
            pos += part.size
        }
        s = s.copy(offset = pos)
        if (pos == s.size) {
            check(reader.read() == -1)
            reader.close()
            input = null
            s = s.copy(phase = BulkPhase.VERIFY)
            send(END, pos, digest.digest())
        }
    }

    fun receive(bytes: ByteArray) {
        if (bytes.size !in HEADER..HEADER+BLOCK) return
        enqueue {
            val buf = ByteBuffer.wrap(bytes)
            val op = buf.get().toInt()
            val id = UUID(buf.long, buf.long)
            val n = buf.long
            if (op == OFFER) {
                if (s.phase != BulkPhase.IDLE || n !in 1..BULK_MAX || buf.remaining() !in 1..400) {
                    send(CANCEL, id = id)
                } else {
                    val name = String(bytes, HEADER, buf.remaining(), Charsets.UTF_8)
                    s = BulkState(BulkPhase.ASK, id, safe(name), n)
                }
                return@enqueue
            }
            if (s.phase == BulkPhase.IDLE || id != s.id) return@enqueue
            if (op == CANCEL) {
                clear(if (output == null) "Передача отменена" else "Передача отменена. Удалите неполный файл.")
                return@enqueue
            }
            when (s.phase) {
                BulkPhase.WAIT -> if (op == ACCEPT) {
                    input = DataInputStream(BufferedInputStream(requireNotNull(source).invoke(), 65536))
                    s = s.copy(phase = BulkPhase.SEND)
                    pump()
                }
                BulkPhase.SEND -> if (op == ACK) {
                    check(n > confirmed && n <= s.offset && n % BLOCK == 0L)
                    confirmed = n
                    pump()
                }
                BulkPhase.RECEIVE -> when (op) {
                    HOLD -> s = s.copy(held = n == 1L)
                    PART -> {
                        val len = buf.remaining()
                        check(n == s.offset && len > 0 && len.toLong() == minOf(BLOCK.toLong(), s.size - n))
                        requireNotNull(output).write(bytes, HEADER, len)
                        digest.update(bytes, HEADER, len)
                        val next = n + len
                        s = s.copy(offset = next)
                        if (next % (WINDOW / 2) == 0L) send(ACK, next)
                    }
                    END -> {
                        check(n == s.size && s.offset == n && buf.remaining() == 32)
                        if (!MessageDigest.isEqual(bytes.copyOfRange(HEADER, bytes.size), digest.digest())) {
                            stop("SHA-256 не совпал.")
                            return@enqueue
                        }
                        requireNotNull(output).close()
                        output = null
                        send(DONE, n)
                        clear("Файл сохранён · SHA-256 совпал")
                    }
                    else -> stop("Неверная последовательность блоков.")
                }
                BulkPhase.VERIFY -> if (op == DONE && n == s.size) clear("Доставка подтверждена · SHA-256 совпал")
                else -> Unit
            }
        }
    }
}
