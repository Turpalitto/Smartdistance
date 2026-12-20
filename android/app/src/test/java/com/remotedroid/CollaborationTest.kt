package com.remotedroid

import com.remotedroid.core.*
import kotlinx.coroutines.Dispatchers
import org.junit.Assert.*
import org.junit.Test

class CollaborationTest {
    private val toB = ArrayDeque<Share>()
    private val toA = ArrayDeque<Share>()
    private val a = Collaboration(false, { error("mic disabled") }, {}, { toB.add(it) }, Dispatchers.Unconfined)
    private val b = Collaboration(false, { false }, {}, { toA.add(it) }, Dispatchers.Unconfined)
    init { a.enable(true); b.enable(true) }

    private fun deliver(queue: ArrayDeque<Share>, receiver: Collaboration) {
        while (queue.isNotEmpty()) {
            val encoded = queue.removeFirst().encode()
            assertTrue(encoded.toByteArray().size <= 8192)
            receiver.receive(decodeMsg(encoded) as Share)
        }
    }
    private fun drain() {
        var count = 0
        while (toA.isNotEmpty() || toB.isNotEmpty()) {
            assertTrue(++count < 1000)
            deliver(toB, b)
            deliver(toA, a)
        }
    }
    @Test fun requiresConsentAndVerifiesMultipleWindows() {
        val content = ByteArray(1048579) { (it * 13).toByte() }
        a.offer("../../abc", content)
        drain()
        val request = b.transfer!!
        assertEquals(Stage.REQUEST, request.stage)
        assertFalse(request.name.contains('/'))
        assertNull(b.content(request.id))
        b.accept("wrong")
        assertTrue(toA.isEmpty())
        b.accept(request.id)
        deliver(toA, a)
        assertEquals(8, toB.size)
        drain()
        assertNull(a.transfer)
        assertEquals(Stage.READY, b.transfer?.stage)
        assertArrayEquals(content, b.content(request.id))
        b.close()
        assertNull(b.content(request.id))
    }
    @Test fun corruptionAndWrongOffsetsAbort() {
        for (tamper in listOf("part", "end")) {
            a.offer("a", byteArrayOf(1,2))
            drain()
            b.accept(b.transfer!!.id)
            deliver(toA, a)
            val index = toB.indexOfFirst { it.op == tamper }
            val old = toB[index]
            toB[index] = if (tamper == "part") old.copy(n=1) else old.copy(data="wrong")
            drain()
            assertNull(a.transfer)
            assertNull(b.transfer)
        }
    }
    @Test fun sharedBoardRestrictsEditsToAuthorAndSession() {
        a.offer("frame", ByteArray(4096), true)
        drain()
        val id = b.transfer!!.id
        b.accept(id)
        drain()
        assertEquals(Stage.BOARD, a.transfer?.stage)
        val points = listOf(0,0,5000,10000)
        a.line(points)
        b.line(points)
        drain()
        b.receive(Share("line", id, data = "0,0,-1,50"))
        b.receive(Share("line", "0".repeat(36), data = "1,2,3,4"))
        assertEquals(2, b.lines.size)
        b.undo()
        drain()
        assertTrue(a.lines.single().mine)
        assertFalse(b.lines.single().mine)
        a.cancelTransfer()
        drain()
        assertTrue(b.lines.isEmpty())
        assertNull(b.transfer)
    }
    @Test fun simultaneousRequestsCancelAndCannotRestartAfterClose() {
        a.offer("a",ByteArray(2))
        b.offer("b",ByteArray(2))
        drain()
        assertNull(a.transfer)
        assertNull(b.transfer)
        a.receive(Share("offer","1".repeat(36),EXTENDED_LIMIT+1))
        assertNull(a.transfer)
        a.close()
        a.enable()
        a.microphone(true)
        assertFalse(a.enabled)
        assertFalse(a.mic)
    }
    @Test fun noRemoteMessageCanEnableVoice() {
        var recording = false
        val session = Collaboration(true, { recording=it; it }, {}, {}, Dispatchers.Unconfined)
        session.enable()
        session.receive(Share("mic","a".repeat(36),1))
        assertFalse(recording)
        session.microphone(true)
        assertTrue(recording)
        session.close()
        assertFalse(recording)
        session.microphone(true)
        assertFalse(recording)
    }

    @Test fun onlyLocalUserCanResumePausedVideo() {
        var visible = true
        val session = Collaboration(false, { false }, {}, {}, Dispatchers.Unconfined,
            video = { visible = it; true })
        session.enable()
        assertTrue(session.pause(true))
        assertFalse(visible)
        session.receive(Share("resume","c".repeat(36)))
        assertFalse(visible)
        session.cancelTransfer()
        assertFalse(visible)
        assertTrue(session.pause(false))
        assertTrue(visible)
        session.close()
        assertFalse(session.pause(true))
    }

    @Test fun pausedTransferResumesAtLastWindowWithoutReplayingBytes() {
        val bytes = ByteArray(FILE_LIMIT + 17) { (it % 251).toByte() }
        a.offer("large", bytes)
        drain()
        val id = b.transfer!!.id
        b.accept(id)
        deliver(toA, a)
        a.hold(true)
        drain()
        val offset = a.transfer!!.offset
        assertTrue(offset in 1 until bytes.size)
        assertTrue(b.held)
        assertEquals(offset, b.transfer!!.offset)
        a.hold(false)
        assertEquals(offset, toB.first { it.op == "part" }.n)
        drain()
        assertArrayEquals(bytes, b.content(id))
        assertFalse(b.held)
        b.close()
    }

    @Test fun oldPeerKeepsEightMiBLimit() {
        val legacy = Collaboration(false, { false }, {}, {}, Dispatchers.Unconfined)
        legacy.enable()
        legacy.receive(Share("offer","1".repeat(36), FILE_LIMIT+1))
        assertNull(legacy.transfer)
        legacy.close()
    }
}
