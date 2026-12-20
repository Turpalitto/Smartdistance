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

    @Test fun resumeUnalignedPrefixWithoutRetransmission() = runBlocking {
        val count = if (System.getenv("SD_LARGE_TEST") == "1") (1L shl 32) + 17 else 65539L
        val tail = ByteArray(1048583) { it.toByte() }
        val original = File.createTempFile("sd-partial-", ".bin")
        val saved = File.createTempFile("sd-final-", ".bin")
        var sent = 0L
        lateinit var receiver: BulkPipe
        val sender = BulkPipe {
            if (it[0].toInt() == 3) sent += it.size - 25
            receiver.receive(it)
            true
        }
        receiver = BulkPipe { sender.receive(it); true }
        try {
            RandomAccessFile(original, "rw").use {
                it.seek(count - 1)
                it.write(72)
            }
            sender.offer("resume.bin", count + tail.size) {
                SequenceInputStream(original.inputStream(), tail.inputStream())
            }
            val offer = receiver.await { it.resumable }
            receiver.resume(offer.id, original::length, original::inputStream, saved::outputStream)
            val result = sender.await { it.notice.isNotBlank() }
            assertTrue(result.notice, result.notice.contains("подтверждена"))
            assertEquals(tail.size.toLong(), sent)
            assertEquals(count, original.length())
            assertEquals(count + tail.size, saved.length())
            RandomAccessFile(saved, "r").use {
                it.seek(count - 1)
                assertEquals(72, it.read())
                val bytes = ByteArray(tail.size)
                it.readFully(bytes)
                assertArrayEquals(tail, bytes)
            }
            println("Resumed at $count bytes, sent $sent bytes of file content")
        } finally {
            sender.close()
            receiver.close()
            original.delete()
            saved.delete()
        }
        Unit
    }

    @Test fun mismatchedPrefixNeverOpensDestinationOrSendsTail() = runBlocking {
        val wrote = AtomicBoolean()
        val sent = AtomicBoolean()
        lateinit var receiver: BulkPipe
        val sender = BulkPipe {
            if (it[0].toInt() == 3) sent.set(true)
            receiver.receive(it)
            true
        }
        receiver = BulkPipe { sender.receive(it); true }
        try {
            sender.offer("same.bin", 50) { ByteArray(50).inputStream() }
            receiver.resume(receiver.await { it.resumable }.id, { 11 }, { ByteArray(11) { 1 }.inputStream() }) {
                wrote.set(true)
                ByteArrayOutputStream()
            }
            assertTrue(receiver.await { it.notice.isNotBlank() }.notice.contains("не совпало"))
            sender.await { it.phase == BulkPhase.IDLE }
            assertFalse(wrote.get())
            assertFalse(sent.get())
        } finally { sender.close(); receiver.close() }
    }

    @Test fun closedSessionCanBeResumedWithNewConsent() = runBlocking {
        val data = ByteArray(500001) { (it * 17).toByte() }
        val first = ByteArrayOutputStream()
        lateinit var oldReceiver: BulkPipe
        val oldSender = BulkPipe { oldReceiver.receive(it); true }
        oldReceiver = BulkPipe { if (it[0].toInt() != 4) oldSender.receive(it); true }
        try {
            oldSender.offer("movie", data.size.toLong()) { data.inputStream() }
            oldReceiver.accept(oldReceiver.await { it.resumable }.id) { first }
            oldReceiver.await { it.offset == 12L * 15360 }
        } finally { oldSender.close(); oldReceiver.close() }
        oldReceiver.await { it.notice == "Канал закрыт" }
        assertEquals(12 * 15360, first.size())

        val result = ByteArrayOutputStream()
        val opened = AtomicBoolean()
        lateinit var receiver: BulkPipe
        val sender = BulkPipe { receiver.receive(it); true }
        receiver = BulkPipe { sender.receive(it); true }
        try {
            sender.offer("movie", data.size.toLong()) { opened.set(true); data.inputStream() }
            val offer = receiver.await { it.resumable }
            assertFalse(opened.get())
            receiver.resume(offer.id, { first.size().toLong() }, { first.toByteArray().inputStream() }) { result }
            assertTrue(sender.await { it.notice.isNotBlank() }.notice.contains("подтверждена"))
            assertArrayEquals(data, result.toByteArray())
        } finally { sender.close(); receiver.close() }
    }

    @Test fun legacySessionOnlyAllowsFreshDownload() = runBlocking {
        lateinit var receiver: BulkPipe
        val sender = BulkPipe { receiver.receive(it); true }
        receiver = BulkPipe { sender.receive(it); true }
        sender.allowResume = false
        receiver.allowResume = false
        try {
            sender.offer("legacy", 3) { byteArrayOf(1, 2, 3).inputStream() }
            val offer = receiver.await { it.phase == BulkPhase.ASK }
            assertFalse(offer.resumable)
            val saved = ByteArrayOutputStream()
            receiver.accept(offer.id) { saved }
            assertTrue(sender.await { it.notice.isNotBlank() }.notice.contains("подтверждена"))
            assertArrayEquals(byteArrayOf(1, 2, 3), saved.toByteArray())
        } finally { sender.close(); receiver.close() }
    }
}
