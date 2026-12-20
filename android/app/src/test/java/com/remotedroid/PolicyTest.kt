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
}
