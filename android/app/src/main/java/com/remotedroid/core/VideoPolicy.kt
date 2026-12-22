package com.remotedroid.core

internal fun isHevc(name: String) = name.equals("H265", true) || name.equals("HEVC", true)

internal fun codecRank(name: String, hardwareAv1: Boolean, hardwareHevc: Boolean = false): Int = when {
    hardwareAv1 && name.equals("AV1", true) -> 0
    hardwareHevc && isHevc(name) -> 1
    name.equals("H264", true) -> 2
    name.equals("AV1", true) || isHevc(name) -> 4
    else -> 3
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

// Apply downscaling before texture capture. Preserve aspect and even YUV dimensions.
internal fun captureDimensions(width: Int, height: Int, scale: Float): Pair<Int, Int> {
    require(width > 0 && height > 0 && scale in 1f..3f)
    val ratio = minOf(1.0, 1920.0 / maxOf(width, height)) / scale
    fun even(value: Int) = (kotlin.math.round(value * ratio / 2).toInt() * 2).coerceAtLeast(2)
    return even(width) to even(height)
}

// Measures delivery to the renderer, not screen scanout. Never retain frames.
internal data class Cadence(val fps: Double, val p95Ms: Int?)
internal class FrameCadence(startNs: Long) {
    private var start = startNs
    private var previous: Long? = null
    private var stamp: Long? = null
    private var count = 0
    private val buckets = IntArray(251)

    @Synchronized fun frame(timestampNs: Long, nowNs: Long) {
        if (stamp == timestampNs) return
        stamp = timestampNs
        previous?.let {
            val ms = ((nowNs - it + 500_000L) / 1_000_000L).coerceIn(0, 250).toInt()
            buckets[ms]++
        }
        previous = nowNs
        count++
    }

    @Synchronized fun sample(nowNs: Long): Cadence {
        val elapsed = (nowNs - start).coerceAtLeast(1L)
        val n = buckets.sum()
        var rank = (n * 95 + 99) / 100
        val p95 = if (n < 10) null else buckets.indices.first { rank -= buckets[it]; rank <= 0 }
        val value = Cadence(count * 1e9 / elapsed, p95)
        count = 0
        buckets.fill(0)
        start = nowNs
        return value
    }
}
