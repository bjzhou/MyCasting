package com.hinnka.mycasting.protocol.lelink

import com.hinnka.mycasting.protocol.airplay.PlistCodec
import java.net.URLDecoder
import java.util.Locale

/**
 * Pure protocol constants and codecs for Lebo's legacy Lelink v1 receiver dialect.
 *
 * The wire facts were verified against the supplied Lebo TV APK (`libelink.so` strings for
 * `_leboremote._tcp.`, `/send_videoInfo`, `/stream.xml`, `Stream-Time`, `Happycast/1.0` and
 * the 128-byte mirror frame path), and cross-checked with public clean-room Lelink receiver
 * implementations. No proprietary code or native libraries are included.
 */
object LelinkProtocol {
    const val DISCOVERY_UDP_PORT: Int = 25353

    /** Lebo's conventional Lelink control port; an ephemeral port is used if it is occupied. */
    const val DEFAULT_CONTROL_PORT: Int = 52245
    const val DEFAULT_MIRROR_PORT: Int = 0

    const val MDNS_SERVICE_TYPE: String = "_leboremote._tcp.local."
    const val PTBL_PREFIX: String = "magic-number:PTBL"
    const val LBTP_PREFIX: String = "magic-number:LBTP"
    const val ENVELOPE_SUFFIX: String = "\r\nxor-key:0000\r\n"
    const val SDK_VERSION: String = "3.18.99"
    const val RECEIVER_VERSION: String = "1"
    const val CHANNEL: String = "5.0.1"

    const val MIRROR_STREAM_TYPE: Int = 110
    const val MIRROR_REFRESH_RATE: Double = 60.0
    const val MIRROR_FRAME_HEADER_SIZE: Int = 128
    const val MAX_MIRROR_FRAME_BYTES: Int = 8 * 1024 * 1024

    val MIRROR_CODECS: String = "h264"

    data class Advertisement(
        val deviceName: String,
        val ip: String,
        val controlPort: Int,
        val mirrorPort: Int,
        val macAddress: String,
        val uuid: String,
        val width: Int = 1920,
        val height: Int = 1080,
    ) {
        val deviceNameForWire: String
            get() = deviceName.trim().take(48).ifEmpty { "MyCasting TV" }

        val macCompact: String
            get() = macAddress.replace(":", "").replace("-", "").uppercase(Locale.US)
    }

    data class DiscoveryMessage(
        val type: String,
        val fields: Map<String, Any?>,
    )

    data class MediaRequest(
        val url: String,
        val startPositionMs: Long = 0L,
        val mediaId: String = "",
        val headers: Map<String, String> = emptyMap(),
    )

    data class PlaybackSnapshot(
        val state: String,
        val mediaId: String,
        val positionMs: Long = 0L,
        val durationMs: Long = 0L,
        val volumePercent: Int = 100,
    )

    // ---------------------------------------------------------------------
    // Discovery (UDP 25353 + mDNS TXT)
    // ---------------------------------------------------------------------

    fun buildDiscoveryEnvelope(advertisement: Advertisement): ByteArray {
        // Real senders send magic-number:PTBL but only parse magic-number:LBTP on replies.
        // The JSON must be the third CRLF line and end with a trailing CRLF.
        return (LBTP_PREFIX + ENVELOPE_SUFFIX + buildDiscoveryJson(advertisement) + "\r\n")
            .toByteArray(Charsets.UTF_8)
    }

    fun buildDiscoveryJson(advertisement: Advertisement): String {
        val ad = advertisement
        // Numeric ports, no "vv" member, and channel 5.0.1 match the record parsed by
        // current Lebo/HappyCast phone senders (vv=="2" is the only V2 selector; absent
        // or non-"2" selects the legacy path).
        val fields = linkedMapOf<String, Any?>(
            "devicename" to ad.deviceNameForWire,
            "deviceip" to ad.ip,
            "u" to ad.uuid,
            "lelinkport" to ad.controlPort,
            "raop" to ad.controlPort,
            "airplay" to ad.controlPort,
            "channel" to CHANNEL,
            // Extra legacy fields used by the mirror/data path. Numeric control ports
            // remain numbers above; mirror is a string in the native wire format.
            "devicemac" to ad.macAddress,
            "mirror" to ad.mirrorPort.toString(),
            "port" to ad.controlPort,
            "remote" to ad.controlPort,
            "name" to ad.deviceNameForWire,
            "ip" to ad.ip,
            "deviceid" to ad.macCompact,
            "version" to RECEIVER_VERSION,
            "w" to ad.width,
            "h" to ad.height,
            "feature" to "0",
            "lebofeature" to "0",
            "packagename" to "",
            "ver" to SDK_VERSION,
            "appinfo" to "",
            "htv" to 0,
            "atv" to 0,
            "tunnels" to 0,
            "drainage" to 0,
        )
        return LelinkJson.stringify(fields)
    }

    fun buildTxtRecords(advertisement: Advertisement): Map<String, String> {
        val ad = advertisement
        val cp = ad.controlPort.toString()
        return linkedMapOf(
            "port" to cp,
            "version" to RECEIVER_VERSION,
            "w" to ad.width.toString(),
            "h" to ad.height.toString(),
            "remote" to cp,
            "lelinkport" to cp,
            "devicemac" to ad.macAddress,
            "channel" to CHANNEL,
            "feature" to "0",
            "lebofeature" to "0",
            "packagename" to "",
            "u" to ad.uuid,
            "ver" to SDK_VERSION,
            "appinfo" to "",
            "htv" to "0",
            "atv" to "0",
            "etv" to "",
            "hmd" to "",
            "hstv" to "",
            "a" to "",
            "tunnels" to "0",
            "drainage" to "0",
            "omd" to "",
            "raop" to cp,
            "airplay" to cp,
            "mirror" to ad.mirrorPort.toString(),
            "devicename" to ad.deviceNameForWire,
        )
    }

    fun parseDiscoveryMessage(data: ByteArray, offset: Int = 0, length: Int = data.size - offset): DiscoveryMessage? {
        if (length <= 0 || offset < 0 || offset + length > data.size) return null
        val ptbl = PTBL_PREFIX.toByteArray(Charsets.US_ASCII)
        val lbtp = LBTP_PREFIX.toByteArray(Charsets.US_ASCII)
        val prefixLength = when {
            matchesAscii(data, offset, length, ptbl) -> ptbl.size
            matchesAscii(data, offset, length, lbtp) -> lbtp.size
            else -> return null
        }
        var brace = -1
        val end = offset + length
        for (i in offset + prefixLength until end) {
            if (data[i] == '{'.code.toByte()) {
                brace = i
                break
            }
        }
        if (brace < 0) return null
        return try {
            val fields = LelinkJson.parseObject(String(data, brace, end - brace, Charsets.UTF_8))
            val type = (fields["type"] as? String).orEmpty()
            DiscoveryMessage(type, fields)
        } catch (_: Exception) {
            null
        }
    }

    private fun matchesAscii(data: ByteArray, offset: Int, length: Int, prefix: ByteArray): Boolean {
        if (length < prefix.size) return false
        for (index in prefix.indices) {
            if (data[offset + index] != prefix[index]) return false
        }
        return true
    }

    // ---------------------------------------------------------------------
    // Playback push request parsing
    // ---------------------------------------------------------------------

    fun parsePlayRequestBody(body: ByteArray): MediaRequest? {
        if (body.isEmpty()) return null
        val params: Map<String, Any?> = try {
            PlistCodec.parseMapAuto(body)
        } catch (_: Exception) {
            return null
        }
        val url = valueIgnoreCase(params, "Content-Location")?.toString()?.trim().orEmpty()
        if (url.isEmpty()) return null
        val start = parseSecondsToMs(valueIgnoreCase(params, "Start-Position"))
        val mediaId = valueIgnoreCase(params, "Content-URLID")?.toString().orEmpty()
        val headers = parseHeaders(valueIgnoreCase(params, "Content-Headers"))
        return MediaRequest(
            url = url,
            startPositionMs = start,
            mediaId = mediaId,
            headers = headers,
        )
    }

    fun parseSendVideoInfoBody(body: ByteArray): MediaRequest? {
        if (body.isEmpty()) return null
        val text = String(body, Charsets.UTF_8).trim()
        if (text.isEmpty()) return null
        val fields = try {
            LelinkJson.parseObject(text)
        } catch (_: Exception) {
            return null
        }
        val url = (fields["playUrl"] ?: fields["url"])?.toString()?.trim().orEmpty()
        if (url.isEmpty()) return null
        val start = parseSecondsToMs(fields["mStartPosition"] ?: fields["startPosition"])
        val mediaId = (fields["urlId"] ?: fields["urlID"])?.toString().orEmpty()
        val headers = parseHeaders(fields["header"])
        return MediaRequest(
            url = url,
            startPositionMs = start,
            mediaId = mediaId,
            headers = headers,
        )
    }

    /**
     * Parses the `header` member of `/send_videoInfo`: senders pass a JSON object, a JSON-encoded
     * object string, or raw `Key: Value` lines. Hop-by-hop headers are discarded so they cannot
     * break ExoPlayer's HTTP data source.
     */
    fun parseHeaders(raw: Any?): Map<String, String> {
        if (raw == null) return emptyMap()
        val pairs = mutableListOf<Pair<String, String>>()
        when (raw) {
            is Map<*, *> -> for ((k, v) in raw) {
                if (k != null && v != null) pairs += k.toString() to headerValue(v)
            }
            is Iterable<*> -> for (item in raw) {
                if (item is Map<*, *>) {
                    for ((k, v) in item) if (k != null && v != null) pairs += k.toString() to headerValue(v)
                }
            }
            else -> {
                val text = raw.toString().trim()
                if (text.startsWith("{")) {
                    val nested = runCatching { LelinkJson.parseObject(text) }.getOrNull()
                    if (nested != null) return parseHeaders(nested)
                }
                for (line in text.split('\n', '\r')) {
                    val clean = line.trim().trim(',').trim('"', '\'')
                    val colon = clean.indexOf(':')
                    if (colon > 0) {
                        pairs += clean.substring(0, colon).trim() to clean.substring(colon + 1).trim()
                    }
                }
            }
        }

        val result = LinkedHashMap<String, String>()
        for ((rawKey, rawValue) in pairs) {
            val key = rawKey.trim()
            val lower = key.lowercase(Locale.US)
            if (key.isEmpty() || lower in FORBIDDEN_HEADERS) continue
            if (key.any { it <= '\u0020' || it == ':' || it.code >= 0x7F }) continue
            val value = rawValue.replace('\r', ' ').replace('\n', ' ').trim()
            if (value.isEmpty()) continue
            // UrlMediaPlayer looks up the exact "User-Agent" spelling to configure its data source.
            val normalizedKey = if (lower == "user-agent") "User-Agent" else key
            val existing = result.keys.firstOrNull { it.equals(normalizedKey, ignoreCase = true) }
            if (existing != null) result.remove(existing)
            result[normalizedKey] = value
        }
        return result
    }

    private fun headerValue(value: Any?): String = when (value) {
        is Iterable<*> -> value.joinToString(" ") { it?.toString().orEmpty() }
        is Array<*> -> value.joinToString(" ") { it?.toString().orEmpty() }
        else -> value?.toString().orEmpty()
    }

    private fun valueIgnoreCase(params: Map<String, Any?>, key: String): Any? {
        return params.entries.firstOrNull { it.key.equals(key, ignoreCase = true) }?.value
    }

    fun parseSecondsToMs(raw: Any?): Long {
        val seconds = when (raw) {
            null -> 0.0
            is Number -> raw.toDouble()
            else -> parseClockSeconds(raw.toString())
        }
        if (!seconds.isFinite() || seconds <= 0.0) return 0L
        return (seconds * 1000.0).toLong().coerceAtLeast(0L)
    }

    fun parseClockSeconds(raw: String): Double {
        val text = raw.trim()
        if (text.isEmpty()) return 0.0
        if (':' !in text) return text.toDoubleOrNull() ?: 0.0
        var total = 0.0
        for (part in text.split(':')) {
            val value = part.trim().toDoubleOrNull() ?: return 0.0
            total = total * 60.0 + value
        }
        return total
    }

    fun parseQuery(target: String): Map<String, String> {
        val query = target.substringAfter('?', "")
        if (query.isEmpty()) return emptyMap()
        val result = LinkedHashMap<String, String>()
        for (pair in query.split('&')) {
            if (pair.isEmpty()) continue
            val key = pair.substringBefore('=')
            val value = pair.substringAfter('=', "")
            val decodedKey = runCatching { URLDecoder.decode(key, "UTF-8") }.getOrDefault(key)
            val decodedValue = runCatching { URLDecoder.decode(value, "UTF-8") }.getOrDefault(value)
            result[decodedKey] = decodedValue
        }
        return result
    }

    // ---------------------------------------------------------------------
    // XML plist response builders
    // ---------------------------------------------------------------------

    fun buildServerInfoPlist(advertisement: Advertisement): ByteArray {
        return PlistCodec.encodeXml(
            linkedMapOf(
                "deviceid" to advertisement.macCompact,
                "features" to "0x0",
                "srcvers" to "1.0",
                "protovers" to "1.0",
                "flags" to "0x4",
                "name" to advertisement.deviceNameForWire,
                "model" to "MyCasting",
                "vv" to 0,
            ),
        )
    }

    fun buildPlaybackInfoPlist(snapshot: PlaybackSnapshot): ByteArray {
        return PlistCodec.encodeXml(
            linkedMapOf(
                "duration" to (snapshot.durationMs.coerceAtLeast(0L) / 1000L),
                "position" to (snapshot.positionMs.coerceAtLeast(0L) / 1000L),
                "uuid" to snapshot.mediaId,
                "playid" to snapshot.mediaId,
                "state" to snapshot.state,
                "rate" to if (snapshot.state == "playing") 1.0 else 0.0,
            ),
        )
    }

    fun buildScrubResponse(snapshot: PlaybackSnapshot): ByteArray {
        val duration = snapshot.durationMs.coerceAtLeast(0L) / 1000.0
        val position = snapshot.positionMs.coerceAtLeast(0L) / 1000.0
        return String.format(
            Locale.US,
            "duration: %.3f\r\nposition: %.3f\r\n",
            duration,
            position,
        ).toByteArray(Charsets.US_ASCII)
    }

    /**
     * Capability reply used when a newer sender probes `/lelink-player-info` with its
     * `LeLink-Client-ID` header. These are the broadly compatible AirPlay-style capabilities
     * advertised by the public Lelink receiver: they let senders pick the unencrypted streaming
     * path instead of attempting the proprietary v2 SRP/ChaCha20 key exchange.
     */
    fun buildV2CompatibilityInfoPlist(advertisement: Advertisement, fps: Int = 60): ByteArray {
        val safeFps = fps.coerceIn(15, 60)
        return PlistCodec.encodeXml(
            linkedMapOf(
                "ast" to 1,
                "atv" to 0,
                "device-id" to "",
                "displays" to listOf(
                    linkedMapOf(
                        "height" to advertisement.height,
                        "refresh-rate" to safeFps,
                        "width" to advertisement.width,
                    ),
                ),
                "etv" to 1,
                "features" to 223,
                "hmd" to "",
                "hstv" to "320.00",
                "htv" to 1,
                "mst" to 2,
                "name" to advertisement.deviceNameForWire,
            ),
        )
    }

    private val FORBIDDEN_HEADERS = setOf(
        "host",
        "content-length",
        "transfer-encoding",
        "connection",
        "keep-alive",
        "proxy-connection",
        "te",
        "trailer",
        "upgrade",
        "expect",
        "accept-encoding",
    )
}
