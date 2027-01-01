package com.hinnka.mycasting.protocol.lanmirror

import com.hinnka.mycasting.core.media.ByteBufferPool
import java.io.EOFException
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.nio.charset.StandardCharsets

/**
 * Thrown when an incoming or outgoing LAN Mirror wire packet violates the
 * `MCST` v1 framing specification (bad magic, invalid payload length, or malformed JSON).
 */
class LanMirrorProtocolException(
    message: String,
    cause: Throwable? = null,
) : IOException(message, cause)

/**
 * Immutable wire frame representation used for control messages, tests, and small payloads.
 */
data class LanMirrorFrame(
    val type: Int,
    val flags: Int = 0,
    val reserved: Int = 0,
    val ptsUs: Long = 0L,
    val payload: ByteArray = EMPTY_BYTES,
) {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is LanMirrorFrame) return false
        return type == other.type &&
            flags == other.flags &&
            reserved == other.reserved &&
            ptsUs == other.ptsUs &&
            payload.contentEquals(other.payload)
    }

    override fun hashCode(): Int {
        var result = type
        result = 31 * result + flags
        result = 31 * result + reserved
        result = 31 * result + ptsUs.hashCode()
        result = 31 * result + payload.contentHashCode()
        return result
    }

    companion object {
        val EMPTY_BYTES: ByteArray = ByteArray(0)
    }
}

/**
 * Zero-copy pooled wire frame whose payload resides inside a [ByteBufferPool.PooledBuffer].
 * Callers MUST either call [release] or transfer ownership of [pooledBuffer] (e.g. to [VideoSyncPacer]).
 */
class PooledLanMirrorFrame(
    val type: Int,
    val flags: Int,
    val reserved: Int,
    val payloadLength: Int,
    val ptsUs: Long,
    val pooledBuffer: ByteBufferPool.PooledBuffer?,
) {
    fun payloadByteArrayCopy(): ByteArray {
        val len = payloadLength
        val pb = pooledBuffer ?: return LanMirrorFrame.EMPTY_BYTES
        if (len == 0) return LanMirrorFrame.EMPTY_BYTES
        val buf = pb.buffer
        return if (buf.hasArray()) {
            buf.array().copyOfRange(buf.arrayOffset(), buf.arrayOffset() + len)
        } else {
            val copy = ByteArray(len)
            val dup = buf.duplicate()
            dup.position(0)
            dup.limit(len)
            dup.get(copy)
            copy
        }
    }

    fun release() {
        pooledBuffer?.release()
    }
}

/**
 * Parsed `0x01 HELLO` handshake payload sent by the Phone Sender.
 */
data class LanMirrorHello(
    val ver: Int,
    val clientName: String,
    val codec: String,
    val width: Int,
    val height: Int,
    val fps: Int,
    val rotation: Int = 0,
)

/**
 * `0x02 HELLO_ACK` handshake response payload sent by the TV Receiver.
 */
data class LanMirrorHelloAck(
    val ver: Int = LanMirrorFrameCodec.PROTOCOL_VERSION,
    val accepted: Boolean,
    val maxW: Int,
    val maxH: Int,
    val maxFps: Int,
    val syncDelayMs: Int,
    val reason: String? = null,
)

/**
 * Unicast UDP discovery JSON response sent in reply to `MYCAST_DISCOVER_V1`.
 */
data class LanMirrorDiscoveryResponse(
    val ver: Int = LanMirrorFrameCodec.PROTOCOL_VERSION,
    val id: String,
    val name: String,
    val ip: String,
    val port: Int,
    val maxW: Int,
    val maxH: Int,
    val maxFps: Int,
    val codecs: String,
    val audio: String = LanMirrorDiscoveryServer.AUDIO_MODE_BT,
)

/**
 * Big-Endian 20-byte `"MCST"` wire framing codec per `docs/lan-mirror-protocol.md` Section 4 & 5.
 *
 * Packet layout (all multi-byte integers Big-Endian):
 * - bytes `0..3`:  magic = `0x4D 0x43 0x53 0x54` (`"MCST"`)
 * - byte  `4`:     `type` (`uint8`, `0x01..0x09`)
 * - byte  `5`:     `flags` (`uint8`, `0x00` in v1)
 * - bytes `6..7`:  `reserved` (`uint16`, `0x0000` in v1)
 * - bytes `8..11`: `payloadLength` (`int32`, `0..4_194_304`)
 * - bytes `12..19`:`ptsUs` (`int64`)
 * - bytes `20..`:  `payload` (`payloadLength` bytes)
 */
object LanMirrorFrameCodec {

    const val PROTOCOL_VERSION: Int = 1

    const val MAGIC_0: Byte = 0x4D // 'M'
    const val MAGIC_1: Byte = 0x43 // 'C'
    const val MAGIC_2: Byte = 0x53 // 'S'
    const val MAGIC_3: Byte = 0x54 // 'T'

    const val HEADER_SIZE: Int = 20
    const val MAX_PAYLOAD_BYTES: Int = 4 * 1024 * 1024 // 4 MiB safety cap

    const val TYPE_HELLO: Int = 0x01
    const val TYPE_HELLO_ACK: Int = 0x02
    const val TYPE_VIDEO_CONFIG: Int = 0x03
    const val TYPE_VIDEO_IDR: Int = 0x04
    const val TYPE_VIDEO_FRAME: Int = 0x05
    const val TYPE_REQUEST_IDR: Int = 0x06
    const val TYPE_PING: Int = 0x07
    const val TYPE_PONG: Int = 0x08
    const val TYPE_STOP: Int = 0x09
    const val TYPE_AUDIO_PCM: Int = 0x0A

    /**
     * Reads one framed packet into a newly allocated [ByteArray] payload.
     * Returns `null` on clean EOF before the first byte of the header.
     */
    @Throws(IOException::class)
    fun readFrame(
        input: InputStream,
        headerScratch: ByteArray = ByteArray(HEADER_SIZE),
    ): LanMirrorFrame? {
        require(headerScratch.size >= HEADER_SIZE) { "headerScratch must be >= $HEADER_SIZE bytes" }

        val firstRead = readHeaderOrEof(input, headerScratch)
        if (!firstRead) return null

        val type = headerScratch[4].toInt() and 0xFF
        val flags = headerScratch[5].toInt() and 0xFF
        val reserved = ((headerScratch[6].toInt() and 0xFF) shl 8) or (headerScratch[7].toInt() and 0xFF)
        val payloadLength = readInt32Be(headerScratch, 8)
        val ptsUs = readInt64Be(headerScratch, 12)

        validateHeader(headerScratch, payloadLength)

        val payload = if (payloadLength == 0) {
            LanMirrorFrame.EMPTY_BYTES
        } else {
            ByteArray(payloadLength).also { buf ->
                readFully(input, buf, 0, payloadLength)
            }
        }
        return LanMirrorFrame(
            type = type,
            flags = flags,
            reserved = reserved,
            ptsUs = ptsUs,
            payload = payload,
        )
    }

    /**
     * Reads one framed packet using [bufferPool] to avoid per-frame allocations on the hot video path.
     * Returns `null` on clean EOF before the first byte of the header.
     *
     * If reading the payload fails mid-frame, any acquired [ByteBufferPool.PooledBuffer] is released
     * automatically before the exception propagates.
     */
    @Throws(IOException::class)
    fun readPooledFrame(
        input: InputStream,
        bufferPool: ByteBufferPool,
        headerScratch: ByteArray = ByteArray(HEADER_SIZE),
    ): PooledLanMirrorFrame? {
        require(headerScratch.size >= HEADER_SIZE) { "headerScratch must be >= $HEADER_SIZE bytes" }

        val hasHeader = readHeaderOrEof(input, headerScratch)
        if (!hasHeader) return null

        val type = headerScratch[4].toInt() and 0xFF
        val flags = headerScratch[5].toInt() and 0xFF
        val reserved = ((headerScratch[6].toInt() and 0xFF) shl 8) or (headerScratch[7].toInt() and 0xFF)
        val payloadLength = readInt32Be(headerScratch, 8)
        val ptsUs = readInt64Be(headerScratch, 12)

        validateHeader(headerScratch, payloadLength)

        if (payloadLength == 0) {
            return PooledLanMirrorFrame(
                type = type,
                flags = flags,
                reserved = reserved,
                payloadLength = 0,
                ptsUs = ptsUs,
                pooledBuffer = null,
            )
        }

        val pooled = bufferPool.acquire(payloadLength)
        try {
            val buf = pooled.buffer
            if (buf.hasArray()) {
                readFully(input, buf.array(), buf.arrayOffset(), payloadLength)
            } else {
                val tmp = ByteArray(minOf(payloadLength, 16 * 1024))
                buf.clear()
                var remaining = payloadLength
                while (remaining > 0) {
                    val toRead = minOf(remaining, tmp.size)
                    readFully(input, tmp, 0, toRead)
                    buf.put(tmp, 0, toRead)
                    remaining -= toRead
                }
            }
            buf.position(0)
            buf.limit(payloadLength)
            return PooledLanMirrorFrame(
                type = type,
                flags = flags,
                reserved = reserved,
                payloadLength = payloadLength,
                ptsUs = ptsUs,
                pooledBuffer = pooled,
            )
        } catch (t: Throwable) {
            pooled.release()
            throw t
        }
    }

    /**
     * Writes a single framed packet to [output] and flushes.
     * Callers MUST serialize concurrent writes to the same [OutputStream].
     */
    @Throws(IOException::class)
    fun writeFrame(
        output: OutputStream,
        type: Int,
        ptsUs: Long = 0L,
        payload: ByteArray = LanMirrorFrame.EMPTY_BYTES,
        offset: Int = 0,
        length: Int = payload.size - offset,
        flags: Int = 0,
        reserved: Int = 0,
        headerScratch: ByteArray = ByteArray(HEADER_SIZE),
    ) {
        require(headerScratch.size >= HEADER_SIZE) { "headerScratch must be >= $HEADER_SIZE bytes" }
        if (length < 0 || length > MAX_PAYLOAD_BYTES) {
            throw LanMirrorProtocolException("Payload length out of bounds: $length (max $MAX_PAYLOAD_BYTES)")
        }
        require(offset >= 0 && offset + length <= payload.size) {
            "Invalid payload slice: offset=$offset length=$length size=${payload.size}"
        }

        encodeHeader(
            dest = headerScratch,
            type = type,
            flags = flags,
            reserved = reserved,
            payloadLength = length,
            ptsUs = ptsUs,
        )
        output.write(headerScratch, 0, HEADER_SIZE)
        if (length > 0) {
            output.write(payload, offset, length)
        }
        output.flush()
    }

    /**
     * Writes an empty-payload control frame (`REQUEST_IDR`, `PING`, `PONG`, `STOP`).
     */
    @Throws(IOException::class)
    fun writeControlFrame(
        output: OutputStream,
        type: Int,
        ptsUs: Long = 0L,
        headerScratch: ByteArray = ByteArray(HEADER_SIZE),
    ) {
        writeFrame(
            output = output,
            type = type,
            ptsUs = ptsUs,
            payload = LanMirrorFrame.EMPTY_BYTES,
            offset = 0,
            length = 0,
            headerScratch = headerScratch,
        )
    }

    /**
     * Encodes a 20-byte Big-Endian `"MCST"` header into [dest].
     */
    fun encodeHeader(
        dest: ByteArray,
        type: Int,
        flags: Int = 0,
        reserved: Int = 0,
        payloadLength: Int = 0,
        ptsUs: Long = 0L,
    ) {
        require(dest.size >= HEADER_SIZE) { "Header buffer must be >= $HEADER_SIZE bytes" }
        if (payloadLength < 0 || payloadLength > MAX_PAYLOAD_BYTES) {
            throw LanMirrorProtocolException("Payload length out of bounds: $payloadLength")
        }
        dest[0] = MAGIC_0
        dest[1] = MAGIC_1
        dest[2] = MAGIC_2
        dest[3] = MAGIC_3
        dest[4] = (type and 0xFF).toByte()
        dest[5] = (flags and 0xFF).toByte()
        dest[6] = ((reserved ushr 8) and 0xFF).toByte()
        dest[7] = (reserved and 0xFF).toByte()
        writeInt32Be(dest, 8, payloadLength)
        writeInt64Be(dest, 12, ptsUs)
    }

    // ---- JSON payload codecs (pure Kotlin, zero Android org.json dependency) ----

    fun encodeHelloJson(hello: LanMirrorHello): ByteArray {
        val sb = StringBuilder(128)
        sb.append('{')
        sb.append("\"ver\":").append(hello.ver)
        sb.append(",\"clientName\":"); appendJsonString(sb, hello.clientName)
        sb.append(",\"codec\":"); appendJsonString(sb, hello.codec)
        sb.append(",\"width\":").append(hello.width)
        sb.append(",\"height\":").append(hello.height)
        sb.append(",\"fps\":").append(hello.fps)
        sb.append(",\"rotation\":").append(hello.rotation)
        sb.append('}')
        return sb.toString().toByteArray(StandardCharsets.UTF_8)
    }

    @Throws(LanMirrorProtocolException::class)
    fun parseHelloJson(payload: ByteArray, offset: Int = 0, length: Int = payload.size - offset): LanMirrorHello {
        val text = String(payload, offset, length, StandardCharsets.UTF_8)
        val obj = parseJsonObject(text)
        val ver = obj.getInt("ver")
            ?: throw LanMirrorProtocolException("HELLO missing required integer 'ver'")
        val clientName = obj.getString("clientName") ?: ""
        val codec = obj.getString("codec")
            ?: throw LanMirrorProtocolException("HELLO missing required string 'codec'")
        val width = obj.getInt("width")
            ?: throw LanMirrorProtocolException("HELLO missing required integer 'width'")
        val height = obj.getInt("height")
            ?: throw LanMirrorProtocolException("HELLO missing required integer 'height'")
        val fps = obj.getInt("fps")
            ?: throw LanMirrorProtocolException("HELLO missing required integer 'fps'")
        val rotation = obj.getInt("rotation") ?: 0
        return LanMirrorHello(
            ver = ver,
            clientName = clientName,
            codec = codec,
            width = width,
            height = height,
            fps = fps,
            rotation = rotation,
        )
    }

    fun encodeHelloAckJson(ack: LanMirrorHelloAck): ByteArray {
        val sb = StringBuilder(128)
        sb.append('{')
        sb.append("\"ver\":").append(ack.ver)
        sb.append(",\"accepted\":").append(ack.accepted)
        sb.append(",\"maxW\":").append(ack.maxW)
        sb.append(",\"maxH\":").append(ack.maxH)
        sb.append(",\"maxFps\":").append(ack.maxFps)
        sb.append(",\"syncDelayMs\":").append(ack.syncDelayMs)
        if (!ack.reason.isNullOrEmpty()) {
            sb.append(",\"reason\":"); appendJsonString(sb, ack.reason)
        }
        sb.append('}')
        return sb.toString().toByteArray(StandardCharsets.UTF_8)
    }

    @Throws(LanMirrorProtocolException::class)
    fun parseHelloAckJson(payload: ByteArray, offset: Int = 0, length: Int = payload.size - offset): LanMirrorHelloAck {
        val text = String(payload, offset, length, StandardCharsets.UTF_8)
        val obj = parseJsonObject(text)
        val ver = obj.getInt("ver")
            ?: throw LanMirrorProtocolException("HELLO_ACK missing required integer 'ver'")
        val accepted = obj.getBoolean("accepted")
            ?: throw LanMirrorProtocolException("HELLO_ACK missing required boolean 'accepted'")
        val maxW = obj.getInt("maxW") ?: 1920
        val maxH = obj.getInt("maxH") ?: 1080
        val maxFps = obj.getInt("maxFps") ?: 60
        val syncDelayMs = obj.getInt("syncDelayMs") ?: 0
        val reason = obj.getString("reason")
        return LanMirrorHelloAck(
            ver = ver,
            accepted = accepted,
            maxW = maxW,
            maxH = maxH,
            maxFps = maxFps,
            syncDelayMs = syncDelayMs,
            reason = reason,
        )
    }

    fun encodeDiscoveryResponseJson(response: LanMirrorDiscoveryResponse): ByteArray {
        val sb = StringBuilder(192)
        sb.append('{')
        sb.append("\"ver\":").append(response.ver)
        sb.append(",\"id\":"); appendJsonString(sb, response.id)
        sb.append(",\"name\":"); appendJsonString(sb, response.name)
        sb.append(",\"ip\":"); appendJsonString(sb, response.ip)
        sb.append(",\"port\":").append(response.port)
        sb.append(",\"maxW\":").append(response.maxW)
        sb.append(",\"maxH\":").append(response.maxH)
        sb.append(",\"maxFps\":").append(response.maxFps)
        sb.append(",\"codecs\":"); appendJsonString(sb, response.codecs)
        sb.append(",\"audio\":"); appendJsonString(sb, response.audio)
        sb.append('}')
        return sb.toString().toByteArray(StandardCharsets.UTF_8)
    }

    @Throws(LanMirrorProtocolException::class)
    fun parseDiscoveryResponseJson(
        payload: ByteArray,
        offset: Int = 0,
        length: Int = payload.size - offset,
    ): LanMirrorDiscoveryResponse {
        val text = String(payload, offset, length, StandardCharsets.UTF_8)
        val obj = parseJsonObject(text)
        val ver = obj.getInt("ver")
            ?: throw LanMirrorProtocolException("Discovery response missing 'ver'")
        val id = obj.getString("id") ?: ""
        val name = obj.getString("name") ?: ""
        val ip = obj.getString("ip") ?: ""
        val port = obj.getInt("port")
            ?: throw LanMirrorProtocolException("Discovery response missing 'port'")
        val maxW = obj.getInt("maxW") ?: 1920
        val maxH = obj.getInt("maxH") ?: 1080
        val maxFps = obj.getInt("maxFps") ?: 60
        val codecs = obj.getString("codecs") ?: "h264"
        val audio = obj.getString("audio") ?: LanMirrorDiscoveryServer.AUDIO_MODE_BT
        return LanMirrorDiscoveryResponse(
            ver = ver,
            id = id,
            name = name,
            ip = ip,
            port = port,
            maxW = maxW,
            maxH = maxH,
            maxFps = maxFps,
            codecs = codecs,
            audio = audio,
        )
    }

    // ---- Internal binary helpers ----

    private fun readHeaderOrEof(input: InputStream, header: ByteArray): Boolean {
        val first = input.read()
        if (first < 0) return false
        header[0] = first.toByte()
        readFully(input, header, 1, HEADER_SIZE - 1)
        return true
    }

    private fun readFully(input: InputStream, dest: ByteArray, offset: Int, length: Int) {
        var read = 0
        while (read < length) {
            val n = input.read(dest, offset + read, length - read)
            if (n < 0) {
                throw EOFException("Unexpected EOF after $read of $length bytes")
            }
            read += n
        }
    }

    private fun validateHeader(header: ByteArray, payloadLength: Int) {
        if (header[0] != MAGIC_0 ||
            header[1] != MAGIC_1 ||
            header[2] != MAGIC_2 ||
            header[3] != MAGIC_3
        ) {
            val hex = String.format(
                "%02X %02X %02X %02X",
                header[0].toInt() and 0xFF,
                header[1].toInt() and 0xFF,
                header[2].toInt() and 0xFF,
                header[3].toInt() and 0xFF,
            )
            throw LanMirrorProtocolException("Invalid LAN Mirror magic: $hex (expected 4D 43 53 54)")
        }
        if (payloadLength < 0 || payloadLength > MAX_PAYLOAD_BYTES) {
            throw LanMirrorProtocolException(
                "Invalid payloadLength $payloadLength (must be 0..$MAX_PAYLOAD_BYTES)",
            )
        }
    }

    private fun readInt32Be(src: ByteArray, offset: Int): Int {
        return ((src[offset].toInt() and 0xFF) shl 24) or
            ((src[offset + 1].toInt() and 0xFF) shl 16) or
            ((src[offset + 2].toInt() and 0xFF) shl 8) or
            (src[offset + 3].toInt() and 0xFF)
    }

    private fun readInt64Be(src: ByteArray, offset: Int): Long {
        return ((src[offset].toLong() and 0xFFL) shl 56) or
            ((src[offset + 1].toLong() and 0xFFL) shl 48) or
            ((src[offset + 2].toLong() and 0xFFL) shl 40) or
            ((src[offset + 3].toLong() and 0xFFL) shl 32) or
            ((src[offset + 4].toLong() and 0xFFL) shl 24) or
            ((src[offset + 5].toLong() and 0xFFL) shl 16) or
            ((src[offset + 6].toLong() and 0xFFL) shl 8) or
            (src[offset + 7].toLong() and 0xFFL)
    }

    private fun writeInt32Be(dest: ByteArray, offset: Int, value: Int) {
        dest[offset] = ((value ushr 24) and 0xFF).toByte()
        dest[offset + 1] = ((value ushr 16) and 0xFF).toByte()
        dest[offset + 2] = ((value ushr 8) and 0xFF).toByte()
        dest[offset + 3] = (value and 0xFF).toByte()
    }

    private fun writeInt64Be(dest: ByteArray, offset: Int, value: Long) {
        dest[offset] = ((value ushr 56) and 0xFFL).toByte()
        dest[offset + 1] = ((value ushr 48) and 0xFFL).toByte()
        dest[offset + 2] = ((value ushr 40) and 0xFFL).toByte()
        dest[offset + 3] = ((value ushr 32) and 0xFFL).toByte()
        dest[offset + 4] = ((value ushr 24) and 0xFFL).toByte()
        dest[offset + 5] = ((value ushr 16) and 0xFFL).toByte()
        dest[offset + 6] = ((value ushr 8) and 0xFFL).toByte()
        dest[offset + 7] = (value and 0xFFL).toByte()
    }

    // ---- Lightweight RFC 8259 JSON encoder / parser ----

    private fun appendJsonString(sb: StringBuilder, value: String) {
        sb.append('"')
        for (i in value.indices) {
            when (val ch = value[i]) {
                '"' -> sb.append("\\\"")
                '\\' -> sb.append("\\\\")
                '\b' -> sb.append("\\b")
                '\u000C' -> sb.append("\\f")
                '\n' -> sb.append("\\n")
                '\r' -> sb.append("\\r")
                '\t' -> sb.append("\\t")
                else -> {
                    if (ch.code < 0x20) {
                        sb.append(String.format("\\u%04x", ch.code))
                    } else {
                        sb.append(ch)
                    }
                }
            }
        }
        sb.append('"')
    }

    private class JsonObjectMap(private val entries: Map<String, Any?>) {
        fun getString(key: String): String? = entries[key] as? String
        fun getBoolean(key: String): Boolean? = entries[key] as? Boolean
        fun getInt(key: String): Int? = (entries[key] as? Number)?.toInt()
    }

    private fun parseJsonObject(text: String): JsonObjectMap {
        val parser = MiniJsonParser(text)
        val result = parser.parseRootObject()
        return JsonObjectMap(result)
    }

    private class MiniJsonParser(private val s: String) {
        private var pos = 0

        fun parseRootObject(): Map<String, Any?> {
            skipWhitespace()
            val obj = parseObject()
            skipWhitespace()
            if (pos != s.length) {
                throw LanMirrorProtocolException("Trailing characters in JSON at index $pos")
            }
            return obj
        }

        private fun parseObject(): Map<String, Any?> {
            expect('{')
            skipWhitespace()
            val map = LinkedHashMap<String, Any?>()
            if (peek() == '}') {
                pos++
                return map
            }
            while (true) {
                skipWhitespace()
                val key = parseString()
                skipWhitespace()
                expect(':')
                skipWhitespace()
                val value = parseValue()
                map[key] = value
                skipWhitespace()
                when (peek()) {
                    ',' -> pos++
                    '}' -> {
                        pos++
                        return map
                    }
                    else -> throw LanMirrorProtocolException("Expected ',' or '}' at index $pos")
                }
            }
        }

        private fun parseArray(): List<Any?> {
            expect('[')
            skipWhitespace()
            val list = ArrayList<Any?>()
            if (peek() == ']') {
                pos++
                return list
            }
            while (true) {
                skipWhitespace()
                list.add(parseValue())
                skipWhitespace()
                when (peek()) {
                    ',' -> pos++
                    ']' -> {
                        pos++
                        return list
                    }
                    else -> throw LanMirrorProtocolException("Expected ',' or ']' at index $pos")
                }
            }
        }

        private fun parseValue(): Any? {
            skipWhitespace()
            val ch = peek() ?: throw LanMirrorProtocolException("Unexpected end of JSON")
            return when (ch) {
                '"' -> parseString()
                '{' -> parseObject()
                '[' -> parseArray()
                't' -> {
                    expectLiteral("true")
                    true
                }
                'f' -> {
                    expectLiteral("false")
                    false
                }
                'n' -> {
                    expectLiteral("null")
                    null
                }
                '-', in '0'..'9' -> parseNumber()
                else -> throw LanMirrorProtocolException("Unexpected token '$ch' at index $pos")
            }
        }

        private fun parseString(): String {
            expect('"')
            val sb = StringBuilder()
            while (pos < s.length) {
                val ch = s[pos++]
                when (ch) {
                    '"' -> return sb.toString()
                    '\\' -> {
                        if (pos >= s.length) {
                            throw LanMirrorProtocolException("Unterminated escape in JSON string")
                        }
                        when (val esc = s[pos++]) {
                            '"' -> sb.append('"')
                            '\\' -> sb.append('\\')
                            '/' -> sb.append('/')
                            'b' -> sb.append('\b')
                            'f' -> sb.append('\u000C')
                            'n' -> sb.append('\n')
                            'r' -> sb.append('\r')
                            't' -> sb.append('\t')
                            'u' -> {
                                if (pos + 4 > s.length) {
                                    throw LanMirrorProtocolException("Invalid unicode escape at index $pos")
                                }
                                val hex = s.substring(pos, pos + 4)
                                val code = hex.toIntOrNull(16)
                                    ?: throw LanMirrorProtocolException("Invalid hex '\\u$hex'")
                                sb.append(code.toChar())
                                pos += 4
                            }
                            else -> throw LanMirrorProtocolException("Invalid escape '\\$esc'")
                        }
                    }
                    else -> sb.append(ch)
                }
            }
            throw LanMirrorProtocolException("Unterminated JSON string")
        }

        private fun parseNumber(): Number {
            val start = pos
            if (peek() == '-') pos++
            var hasDigits = false
            while (pos < s.length && s[pos] in '0'..'9') {
                pos++
                hasDigits = true
            }
            if (!hasDigits) {
                throw LanMirrorProtocolException("Invalid JSON number at index $start")
            }
            var isFloat = false
            if (pos < s.length && s[pos] == '.') {
                isFloat = true
                pos++
                while (pos < s.length && s[pos] in '0'..'9') pos++
            }
            if (pos < s.length && (s[pos] == 'e' || s[pos] == 'E')) {
                isFloat = true
                pos++
                if (pos < s.length && (s[pos] == '+' || s[pos] == '-')) pos++
                while (pos < s.length && s[pos] in '0'..'9') pos++
            }
            val token = s.substring(start, pos)
            return if (isFloat) {
                token.toDoubleOrNull()
                    ?: throw LanMirrorProtocolException("Malformed number '$token'")
            } else {
                token.toLongOrNull()
                    ?: throw LanMirrorProtocolException("Malformed integer '$token'")
            }
        }

        private fun expect(expected: Char) {
            if (pos >= s.length || s[pos] != expected) {
                throw LanMirrorProtocolException("Expected '$expected' at index $pos")
            }
            pos++
        }

        private fun expectLiteral(literal: String) {
            if (!s.startsWith(literal, pos)) {
                throw LanMirrorProtocolException("Expected '$literal' at index $pos")
            }
            pos += literal.length
        }

        private fun skipWhitespace() {
            while (pos < s.length) {
                when (s[pos]) {
                    ' ', '\t', '\r', '\n' -> pos++
                    else -> return
                }
            }
        }

        private fun peek(): Char? = if (pos < s.length) s[pos] else null
    }
}
