package com.remotedroid.core

data class LinkStats(
    val rttMs: Int = 0,
    val fps: Int = 0,
    val kbps: Int = 0,
    val lossPct: Float = 0f,
    val route: String = "",
    val codec: String = "",
    val packets: Long = 0,
    val jitterBufferMs: Int? = null,
    val freezes: Int? = null,
    val decodeMs: Int? = null,
    val encodeMs: Int? = null,
    val sendQueueMs: Int? = null,
    val jitterMs: Int? = null,
    val pathEpoch: Long = 0,
)

// Keep a rolling RTT floor for the active path. No IPs or ICE identifiers leave VideoMeter.
private class PathHistory {
    private val samples = IntArray(30)
    private var cursor = 0
    private var last: LinkStats? = null

    fun reset() {
        last = null
        cursor = 0
        samples.fill(0)
    }

    fun changed(s: LinkStats): Boolean {
        val old = last ?: return false
        return s.pathEpoch != old.pathEpoch || s.route != old.route || s.codec != old.codec
    }

    fun excess(s: LinkStats): Int {
        last = s
        if (s.rttMs <= 0) return 0
        samples[cursor] = s.rttMs
        cursor = (cursor + 1) % samples.size
        var floor = s.rttMs
        for (rtt in samples) if (rtt in 1 until floor) floor = rtt
        return s.rttMs - floor
    }
}

/**
 * The WebRTC congestion controller still chooses the encoder's actual bitrate.
 * This slower loop adjusts the profile ceiling. Counts assume one report per second.
 */
class AutoQuality {
    private val trend = QueueTrend()
    private val path = PathHistory()
    private var bad = 0
    private var stressed = 0
    private var good = 0
    private var recovery = 10
    private var probeLeft = 0
    private var expected: Profile? = null

    fun sample(profile: Profile, rttMs: Int, lossPct: Float, packets: Long): Profile =
        sample(profile, LinkStats(rttMs = rttMs, lossPct = lossPct, packets = packets))

    fun sample(profile: Profile, stats: LinkStats): Profile {
        if (profile == Profile.TEXT) { reset(); return profile.automaticStart() }
        if (path.changed(stats) || (expected != null && expected != profile)) reset()
        expected = profile
        // Sparse updates on static screens are normal. Missing data breaks a streak.
        if (stats.packets < 20 || stats.lossPct !in 0f..100f) {
            trend.reset()
            clearStreaks()
            return profile
        }
        val excess = path.excess(stats)
        val warning = trend.sample(stats)
        val queue = stats.jitterBufferMs ?: 0
        val froze = (stats.freezes ?: 0) > 0
        val congested = stats.lossPct >= 4f || queue >= 180
        // RTT alone may reflect geography. Require independent queue or jitter evidence.
        val building = excess >= 45 && (queue >= 65 || (stats.sendQueueMs ?: 0) >= 25 ||
            (stats.jitterMs ?: 0) >= 25)
        // The 60 fps frame budget is 16.67 ms. Only react to sustained overload.
        val codecMs = maxOf(stats.decodeMs ?: 0, stats.encodeMs ?: 0)
        val sendQueue = stats.sendQueueMs ?: 0
        val pressure = codecMs >= 17 || sendQueue >= 50 || congested || building || stats.lossPct >= 2f || queue >= 100 || froze
        val stable = codecMs < 13 && sendQueue < 25 && stats.rttMs > 0 && excess < 30 && (stats.jitterMs ?: 0) < 20 && stats.lossPct < 1f && queue < 60 && !froze

        bad = if (congested) bad + 1 else 0
        stressed = if (pressure) stressed + 1 else 0
        good = if (stable) good + 1 else 0
        val next = when {
            bad >= 2 -> Profile.SAVER
            warning && profile == Profile.ULTRA -> Profile.BALANCED
            stressed >= 3 -> when (profile) {
                Profile.ULTRA -> Profile.BALANCED
                Profile.BALANCED -> Profile.COMPACT
                else -> Profile.SAVER
            }
            good >= recovery && profile == Profile.COMPACT -> Profile.BALANCED
            good >= recovery && profile == Profile.SAVER -> Profile.BALANCED
            good >= recovery && profile == Profile.BALANCED -> Profile.ULTRA
            else -> profile
        }

        // Failed upward probes back off for 20, then 40 stable samples.
        if (next != profile) {
            if (next.ordinal > profile.ordinal) {
                if (probeLeft > 0) recovery = minOf(40, recovery * 2)
                probeLeft = 0
            } else {
                probeLeft = 8
            }
            clearStreaks()
        } else if (probeLeft > 0 && --probeLeft == 0) {
            recovery = 10
        }
        expected = next
        return next
    }

    private fun clearStreaks() { bad = 0; stressed = 0; good = 0 }

    fun reset() {
        path.reset()
        trend.reset()
        clearStreaks()
        recovery = 10
        expected = null
        probeLeft = 0
    }
}

/** One governor per receiver. Native congestion control still owns the actual send rate. */
internal class RateCeiling {
    private var limit = 0
    private var stressed = 0
    private var clean = 0
    private val path = PathHistory()
    private var current: Profile? = null

    fun reset(profile: Profile) {
        limit = profile.kbps
        stressed = 0
        clean = 0
        path.reset()
        current = profile
    }

    fun sample(profile: Profile, stats: LinkStats): Int {
        if (profile != current) reset(profile)
        if (path.changed(stats)) {
            path.reset()
            stressed = 0
            clean = 0
        }
        if (stats.packets < 20 || stats.lossPct !in 0f..100f || stats.rttMs <= 0) {
            stressed = 0
            clean = 0
            return limit
        }
        val excess = path.excess(stats)
        val queue = stats.sendQueueMs
        val buffer = stats.jitterBufferMs
        val early = excess >= 35 && ((queue ?: 0) >= 20 || (buffer ?: 0) >= 65)
        val pressure = early || stats.lossPct >= 1.5f || (queue ?: 0) >= 35 || (buffer ?: 0) >= 90
        val stable = stats.lossPct < .5f && excess < 30 && (stats.jitterMs ?: 0) < 20 && buffer != null && buffer < 60 &&
            (queue ?: 0) < 20 && maxOf(stats.encodeMs ?: 0, stats.decodeMs ?: 0) < 17 &&
            stats.kbps >= limit * .70 && (stats.freezes ?: 0) == 0
        stressed = if (pressure) stressed + 1 else 0
        clean = if (stable) clean + 1 else 0
        if (stressed >= 2) {
            limit = maxOf(profile.kbps / 2, limit * 80 / 100)
            stressed = 0
        } else if (clean >= 8) {
            limit = minOf(profile.kbps, limit * 112 / 100)
            clean = 0
        }
        return limit
    }
}
