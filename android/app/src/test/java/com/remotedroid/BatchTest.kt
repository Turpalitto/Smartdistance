package com.remotedroid

import com.remotedroid.core.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import org.junit.Assert.*
import org.junit.Test
import java.io.*
import java.util.zip.ZipFile

class BatchTest {
    private fun transfer(reject: Boolean) = runBlocking {
        lateinit var receiver: BulkPipe
        val sender = BulkPipe { receiver.receive(it); true }
        receiver = BulkPipe { sender.receive(it); true }
        try {
            withTimeout(10000) {
                val opened = mutableListOf<Int>()
                val done = sender.offerBatch((1..3).map { n ->
                    BulkItem("$n.bin", 1) { opened.add(n); byteArrayOf(n.toByte()).inputStream() }
                })
                val outputs = mutableListOf<ByteArrayOutputStream>()
                for (n in 1..3) {
                    val offer = receiver.state.first { it.phase == BulkPhase.ASK && it.name == "$n.bin" }
                    assertEquals(n, sender.state.value.position)
                    assertEquals(3, sender.state.value.total)
                    assertEquals(n - 1, opened.size)
                    if (reject && n == 2) {
                        receiver.cancel(offer.id)
                        break
                    }
                    val output = ByteArrayOutputStream()
                    outputs.add(output)
                    receiver.accept(offer.id) { output }
                }
                done.await()
                sender.state.first { it.phase == BulkPhase.IDLE }
                assertEquals(if (reject) listOf(1) else listOf(1,2,3), opened)
                outputs.forEachIndexed { index, output -> assertArrayEquals(byteArrayOf((index+1).toByte()), output.toByteArray()) }
            }
        } finally { sender.close(); receiver.close() }
        Unit
    }
    @Test fun orderedDelivery() = transfer(false)
    @Test fun rejectionStopsBatch() = transfer(true)

    @Test fun zipRoundTrip() = runBlocking {
        val file = File.createTempFile("sd-", ".zip")
        try {
            packFolder(listOf(ArchiveEntry("Фото",0,null), ArchiveEntry("Фото/1.jpg",3) {
                byteArrayOf(1,2,3).inputStream()
            }, ArchiveEntry("empty",0) { byteArrayOf().inputStream() }), file)
            ZipFile(file).use {
                assertTrue(it.getEntry("Фото/").isDirectory)
                assertEquals(0L,it.getEntry("empty").size)
                assertArrayEquals(byteArrayOf(1,2,3), it.getInputStream(it.getEntry("Фото/1.jpg")).readBytes())
            }
        } finally { file.delete() }
    }

    @Test fun unsafeOrChangedFolderFails() = runBlocking {
        val file = File.createTempFile("sd-", ".zip")
        try {
            val item = ArchiveEntry("a",1) { byteArrayOf(1).inputStream() }
            for (entries in listOf(listOf(item, item.copy(path="A")), listOf(item.copy(path="../x")),
                listOf(item.copy(path="a\\b")), listOf(item.copy(size=2)), listOf(item.copy(size=0)),
                listOf(item.copy(size=BULK_MAX+1)))) {
                assertTrue(runCatching { packFolder(entries, file) }.exceptionOrNull() is IllegalArgumentException)
            }
        } finally { file.delete() }
    }
}
