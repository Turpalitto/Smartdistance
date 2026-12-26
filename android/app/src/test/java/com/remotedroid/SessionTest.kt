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

    @Test fun gesturesCountOnceWithoutInterruptingTheMinute() {
        repeat(4) { assertTrue(grant.admit(home)) }
        assertFalse(grant.admit(Touch(TouchAction.MOVE, 0f, 0f)))
        assertTrue(grant.admit(Touch(TouchAction.DOWN, 0f, 0f)))
        repeat(100) { assertTrue(grant.admit(Touch(TouchAction.MOVE, .5f, .5f))) }
        assertFalse(grant.admit(home))
        assertTrue(grant.admit(Touch(TouchAction.UP, .5f, .5f)))
        assertEquals(5, grant.used)
        assertTrue(grant.admit(home))
        assertEquals(60, grant.status().seconds)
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
        // A distant path alone no longer counts as the first loss interval.
        assertEquals(Profile.BALANCED, auto.sample(Profile.BALANCED, 80, 6f, 100))
        assertEquals(Profile.SAVER, auto.sample(Profile.BALANCED, 80, 6f, 100))
        repeat(15) { assertEquals(Profile.SAVER, auto.sample(Profile.SAVER, 0, 0f, 0)) }
        repeat(9) { assertEquals(Profile.SAVER, auto.sample(Profile.SAVER, 60, .2f, 100)) }
        assertEquals(Profile.BALANCED, auto.sample(Profile.SAVER, 60, 0f, 100))
    }

    @Test fun expiredGrantNeedsNewLocalConfirmationAndRejectsLateCommands() {
        val first = ActionBudget(true, "first") { time }
        val command = home.copy(grant = "first")
        assertFalse(first.consumeRenewal("first"))
        repeat(30) {
            assertTrue(first.admit(command))
            time += 2000
        }
        assertFalse(first.admit(command))
        assertNull(first.renewalTicket())
        time += 1999
        assertNull(first.renewalTicket())
        time++
        assertFalse(first.consumeRenewal("other"))
        assertTrue(first.consumeRenewal(first.renewalTicket()))
        assertFalse(first.consumeRenewal("first"))
        val next = ActionBudget(true, "second") { time }
        assertFalse(next.admit(command))
        assertFalse(next.admit(home))
        assertFalse(next.admit(Access(60, 5, "second")))
        assertTrue(next.admit(home.copy(grant = "second")))
    }

    @Test fun ownerRevokeOrViewOnlyCannotRenew() {
        for (allowed in listOf(false, true)) {
            val b = ActionBudget(allowed, "id") { time }
            if (allowed) b.revoke()
            time += 61000
            assertNull(b.renewalTicket())
            time += 3000
            assertFalse(b.consumeRenewal("id"))
            assertNull(b.renewalTicket())
        }
    }

    @Test fun lateMoveCannotJoinAnotherStroke() {
        val b = ActionBudget(true, "grant") { time }
        fun send(kind: Int, n: Long): Boolean {
            val msg = Touch(kind, .25f, .5f, "grant", n)
            assertEquals(msg, decodeMsg(msg.encode()))
            return b.admit(msg)
        }
        assertTrue(send(TouchAction.DOWN, 1))
        assertTrue(send(TouchAction.UP, 3))
        assertTrue(send(TouchAction.DOWN, 4))
        assertFalse(send(TouchAction.MOVE, 2))
        assertTrue(send(TouchAction.MOVE, 5))
        assertFalse(send(TouchAction.MOVE, 5))
        assertTrue(send(TouchAction.UP, 6))
        assertEquals(2, b.used)
    }

    @Test fun timedOutGestureCannotContinueOrReopenItself() {
        val b = ActionBudget(true, "a") { time }
        assertTrue(b.admit(Touch(TouchAction.DOWN, .5f, .5f, "a", 1)))
        time += 60000
        assertFalse(b.admit(Touch(TouchAction.UP, .5f, .5f, "a", 2)))
        assertNull(b.renewalTicket())
        time += 2000
        assertEquals("a", b.renewalTicket())
        b.revoke()
        assertFalse(b.consumeRenewal("a"))
    }

    @Test fun activeMinuteDoesNotExtendWithUse() {
        val b = ActionBudget(true, "local") { time }
        repeat(60) { index ->
            val access = b.status()
            assertEquals(60 - index, access.seconds)
            assertFalse(access.label.contains("действий"))
            assertEquals(access, decodeMsg(access.encode()))
            assertTrue(b.admit(home.copy(grant = "local")))
            assertFalse(b.consumeRenewal("local"))
            time += 1000
        }
        assertEquals(60, b.used)
        assertFalse(b.admit(home.copy(grant = "local")))
        assertEquals(Access(), b.status())
    }

    @Test fun manualStopImmediatelyEndsBusySession() {
        val b = ActionBudget(true, "local") { time }
        repeat(8) {
            assertTrue(b.admit(home.copy(grant = "local")))
            time += 500
        }
        b.revoke()
        assertFalse(b.admit(home.copy(grant = "local")))
        assertNull(b.renewalTicket())
        assertEquals(Access(), b.status())
    }
}
