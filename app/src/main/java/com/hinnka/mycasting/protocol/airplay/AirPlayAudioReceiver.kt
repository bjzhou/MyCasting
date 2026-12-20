package com.hinnka.mycasting.protocol.airplay

import android.util.Log
import com.hinnka.mycasting.core.media.MediaPipelineHost
import com.hinnka.mycasting.core.model.AudioCodec
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.util.TreeMap
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Decoupled audio sink interface for RAOP & AirPlay mirroring audio frames.
 */
interface AirPlayAudioSink {
    fun onConfigure(codec: AudioCodec, sampleRate: Int, channels: Int, audioSpecificConfig: ByteArray?)
    fun onPcmAudio(data: ByteArray, offset: Int, length: Int)
    fun onCompressedAudio(data: ByteArray, offset: Int, length: Int, ptsUs: Long)
}

/**
 * Production [AirPlayAudioSink] forwarding decoded/compressed audio directly to [MediaPipelineHost].
 */
class MediaPipelineAudioSink(
    private val mediaPipeline: MediaPipelineHost,
) : AirPlayAudioSink {
    override fun onConfigure(codec: AudioCodec, sampleRate: Int, channels: Int, audioSpecificConfig: ByteArray?) {
        mediaPipeline.configureAudioOnly(codec, sampleRate, channels, audioSpecificConfig)
    }

    override fun onPcmAudio(data: ByteArray, offset: Int, length: Int) {
        mediaPipeline.submitAudioPcm(data, offset, length)
    }

    override fun onCompressedAudio(data: ByteArray, offset: Int, length: Int, ptsUs: Long) {
        mediaPipeline.submitAudioCompressed(data, offset, length, ptsUs)
    }
}

/**
 * UDP RTP receiver for AirPlay mirroring & RAOP audio streams:
 * - Binds UDP audio data, RTCP control (resend requests / retransmissions), and NTP timing sockets
 * - Supports PCM L16 (big-endian -> little-endian), AAC-LC, AAC-ELD, and ALAC (including uncompressed escape frames)
 * - Optional AES-128-CBC per-packet decryption (RAOP spec)
 * - Lightweight sequence reorder buffer + RTCP retransmission request on packet loss
 */
class AirPlayAudioReceiver(
    private val audioSink: AirPlayAudioSink,
    private val codec: AudioCodec = AudioCodec.AAC_ELD,
    private val sampleRate: Int = 44100,
    private val channels: Int = 2,
    private val samplesPerFrame: Int = 480,
    private val aesKey16: ByteArray? = null,
    private val aesIv16: ByteArray? = null,
    private val clientAddress: InetAddress? = null,
    private val clientControlPort: Int = 0,
) {
    private val running = AtomicBoolean(false)
    private var dataSocket: DatagramSocket? = null
    private var controlSocket: DatagramSocket? = null
    private var timingSocket: DatagramSocket? = null

    private var dataThread: Thread? = null
    private var controlThread: Thread? = null
    private var timingThread: Thread? = null

    private val reorderLock = Any()
    private val reorderBuffer = TreeMap<Int, RtpAudioPacket>()
    private var expectedSeq: Int = -1
    @Volatile
    private var lastClientAddress: InetAddress? = clientAddress

    val dataPort: Int
        get() = dataSocket?.localPort ?: -1

    val controlPort: Int
        get() = controlSocket?.localPort ?: -1

    val timingPort: Int
        get() = timingSocket?.localPort ?: -1

    data class RtpAudioPacket(
        val payloadType: Int,
        val sequenceNumber: Int,
        val timestamp: Long,
        val payload: ByteArray,
    )

    fun start() {
        if (running.getAndSet(true)) return

        val asc = buildAudioSpecificConfig(codec, sampleRate, channels, samplesPerFrame)
        audioSink.onConfigure(codec, sampleRate, channels, asc)

        val dSock = DatagramSocket(0).apply {
            reuseAddress = true
            runCatching { receiveBufferSize = 512 * 1024 }
        }
        val cSock = DatagramSocket(0).apply { reuseAddress = true }
        val tSock = DatagramSocket(0).apply { reuseAddress = true }

        dataSocket = dSock
        controlSocket = cSock
        timingSocket = tSock

        dataThread = Thread({ dataLoop(dSock) }, "AirPlay-AudioData-${dSock.localPort}").apply {
            isDaemon = true
            start()
        }
        controlThread = Thread({ controlLoop(cSock) }, "AirPlay-AudioCtrl-${cSock.localPort}").apply {
            isDaemon = true
            start()
        }
        timingThread = Thread({ timingLoop(tSock) }, "AirPlay-AudioTime-${tSock.localPort}").apply {
            isDaemon = true
            start()
        }

        Log.i(
            TAG,
            "AirPlay audio receiver started ($codec ${sampleRate}Hz ${channels}ch) " +
                "data=${dSock.localPort} ctrl=${cSock.localPort} timing=${tSock.localPort}",
        )
    }

    fun flush() {
        synchronized(reorderLock) {
            reorderBuffer.clear()
            expectedSeq = -1
        }
    }

    fun stop() {
        if (!running.getAndSet(false)) return
        runCatching { dataSocket?.close() }
        runCatching { controlSocket?.close() }
        runCatching { timingSocket?.close() }
        dataSocket = null
        controlSocket = null
        timingSocket = null
        dataThread?.interrupt()
        controlThread?.interrupt()
        timingThread?.interrupt()
        dataThread = null
        controlThread = null
        timingThread = null
        flush()
    }

    private fun dataLoop(socket: DatagramSocket) {
        val buf = ByteArray(MAX_UDP_PACKET_BYTES)
        val packet = DatagramPacket(buf, buf.size)
        while (running.get()) {
            try {
                socket.receive(packet)
                lastClientAddress = packet.address
                val parsed = parseRtpAudioPacket(packet.data, packet.offset, packet.length) ?: continue
                handleIncomingRtpPacket(parsed)
            } catch (e: Exception) {
                if (running.get()) {
                    Log.w(TAG, "Audio data receive error", e)
                }
            }
        }
    }

    private fun controlLoop(socket: DatagramSocket) {
        val buf = ByteArray(MAX_UDP_PACKET_BYTES)
        val packet = DatagramPacket(buf, buf.size)
        while (running.get()) {
            try {
                socket.receive(packet)
                if (packet.length < 4) continue
                val payloadType = packet.data[packet.offset + 1].toInt() and 0x7F
                // Payload type 86 (0x56) = retransmitted audio packet wrapped with 4-byte RTCP header
                if (payloadType == RTCP_PT_RETRANSMIT_RESPONSE && packet.length > 16) {
                    val inner = parseRtpAudioPacket(packet.data, packet.offset + 4, packet.length - 4) ?: continue
                    handleIncomingRtpPacket(inner)
                }
            } catch (e: Exception) {
                if (running.get()) {
                    Log.w(TAG, "Audio control receive error", e)
                }
            }
        }
    }

    private fun timingLoop(socket: DatagramSocket) {
        val buf = ByteArray(64)
        val packet = DatagramPacket(buf, buf.size)
        while (running.get()) {
            try {
                socket.receive(packet)
                if (packet.length < 32) continue
                val pt = packet.data[packet.offset + 1].toInt() and 0x7F
                // Payload type 82 (0x52) = NTP timing request -> reply with 83 (0x53)
                if (pt == RTCP_PT_TIMING_REQUEST) {
                    val reply = buildTimingResponse(packet.data, packet.offset)
                    val out = DatagramPacket(reply, reply.size, packet.address, packet.port)
                    socket.send(out)
                }
            } catch (e: Exception) {
                if (running.get()) {
                    Log.w(TAG, "Audio timing receive error", e)
                }
            }
        }
    }

    internal fun handleIncomingRtpPacket(rtp: RtpAudioPacket) {
        val ready = mutableListOf<RtpAudioPacket>()
        var missedSeqStart = -1
        var missedCount = 0

        synchronized(reorderLock) {
            if (expectedSeq == -1) {
                expectedSeq = rtp.sequenceNumber
            }

            val diff = seqDiff(rtp.sequenceNumber, expectedSeq)
            when {
                diff == 0 -> {
                    ready.add(rtp)
                    expectedSeq = (expectedSeq + 1) and 0xFFFF
                    while (true) {
                        val next = reorderBuffer.remove(expectedSeq) ?: break
                        ready.add(next)
                        expectedSeq = (expectedSeq + 1) and 0xFFFF
                    }
                }

                diff in 1..MAX_REORDER_WINDOW -> {
                    if (reorderBuffer.isEmpty()) {
                        missedSeqStart = expectedSeq
                        missedCount = diff
                    }
                    reorderBuffer[rtp.sequenceNumber] = rtp
                    // If buffer grows too deep, flush in wrap-aware 16-bit sequence order
                    if (reorderBuffer.size >= MAX_REORDER_BUFFER_PACKETS) {
                        val baseSeq = expectedSeq
                        val orderedKeys = reorderBuffer.keys.sortedBy { seqDiff(it, baseSeq) }
                        for (key in orderedKeys) {
                            val pkt = reorderBuffer.remove(key) ?: continue
                            ready.add(pkt)
                            expectedSeq = (key + 1) and 0xFFFF
                        }
                    }
                }

                diff > MAX_REORDER_WINDOW -> {
                    // Large jump / stream restart
                    reorderBuffer.clear()
                    ready.add(rtp)
                    expectedSeq = (rtp.sequenceNumber + 1) and 0xFFFF
                }

                else -> {
                    // Late duplicate already played; drop silently
                }
            }
        }

        if (missedSeqStart >= 0 && missedCount > 0) {
            sendResendRequest(missedSeqStart, missedCount)
        }

        for (pkt in ready) {
            deliverAudioPayload(pkt)
        }
    }

    private fun deliverAudioPayload(pkt: RtpAudioPacket) {
        val decrypted = if (aesKey16 != null && aesIv16 != null) {
            AirPlayCrypto.decryptAesCbcRaop(aesKey16, aesIv16, pkt.payload)
        } else {
            pkt.payload
        }

        val ptsUs = (pkt.timestamp * 1_000_000L) / sampleRate.coerceAtLeast(1)

        when (codec) {
            AudioCodec.PCM -> {
                // RAOP L16 PCM is big-endian 16-bit signed; swap to Android little-endian PCM16
                val lePcm = swapBigEndian16ToLittleEndian(decrypted)
                audioSink.onPcmAudio(lePcm, 0, lePcm.size)
            }

            AudioCodec.AAC_LC, AudioCodec.AAC_ELD -> {
                audioSink.onCompressedAudio(decrypted, 0, decrypted.size, ptsUs)
            }

            AudioCodec.ALAC -> {
                val uncompressedPcm = tryExtractUncompressedAlacPcm(decrypted, channels)
                if (uncompressedPcm != null) {
                    audioSink.onPcmAudio(uncompressedPcm, 0, uncompressedPcm.size)
                } else {
                    audioSink.onCompressedAudio(decrypted, 0, decrypted.size, ptsUs)
                }
            }
        }
    }

    private fun sendResendRequest(firstMissedSeq: Int, count: Int) {
        val sock = controlSocket ?: return
        val addr = lastClientAddress ?: return
        if (clientControlPort <= 0) return

        val req = byteArrayOf(
            0x80.toByte(),
            (0x80 or RTCP_PT_RESEND_REQUEST).toByte(),
            0x00,
            0x01,
            ((firstMissedSeq ushr 8) and 0xFF).toByte(),
            (firstMissedSeq and 0xFF).toByte(),
            ((count ushr 8) and 0xFF).toByte(),
            (count and 0xFF).toByte(),
        )
        runCatching {
            sock.send(DatagramPacket(req, req.size, addr, clientControlPort))
        }
    }

    companion object {
        private const val TAG = "AirPlayAudioReceiver"

        private const val MAX_UDP_PACKET_BYTES = 4096
        private const val MAX_REORDER_WINDOW = 64
        private const val MAX_REORDER_BUFFER_PACKETS = 12

        const val RTCP_PT_TIMING_REQUEST = 82 // 0x52
        const val RTCP_PT_TIMING_RESPONSE = 83 // 0x53
        const val RTCP_PT_RESEND_REQUEST = 85 // 0x55
        const val RTCP_PT_RETRANSMIT_RESPONSE = 86 // 0x56
        const val RTP_PT_AUDIO_REALTIME = 96 // 0x60

        /**
         * Signed 16-bit sequence difference `(a - b)` wrapped to `[-32768, 32767]`.
         */
        fun seqDiff(a: Int, b: Int): Int {
            return ((a - b) shl 16) shr 16
        }

        fun parseRtpAudioPacket(data: ByteArray, offset: Int, length: Int): RtpAudioPacket? {
            if (length < 12) return null
            val vpxcc = data[offset].toInt() and 0xFF
            val csrcCount = vpxcc and 0x0F
            val hasExt = (vpxcc and 0x10) != 0
            var headerLen = 12 + csrcCount * 4
            if (hasExt) {
                if (length < headerLen + 4) return null
                val extWords = ((data[offset + headerLen + 2].toInt() and 0xFF) shl 8) or
                    (data[offset + headerLen + 3].toInt() and 0xFF)
                headerLen += 4 + extWords * 4
            }
            if (length <= headerLen) return null

            val payloadType = data[offset + 1].toInt() and 0x7F
            val seq = ((data[offset + 2].toInt() and 0xFF) shl 8) or (data[offset + 3].toInt() and 0xFF)
            val ts = ((data[offset + 4].toLong() and 0xFFL) shl 24) or
                ((data[offset + 5].toLong() and 0xFFL) shl 16) or
                ((data[offset + 6].toLong() and 0xFFL) shl 8) or
                (data[offset + 7].toLong() and 0xFFL)

            val payload = data.copyOfRange(offset + headerLen, offset + length)
            return RtpAudioPacket(payloadType, seq, ts, payload)
        }

        fun swapBigEndian16ToLittleEndian(bePcm: ByteArray): ByteArray {
            val out = ByteArray(bePcm.size)
            var i = 0
            while (i + 1 < bePcm.size) {
                out[i] = bePcm[i + 1]
                out[i + 1] = bePcm[i]
                i += 2
            }
            return out
        }

        /**
         * Builds AudioSpecificConfig (`csd-0`) for Android MediaCodec AAC-LC / AAC-ELD decoding.
         */
        fun buildAudioSpecificConfig(
            codec: AudioCodec,
            sampleRate: Int,
            channels: Int,
            samplesPerFrame: Int = 480,
        ): ByteArray? {
            return when (codec) {
                AudioCodec.AAC_LC -> {
                    val srIdx = aacSampleRateIndex(sampleRate)
                    // audioObjectType = 2 (AAC-LC): 5 bits (00010), srIdx: 4 bits, ch: 4 bits, 000
                    val b0 = (2 shl 3) or (srIdx ushr 1)
                    val b1 = ((srIdx and 0x01) shl 7) or ((channels and 0x0F) shl 3)
                    byteArrayOf(b0.toByte(), b1.toByte())
                }

                AudioCodec.AAC_ELD -> {
                    // Standard AirPlay 44.1kHz stereo 480-sample AAC-ELD ASC = 0xF8 0xE8 0x50 0x00
                    if (sampleRate == 44100 && channels == 2 && samplesPerFrame == 480) {
                        byteArrayOf(0xF8.toByte(), 0xE8.toByte(), 0x50.toByte(), 0x00.toByte())
                    } else {
                        // General ELD ASC: AOT=31 (5 bits) + AOTExt=7 (6 bits -> 39) + srIdx (4 bits) + ch (4 bits) + frameLenFlag (1 bit)
                        val srIdx = aacSampleRateIndex(sampleRate)
                        val frameLenFlag = if (samplesPerFrame == 480) 1 else 0
                        val bits = (31 shl 27) or (7 shl 21) or (srIdx shl 17) or (channels shl 13) or (frameLenFlag shl 12)
                        byteArrayOf(
                            ((bits ushr 24) and 0xFF).toByte(),
                            ((bits ushr 16) and 0xFF).toByte(),
                            ((bits ushr 8) and 0xFF).toByte(),
                            (bits and 0xFF).toByte(),
                        )
                    }
                }

                AudioCodec.PCM, AudioCodec.ALAC -> null
            }
        }

        /**
         * Extracts 16-bit LE PCM if an ALAC packet has the `isNotCompressed` (escape) flag set.
         * Returns `null` for normal entropy-coded ALAC packets.
         */
        fun tryExtractUncompressedAlacPcm(alacPacket: ByteArray, channels: Int): ByteArray? {
            if (alacPacket.size < 4 || channels !in 1..2) return null
            // Bit layout of ALAC frame header:
            // 3 bits: channel tag (0=mono, 1=stereo)
            // 16 bits: unused/reserved
            // 1 bit: hasSize
            // 2 bits: unusedBytes
            // 1 bit: isNotCompressed (bit 22 from MSB -> byte[2] bit 1: (byte[2] & 0x02) != 0)
            val b2 = alacPacket[2].toInt() and 0xFF
            val hasSize = (b2 and 0x10) != 0
            val isNotCompressed = (b2 and 0x02) != 0
            if (!isNotCompressed) return null

            // Header bit offset after isNotCompressed is 23 bits (+ 32 bits if hasSize)
            val startBit = if (hasSize) 55 else 23
            val totalBits = alacPacket.size * 8
            val availableSamples = (totalBits - startBit) / 16
            val alignedSamples = (availableSamples / channels) * channels
            if (alignedSamples <= 0) return null

            val pcm = ByteArray(alignedSamples * 2)
            var bitPos = startBit
            for (i in 0 until alignedSamples) {
                val sample = readBitsBe(alacPacket, bitPos, 16)
                bitPos += 16
                // Write 16-bit little-endian
                pcm[i * 2] = (sample and 0xFF).toByte()
                pcm[i * 2 + 1] = ((sample ushr 8) and 0xFF).toByte()
            }
            return pcm
        }

        private fun readBitsBe(data: ByteArray, bitOffset: Int, bitCount: Int): Int {
            var result = 0
            for (i in 0 until bitCount) {
                val idx = (bitOffset + i) ushr 3
                val shift = 7 - ((bitOffset + i) and 7)
                val bit = (data[idx].toInt() ushr shift) and 1
                result = (result shl 1) or bit
            }
            return result
        }

        internal fun buildTimingResponse(request: ByteArray, offset: Int): ByteArray {
            val nowNtp = currentNtpTimestamp()
            val resp = ByteArray(32)
            resp[0] = 0x80.toByte()
            resp[1] = (0x80 or RTCP_PT_TIMING_RESPONSE).toByte()
            resp[2] = 0x00
            resp[3] = 0x07
            // Copy client's transmit timestamp (bytes 24..31) into reference timestamp (bytes 8..15)
            System.arraycopy(request, offset + 24, resp, 8, 8)
            // Write receive timestamp (bytes 16..23) and transmit timestamp (bytes 24..31)
            writeLongBe(resp, 16, nowNtp)
            writeLongBe(resp, 24, nowNtp)
            return resp
        }

        private fun currentNtpTimestamp(): Long {
            val nowMs = System.currentTimeMillis()
            val secs = (nowMs / 1000L) + 2208988800L // NTP epoch 1900 -> Unix epoch 1970
            val frac = ((nowMs % 1000L) shl 32) / 1000L
            return (secs shl 32) or (frac and 0xFFFFFFFFL)
        }

        private fun writeLongBe(dest: ByteArray, offset: Int, value: Long) {
            for (i in 0 until 8) {
                dest[offset + i] = ((value ushr ((7 - i) * 8)) and 0xFFL).toByte()
            }
        }

        private fun aacSampleRateIndex(sampleRate: Int): Int = when (sampleRate) {
            96000 -> 0
            88200 -> 1
            64000 -> 2
            48000 -> 3
            44100 -> 4
            32000 -> 5
            24000 -> 6
            22050 -> 7
            16000 -> 8
            12000 -> 9
            11025 -> 10
            8000 -> 11
            else -> 4 // 44100 Hz default
        }
    }
}
