package com.remotedroid

import com.remotedroid.core.encode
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
        pair: String = "active", jitter: Double = .0123,
    ): RTCStatsReport {
        val stats = mutableMapOf<String, RTCStats>()
        fun add(type: String, id: String, vararg pairs: Pair<String, Any>) {
            stats[id] = RTCStats(time, type, id, mapOf(*pairs))
        }
        add("codec", "video-codec", "mimeType" to "video/AV1")
        add("transport", "transport", "selectedCandidatePairId" to pair)
        add("candidate-pair", pair, "currentRoundTripTime" to .025, "state" to "succeeded",
            "localCandidateId" to "local", "remoteCandidateId" to "remote")
        add("candidate-pair", "stale", "nominated" to true, "state" to "succeeded",
            "currentRoundTripTime" to .8)
        add("local-candidate", "local", "candidateType" to "host")
        add("remote-candidate", "remote", "candidateType" to "relay")
        val inbound = mutableMapOf<String, Any>(
            "kind" to "video", "codecId" to "video-codec", "transportId" to "transport", "ssrc" to ssrc,
            "bytesReceived" to bytes, "packetsReceived" to received,
            "jitterBufferDelay" to delay, "jitterBufferEmittedCount" to emitted,
            "freezeCount" to freezes, "jitter" to jitter,
            "totalDecodeTime" to (emitted * 0.012), "framesDecoded" to emitted,
        )
        if (lost != null) inbound["packetsLost"] = lost
        stats["screen"] = RTCStats(time, "inbound-rtp", "screen", inbound)
        add("inbound-rtp", "voice", "kind" to "audio", "bytesReceived" to 10L)
        add("outbound-rtp", "out", "kind" to "video", "bytesSent" to 2 * bytes,
            "packetsSent" to 2 * received, "totalEncodeTime" to emitted * .018,
            "framesEncoded" to emitted, "totalPacketSendDelay" to 2 * received * .051)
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
        assertEquals(18, sent.encodeMs)
        assertEquals(51, sent.sendQueueMs)
        assertNull(sent.decodeMs)
        assertNull(stats.encodeMs)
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

    @Test fun protectsSixtyFpsWhenEncodeOrSendQueueIsSlow() {
        for (sample in listOf(clean.copy(encodeMs = 18), clean.copy(sendQueueMs = 55))) {
            val policy = AutoQuality()
            var profile = Profile.ULTRA
            repeat(6) { profile = policy.sample(profile, sample) }
            assertEquals(Profile.COMPACT, profile)
            assertEquals(60, profile.fps)
            repeat(9) { assertEquals(profile, policy.sample(profile, clean)) }
            assertEquals(Profile.BALANCED, policy.sample(profile, clean))
        }
    }

    @Test fun scaleIsAppliedOnceAtSourceAndRotationPreservesEvenDimensions() {
        fun size(w: Int, h: Int, p: Profile) = com.remotedroid.core.captureDimensions(w, h, p.scale)
        assertEquals(1920 to 1080, size(3840, 2160, Profile.ULTRA))
        assertEquals(810 to 1440, size(1080, 1920, Profile.BALANCED))
        assertEquals(1080 to 608, size(1920, 1080, Profile.COMPACT))
        assertEquals(720 to 1280, size(1080, 1920, Profile.SAVER))
        for (p in Profile.entries) {
            val (w, h) = size(1221, 2713, p)
            assertEquals(h to w, size(2713, 1221, p))
            assertTrue(w % 2 == 0 && h % 2 == 0 && h <= 1920)
        }
    }

    @Test fun timingMessageRoundTripsWithAndWithoutPacketDelay() {
        for (delay in listOf(null, 14)) {
            val msg = com.remotedroid.core.EncoderTiming(12, delay)
            assertEquals(msg, com.remotedroid.core.decodeMsg(msg.encode()))
        }
    }

    @Test fun cadenceUsesElapsedTimeAndIgnoresDuplicateTimestamps() {
        val meter = com.remotedroid.core.FrameCadence(0L)
        repeat(60) { frame ->
            val t = frame * 1_000_000_000L / 60
            meter.frame(t, t)
            meter.frame(t, t + 500000L)
        }
        val normal = meter.sample(1_000_000_000)
        assertEquals(60.0, normal.fps, .01)
        assertEquals(17, normal.p95Ms)
        val idle = meter.sample(2_000_000_000)
        assertEquals(0.0, idle.fps, .01)
        assertNull(idle.p95Ms)
        repeat(30) { meter.frame(2_000_000_000L + it, 2_000_000_000L + it * 40_000_000L) }
        val slow = meter.sample(3_200_000_000L)
        assertEquals(25.0, slow.fps, .01)
        assertEquals(40, slow.p95Ms)
    }

    @Test fun sameTypeNewPairResetsMeterAndJitterUsesMilliseconds() {
        val meter = VideoMeter(false)
        val first = meter.read(report(1_000_000, 10, 1, 0))
        val next = meter.read(report(2_000_000, 1000, 100, 0))
        assertEquals(first.pathEpoch, next.pathEpoch)
        assertEquals(12, next.jitterMs)
        val changed = meter.read(report(3_000_000, 2000, 200, 0, pair="another", jitter=Double.NaN))
        assertEquals(next.route, changed.route)
        assertNotEquals(next.pathEpoch, changed.pathEpoch)
        assertEquals(0L, changed.packets)
        assertNull(changed.jitterMs)
        val fresh = meter.read(report(4_000_000, 3000, 300, 0, pair="another"))
        assertEquals(changed.pathEpoch, fresh.pathEpoch)
        assertEquals(100L, fresh.packets)
    }
}
