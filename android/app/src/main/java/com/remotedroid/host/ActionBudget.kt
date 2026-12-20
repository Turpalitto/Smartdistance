package com.remotedroid.host

import com.remotedroid.core.*

/** Owned by the main thread. A grant is single-use, even across a channel reconnect. */
class ActionBudget(allowed: Boolean, private val grant: String = "", private val now: () -> Long) {
    private var renewable = allowed && grant.isNotEmpty()
    private var inactiveSince: Long? = null

    // Only the local service can consume this one-shot ticket, after the last
    // gesture has settled and a separate confirmation has been shown.
    fun renewalTicket(): String? {
        if (!renewable || status().seconds != 0) return null
        val time = now()
        val since = inactiveSince ?: time.also { inactiveSince = it }
        return grant.takeIf { time - since >= 2000L }
    }

    fun consumeRenewal(ticket: String?): Boolean {
        if (ticket == null || ticket != renewalTicket()) return false
        revoke()
        return true
    }

    private var deadline = if (allowed) now() + 60_000 else 0L
    private var touching = false
    private var lastSequence = 0L
    var used = 0
        private set

    fun revoke() {
        renewable = false
        deadline = 0L
        touching = false
    }

    fun status(): Access {
        val left = deadline - now()
        if (left <= 0 || (used == 5 && !touching)) return Access()
        return Access(((left + 999) / 1000).toInt(), 5 - used, grant)
    }

    fun admit(m: Msg): Boolean {
        if (now() >= deadline) return false
        val supplied = when (m) {
            is Touch -> m.grant
            is Pinch -> m.grant
            is Scroll -> m.grant
            is Global -> m.grant
            else -> return false
        }
        if (supplied != grant) return false
        if (m is Touch) {
            // MOVE may arrive later than UP, or even during the next gesture.
            if (grant.isNotEmpty()) {
                if (m.sequence <= lastSequence) return false
                if (m.a != TouchAction.DOWN && !touching) return false
                lastSequence = m.sequence
            }
            if (m.x !in 0f..1f || m.y !in 0f..1f) return false
            when (m.a) {
                TouchAction.MOVE -> return touching
                TouchAction.UP, TouchAction.CANCEL -> {
                    if (!touching) return false
                    touching = false
                    return true
                }
                TouchAction.DOWN -> Unit
                else -> return false
            }
        }
        if (touching || used >= 5) return false
        val valid = when (m) {
            is Touch -> true
            is Global -> m.action in listOf(GlobalAction.BACK, GlobalAction.HOME, GlobalAction.RECENTS)
            is Pinch -> m.cx in 0f..1f && m.cy in 0f..1f && m.from in 0f..2f && m.to in 0f..2f
                && maxOf(m.from, m.to) / 2 <= minOf(m.cx, 1f - m.cx)
            is Scroll -> m.x in 0f..1f && m.y in 0f..1f && m.dx in -1f..1f && m.dy in -1f..1f
            else -> false
        }
        if (!valid) return false
        touching = m is Touch
        used++
        return true
    }
}
