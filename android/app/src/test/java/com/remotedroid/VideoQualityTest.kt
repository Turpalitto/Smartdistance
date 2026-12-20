package com.remotedroid

import com.remotedroid.core.AutoQuality
import com.remotedroid.core.LinkStats
import com.remotedroid.core.Profile
import com.remotedroid.core.VideoMeter
import org.junit.Assert.*
import org.junit.Test
import org.webrtc.RTCStats
import org.webrtc.RTCStatsReport

class VideoQualityTest {
    private val clean = LinkStats(rttMs = 60, lossPct = .4f, packets = 200, jitterBufferMs = 30)
    private val congested = clean.copy(lossPct = 6f)

    @Test fun mildPressureLowersUltraOneStepAndIgnoresIsolatedFreeze() {
        val auto = AutoQuality()
        val freeze = clean.copy(freezes = 1)
        assertEquals(Profile.ULTRA, auto.sample(Profile.ULTRA, freeze))
        assertEquals(Profile.ULTRA, auto.sample(Profile.ULTRA, clean))
        val queued = clean.copy(jitterBufferMs = 110)
        repeat(2) { assertEquals(Profile.ULTRA, auto.sample(Profile.ULTRA, queued)) }
        assertEquals(Profile.BALANCED, auto.sample(Profile.ULTRA, queued))
    }

    @Test fun repeatedFailedProbesBackOffAndResetBetweenSessions() {
        val auto = AutoQuality()
        fun upgrade(after: Int) {
            repeat(after - 1) { assertEquals(Profile.SAVER, auto.sample(Profile.SAVER, clean)) }
            assertEquals(Profile.BALANCED, auto.sample(Profile.SAVER, clean))
        }
        for (samples in listOf(10, 20, 40, 40)) {
            upgrade(samples)
            assertEquals(Profile.BALANCED, auto.sample(Profile.BALANCED, congested))
            assertEquals(Profile.SAVER, auto.sample(Profile.BALANCED, congested))
        }
        auto.reset()
        upgrade(10)
    }

    @Test fun staleOrSparseMeasurementsCannotSwitchProfiles() {
        val auto = AutoQuality()
        repeat(12) {
            assertEquals(Profile.BALANCED, auto.sample(Profile.BALANCED, clean.copy(packets = 0, rttMs = 500)))
            assertEquals(Profile.BALANCED, auto.sample(Profile.BALANCED, clean.copy(rttMs = 0)))
            assertEquals(Profile.BALANCED, auto.sample(Profile.BALANCED, clean.copy(lossPct = Float.NaN)))
        }
    }

    private fun report(
        time: Long, bytes: Long, received: Long, lost: Long?,
        delay: Double = .0, emitted: Long = 0, freezes: Long = 0, ssrc: Long = 12L,
    ): RTCStatsReport {
        val stats = mutableMapOf<String, RTCStats>()
        fun add(type: String, id: String, vararg pairs: Pair<String, Any>) {
            stats[id] = RTCStats(time, type, id, mapOf(*pairs))
        }
        add("codec", "video-codec", "mimeType" to "video/AV1")
        add("transport", "transport", "selectedCandidatePairId" to "active")
        add("candidate-pair", "active", "currentRoundTripTime" to .025, "state" to "succeeded",
            "localCandidateId" to "local", "remoteCandidateId" to "remote")
        add("candidate-pair", "stale", "nominated" to true, "state" to "succeeded",
            "currentRoundTripTime" to .8)
        add("local-candidate", "local", "candidateType" to "host")
        add("remote-candidate", "remote", "candidateType" to "relay")
        val inbound = mutableMapOf<String, Any>(
            "kind" to "video", "codecId" to "video-codec", "transportId" to "transport", "ssrc" to ssrc,
            "bytesReceived" to bytes, "packetsReceived" to received,
            "jitterBufferDelay" to delay, "jitterBufferEmittedCount" to emitted,
            "freezeCount" to freezes,
            "totalDecodeTime" to (emitted * 0.012), "framesDecoded" to emitted,
        )
        if (lost != null) inbound["packetsLost"] = lost
        stats["screen"] = RTCStats(time, "inbound-rtp", "screen", inbound)
        add("inbound-rtp", "voice", "kind" to "audio", "bytesReceived" to 10L)
        add("outbound-rtp", "out", "kind" to "video", "bytesSent" to 2 * bytes,
            "packetsSent" to 2 * received)
        return RTCStatsReport(time, stats)
    }

    @Test fun measuresSelectedRouteActualElapsedTimeAndVideoOnly() {
        val incoming = VideoMeter(sending = false)
        val outgoing = VideoMeter(sending = true)
        val a = report(1_000_000, 30_000, 50, 1, .2, 20, 1)
        val b = report(2_500_000, 405_000, 148, 3, 1.4, 50, 2)
        assertEquals(0, incoming.read(a).kbps)
        outgoing.read(a)
        val stats = incoming.read(b)
        assertEquals(25, stats.rttMs)
        assertEquals("AV1", stats.codec)
        assertEquals("TURN", stats.route)
        assertEquals(2000, stats.kbps)
        assertEquals(100L, stats.packets)
        assertEquals(2f, stats.lossPct, .01f)
        assertEquals(40, stats.jitterBufferMs)
        assertEquals(12, stats.decodeMs)
        assertEquals(1, stats.freezes)
        val sent = outgoing.read(b)
        assertEquals(4000, sent.kbps)
        assertEquals(196L, sent.packets)
    }

    @Test fun resetsBaselineAfterStreamChangeLongPauseOrCounterReset() {
        val meter = VideoMeter(sending = false)
        meter.read(report(1_000_000, 30_000, 80, 2))
        assertEquals(0, meter.read(report(2_000_000, 80_000, 180, 7, ssrc = 77)).kbps)
        assertEquals(0, meter.read(report(3_000_000, 0, 0, 0, ssrc = 77)).kbps)
        assertEquals(0, meter.read(report(12_000_000, 80_000, 180, 8, ssrc = 77)).kbps)
        val late = meter.read(report(13_000_000, 90_000, 205, -1, ssrc = 77))
        assertEquals(0f, late.lossPct, 0f)
        assertEquals(25L, late.packets)
        assertNull(late.jitterBufferMs)
        assertEquals(0L, meter.read(report(14_000_000, 95_000, 250, null, ssrc = 77)).packets)
    }

    @Test fun slowDecodeReducesResolutionFirstAndKeepsSixtyFps() {
        val policy = AutoQuality()
        val overloaded = clean.copy(decodeMs = 19)
        repeat(2) { assertEquals(Profile.ULTRA, policy.sample(Profile.ULTRA, overloaded)) }
        val reduced = policy.sample(Profile.ULTRA, overloaded)
        assertEquals(Profile.BALANCED, reduced)
        assertEquals(60, reduced.fps)
        assertTrue(reduced.scale > Profile.ULTRA.scale)
        repeat(12) {
            assertEquals(reduced, policy.sample(reduced, clean.copy(decodeMs = 15)))
        }
    }
}
