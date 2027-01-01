package com.hinnka.mycasting.sender.stream

import java.io.IOException

/**
 * Protocol constants and payload models matching `docs/lan-mirror-protocol.md` (v1) verbatim.
 */
object LanMirrorProtocol {
    const val PROTOCOL_VERSION = 1

    const val MDNS_SERVICE_TYPE = "_mycasting._tcp."
    const val DEFAULT_STREAM_PORT = 7237
    const val UDP_DISCOVERY_PORT = 7238
    const val UDP_DISCOVERY_REQUEST = "MYCAST_DISCOVER_V1"

    val HEADER_MAGIC = byteArrayOf(0x4D, 0x43, 0x53, 0x54) // ASCII "MCST"
    const val HEADER_SIZE = 20
    const val MAX_PAYLOAD_LENGTH = 4_194_304 // 4 MiB

    const val TYPE_HELLO = 0x01
    const val TYPE_HELLO_ACK = 0x02
    const val TYPE_VIDEO_CONFIG = 0x03
    const val TYPE_VIDEO_IDR = 0x04
    const val TYPE_VIDEO_FRAME = 0x05
    const val TYPE_REQUEST_IDR = 0x06
    const val TYPE_PING = 0x07
    const val TYPE_PONG = 0x08
    const val TYPE_STOP = 0x09
    const val TYPE_AUDIO_PCM = 0x0A

    const val CODEC_H264 = "h264"
    const val CODEC_HEVC = "hevc"
    const val AUDIO_MODE_BT = "bt"

    const val HANDSHAKE_TIMEOUT_MS = 5_000
    const val STREAM_READ_TIMEOUT_MS = 12_000
    const val PING_INTERVAL_MS = 2_000L
    const val PONG_TIMEOUT_MS = 10_000L
    const val SOCKET_BUFFER_BYTES = 524_288

    fun isKnownType(type: Int): Boolean = type in TYPE_HELLO..TYPE_AUDIO_PCM
}

class LanMirrorProtocolException(message: String) : IOException(message)

data class LanMirrorFrame(
    val type: Int,
    val flags: Int = 0,
    val ptsUs: Long = 0L,
    val payload: ByteArray = EMPTY_PAYLOAD
) {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is LanMirrorFrame) return false
        return type == other.type &&
            flags == other.flags &&
            ptsUs == other.ptsUs &&
            payload.contentEquals(other.payload)
    }

    override fun hashCode(): Int {
        var result = type
        result = 31 * result + flags
        result = 31 * result + ptsUs.hashCode()
        result = 31 * result + payload.contentHashCode()
        return result
    }

    companion object {
        val EMPTY_PAYLOAD = ByteArray(0)
    }
}

data class HelloRequest(
    val ver: Int = LanMirrorProtocol.PROTOCOL_VERSION,
    val clientName: String,
    val codec: String = LanMirrorProtocol.CODEC_H264,
    val width: Int,
    val height: Int,
    val fps: Int,
    val rotation: Int = 0
)

data class HelloAck(
    val ver: Int,
    val accepted: Boolean,
    val maxW: Int = 1920,
    val maxH: Int = 1080,
    val maxFps: Int = 60,
    val syncDelayMs: Int = 0,
    val reason: String? = null
)
