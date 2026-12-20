package com.remotedroid.core

internal fun codecRank(name: String, hardwareAv1: Boolean): Int = when {
    hardwareAv1 && name.equals("AV1", true) -> 0
    name.equals("H264", true) -> 1
    name.equals("AV1", true) -> 3
    else -> 2
}

// Require both RTT and receiver buffering to grow across three intervals.
// Never infer congestion from a single delayed frame or sparse screen updates.
internal class QueueTrend {
    private var last: LinkStats? = null
    private var rising = 0

    fun reset() { last = null; rising = 0 }

    fun sample(s: LinkStats): Boolean {
        val old = last
        val queue = s.jitterBufferMs
        if (queue == null || s.packets < 20 || s.rttMs <= 0) {
            reset()
            return false
        }
        last = s
        rising = if (old != null && old.route == s.route && old.codec == s.codec &&
            s.rttMs - old.rttMs >= 15 && queue - (old.jitterBufferMs ?: queue) >= 10)
            rising + 1 else 0
        return rising >= 3 && s.rttMs >= 100 && queue >= 65
    }
}
