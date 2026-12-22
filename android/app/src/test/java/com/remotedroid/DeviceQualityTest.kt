package com.remotedroid

import com.remotedroid.core.DeviceQuality
import com.remotedroid.core.Quality
import org.junit.Assert.*
import org.junit.Test

class DeviceQualityTest {
    private val high = Quality(12000, 60, 1f)

    @Test fun thermalCapsCannotBeOverriddenByRemoteQuality() {
        val policy = DeviceQuality()
        assertTrue(policy.sample(2, false))
        assertEquals(60, policy.limit(high).fps)
        assertEquals(6000, policy.limit(high).kbps)
        assertTrue(policy.sample(3, false))
        assertEquals(30, policy.limit(high).fps)
        assertTrue(policy.sample(4, false))
        assertEquals(Quality(800, 15, 2f), policy.limit(high))
        val low = Quality(300, 10, 3f)
        assertEquals(low, policy.limit(low))
    }

    @Test fun cooldownIsGradualAndInterruptedByHeat() {
        val policy = DeviceQuality()
        policy.sample(4, false)
        repeat(19) { assertFalse(policy.sample(0, false)) }
        assertFalse(policy.sample(4, false))
        repeat(19) { assertFalse(policy.sample(0, false)) }
        assertTrue(policy.sample(0, false))
        assertEquals(30, policy.limit(high).fps)
        repeat(40) { policy.sample(0, false) }
        assertEquals(high, policy.limit(high))
    }

    @Test fun batterySaverWorksWithoutThermalApi() {
        val policy = DeviceQuality()
        policy.sample(null, true)
        assertEquals(6000, policy.limit(high).kbps)
        repeat(20) { policy.sample(null, false) }
        assertEquals(high, policy.limit(high))
    }
}
