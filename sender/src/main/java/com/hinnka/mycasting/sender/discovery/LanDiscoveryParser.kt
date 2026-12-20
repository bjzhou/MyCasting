package com.hinnka.mycasting.sender.discovery

import com.hinnka.mycasting.sender.stream.LanMirrorProtocol
import com.hinnka.mycasting.sender.stream.SimpleJson
import com.hinnka.mycasting.sender.stream.optInt
import com.hinnka.mycasting.sender.stream.optString
import java.nio.charset.StandardCharsets

/**
 * Pure-Kotlin parsing and deduplication logic for LAN Mirror discovery (mDNS TXT, UDP JSON, manual IP).
 */
object LanDiscoveryParser {

    fun parseUdpResponse(
        jsonText: String,
        fallbackIp: String,
        nowMs: Long
    ): DiscoveredReceiver? {
        val map = SimpleJson.parseObject(jsonText.trim()) ?: return null
        val version = map.optInt("ver", 0)
        if (version != LanMirrorProtocol.PROTOCOL_VERSION) return null

        val rawIp = map.optString("ip").trim()
        val ip = rawIp.ifEmpty { fallbackIp.trim() }
        if (ip.isEmpty() || ip == "0.0.0.0") return null

        val port = map.optInt("port", LanMirrorProtocol.DEFAULT_STREAM_PORT)
        if (port !in 1..65535) return null

        val id = map.optString("id").trim()
        val name = map.optString("name").trim().ifEmpty { "MyCasting TV ($ip)" }
        val maxW = map.optInt("maxW", 1920).coerceIn(320, 3840)
        val maxH = map.optInt("maxH", 1080).coerceIn(240, 2160)
        val maxFps = map.optInt("maxFps", 60).coerceIn(15, 60)
        val codecs = parseCodecList(map.optString("codecs", LanMirrorProtocol.CODEC_H264))
        val audio = map.optString("audio", LanMirrorProtocol.AUDIO_MODE_BT).trim()
            .ifEmpty { LanMirrorProtocol.AUDIO_MODE_BT }

        return DiscoveredReceiver(
            id = id,
            name = name,
            ip = ip,
            port = port,
            maxW = maxW,
            maxH = maxH,
            maxFps = maxFps,
            codecs = codecs,
            audio = audio,
            source = DiscoverySource.UDP,
            lastSeenMs = nowMs
        )
    }

    fun parseNsdAttributes(
        serviceName: String,
        hostIp: String,
        port: Int,
        attributes: Map<String, ByteArray?>,
        nowMs: Long
    ): DiscoveredReceiver? {
        val cleanIp = hostIp.trim()
        if (cleanIp.isEmpty() || cleanIp == "0.0.0.0" || port !in 1..65535) return null

        val txt = LinkedHashMap<String, String>(attributes.size)
        for ((k, v) in attributes) {
            if (v != null) {
                txt[k] = String(v, StandardCharsets.UTF_8).trim()
            }
        }

        val version = txt["ver"]?.toIntOrNull() ?: LanMirrorProtocol.PROTOCOL_VERSION
        if (version != LanMirrorProtocol.PROTOCOL_VERSION) return null

        val id = txt["id"].orEmpty().trim()
        val name = txt["name"]?.takeIf { it.isNotEmpty() }
            ?: serviceName.trim().ifEmpty { "MyCasting TV ($cleanIp)" }
        val maxW = (txt["maxW"]?.toIntOrNull() ?: 1920).coerceIn(320, 3840)
        val maxH = (txt["maxH"]?.toIntOrNull() ?: 1080).coerceIn(240, 2160)
        val maxFps = (txt["maxFps"]?.toIntOrNull() ?: 60).coerceIn(15, 60)
        val codecs = parseCodecList(txt["codecs"] ?: LanMirrorProtocol.CODEC_H264)
        val audio = txt["audio"]?.takeIf { it.isNotEmpty() } ?: LanMirrorProtocol.AUDIO_MODE_BT

        return DiscoveredReceiver(
            id = id,
            name = name,
            ip = cleanIp,
            port = port,
            maxW = maxW,
            maxH = maxH,
            maxFps = maxFps,
            codecs = codecs,
            audio = audio,
            source = DiscoverySource.MDNS,
            lastSeenMs = nowMs
        )
    }

    fun parseManualEndpoint(
        rawInput: String,
        defaultPort: Int = LanMirrorProtocol.DEFAULT_STREAM_PORT,
        nowMs: Long = 0L
    ): DiscoveredReceiver? {
        val trimmed = rawInput.trim()
        if (trimmed.isEmpty() || trimmed.any { it.isWhitespace() }) return null

        val host: String
        val port: Int
        val lastColon = trimmed.lastIndexOf(':')
        if (lastColon > 0 && trimmed.indexOf(':') == lastColon) {
            host = trimmed.substring(0, lastColon).trim()
            val portStr = trimmed.substring(lastColon + 1).trim()
            port = portStr.toIntOrNull() ?: return null
        } else if (lastColon == -1) {
            host = trimmed
            port = defaultPort
        } else {
            return null
        }

        if (host.isEmpty() || port !in 1..65535) return null
        if (!isPlausibleHost(host)) return null

        return DiscoveredReceiver(
            id = "",
            name = "手动电视 ($host)",
            ip = host,
            port = port,
            maxW = 1920,
            maxH = 1080,
            maxFps = 60,
            codecs = listOf(LanMirrorProtocol.CODEC_H264),
            audio = LanMirrorProtocol.AUDIO_MODE_BT,
            source = DiscoverySource.MANUAL,
            lastSeenMs = nowMs
        )
    }

    private fun parseCodecList(raw: String): List<String> {
        val list = raw.split(',')
            .map { it.trim().lowercase() }
            .filter { it.isNotEmpty() }
            .distinct()
        return list.ifEmpty { listOf(LanMirrorProtocol.CODEC_H264) }
    }

    private fun isPlausibleHost(host: String): Boolean {
        val ipv4Parts = host.split('.')
        if (ipv4Parts.size == 4 && ipv4Parts.all { part ->
                val n = part.toIntOrNull()
                n != null && n in 0..255
            }
        ) {
            return true
        }
        return host.length <= 253 &&
            host.all { it.isLetterOrDigit() || it == '.' || it == '-' } &&
            !host.startsWith('.') && !host.endsWith('.')
    }
}

/**
 * Thread-safe deduplicator merging mDNS and UDP discoveries by stable `id` or `ip:port`.
 */
class ReceiverDeduplicator(
    private val expiryMs: Long = 15_000L
) {
    private val entries = LinkedHashMap<String, DiscoveredReceiver>()

    @Synchronized
    fun upsert(candidate: DiscoveredReceiver): List<DiscoveredReceiver> {
        val matchingKey = findMatchingKey(candidate)
        if (matchingKey != null) {
            val existing = entries.remove(matchingKey)
            val merged = if (existing != null) merge(existing, candidate) else candidate
            entries[merged.dedupKey] = merged
        } else {
            entries[candidate.dedupKey] = candidate
        }
        return snapshotLocked()
    }

    @Synchronized
    fun removeByEndpoint(ip: String, port: Int): List<DiscoveredReceiver> {
        val toRemove = entries.entries
            .filter { (_, v) -> v.ip == ip && v.port == port }
            .map { it.key }
        for (key in toRemove) {
            entries.remove(key)
        }
        return snapshotLocked()
    }

    @Synchronized
    fun pruneStale(nowMs: Long): List<DiscoveredReceiver> {
        val iterator = entries.entries.iterator()
        while (iterator.hasNext()) {
            val entry = iterator.next().value
            if (entry.source != DiscoverySource.MANUAL && nowMs - entry.lastSeenMs > expiryMs) {
                iterator.remove()
            }
        }
        return snapshotLocked()
    }

    @Synchronized
    fun clear(): List<DiscoveredReceiver> {
        entries.clear()
        return emptyList()
    }

    @Synchronized
    fun snapshot(): List<DiscoveredReceiver> = snapshotLocked()

    private fun findMatchingKey(candidate: DiscoveredReceiver): String? {
        if (candidate.normalizedId.isNotEmpty() && entries.containsKey(candidate.normalizedId)) {
            return candidate.normalizedId
        }
        for ((key, existing) in entries) {
            if (candidate.normalizedId.isNotEmpty() &&
                existing.normalizedId.isNotEmpty() &&
                existing.normalizedId == candidate.normalizedId
            ) {
                return key
            }
            if (existing.ip == candidate.ip && existing.port == candidate.port) {
                return key
            }
        }
        return null
    }

    private fun merge(existing: DiscoveredReceiver, incoming: DiscoveredReceiver): DiscoveredReceiver {
        val resolvedId = incoming.id.ifBlank { existing.id }
        val resolvedName = incoming.name.ifBlank { existing.name }
        val resolvedCodecs = if (incoming.codecs.isNotEmpty()) incoming.codecs else existing.codecs
        return incoming.copy(
            id = resolvedId,
            name = resolvedName,
            codecs = resolvedCodecs,
            lastSeenMs = maxOf(existing.lastSeenMs, incoming.lastSeenMs)
        )
    }

    private fun snapshotLocked(): List<DiscoveredReceiver> {
        return entries.values.sortedWith(
            compareBy<DiscoveredReceiver>({ it.name.lowercase() }, { it.ip }, { it.port })
        )
    }
}
