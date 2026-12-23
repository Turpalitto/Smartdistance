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
private const val REQUEST_PREFIX = 9
private const val PREFIX_HASH = 10
private const val READY = 11

data class BulkItem(val name: String, val size: Long, val open: () -> InputStream)

enum class BulkPhase { IDLE, ASK, WAIT, SEND, RECEIVE, VERIFY, CHECK, COPY }
data class BulkState(
    val phase: BulkPhase = BulkPhase.IDLE,
    val id: UUID = UUID(0, 0), val name: String = "", val size: Long = 0,
    val position: Int = 0, val total: Int = 0,
    val offset: Long = 0, val resumable: Boolean = false, val held: Boolean = false, val notice: String = "",
)

// One serial IO worker per session. A bounded mailbox and ACK window keep heap usage
// independent of file size. All provider access happens away from the UI thread.
class BulkPipe(private val transmit: (ByteArray) -> Boolean) {
    @Volatile internal var allowResume = true
    private val current = MutableStateFlow(BulkState())
    val state = current.asStateFlow()
    private var s: BulkState
        get() = current.value
        set(value) { current.value = value }
    private val jobs = Channel<() -> Unit>(48)
    private var batch = emptyList<BulkItem>()
    private var completion: CompletableDeferred<Unit>? = null
    private var source: (() -> InputStream)? = null
    private var input: DataInputStream? = null
    private var output: OutputStream? = null
    private val digest = MessageDigest.getInstance("SHA-256")
    private var confirmed = 0L
    private var partial: (() -> InputStream)? = null
    private var destination: (() -> OutputStream)? = null
    @Volatile private var cancelled: UUID? = null
    private val worker = CoroutineScope(Dispatchers.IO + SupervisorJob()).launch {
        try {
            while (isActive) {
                val task = if (s.phase == BulkPhase.IDLE) jobs.receive()
                    else withTimeoutOrNull(when {
                        s.phase == BulkPhase.CHECK -> 900000L
                        s.held || s.phase == BulkPhase.ASK || s.phase == BulkPhase.WAIT -> 300000L
                        else -> 90000L
                    }) { jobs.receive() }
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
    fun cancel(id: UUID) {
        if (id == s.id) cancelled = id
        enqueue { if (id == s.id) stop("Передача отменена") }
    }
    private fun clear(text: String, advance: Boolean = false) {
        runCatching { input?.close() }
        runCatching { output?.close() }
        input = null
        source = null
        partial = null
        destination = null
        output = null
        digest.reset()
        confirmed = 0L
        if (advance && s.position < batch.size && cancelled != s.id && workerActive()) {
            begin(s.position)
            return
        }
        cancelled = null
        batch = emptyList()
        completion?.complete(Unit)
        completion = null
        s = BulkState(notice = text)
    }
    private fun stop(reason: String) {
        if (s.phase != BulkPhase.IDLE) runCatching { send(CANCEL) }
        val partial = when {
            output == null -> ""
            !s.resumable || s.offset == s.size -> " Удалите незавершённый документ."
            else -> " Сохраните неполный файл для докачки."
        }
        clear(reason + partial)
    }
    private fun safe(name: String) = name.replace(Regex("[^\\p{L}\\p{N}_. ()-]"), "_")
        .trim(' ', '.').take(100).ifBlank { "file.bin" }

    private fun send(op: Int, n: Long = 0, data: ByteArray = byteArrayOf(), id: UUID = s.id) {
        val frame = ByteBuffer.allocate(HEADER + data.size).put(op.toByte())
            .putLong(id.mostSignificantBits).putLong(id.leastSignificantBits).putLong(n).put(data)
        check(transmit(frame.array()))
    }

    private fun workerActive() = worker.isActive

    fun offer(name: String, length: Long, open: () -> InputStream) {
        offerBatch(listOf(BulkItem(name, length, open)))
    }

    // The returned deferred also owns the lifetime of a staged ZIP.
    fun offerBatch(items: List<BulkItem>): Deferred<Unit> {
        require(items.size in 1..1000 && items.all { it.size in 1..BULK_MAX })
        val snapshot = items.toList()
        val done = CompletableDeferred<Unit>()
        val registration = worker.invokeOnCompletion { done.complete(Unit) }
        done.invokeOnCompletion { registration.dispose() }
        enqueue {
            if (s.phase != BulkPhase.IDLE) done.completeExceptionally(IllegalStateException("Канал занят"))
            else {
                batch = snapshot
                completion = done
                begin(0)
            }
        }
        return done
    }

    private fun begin(index: Int) {
        val item = batch[index]
        source = item.open
        s = BulkState(BulkPhase.WAIT, UUID.randomUUID(), safe(item.name), item.size,
            position = index + 1, total = batch.size)
        send(OFFER, item.size, s.name.toByteArray())
    }
    fun accept(id: UUID, open: () -> OutputStream) = enqueue {
        if (s.phase != BulkPhase.ASK || s.id != id) return@enqueue
        output = BufferedOutputStream(open(), 65536)
        s = s.copy(phase = BulkPhase.RECEIVE)
        send(ACCEPT)
    }
    fun resume(id: UUID, length: () -> Long, prefix: () -> InputStream, create: () -> OutputStream) = enqueue {
        if (s.phase != BulkPhase.ASK || s.id != id || !s.resumable) return@enqueue
        val count = length()
        if (count !in 1 until s.size) {
            stop("Нужен неполный файл с известным размером.")
            return@enqueue
        }
        partial = prefix
        destination = create
        s = s.copy(phase = BulkPhase.CHECK, offset = count)
        send(REQUEST_PREFIX, count)
    }

    // Only the sender publishes a hash. The receiver never sends local document bytes or hashes.
    private fun scan(reader: DataInputStream, count: Long, include: Boolean): ByteArray {
        val checkHash = MessageDigest.getInstance("SHA-256")
        val block = ByteArray(128 * 1024)
        var left = count
        while (left > 0) {
            check(worker.isActive && cancelled != s.id)
            val len = minOf(left, block.size.toLong()).toInt()
            reader.readFully(block, 0, len)
            checkHash.update(block, 0, len)
            if (include) {
                digest.update(block, 0, len)
                output?.write(block, 0, len)
            }
            left -= len
        }
        return checkHash.digest()
    }

    private fun restore(expected: ByteArray) {
        fun matches(copy: Boolean) = DataInputStream(requireNotNull(partial).invoke()).use {
            MessageDigest.isEqual(scan(it, s.offset, copy), expected) && it.read() == -1
        }
        if (!matches(false)) {
            stop("Начало файла не совпало. Повторите с правильным документом.")
            return
        }
        s = s.copy(phase = BulkPhase.COPY)
        output = BufferedOutputStream(requireNotNull(destination).invoke(), 65536)
        check(matches(true))
        confirmed = s.offset
        s = s.copy(phase = BulkPhase.RECEIVE)
        send(READY, s.offset)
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
        if (bytes[0].toInt() == CANCEL) {
            val frame = ByteBuffer.wrap(bytes)
            val id = UUID(frame.getLong(1), frame.getLong(9))
            if (s.id == id) cancelled = id
        }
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
                    s = BulkState(BulkPhase.ASK, id, safe(name), n, resumable = allowResume)
                }
                return@enqueue
            }
            if (s.phase == BulkPhase.IDLE || id != s.id) return@enqueue
            if (op == CANCEL) {
                clear(if (output == null || !s.resumable) "Передача отменена" else "Передача отменена. Можно повторить с докачкой.")
                return@enqueue
            }
            when (s.phase) {
                BulkPhase.WAIT -> if (op == ACCEPT || op == REQUEST_PREFIX) {
                    check(!buf.hasRemaining() && (if (op == ACCEPT) n == 0L else allowResume && n in 1 until s.size))
                    input = DataInputStream(BufferedInputStream(requireNotNull(source).invoke(), 65536))
                    if (op == REQUEST_PREFIX) {
                        s = s.copy(phase = BulkPhase.CHECK, offset = n)
                        send(PREFIX_HASH, n, scan(requireNotNull(input), n, true))
                    } else {
                        s = s.copy(phase = BulkPhase.SEND)
                        pump()
                    }
                }
                BulkPhase.CHECK -> {
                    check(n == s.offset)
                    if (input != null) {
                        check(op == READY && !buf.hasRemaining())
                        confirmed = n
                        s = s.copy(phase = BulkPhase.SEND)
                        pump()
                    } else {
                        check(op == PREFIX_HASH && buf.remaining() == 32)
                        restore(bytes.copyOfRange(HEADER, bytes.size))
                    }
                }
                BulkPhase.SEND -> if (op == ACK) {
                    check(n > confirmed && n <= s.offset && (n - confirmed) % BLOCK == 0L)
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
                        if (next - confirmed == WINDOW / 2) {
                            confirmed = next
                            send(ACK, next)
                        }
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
                BulkPhase.VERIFY -> if (op == DONE && n == s.size) clear("Доставка подтверждена · SHA-256 совпал", advance = true)
                else -> Unit
            }
        }
    }
}
