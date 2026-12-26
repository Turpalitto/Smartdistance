package com.remotedroid

import com.remotedroid.core.*
import org.junit.Assert.*
import org.junit.Test

class PolicyTest {
    @Test fun manualTextKeepsFullSizeAndReturnsToAutomaticLadder() {
        val p = Profile.TEXT
        assertEquals(1920 to 1080, captureDimensions(3840, 2160, p.scale))
        assertEquals(30, p.fps)
        assertEquals(Profile.BALANCED, p.automaticStart())
        assertEquals(Profile.BALANCED, AutoQuality().sample(p, sample(0)))
        for (other in Profile.entries.filter { it != p }) assertEquals(other, other.automaticStart())
        val message = Quality(p.kbps, p.fps, p.scale)
        assertEquals(message, decodeMsg(message.encode()))
        val device = DeviceQuality()
        device.sample(4, false)
        assertEquals(Quality(800, 15, 2f), device.limit(message))
    }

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

    @Test fun highButStableLatencyKeepsResolutionAndAllowsRecovery() {
        val auto = AutoQuality()
        val rate = RateCeiling()
        val far = sample(0).copy(rttMs=290, kbps=9000, jitterMs=4)
        repeat(60) { assertEquals(Profile.ULTRA, auto.sample(Profile.ULTRA, far)) }
        repeat(2) { rate.sample(Profile.ULTRA, far.copy(lossPct=1.8f)) }
        repeat(7) { assertEquals(9600, rate.sample(Profile.ULTRA, far)) }
        assertEquals(10752, rate.sample(Profile.ULTRA, far))
        repeat(9) { assertEquals(Profile.BALANCED, auto.sample(Profile.BALANCED, far)) }
        assertEquals(Profile.ULTRA, auto.sample(Profile.BALANCED, far))
    }

    @Test fun queueAndRelativeLatencyReduceRateBeforeProfile() {
        val rate = RateCeiling()
        val auto = AutoQuality()
        val p = Profile.ULTRA
        val far = sample(0).copy(rttMs=270)
        val building = far.copy(rttMs=330, jitterBufferMs=70)
        rate.sample(p, far)
        auto.sample(p, far)
        assertEquals(12000, rate.sample(p, building))
        assertEquals(9600, rate.sample(p, building))
        repeat(2) { assertEquals(p, auto.sample(p, building)) }
        assertEquals(Profile.BALANCED, auto.sample(p, building))
    }

    @Test fun newIcePairWithinSameRouteClearsEvidence() {
        val rate = RateCeiling()
        val auto = AutoQuality()
        val p = Profile.ULTRA
        val impaired = sample(0).copy(lossPct=5f)
        for (epoch in 1L..8L) {
            val changed = impaired.copy(pathEpoch=epoch)
            assertEquals(p, auto.sample(p, changed))
            assertEquals(12000, rate.sample(p, changed))
        }
        assertEquals(Profile.SAVER, auto.sample(p, impaired.copy(pathEpoch=8)))
        assertEquals(9600, rate.sample(p, impaired.copy(pathEpoch=8)))
    }

    @Test fun transientDelayWithoutQueueDoesNotReduceQuality() {
        val auto = AutoQuality()
        val rate = RateCeiling()
        repeat(60) {
            val spike = sample(0).copy(rttMs=if (it % 5 == 0) 40 else 340)
            assertEquals(Profile.ULTRA, auto.sample(Profile.ULTRA, spike))
            assertEquals(12000, rate.sample(Profile.ULTRA, spike))
        }
    }

    @Test fun codecPressureDoesNotTriggerBitrateProbes() {
        val rate = RateCeiling()
        val p = Profile.ULTRA
        repeat(2) { rate.sample(p, sample(0).copy(lossPct=2f)) }
        repeat(20) { assertEquals(9600, rate.sample(p, sample(0).copy(kbps=9000, encodeMs=20))) }
        assertEquals(2000, rate.sample(Profile.SAVER, sample(0)))
    }

    @Test fun jitterPausesRecoveryButIsNotEnoughToCutResolution() {
        val auto = AutoQuality()
        val noisy = sample(0).copy(jitterMs=40)
        repeat(60) { assertEquals(Profile.BALANCED, auto.sample(Profile.BALANCED, noisy)) }
        repeat(9) { assertEquals(Profile.BALANCED, auto.sample(Profile.BALANCED, sample(0))) }
        assertEquals(Profile.ULTRA, auto.sample(Profile.BALANCED, sample(0)))
    }
}
