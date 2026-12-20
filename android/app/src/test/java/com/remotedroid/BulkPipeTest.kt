package com.remotedroid

import com.remotedroid.core.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import org.junit.Assert.*
import org.junit.Test
import java.io.*
import java.security.MessageDigest
import java.util.concurrent.atomic.AtomicBoolean

class BulkPipeTest {
    private suspend fun BulkPipe.await(test: (BulkState) -> Boolean) = withTimeout(180000) { state.first(test) }

    @Test fun streamsAcross32BitBoundary() = runBlocking {
        val size = if (System.getenv("SD_LARGE_TEST") == "1") (1L shl 32) + 17 else 5L*1024*1024 + 17
        val path = File.createTempFile("sd-transfer-", ".bin")
        val opened = AtomicBoolean(false)
        val hash = MessageDigest.getInstance("SHA-256")
        lateinit var receiver: BulkPipe
        val sender = BulkPipe { receiver.receive(it); true }
        receiver = BulkPipe { sender.receive(it); true }
        try {
            sender.offer("test.bin", size) {
                opened.set(true)
                object : InputStream() {
                    var cursor = 0L
                    override fun read(): Int { check(cursor == size); return -1 }
                    override fun read(b: ByteArray, off: Int, len: Int): Int {
                        val count = minOf(size-cursor, len.toLong()).toInt()
                        if (count == 0) return -1
                        b.fill((cursor ushr 16).toByte(), off, off+count)
                        hash.update(b, off, count)
                        cursor += count
                        return count
                    }
                }
            }
            val offer = receiver.await { it.phase == BulkPhase.ASK }
            assertEquals(size, offer.size)
            assertFalse(opened.get())
            receiver.accept(offer.id) { path.outputStream() }
            val sent = sender.await { it.notice.isNotBlank() }
            assertTrue(sent.notice, sent.notice.contains("SHA-256"))
            assertTrue(receiver.await { it.notice.isNotBlank() }.notice.contains("совпал"))
            assertEquals(size, path.length())
            val stored = MessageDigest.getInstance("SHA-256")
            path.inputStream().use { file ->
                val buffer = ByteArray(65536)
                while (true) {
                    val n = file.read(buffer)
                    if (n < 0) break
                    stored.update(buffer, 0, n)
                }
            }
            assertArrayEquals(hash.digest(), stored.digest())
            println("Verified ${path.length()} bytes with JVM heap ceiling ${Runtime.getRuntime().maxMemory()}")
        } finally { sender.close(); receiver.close(); path.delete() }
        Unit
    }

    @Test fun corruptFrameNeverConfirmsDelivery() = runBlocking {
        lateinit var receiver: BulkPipe
        val sender = BulkPipe {
            if (it[0].toInt() == 3) it[25] = 77
            receiver.receive(it); true
        }
        receiver = BulkPipe { sender.receive(it); true }
        try {
            sender.offer("test", 42) { ByteArrayInputStream(ByteArray(42)) }
            val offer = receiver.await { it.phase == BulkPhase.ASK }
            receiver.accept(offer.id) { ByteArrayOutputStream() }
            assertTrue(receiver.await { it.notice.isNotEmpty() }.notice.contains("не совпал"))
            assertFalse(sender.await { it.notice.isNotEmpty() }.notice.contains("подтверждена"))
        } finally { sender.close(); receiver.close() }
    }

    @Test fun boundedWindowAndPause() = runBlocking {
        val acks = java.util.concurrent.ConcurrentLinkedQueue<ByteArray>()
        lateinit var receiver: BulkPipe
        val sender = BulkPipe { receiver.receive(it); true }
        receiver = BulkPipe { if (it[0].toInt() == 4) acks.add(it) else sender.receive(it); true }
        try {
            val size = 1024*1024
            sender.offer("pause",size.toLong()) { ByteArrayInputStream(ByteArray(size)) }
            val id = receiver.await { it.phase == BulkPhase.ASK }.id
            receiver.accept(id) { ByteArrayOutputStream() }
            val first = sender.await { it.offset > 0 }
            assertEquals(12L*15360, first.offset)
            sender.pause(id, true)
            receiver.await { it.held }
            while (acks.isNotEmpty()) sender.receive(acks.remove())
            sender.pause(id, false)
            assertTrue(sender.await { it.offset > first.offset }.offset <= 2*first.offset)
            sender.cancel(id)
            receiver.await { it.phase == BulkPhase.IDLE }
        } finally { sender.close(); receiver.close() }
        Unit
    }
}
