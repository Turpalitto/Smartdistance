package com.remotedroid

import com.remotedroid.core.*
import org.junit.Assert.*
import org.junit.Test

class PolicyTest {
    @Test fun codecOrderKeepsFallbacks() {
        val codecs = listOf("VP8", "AV1", "H264", "VP9")
        assertEquals(listOf("AV1","H264","VP8","VP9"), codecs.sortedBy { codecRank(it, true) })
        assertEquals(listOf("H264","VP8","VP9","AV1"), codecs.sortedBy { codecRank(it, false) })
    }

    @Test fun hevcPreferenceRequiresCapabilityAndKeepsH264Fallback() {
        val codecs = listOf("VP8", "AV1", "H264", "H265")
        assertEquals("H265", codecs.minBy { codecRank(it, false, true) })
        assertEquals("H264", codecs.minBy { codecRank(it, false, false) })
        assertEquals("AV1", codecs.minBy { codecRank(it, true, true) })
        assertEquals(codecRank("H265", false, true), codecRank("hevc", false, true))
    }

    private fun sample(i: Int) = LinkStats(rttMs = 50 + 20*i, jitterBufferMs = 25 + 15*i,
        packets = 120, codec = "H264", route = "P2P")

    @Test fun anticipatesQueueGrowthBeforeLoss() {
        val auto = AutoQuality()
        repeat(3) { assertEquals(Profile.ULTRA, auto.sample(Profile.ULTRA, sample(it))) }
        assertEquals(Profile.BALANCED, auto.sample(Profile.ULTRA, sample(3)))
        assertEquals(Profile.BALANCED, auto.sample(Profile.BALANCED, sample(4)))
    }
    @Test fun neverPredictAcrossGapsOrRouteChanges() {
        for (invalid in listOf(sample(2).copy(route="TURN"), sample(2).copy(codec="VP8"),
            sample(2).copy(packets=0), sample(2).copy(jitterBufferMs=null), sample(2).copy(rttMs=0))) {
            val auto = AutoQuality()
            for (s in listOf(sample(0),sample(1),invalid,sample(3))) {
                assertEquals(Profile.ULTRA,auto.sample(Profile.ULTRA,s))
            }
        }
    }

    @Test fun ceilingRespondsBeforeResolutionChangesAndRecoversSlowly() {
        val governor = RateCeiling()
        val p = Profile.ULTRA
        val pressure = sample(0).copy(sendQueueMs = 38)
        assertEquals(12000, governor.sample(p, pressure))
        assertEquals(9600, governor.sample(p, pressure))
        repeat(30) { assertEquals(9600, governor.sample(p, sample(0).copy(kbps = 100))) }
        repeat(7) { assertEquals(9600, governor.sample(p, sample(0).copy(kbps = 9000))) }
        assertEquals(10752, governor.sample(p, sample(0).copy(kbps = 9000)))
        repeat(20) { governor.sample(p, pressure) }
        assertEquals(6000, governor.sample(p, pressure))
    }

    @Test fun ceilingDiscardsEvidenceAfterGapRouteOrProfileChange() {
        val governor = RateCeiling()
        val p = Profile.BALANCED
        val high = sample(0).copy(lossPct = 1.8f)
        for (s in listOf(high, high.copy(route="TURN"), high.copy(packets=0), high)) {
            assertEquals(6000, governor.sample(p, s))
        }
        governor.reset(Profile.SAVER)
        assertEquals(2000, governor.sample(Profile.SAVER, high))
    }
}
