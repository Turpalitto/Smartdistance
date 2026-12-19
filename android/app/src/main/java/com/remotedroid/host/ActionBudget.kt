package com.remotedroid.host

import com.remotedroid.core.*

/** Owned by the main thread. A grant is single-use, even across a channel reconnect. */
class ActionBudget(allowed: Boolean, private val now: () -> Long) {
    private var deadline = if (allowed) now() + 60_000 else 0L
    private var touching = false
    var used = 0
        private set

    fun revoke() {
        deadline = 0L
        touching = false
    }

    fun status(): Access {
        val left = deadline - now()
        if (left <= 0 || (used == 5 && !touching)) return Access()
        return Access(((left + 999) / 1000).toInt(), 5 - used)
    }

    fun admit(m: Msg): Boolean {
        if (now() >= deadline) return false
        if (m is Touch) {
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
