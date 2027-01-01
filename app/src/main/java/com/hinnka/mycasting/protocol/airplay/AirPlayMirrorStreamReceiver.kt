package com.hinnka.mycasting.protocol.airplay

import android.util.Log
import com.hinnka.mycasting.core.media.ByteBufferPool
import com.hinnka.mycasting.core.media.MediaPipelineHost
import java.io.ByteArrayOutputStream
import java.io.EOFException
import java.io.InputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.atomic.AtomicBoolean
import javax.crypto.Cipher
import kotlin.math.roundToInt

/**
 * Decoupled video sink interface for AirPlay mirroring packets, enabling pure-JVM unit testing
 * without requiring Android MediaCodec.
 */
interface AirPlayVideoSink {
    fun onVideoConfig(spsPpsAnnexB: ByteArray, width: Int, height: Int)
    fun onVideoFrame(data: ByteArray, offset: Int, length: Int, ptsUs: Long, isAvcc: Boolean)
}

/**
 * Production [AirPlayVideoSink] bridging AirPlay mirroring frames directly to [MediaPipelineHost].
 */
class MediaPipelineVideoSink(
    private val mediaPipeline: MediaPipelineHost,
) : AirPlayVideoSink {
    override fun onVideoConfig(spsPpsAnnexB: ByteArray, width: Int, height: Int) {
        if (width >= 16 && height >= 16) {
            mediaPipeline.reconfigureVideoDimensions(width, height)
        }
        mediaPipeline.submitVideoAccessUnit(
            data = spsPpsAnnexB,
            offset = 0,
            length = spsPpsAnnexB.size,
            ptsUs = 0L,
            isAvcc = false,
        )
    }

    override fun onVideoFrame(data: ByteArray, offset: Int, length: Int, ptsUs: Long, isAvcc: Boolean) {
        mediaPipeline.submitVideoAccessUnit(
            data = data,
            offset = offset,
            length = length,
            ptsUs = ptsUs,
            isAvcc = isAvcc,
        )
    }
}

/**
 * Parsed 128-byte AirPlay screen mirroring packet header.
 */
data class MirrorPacketHeader(
    val payloadSize: Int,
    val payloadType: Int,
    val payloadOption: Int,
    val rawTimestamp: Long,
    val ptsUs: Long,
    val width: Int,
    val height: Int,
    /** Byte 5 of the header: e.g. 0x10 marks an IDR (key) frame on iOS/macOS senders. */
    val payloadFlags: Int = 0,
)

/**
 * TCP receiver for the AirPlay screen mirroring video stream (stream type 110).
 *
 * Reads 128-byte little-endian AirPlay mirror headers, decrypts video frames via optional
 * AES-128-CTR stream cipher, converts AVCC `avcC` SPS/PPS config packets (payloadType=1) into
 * Annex-B codec config, and submits 4-byte length-prefixed AVCC H.264 frames (payloadType=0)
 * directly to [videoSink] using [ByteBufferPool] to avoid per-frame GC allocations.
 */
class AirPlayMirrorStreamReceiver(
    private val videoSink: AirPlayVideoSink,
    private val bufferPool: ByteBufferPool = ByteBufferPool(),
    private val aesKey16: ByteArray? = null,
    private val aesIv16: ByteArray? = null,
    private val preferredPort: Int = DEFAULT_MIRROR_PORT,
    private val bindAddress: InetAddress? = null,
    private val onDisconnected: (() -> Unit)? = null,
) {

    private val running = AtomicBoolean(false)
    private var serverSocket: ServerSocket? = null
    @Volatile
    private var clientSocket: Socket? = null
    private var acceptThread: Thread? = null

    val localPort: Int
        get() = serverSocket?.localPort ?: -1

    fun start(): Int {
        if (running.getAndSet(true)) return localPort

        val srv = bindServerSocket(preferredPort, bindAddress)
        serverSocket = srv

        val thread = Thread({ acceptAndReadLoop(srv) }, "AirPlay-MirrorVideo-${srv.localPort}").apply {
            isDaemon = true
            start()
        }
        acceptThread = thread
        Log.i(TAG, "Mirror stream receiver listening on TCP port ${srv.localPort}")
        return srv.localPort
    }

    fun stop() {
        if (!running.getAndSet(false)) return
        runCatching { clientSocket?.close() }
        runCatching { serverSocket?.close() }
        clientSocket = null
        serverSocket = null
        acceptThread?.interrupt()
        acceptThread = null
    }

    private fun bindServerSocket(port: Int, address: InetAddress?): ServerSocket {
        if (port > 0) {
            val bound = runCatching {
                ServerSocket().apply {
                    reuseAddress = true
                    bind(InetSocketAddress(address, port), 4)
                }
            }.getOrNull()
            if (bound != null) return bound
        }
        return ServerSocket().apply {
            reuseAddress = true
            bind(InetSocketAddress(address, 0), 4)
        }
    }

    private fun acceptAndReadLoop(srv: ServerSocket) {
        try {
            while (running.get()) {
                val socket = srv.accept()
                clientSocket = socket
                socket.tcpNoDelay = true
                runCatching { socket.receiveBufferSize = 2 * 1024 * 1024 }
                Log.i(TAG, "AirPlay mirror video client connected from ${socket.inetAddress?.hostAddress}")

                try {
                    processStream(socket.getInputStream())
                } catch (e: EOFException) {
                    Log.i(TAG, "AirPlay mirror video stream closed by client")
                } catch (e: Exception) {
                    if (running.get()) {
                        Log.w(TAG, "Mirror video stream error", e)
                    }
                } finally {
                    runCatching { socket.close() }
                    if (clientSocket === socket) clientSocket = null
                    onDisconnected?.invoke()
                }
            }
        } catch (e: Exception) {
            if (running.get()) {
                Log.w(TAG, "Mirror video accept loop terminated", e)
            }
        }
    }

    /**
     * Reads and dispatches AirPlay mirror packets from [input] until EOF or [stop].
     * Exposed as internal for direct unit-test verification.
     */
    internal fun processStream(input: InputStream) {
        val headerBytes = ByteArray(HEADER_SIZE)
        val cipher: Cipher? = if (aesKey16 != null && aesIv16 != null) {
            AirPlayCrypto.createAesCtrCipher(aesKey16, aesIv16)
        } else {
            null
        }

        while (true) {
            if (!readFullyOrEof(input, headerBytes, 0, HEADER_SIZE)) {
                return
            }

            val header = parseHeader(headerBytes)
            val payloadSize = header.payloadSize
            if (payloadSize < 0 || payloadSize > MAX_PAYLOAD_BYTES) {
                throw IllegalStateException("Invalid AirPlay mirror payloadSize: $payloadSize")
            }

            if (payloadSize == 0) {
                // Heartbeat or empty packet
                continue
            }

            val pooled = bufferPool.acquire(payloadSize)
            try {
                val array = if (pooled.buffer.hasArray()) {
                    pooled.buffer.array()
                } else {
                    ByteArray(payloadSize)
                }

                if (!readFullyOrEof(input, array, 0, payloadSize)) {
                    throw EOFException("Unexpected EOF mid-payload ($payloadSize bytes)")
                }

                when (header.payloadType) {
                    PAYLOAD_TYPE_VIDEO_FRAME -> {
                        if (cipher != null) {
                            cipher.update(array, 0, payloadSize, array, 0)
                        }
                        videoSink.onVideoFrame(
                            data = array,
                            offset = 0,
                            length = payloadSize,
                            ptsUs = header.ptsUs,
                            isAvcc = true,
                        )
                    }

                    PAYLOAD_TYPE_CODEC_CONFIG -> {
                        val annexB = parseAvccConfigToAnnexB(array, 0, payloadSize)
                        if (annexB.isNotEmpty()) {
                            videoSink.onVideoConfig(annexB, header.width, header.height)
                        }
                    }

                    PAYLOAD_TYPE_HEARTBEAT, PAYLOAD_TYPE_STREAMING_REPORT -> {
                        // Consumed and ignored
                    }

                    else -> {
                        // Unknown payload type safely skipped to maintain stream framing
                    }
                }
            } finally {
                pooled.release()
            }
        }
    }

    private fun readFullyOrEof(input: InputStream, dest: ByteArray, offset: Int, length: Int): Boolean {
        var total = 0
        while (total < length) {
            val n = input.read(dest, offset + total, length - total)
            if (n < 0) {
                return if (total == 0) false else throw EOFException("Truncated mirror stream: got $total/$length")
            }
            total += n
        }
        return true
    }

    companion object {
        private const val TAG = "AirPlayMirrorVideo"

        const val DEFAULT_MIRROR_PORT = 7100
        const val HEADER_SIZE = 128
        const val MAX_PAYLOAD_BYTES = 8 * 1024 * 1024

        const val PAYLOAD_TYPE_VIDEO_FRAME = 0
        const val PAYLOAD_TYPE_CODEC_CONFIG = 1
        const val PAYLOAD_TYPE_HEARTBEAT = 2
        const val PAYLOAD_TYPE_STREAMING_REPORT = 5

        /**
         * Parses a 128-byte little-endian AirPlay screen mirroring packet header.
         */
        fun parseHeader(headerBytes: ByteArray, offset: Int = 0): MirrorPacketHeader {
            require(headerBytes.size - offset >= HEADER_SIZE) {
                "Mirror header requires $HEADER_SIZE bytes"
            }
            val bb = ByteBuffer.wrap(headerBytes, offset, HEADER_SIZE).order(ByteOrder.LITTLE_ENDIAN)
            val payloadSize = bb.getInt(0)
            // Bytes 4..5 are a single "payload type" field in the old uncompressed layout, but
            // real iOS/macOS senders use byte 4 as the type and byte 5 as flags (0x10 = IDR).
            // UxPlay switches on packet[4] only, so classify by the low byte and keep the high
            // byte as flags to avoid dropping encrypted key frames (0x00 0x10 → type 0, flag 0x10).
            val payloadType = headerBytes[offset + 4].toInt() and 0xFF
            val payloadFlags = headerBytes[offset + 5].toInt() and 0xFF
            val payloadOption = bb.getShort(6).toInt() and 0xFFFF
            val rawTimestamp = bb.getLong(8)
            val widthSourceFloat = bb.getFloat(16)
            val heightSourceFloat = bb.getFloat(20)
            val widthDisplayFloat = bb.getFloat(40)
            val heightDisplayFloat = bb.getFloat(44)

            val width = parseHeaderDimension(widthSourceFloat).takeIf { it > 0 }
                ?: parseHeaderDimension(widthDisplayFloat)
            val height = parseHeaderDimension(heightSourceFloat).takeIf { it > 0 }
                ?: parseHeaderDimension(heightDisplayFloat)
            val ptsUs = convertTimestampToUs(rawTimestamp)

            return MirrorPacketHeader(
                payloadSize = payloadSize,
                payloadType = payloadType,
                payloadOption = payloadOption,
                rawTimestamp = rawTimestamp,
                ptsUs = ptsUs,
                width = width,
                height = height,
                payloadFlags = payloadFlags,
            )
        }

        /**
         * Builds a 128-byte AirPlay mirror packet header (useful for protocol tests and tooling).
         */
        fun buildHeader(
            payloadSize: Int,
            payloadType: Int,
            rawTimestamp: Long = 0L,
            payloadOption: Int = 0,
            width: Int = 0,
            height: Int = 0,
            payloadFlags: Int = 0,
        ): ByteArray {
            val bytes = ByteArray(HEADER_SIZE)
            val bb = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
            bb.putInt(0, payloadSize)
            bb.put(4, payloadType.toByte())
            bb.put(5, payloadFlags.toByte())
            bb.putShort(6, payloadOption.toShort())
            bb.putLong(8, rawTimestamp)
            if (width > 0) bb.putFloat(16, width.toFloat())
            if (height > 0) bb.putFloat(20, height.toFloat())
            return bytes
        }

        /**
         * Converts AirPlay NTP timestamp (64-bit: upper 32-bit seconds, lower 32-bit fractional)
         * or small monotonic microsecond timestamps (high32 == 0) into presentation microseconds.
         */
        fun convertTimestampToUs(rawTimestamp: Long): Long {
            if (rawTimestamp == 0L) return 0L
            val high32 = (rawTimestamp ushr 32) and 0xFFFFFFFFL
            val low32 = rawTimestamp and 0xFFFFFFFFL
            // AirPlay mirroring uses 64-bit NTP 32.32 fixed-point timestamps (either wall-clock
            // epoch 1900 or monotonic uptime since boot). Any non-zero high32 indicates a 32.32
            // timestamp; passing it raw as microseconds overflows MediaCodec's ptsUs * 1000LL on
            // Android 9+ UBSan-enabled decoders once device uptime exceeds ~24.8 days.
            return if (high32 != 0L) {
                val secsUs = (high32 and 0x7FFFFFFFL) * 1_000_000L
                val fracUs = (low32 * 1_000_000L) ushr 32
                secsUs + fracUs
            } else {
                rawTimestamp
            }
        }

        /**
         * Parses an ISO 14496-15 `avcC` AVCDecoderConfigurationRecord (payloadType=1) and emits
         * Annex-B start-code prefixed SPS + PPS NAL units (`00 00 00 01 ...`).
         */
        fun parseAvccConfigToAnnexB(data: ByteArray, offset: Int = 0, length: Int = data.size - offset): ByteArray {
            if (length < 7 || offset < 0 || offset + length > data.size) return ByteArray(0)
            val end = offset + length
            var pos = offset

            // Byte 0: configurationVersion (1), Byte 1..3: profile/compat/level, Byte 4: lengthSizeMinusOne
            pos += 5
            if (pos >= end) return ByteArray(0)

            val out = ByteArrayOutputStream(length + 16)
            val numSps = data[pos++].toInt() and 0x1F
            for (i in 0 until numSps) {
                if (pos + 2 > end) break
                val spsLen = ((data[pos].toInt() and 0xFF) shl 8) or (data[pos + 1].toInt() and 0xFF)
                pos += 2
                if (spsLen <= 0 || pos + spsLen > end) break
                writeStartCode(out)
                out.write(data, pos, spsLen)
                pos += spsLen
            }

            if (pos < end) {
                val numPps = data[pos++].toInt() and 0xFF
                for (i in 0 until numPps) {
                    if (pos + 2 > end) break
                    val ppsLen = ((data[pos].toInt() and 0xFF) shl 8) or (data[pos + 1].toInt() and 0xFF)
                    pos += 2
                    if (ppsLen <= 0 || pos + ppsLen > end) break
                    writeStartCode(out)
                    out.write(data, pos, ppsLen)
                    pos += ppsLen
                }
            }
            return out.toByteArray()
        }

        private fun parseHeaderDimension(value: Float): Int {
            return if (value.isFinite() && value in 16f..7680f) value.roundToInt() else 0
        }

        private fun writeStartCode(out: ByteArrayOutputStream) {
            out.write(0)
            out.write(0)
            out.write(0)
            out.write(1)
        }
    }
}
