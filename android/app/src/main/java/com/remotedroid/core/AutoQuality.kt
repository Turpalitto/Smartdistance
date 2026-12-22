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
)

/**
 * The WebRTC congestion controller still chooses the encoder's actual bitrate.
 * This slower loop adjusts the profile ceiling. Counts assume one report per second.
 */
class AutoQuality {
    private val trend = QueueTrend()
    private var bad = 0
    private var stressed = 0
    private var good = 0
    private var recovery = 10
    private var probeLeft = 0

    fun sample(profile: Profile, rttMs: Int, lossPct: Float, packets: Long): Profile =
        sample(profile, LinkStats(rttMs = rttMs, lossPct = lossPct, packets = packets))

    fun sample(profile: Profile, stats: LinkStats): Profile {
        // Sparse updates on static screens are normal. Missing data breaks a streak.
        if (stats.packets < 20 || stats.lossPct !in 0f..100f) {
            trend.reset()
            clearStreaks()
            return profile
        }
        val warning = trend.sample(stats)
        val queue = stats.jitterBufferMs ?: 0
        val froze = (stats.freezes ?: 0) > 0
        val congested = stats.rttMs >= 220 || stats.lossPct >= 4f || queue >= 180
        // The 60 fps frame budget is 16.67 ms. Only react to sustained overload.
        val codecMs = maxOf(stats.decodeMs ?: 0, stats.encodeMs ?: 0)
        val sendQueue = stats.sendQueueMs ?: 0
        val pressure = codecMs >= 17 || sendQueue >= 50 || congested || stats.rttMs >= 140 || stats.lossPct >= 2f || queue >= 100 || froze
        val stable = codecMs < 13 && sendQueue < 25 && stats.rttMs in 1..90 && stats.lossPct < 1f && queue < 60 && !froze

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
        return next
    }

    private fun clearStreaks() { bad = 0; stressed = 0; good = 0 }

    fun reset() {
        trend.reset()
        clearStreaks()
        recovery = 10
        probeLeft = 0
    }
}

/** One governor per receiver. Native congestion control still owns the actual send rate. */
internal class RateCeiling {
    private var limit = 0
    private var stressed = 0
    private var clean = 0
    private var route = ""
    private var codec = ""

    fun reset(profile: Profile) {
        limit = profile.kbps
        stressed = 0
        clean = 0
        route = ""
        codec = ""
    }

    fun sample(profile: Profile, stats: LinkStats): Int {
        if (limit == 0) reset(profile)
        if (route != stats.route || codec != stats.codec) {
            stressed = 0
            clean = 0
            route = stats.route
            codec = stats.codec
        }
        if (stats.packets < 20 || stats.lossPct !in 0f..100f || stats.rttMs <= 0) {
            stressed = 0
            clean = 0
            return limit
        }
        val queue = stats.sendQueueMs
        val jitter = stats.jitterBufferMs
        val pressure = stats.lossPct >= 1.5f || (queue ?: 0) >= 35 || (jitter ?: 0) >= 90
        val stable = stats.lossPct < .5f && stats.rttMs <= 120 && jitter != null && jitter < 60 &&
            (queue ?: 0) < 20 && stats.kbps >= limit * .70 && (stats.freezes ?: 0) == 0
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
