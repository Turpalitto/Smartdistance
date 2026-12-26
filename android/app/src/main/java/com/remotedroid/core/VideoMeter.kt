package com.remotedroid.core

import org.webrtc.RTCStatsReport
import kotlin.math.roundToInt

/** Per-call sampler for the single screen track. Never retain addresses or a full report. */
internal class VideoMeter(private val sending: Boolean) {
    private data class Counters(
        val key: String, val timestampUs: Double, val bytes: Long, val packets: Long,
        val lost: Long?, val bufferDelay: Double?, val emitted: Long?, val freezes: Long?,
        val codecTime: Double?, val frames: Long?, val packetDelay: Double?,
    )
    private var prior: Counters? = null
    private var epoch = 0L

    fun read(report: RTCStatsReport): LinkStats {
        val records = report.statsMap
        val direction = if (sending) "outbound-rtp" else "inbound-rtp"
        val stream = records.values.firstOrNull {
            it.type == direction && (it.members["kind"] ?: it.members["mediaType"]) == "video"
        }
        val data = stream?.members.orEmpty()
        val transport = (data["transportId"] as? String)?.let(records::get)
            ?: records.values.singleOrNull { it.type == "transport" }
        val selected = transport?.members?.get("selectedCandidatePairId")
        val pair = if (selected is String) records[selected] else records.values.singleOrNull {
            it.type == "candidate-pair" && it.members["nominated"] == true && it.members["state"] == "succeeded"
        }
        val link = pair?.members.orEmpty()
        val local = (link["localCandidateId"] as? String)?.let(records::get)?.members?.get("candidateType")
        val remote = (link["remoteCandidateId"] as? String)?.let(records::get)?.members?.get("candidateType")
        val route = when {
            local == "relay" || remote == "relay" -> "TURN"
            local == "host" && remote == "host" -> "LAN/P2P"
            local != null || remote != null -> "P2P"
            else -> ""
        }
        val rtt = (link["currentRoundTripTime"] as? Number)?.toDouble()
        val codec = (data["codecId"] as? String)?.let(records::get)?.members?.get("mimeType") as? String
        val base = LinkStats(
            codec = codec?.substringAfter('/')?.take(16).orEmpty(),
            rttMs = if (rtt != null && rtt.isFinite() && rtt >= 0) (rtt * 1000).roundToInt().coerceAtLeast(1) else 0,
            fps = (data["framesPerSecond"] as? Number)?.toInt() ?: 0,
            route = route,
            pathEpoch = epoch,
            jitterMs = (data["jitter"] as? Number)?.toDouble()
                ?.takeIf { !sending && it.isFinite() && it in 0.0..60.0 }
                ?.let { (it * 1000).roundToInt() },
        )
        fun count(field: String) = (data[field] as? Number)?.toLong()
        val bytes = count(if (sending) "bytesSent" else "bytesReceived")
        val packets = count(if (sending) "packetsSent" else "packetsReceived")
        if (stream == null || bytes == null || packets == null) {
            prior = null
            return base
        }
        val now = Counters(
            "${stream.id}/${data["ssrc"]}/${pair?.id}", stream.timestampUs, bytes, packets, count("packetsLost"),
            (data["jitterBufferDelay"] as? Number)?.toDouble(), count("jitterBufferEmittedCount"), count("freezeCount"),
            (data[if (sending) "totalEncodeTime" else "totalDecodeTime"] as? Number)?.toDouble(),
            count(if (sending) "framesEncoded" else "framesDecoded"),
            (data["totalPacketSendDelay"] as? Number)?.toDouble(),
        )
        val old = prior
        prior = now
        if (old == null || old.key != now.key || bytes < old.bytes || packets < old.packets) {
            epoch++
            return base.copy(pathEpoch = epoch)
        }
        val elapsedUs = now.timestampUs - old.timestampUs
        if (elapsedUs !in 1.0..5_000_000.0) {
            epoch++
            return base.copy(pathEpoch = epoch)
        }

        // Cumulative packetsLost can decrease when delayed packets arrive (RFC 3550).
        val lost = if (!sending && now.lost != null && old.lost != null) (now.lost - old.lost).coerceAtLeast(0) else null
        val total = if (sending || lost != null) packets - old.packets + (lost ?: 0L) else 0L
        val emitted = if (now.emitted != null && old.emitted != null) now.emitted - old.emitted else 0L
        val delay = if (emitted > 0 && now.bufferDelay != null && old.bufferDelay != null)
            (now.bufferDelay - old.bufferDelay) * 1000 / emitted else null
        val freezes = if (now.freezes != null && old.freezes != null && now.freezes >= old.freezes)
            (now.freezes - old.freezes).toInt() else null

        val frames = if (now.frames != null && old.frames != null) now.frames - old.frames else 0
        fun averageMs(current: Double?, previous: Double?, count: Long): Int? {
            if (count < 10 || current == null || previous == null) return null
            return ((current - previous) * 1000 / count).takeIf { it.isFinite() && it in 0.0..5000.0 }?.roundToInt()
        }
        val perFrame = averageMs(now.codecTime, old.codecTime, frames)
        return base.copy(
            encodeMs = if (sending) perFrame else null,
            decodeMs = if (sending) null else perFrame,
            sendQueueMs = if (sending) averageMs(now.packetDelay, old.packetDelay, total) else null,
            kbps = ((bytes - old.bytes) * 8000.0 / elapsedUs).roundToInt(),
            lossPct = if (total > 0 && lost != null) lost * 100f / total else 0f,
            packets = total,
            jitterBufferMs = delay?.takeIf { it.isFinite() && it >= 0 }?.roundToInt(),
            freezes = freezes,
        )
    }
}
