package com.hinnka.mycasting.sender.stream

import java.io.EOFException
import java.io.InputStream
import java.io.OutputStream
import java.nio.charset.StandardCharsets

/**
 * Exact 20-byte Big-Endian `"MCST"` frame codec conforming to `docs/lan-mirror-protocol.md`.
 *
 * Header layout (20 bytes):
 * - bytes 0..3:   magic = 0x4D, 0x43, 0x53, 0x54 ("MCST")
 * - byte 4:       type (uint8)
 * - byte 5:       flags (uint8, 0x00 in v1)
 * - bytes 6..7:   reserved (uint16 BE, 0x0000)
 * - bytes 8..11:  payloadLength (int32 BE, 0..4_194_304)
 * - bytes 12..19: ptsUs (int64 BE)
 */
object LanMirrorFrameCodec {

    fun writeFrame(
        output: OutputStream,
        type: Int,
        ptsUs: Long = 0L,
        payload: ByteArray = LanMirrorFrame.EMPTY_PAYLOAD,
        payloadOffset: Int = 0,
        payloadLength: Int = payload.size,
        flags: Int = 0
    ) {
        if (payloadLength < 0 || payloadLength > LanMirrorProtocol.MAX_PAYLOAD_LENGTH) {
            throw LanMirrorProtocolException("Invalid payload length: $payloadLength")
        }
        if (payloadOffset < 0 || payloadOffset + payloadLength > payload.size) {
            throw LanMirrorProtocolException("Payload bounds out of range: offset=$payloadOffset len=$payloadLength size=${payload.size}")
        }

        val header = ByteArray(LanMirrorProtocol.HEADER_SIZE)
        header[0] = LanMirrorProtocol.HEADER_MAGIC[0]
        header[1] = LanMirrorProtocol.HEADER_MAGIC[1]
        header[2] = LanMirrorProtocol.HEADER_MAGIC[2]
        header[3] = LanMirrorProtocol.HEADER_MAGIC[3]
        header[4] = (type and 0xFF).toByte()
        header[5] = (flags and 0xFF).toByte()
        header[6] = 0
        header[7] = 0

        header[8] = ((payloadLength ushr 24) and 0xFF).toByte()
        header[9] = ((payloadLength ushr 16) and 0xFF).toByte()
        header[10] = ((payloadLength ushr 8) and 0xFF).toByte()
        header[11] = (payloadLength and 0xFF).toByte()

        header[12] = ((ptsUs ushr 56) and 0xFF).toByte()
        header[13] = ((ptsUs ushr 48) and 0xFF).toByte()
        header[14] = ((ptsUs ushr 40) and 0xFF).toByte()
        header[15] = ((ptsUs ushr 32) and 0xFF).toByte()
        header[16] = ((ptsUs ushr 24) and 0xFF).toByte()
        header[17] = ((ptsUs ushr 16) and 0xFF).toByte()
        header[18] = ((ptsUs ushr 8) and 0xFF).toByte()
        header[19] = (ptsUs and 0xFF).toByte()

        output.write(header)
        if (payloadLength > 0) {
            output.write(payload, payloadOffset, payloadLength)
        }
        output.flush()
    }

    /**
     * Reads the next frame from [input].
     *
     * Returns `null` on a clean EOF at byte 0 of a frame header.
     * Throws [EOFException] if EOF occurs mid-header or mid-payload.
     * Throws [LanMirrorProtocolException] on bad magic or out-of-range payloadLength.
     * When [skipUnknownTypes] is `true`, unrecognized message types are discarded safely for
     * forward compatibility per Section 4.2 of the wire specification.
     */
    fun readFrame(input: InputStream, skipUnknownTypes: Boolean = true): LanMirrorFrame? {
        val header = ByteArray(LanMirrorProtocol.HEADER_SIZE)
        while (true) {
            val firstByte = input.read()
            if (firstByte == -1) {
                return null
            }
            header[0] = firstByte.toByte()
            readFully(input, header, 1, LanMirrorProtocol.HEADER_SIZE - 1)

            if (header[0] != LanMirrorProtocol.HEADER_MAGIC[0] ||
                header[1] != LanMirrorProtocol.HEADER_MAGIC[1] ||
                header[2] != LanMirrorProtocol.HEADER_MAGIC[2] ||
                header[3] != LanMirrorProtocol.HEADER_MAGIC[3]
            ) {
                throw LanMirrorProtocolException(
                    String.format(
                        "Invalid magic: 0x%02X 0x%02X 0x%02X 0x%02X",
                        header[0], header[1], header[2], header[3]
                    )
                )
            }

            val type = header[4].toInt() and 0xFF
            val flags = header[5].toInt() and 0xFF
            val payloadLength =
                ((header[8].toInt() and 0xFF) shl 24) or
                    ((header[9].toInt() and 0xFF) shl 16) or
                    ((header[10].toInt() and 0xFF) shl 8) or
                    (header[11].toInt() and 0xFF)

            if (payloadLength < 0 || payloadLength > LanMirrorProtocol.MAX_PAYLOAD_LENGTH) {
                throw LanMirrorProtocolException("Payload length out of range: $payloadLength")
            }

            val ptsUs =
                ((header[12].toLong() and 0xFFL) shl 56) or
                    ((header[13].toLong() and 0xFFL) shl 48) or
                    ((header[14].toLong() and 0xFFL) shl 40) or
                    ((header[15].toLong() and 0xFFL) shl 32) or
                    ((header[16].toLong() and 0xFFL) shl 24) or
                    ((header[17].toLong() and 0xFFL) shl 16) or
                    ((header[18].toLong() and 0xFFL) shl 8) or
                    (header[19].toLong() and 0xFFL)

            if (skipUnknownTypes && !LanMirrorProtocol.isKnownType(type)) {
                discardFully(input, payloadLength)
                continue
            }

            val payload = if (payloadLength == 0) {
                LanMirrorFrame.EMPTY_PAYLOAD
            } else {
                ByteArray(payloadLength).also { buf ->
                    readFully(input, buf, 0, payloadLength)
                }
            }
            return LanMirrorFrame(
                type = type,
                flags = flags,
                ptsUs = ptsUs,
                payload = payload
            )
        }
    }

    fun encodeHello(request: HelloRequest): ByteArray {
        val json = SimpleJson.buildObject(
            listOf(
                "ver" to request.ver,
                "clientName" to request.clientName,
                "codec" to request.codec,
                "width" to request.width,
                "height" to request.height,
                "fps" to request.fps,
                "rotation" to request.rotation
            )
        )
        return json.toByteArray(StandardCharsets.UTF_8)
    }

    fun decodeHello(payload: ByteArray): HelloRequest {
        val text = String(payload, StandardCharsets.UTF_8)
        val map = SimpleJson.parseObject(text)
            ?: throw LanMirrorProtocolException("Malformed HELLO JSON")
        return HelloRequest(
            ver = map.optInt("ver", 0),
            clientName = map.optString("clientName"),
            codec = map.optString("codec", LanMirrorProtocol.CODEC_H264),
            width = map.optInt("width", 0),
            height = map.optInt("height", 0),
            fps = map.optInt("fps", 0),
            rotation = map.optInt("rotation", 0)
        )
    }

    fun encodeHelloAck(ack: HelloAck): ByteArray {
        val fields = mutableListOf<Pair<String, Any?>>(
            "ver" to ack.ver,
            "accepted" to ack.accepted,
            "maxW" to ack.maxW,
            "maxH" to ack.maxH,
            "maxFps" to ack.maxFps,
            "syncDelayMs" to ack.syncDelayMs
        )
        if (!ack.reason.isNullOrBlank()) {
            fields.add("reason" to ack.reason)
        }
        return SimpleJson.buildObject(fields).toByteArray(StandardCharsets.UTF_8)
    }

    fun decodeHelloAck(payload: ByteArray): HelloAck {
        val text = String(payload, StandardCharsets.UTF_8)
        val map = SimpleJson.parseObject(text)
            ?: throw LanMirrorProtocolException("Malformed HELLO_ACK JSON")
        return HelloAck(
            ver = map.optInt("ver", 0),
            accepted = map.optBoolean("accepted", false),
            maxW = map.optInt("maxW", 1920).coerceAtLeast(160),
            maxH = map.optInt("maxH", 1080).coerceAtLeast(160),
            maxFps = map.optInt("maxFps", 60).coerceIn(15, 60),
            syncDelayMs = map.optInt("syncDelayMs", 0).coerceIn(0, 500),
            reason = (map["reason"] as? String)?.takeIf { it.isNotBlank() }
        )
    }

    private fun readFully(input: InputStream, target: ByteArray, offset: Int, length: Int) {
        var remaining = length
        var currentOffset = offset
        while (remaining > 0) {
            val read = input.read(target, currentOffset, remaining)
            if (read == -1) {
                throw EOFException("Unexpected EOF while reading $length bytes (remaining=$remaining)")
            }
            currentOffset += read
            remaining -= read
        }
    }

    private fun discardFully(input: InputStream, length: Int) {
        if (length <= 0) return
        val scratch = ByteArray(minOf(length, 4096))
        var remaining = length
        while (remaining > 0) {
            val toRead = minOf(remaining, scratch.size)
            val read = input.read(scratch, 0, toRead)
            if (read == -1) {
                throw EOFException("Unexpected EOF while skipping $length bytes (remaining=$remaining)")
            }
            remaining -= read
        }
    }
}
