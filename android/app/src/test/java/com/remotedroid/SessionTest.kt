package com.remotedroid

import com.remotedroid.core.*
import com.remotedroid.host.ActionBudget
import org.junit.Assert.*
import org.junit.Test

class SessionTest {
    private var time = 10L
    private val grant = ActionBudget(true) { time }
    private val home = Global(GlobalAction.HOME)

    @Test fun viewOnlyDeniesAllInput() {
        val view = ActionBudget(false) { time }
        assertFalse(view.admit(home))
        assertFalse(view.admit(Touch(TouchAction.DOWN, 0f, 0f)))
        assertEquals(Access(), view.status())
    }

    @Test fun remoteCannotGrantOrReadClipboard() {
        for (msg in listOf(Access(60, 5), ClipPull, Clip("x", 1), TextInput("x"), Blackout(true),
            Global(GlobalAction.SCREENSHOT), Touch(TouchAction.DOWN, Float.NaN, 0f))) {
            assertFalse(grant.admit(msg))
        }
        assertEquals(0, grant.used)
    }

    @Test fun lastGestureCountsOnceAndCanFinish() {
        repeat(4) { assertTrue(grant.admit(home)) }
        assertFalse(grant.admit(Touch(TouchAction.MOVE, 0f, 0f)))
        assertTrue(grant.admit(Touch(TouchAction.DOWN, 0f, 0f)))
        repeat(100) { assertTrue(grant.admit(Touch(TouchAction.MOVE, .5f, .5f))) }
        assertFalse(grant.admit(home))
        assertTrue(grant.admit(Touch(TouchAction.UP, .5f, .5f)))
        assertFalse(grant.admit(home))
        assertEquals(Access(), grant.status())
    }

    @Test fun timeoutIndependentOfDisplayRefresh() {
        time += 59999
        assertTrue(grant.admit(home))
        time++
        assertFalse(grant.admit(home))
        assertEquals(Access(), grant.status())
    }

    @Test fun revokeDuringGesture() {
        assertTrue(grant.admit(Touch(TouchAction.DOWN, .4f, .4f)))
        grant.revoke()
        assertFalse(grant.admit(Touch(TouchAction.MOVE, .4f, .5f)))
        assertFalse(grant.admit(home))
    }

    @Test fun recoveryRequiresStableSamples() {
        val auto = AutoQuality()
        assertEquals(Profile.BALANCED, auto.sample(Profile.BALANCED, 250, 0f, 100))
        assertEquals(Profile.SAVER, auto.sample(Profile.BALANCED, 80, 6f, 100))
        repeat(15) { assertEquals(Profile.SAVER, auto.sample(Profile.SAVER, 0, 0f, 0)) }
        repeat(9) { assertEquals(Profile.SAVER, auto.sample(Profile.SAVER, 60, .2f, 100)) }
        assertEquals(Profile.BALANCED, auto.sample(Profile.SAVER, 60, 0f, 100))
    }
}
