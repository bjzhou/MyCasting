package com.hinnka.mycasting.protocol.miracast

import android.os.Process
import android.util.Log
import com.hinnka.mycasting.core.media.ByteBufferPool
import com.hinnka.mycasting.core.model.AudioCodec
import com.hinnka.mycasting.core.model.VideoCodec
import java.io.Closeable
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetSocketAddress
import java.net.SocketException
import java.net.SocketTimeoutException
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/**
 * Callback interface receiving demuxed Miracast video/audio elementary stream frames.
 */
interface RtpTsMediaSink {
    fun onVideoAccessUnit(
        data: ByteArray,
        offset: Int,
        length: Int,
        ptsUs: Long,
        isAvcc: Boolean = false,
    )

    fun onAudioPcm(data: ByteArray, offset: Int, length: Int)

    fun onAudioCompressed(
        data: ByteArray,
        offset: Int,
        length: Int,
        ptsUs: Long,
        sampleRate: Int,
        channels: Int,
    )

    fun onStreamInfoChanged(videoCodec: VideoCodec?, audioCodec: AudioCodec?) = Unit

    fun onPacketLoss(lostPackets: Int) = Unit
}

/**
 * Zero-GC UDP RTP & MPEG-TS demuxer for Miracast (WFD 1.0) mirroring streams.
 *
 * Features:
 * - Binds a UDP receiver socket with `SO_RCVBUF >= 2 MB` to survive Wi-Fi bursts on low-end TV SoCs.
 * - Reuses pooled buffers from [ByteBufferPool] to avoid per-packet/per-frame allocations.
 * - Strips 12-byte RFC 3550 RTP headers (including CSRC, extension, and padding) and detects
 *   sequence-number gaps to request IDR recovery frames.
 * - Demuxes 188-byte MPEG-TS packets: PAT (`0x0000`) -> PMT -> H.264 (`0x1B`) / HEVC (`0x24`) video
 *   and ADTS AAC (`0x0F`) / WFD LPCM (`0x83`) audio.
 * - Reassembles PES packets, extracts 33-bit 90 kHz PTS -> microseconds (`pts * 100 / 9`),
 *   byte-swaps WFD LPCM big-endian 16-bit PCM to little-endian in-place, and strips 7/9-byte ADTS headers.
 */
class RtpTsDemuxer(
    private val sink: RtpTsMediaSink,
    private val bufferPool: ByteBufferPool = ByteBufferPool(),
    private val packetLossNotifyCooldownMs: Long = 1000L,
) : Closeable {

    private val running = AtomicBoolean(false)
    private val socketLock = Any()

    @Volatile
    private var socket: DatagramSocket? = null

    @Volatile
    private var receiverThread: Thread? = null

    private var packetPooled: ByteBufferPool.PooledBuffer? = null
    private var videoPesPooled: ByteBufferPool.PooledBuffer? = null
    private var audioPesPooled: ByteBufferPool.PooledBuffer? = null

    private var videoPesBuf: ByteArray
    private var videoPesLen: Int = 0
    private var videoPesStarted: Boolean = false
    private var videoPesCorrupted: Boolean = false
    private var lastVideoCc: Int = -1

    private var audioPesBuf: ByteArray
    private var audioPesLen: Int = 0
    private var audioPesStarted: Boolean = false
    private var lastAudioCc: Int = -1

    // Discovered MPEG-TS tables & PIDs
    @Volatile
    var pmtPid: Int = -1
        private set

    @Volatile
    var videoPid: Int = -1
        private set

    @Volatile
    var audioPid: Int = -1
        private set

    @Volatile
    var detectedVideoCodec: VideoCodec? = null
        private set

    @Volatile
    var detectedAudioCodec: AudioCodec? = null
        private set

    private var lastRtpSeq: Int = -1
    private var lastLossNotifyMs: Long = 0L

    private val totalRtpPacketsCounter = AtomicLong(0L)
    private val lostRtpPacketsCounter = AtomicLong(0L)

    val totalRtpPackets: Long
        get() = totalRtpPacketsCounter.get()

    val lostRtpPackets: Long
        get() = lostRtpPacketsCounter.get()

    val localPort: Int
        get() = synchronized(socketLock) { socket?.localPort ?: -1 }

    init {
        val vPool = bufferPool.acquire(INITIAL_VIDEO_PES_CAPACITY)
        videoPesPooled = vPool
        videoPesBuf = extractBackingArray(vPool, INITIAL_VIDEO_PES_CAPACITY)

        val aPool = bufferPool.acquire(INITIAL_AUDIO_PES_CAPACITY)
        audioPesPooled = aPool
        audioPesBuf = extractBackingArray(aPool, INITIAL_AUDIO_PES_CAPACITY)
    }

    /**
     * Binds the UDP RTP listening socket (trying [preferredPort] first, then an ephemeral port)
     * with `SO_RCVBUF >= 2 MB`. Returns the actual bound local UDP port.
     */
    fun bind(preferredPort: Int = DEFAULT_RTP_PORT): Int {
        synchronized(socketLock) {
            socket?.let { existing ->
                if (!existing.isClosed) return existing.localPort
            }

            val udpSocket = try {
                createConfiguredSocket(preferredPort)
            } catch (_: SocketException) {
                createConfiguredSocket(0)
            }
            socket = udpSocket
            Log.i(
                TAG,
                "Bound Miracast RTP UDP socket on port ${udpSocket.localPort} " +
                    "(SO_RCVBUF=${udpSocket.receiveBufferSize})",
            )
            return udpSocket.localPort
        }
    }

    /**
     * Starts the dedicated high-priority UDP receive loop. Calls [bind] if not already bound.
     */
    fun start(preferredPort: Int = DEFAULT_RTP_PORT): Int {
        val boundPort = bind(preferredPort)
        if (!running.compareAndSet(false, true)) {
            return boundPort
        }

        val thread = Thread(::receiveLoop, "MyCasting-Miracast-RTP")
        thread.priority = Thread.MAX_PRIORITY
        thread.isDaemon = true
        receiverThread = thread
        thread.start()
        return boundPort
    }

    /**
     * Stops receiving, closes the UDP socket, flushes any pending PES packet, and releases pooled buffers.
     */
    fun stop() {
        running.set(false)
        synchronized(socketLock) {
            runCatching { socket?.close() }
            socket = null
        }
        val thread = receiverThread
        receiverThread = null
        if (thread != null && thread !== Thread.currentThread()) {
            runCatching { thread.join(1000L) }
        }
        releasePooledBuffers()
    }

    override fun close() {
        stop()
    }

    /**
     * Resets demuxer state (PIDs, RTP sequence tracking, partial PES buffers) for a new stream.
     */
    fun reset() {
        pmtPid = -1
        videoPid = -1
        audioPid = -1
        detectedVideoCodec = null
        detectedAudioCodec = null
        lastRtpSeq = -1
        lastLossNotifyMs = 0L
        videoPesLen = 0
        videoPesStarted = false
        videoPesCorrupted = false
        lastVideoCc = -1
        audioPesLen = 0
        audioPesStarted = false
        lastAudioCc = -1
        totalRtpPacketsCounter.set(0L)
        lostRtpPacketsCounter.set(0L)
    }

    /**
     * Flushes any buffered video/audio PES access unit (useful on stream stop or in unit tests).
     */
    fun flush() {
        if (videoPesStarted && videoPesLen > 0) {
            flushVideoPes()
        }
        if (audioPesStarted && audioPesLen > 0) {
            flushAudioPes()
        }
    }

    /**
     * Processes a single raw UDP datagram containing an RFC 3550 RTP packet encapsulating
     * one or more 188-byte MPEG-TS packets.
     */
    fun feedRtpPacket(data: ByteArray, offset: Int = 0, length: Int = data.size - offset) {
        if (length < RTP_FIXED_HEADER_SIZE || offset < 0 || offset + length > data.size) return

        val b0 = data[offset].toInt() and 0xFF
        val version = b0 ushr 6
        if (version != 2) return

        val hasPadding = (b0 and 0x20) != 0
        val hasExtension = (b0 and 0x10) != 0
        val csrcCount = b0 and 0x0F

        val seq = ((data[offset + 2].toInt() and 0xFF) shl 8) or
            (data[offset + 3].toInt() and 0xFF)

        var headerLen = RTP_FIXED_HEADER_SIZE + csrcCount * 4
        if (headerLen > length) return

        if (hasExtension) {
            if (headerLen + 4 > length) return
            val extWords = ((data[offset + headerLen + 2].toInt() and 0xFF) shl 8) or
                (data[offset + headerLen + 3].toInt() and 0xFF)
            headerLen += 4 + extWords * 4
            if (headerLen > length) return
        }

        var payloadEnd = offset + length
        if (hasPadding) {
            val padLen = data[payloadEnd - 1].toInt() and 0xFF
            if (padLen == 0 || padLen > (payloadEnd - (offset + headerLen))) return
            payloadEnd -= padLen
        }

        val payloadStart = offset + headerLen
        totalRtpPacketsCounter.incrementAndGet()
        trackRtpSequence(seq)

        var pos = payloadStart
        while (pos + TS_PACKET_SIZE <= payloadEnd) {
            if (data[pos] != TS_SYNC_BYTE) {
                pos++
                continue
            }
            feedTsPacket(data, pos)
            pos += TS_PACKET_SIZE
        }
    }

    /**
     * Processes a single 188-byte MPEG-TS packet starting at [offset].
     */
    fun feedTsPacket(data: ByteArray, offset: Int) {
        if (offset < 0 || offset + TS_PACKET_SIZE > data.size) return
        if (data[offset] != TS_SYNC_BYTE) return

        val b1 = data[offset + 1].toInt() and 0xFF
        val b2 = data[offset + 2].toInt() and 0xFF
        val b3 = data[offset + 3].toInt() and 0xFF

        val transportError = (b1 and 0x80) != 0
        if (transportError) {
            videoPesCorrupted = true
            return
        }

        val pusi = (b1 and 0x40) != 0
        val pid = ((b1 and 0x1F) shl 8) or b2
        val afc = (b3 ushr 4) and 0x03
        val cc = b3 and 0x0F

        // Null packet
        if (pid == 0x1FFF) return

        var payloadPos = offset + 4
        val packetEnd = offset + TS_PACKET_SIZE

        if ((afc and 0x02) != 0) {
            if (payloadPos >= packetEnd) return
            val adaptLen = data[payloadPos].toInt() and 0xFF
            payloadPos += 1 + adaptLen
        }

        if ((afc and 0x01) == 0 || payloadPos >= packetEnd) return
        val payloadLen = packetEnd - payloadPos

        when {
            pid == PAT_PID -> parsePat(data, payloadPos, payloadLen, pusi)
            pid == pmtPid && pmtPid > 0 -> parsePmt(data, payloadPos, payloadLen, pusi)
            pid == videoPid && videoPid > 0 -> appendVideoTsPayload(data, payloadPos, payloadLen, pusi, cc)
            pid == audioPid && audioPid > 0 -> appendAudioTsPayload(data, payloadPos, payloadLen, pusi, cc)
        }
    }

    private fun receiveLoop() {
        runCatching { Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO) }

        val pooled = bufferPool.acquire(UDP_PACKET_BUFFER_SIZE)
        packetPooled = pooled
        val packetBytes = extractBackingArray(pooled, UDP_PACKET_BUFFER_SIZE)
        val datagram = DatagramPacket(packetBytes, packetBytes.size)

        try {
            while (running.get()) {
                val activeSocket = socket ?: break
                try {
                    datagram.length = packetBytes.size
                    activeSocket.receive(datagram)
                    if (datagram.length > 0) {
                        feedRtpPacket(packetBytes, datagram.offset, datagram.length)
                    }
                } catch (_: SocketTimeoutException) {
                    // Normal periodic wakeup so stop() terminates promptly
                } catch (e: SocketException) {
                    if (running.get()) {
                        Log.w(TAG, "RTP UDP socket error", e)
                    }
                    break
                } catch (e: Exception) {
                    if (running.get()) {
                        Log.w(TAG, "Unexpected error in RTP demux loop", e)
                    }
                }
            }
        } finally {
            flush()
            packetPooled?.release()
            packetPooled = null
        }
    }

    private fun trackRtpSequence(seq: Int) {
        if (lastRtpSeq >= 0) {
            val expected = (lastRtpSeq + 1) and 0xFFFF
            if (seq != expected) {
                val forwardGap = (seq - expected) and 0xFFFF
                // Treat small forward jumps as packet loss; ignore tiny backward reordering/duplicates
                if (forwardGap in 1..MAX_REASONABLE_SEQ_GAP) {
                    lostRtpPacketsCounter.addAndGet(forwardGap.toLong())
                    videoPesCorrupted = true
                    val now = System.currentTimeMillis()
                    if (packetLossNotifyCooldownMs <= 0L ||
                        now - lastLossNotifyMs >= packetLossNotifyCooldownMs
                    ) {
                        lastLossNotifyMs = now
                        sink.onPacketLoss(forwardGap)
                    }
                }
            }
        }
        lastRtpSeq = seq
    }

    private fun parsePat(data: ByteArray, offset: Int, length: Int, pusi: Boolean) {
        var pos = offset
        val end = offset + length
        if (pusi) {
            if (pos >= end) return
            val pointerField = data[pos].toInt() and 0xFF
            pos += 1 + pointerField
        }
        if (pos + 8 > end) return
        val tableId = data[pos].toInt() and 0xFF
        if (tableId != 0x00) return

        val sectionLength = ((data[pos + 1].toInt() and 0x0F) shl 8) or
            (data[pos + 2].toInt() and 0xFF)
        val sectionEnd = minOf(pos + 3 + sectionLength - 4, end)
        var cursor = pos + 8
        while (cursor + 4 <= sectionEnd) {
            val programNumber = ((data[cursor].toInt() and 0xFF) shl 8) or
                (data[cursor + 1].toInt() and 0xFF)
            val pid = ((data[cursor + 2].toInt() and 0x1F) shl 8) or
                (data[cursor + 3].toInt() and 0xFF)
            if (programNumber != 0 && pid > 0) {
                if (pmtPid != pid) {
                    pmtPid = pid
                }
                return
            }
            cursor += 4
        }
    }

    private fun parsePmt(data: ByteArray, offset: Int, length: Int, pusi: Boolean) {
        var pos = offset
        val end = offset + length
        if (pusi) {
            if (pos >= end) return
            val pointerField = data[pos].toInt() and 0xFF
            pos += 1 + pointerField
        }
        if (pos + 12 > end) return
        val tableId = data[pos].toInt() and 0xFF
        if (tableId != 0x02) return

        val sectionLength = ((data[pos + 1].toInt() and 0x0F) shl 8) or
            (data[pos + 2].toInt() and 0xFF)
        val programInfoLen = ((data[pos + 10].toInt() and 0x0F) shl 8) or
            (data[pos + 11].toInt() and 0xFF)
        val sectionEnd = minOf(pos + 3 + sectionLength - 4, end)

        var cursor = pos + 12 + programInfoLen
        var newVideoPid = videoPid
        var newVideoCodec = detectedVideoCodec
        var newAudioPid = audioPid
        var newAudioCodec = detectedAudioCodec

        while (cursor + 5 <= sectionEnd) {
            val streamType = data[cursor].toInt() and 0xFF
            val elementaryPid = ((data[cursor + 1].toInt() and 0x1F) shl 8) or
                (data[cursor + 2].toInt() and 0xFF)
            val esInfoLen = ((data[cursor + 3].toInt() and 0x0F) shl 8) or
                (data[cursor + 4].toInt() and 0xFF)

            when (streamType) {
                STREAM_TYPE_H264 -> {
                    newVideoPid = elementaryPid
                    newVideoCodec = VideoCodec.H264
                }
                STREAM_TYPE_HEVC -> {
                    newVideoPid = elementaryPid
                    newVideoCodec = VideoCodec.HEVC
                }
                STREAM_TYPE_AAC_ADTS -> {
                    newAudioPid = elementaryPid
                    newAudioCodec = AudioCodec.AAC_LC
                }
                STREAM_TYPE_WFD_LPCM -> {
                    newAudioPid = elementaryPid
                    newAudioCodec = AudioCodec.PCM
                }
            }
            cursor += 5 + esInfoLen
        }

        val changed = newVideoPid != videoPid ||
            newAudioPid != audioPid ||
            newVideoCodec != detectedVideoCodec ||
            newAudioCodec != detectedAudioCodec

        videoPid = newVideoPid
        audioPid = newAudioPid
        detectedVideoCodec = newVideoCodec
        detectedAudioCodec = newAudioCodec

        if (changed) {
            sink.onStreamInfoChanged(detectedVideoCodec, detectedAudioCodec)
        }
    }

    private fun appendVideoTsPayload(
        data: ByteArray,
        offset: Int,
        length: Int,
        pusi: Boolean,
        cc: Int,
    ) {
        if (lastVideoCc >= 0 && !pusi) {
            val expectedCc = (lastVideoCc + 1) and 0x0F
            if (cc != expectedCc) {
                videoPesCorrupted = true
            }
        }
        lastVideoCc = cc

        if (pusi) {
            if (videoPesStarted && videoPesLen > 0) {
                flushVideoPes()
            }
            videoPesLen = 0
            videoPesStarted = true
            videoPesCorrupted = false
        } else if (!videoPesStarted) {
            return
        }

        ensureVideoPesCapacity(videoPesLen + length)
        if (videoPesLen + length > MAX_PES_BUFFER_SIZE) {
            videoPesCorrupted = true
            videoPesLen = 0
            videoPesStarted = false
            return
        }
        System.arraycopy(data, offset, videoPesBuf, videoPesLen, length)
        videoPesLen += length

        // If PES packet length is bounded (>0) and complete, dispatch immediately for minimal latency.
        if (videoPesLen >= 6) {
            val pesPacketLen = ((videoPesBuf[4].toInt() and 0xFF) shl 8) or
                (videoPesBuf[5].toInt() and 0xFF)
            if (pesPacketLen > 0 && videoPesLen >= 6 + pesPacketLen) {
                videoPesLen = 6 + pesPacketLen
                flushVideoPes()
            }
        }
    }

    private fun appendAudioTsPayload(
        data: ByteArray,
        offset: Int,
        length: Int,
        pusi: Boolean,
        cc: Int,
    ) {
        val ccDiscontinuity = lastAudioCc >= 0 && !pusi && cc != ((lastAudioCc + 1) and 0x0F)
        lastAudioCc = cc
        if (ccDiscontinuity) {
            audioPesLen = 0
            audioPesStarted = false
            return
        }

        if (pusi) {
            if (audioPesStarted && audioPesLen > 0) {
                flushAudioPes()
            }
            audioPesLen = 0
            audioPesStarted = true
        } else if (!audioPesStarted) {
            return
        }

        ensureAudioPesCapacity(audioPesLen + length)
        if (audioPesLen + length > MAX_AUDIO_PES_BUFFER_SIZE) {
            audioPesLen = 0
            audioPesStarted = false
            return
        }
        System.arraycopy(data, offset, audioPesBuf, audioPesLen, length)
        audioPesLen += length

        if (audioPesLen >= 6) {
            val pesPacketLen = ((audioPesBuf[4].toInt() and 0xFF) shl 8) or
                (audioPesBuf[5].toInt() and 0xFF)
            if (pesPacketLen > 0 && audioPesLen >= 6 + pesPacketLen) {
                audioPesLen = 6 + pesPacketLen
                flushAudioPes()
            }
        }
    }

    private fun flushVideoPes() {
        val len = videoPesLen
        val corrupted = videoPesCorrupted
        videoPesLen = 0
        videoPesStarted = false
        videoPesCorrupted = false

        if (corrupted || len < 9) return
        if (!hasPesStartCode(videoPesBuf, len)) return

        val headerDataLen = videoPesBuf[8].toInt() and 0xFF
        val payloadOffset = 9 + headerDataLen
        if (payloadOffset >= len) return

        val ptsUs = extractPtsUs(videoPesBuf, len)
        val payloadLen = len - payloadOffset
        sink.onVideoAccessUnit(
            data = videoPesBuf,
            offset = payloadOffset,
            length = payloadLen,
            ptsUs = ptsUs,
            isAvcc = false,
        )
    }

    private fun flushAudioPes() {
        val len = audioPesLen
        audioPesLen = 0
        audioPesStarted = false

        if (len < 9) return
        if (!hasPesStartCode(audioPesBuf, len)) return

        val headerDataLen = audioPesBuf[8].toInt() and 0xFF
        val payloadOffset = 9 + headerDataLen
        if (payloadOffset >= len) return

        val ptsUs = extractPtsUs(audioPesBuf, len)
        val payloadLen = len - payloadOffset

        when (detectedAudioCodec) {
            AudioCodec.PCM -> dispatchWfdLpcm(audioPesBuf, payloadOffset, payloadLen)
            AudioCodec.AAC_LC, AudioCodec.AAC_ELD -> dispatchAdtsAac(audioPesBuf, payloadOffset, payloadLen, ptsUs)
            else -> Unit
        }
    }

    /**
     * Strips the 4-byte WFD LPCM private header (`stream_type = 0x83`), converts big-endian
     * 16-bit PCM samples to little-endian in-place, and delivers to [sink].
     */
    private fun dispatchWfdLpcm(buf: ByteArray, offset: Int, length: Int) {
        if (length <= WFD_LPCM_HEADER_SIZE) return
        val pcmOffset = offset + WFD_LPCM_HEADER_SIZE
        val pcmLen = (length - WFD_LPCM_HEADER_SIZE) and 0x7FFFFFFE // even byte count for 16-bit samples
        if (pcmLen <= 0) return

        var i = pcmOffset
        val end = pcmOffset + pcmLen
        while (i + 1 < end) {
            val high = buf[i]
            buf[i] = buf[i + 1]
            buf[i + 1] = high
            i += 2
        }

        sink.onAudioPcm(buf, pcmOffset, pcmLen)
    }

    /**
     * Parses one or more ADTS AAC frames (`stream_type = 0x0F`), stripping 7-byte (no CRC)
     * or 9-byte (CRC present) ADTS headers and forwarding raw AAC frames to [sink].
     */
    private fun dispatchAdtsAac(buf: ByteArray, offset: Int, length: Int, ptsUs: Long) {
        var pos = offset
        val end = offset + length
        var frameIndex = 0

        while (pos + 7 <= end) {
            // Find 12-bit ADTS syncword 0xFFF
            val b0 = buf[pos].toInt() and 0xFF
            val b1 = buf[pos + 1].toInt() and 0xFF
            if (b0 != 0xFF || (b1 and 0xF0) != 0xF0) {
                pos++
                continue
            }

            val protectionAbsent = (b1 and 0x01) == 1
            val headerLen = if (protectionAbsent) 7 else 9
            if (pos + headerLen > end) break

            val b2 = buf[pos + 2].toInt() and 0xFF
            val b3 = buf[pos + 3].toInt() and 0xFF
            val b4 = buf[pos + 4].toInt() and 0xFF
            val b5 = buf[pos + 5].toInt() and 0xFF

            val sampleRateIndex = (b2 ushr 2) and 0x0F
            val sampleRate = if (sampleRateIndex in ADTS_SAMPLE_RATES.indices) {
                ADTS_SAMPLE_RATES[sampleRateIndex]
            } else {
                48000
            }
            val channelConfig = ((b2 and 0x01) shl 2) or ((b3 ushr 6) and 0x03)
            val channels = if (channelConfig in 1..2) channelConfig else 2

            val frameLength = ((b3 and 0x03) shl 11) or (b4 shl 3) or ((b5 ushr 5) and 0x07)
            if (frameLength < headerLen || pos + frameLength > end) break

            val rawOffset = pos + headerLen
            val rawLength = frameLength - headerLen
            if (rawLength > 0) {
                val framePtsUs = if (frameIndex == 0) {
                    ptsUs
                } else {
                    ptsUs + (frameIndex * 1024L * 1_000_000L) / sampleRate
                }
                sink.onAudioCompressed(buf, rawOffset, rawLength, framePtsUs, sampleRate, channels)
            }
            pos += frameLength
            frameIndex++
        }
    }

    private fun ensureVideoPesCapacity(required: Int) {
        if (required <= videoPesBuf.size || required > MAX_PES_BUFFER_SIZE) return
        val newCap = maxOf(required, videoPesBuf.size * 2).coerceAtMost(MAX_PES_BUFFER_SIZE)
        val nextPooled = bufferPool.acquire(newCap)
        val nextBuf = extractBackingArray(nextPooled, newCap)
        if (videoPesLen > 0) {
            System.arraycopy(videoPesBuf, 0, nextBuf, 0, videoPesLen)
        }
        videoPesPooled?.release()
        videoPesPooled = nextPooled
        videoPesBuf = nextBuf
    }

    private fun ensureAudioPesCapacity(required: Int) {
        if (required <= audioPesBuf.size || required > MAX_AUDIO_PES_BUFFER_SIZE) return
        val newCap = maxOf(required, audioPesBuf.size * 2).coerceAtMost(MAX_AUDIO_PES_BUFFER_SIZE)
        val nextPooled = bufferPool.acquire(newCap)
        val nextBuf = extractBackingArray(nextPooled, newCap)
        if (audioPesLen > 0) {
            System.arraycopy(audioPesBuf, 0, nextBuf, 0, audioPesLen)
        }
        audioPesPooled?.release()
        audioPesPooled = nextPooled
        audioPesBuf = nextBuf
    }

    private fun releasePooledBuffers() {
        packetPooled?.release()
        packetPooled = null
        videoPesPooled?.release()
        videoPesPooled = null
        audioPesPooled?.release()
        audioPesPooled = null
    }

    private fun extractBackingArray(pooled: ByteBufferPool.PooledBuffer, minSize: Int): ByteArray {
        val bb = pooled.buffer
        return if (bb.hasArray() && bb.arrayOffset() == 0 && bb.array().size >= minSize) {
            bb.array()
        } else {
            ByteArray(minSize)
        }
    }

    private fun createConfiguredSocket(port: Int): DatagramSocket {
        return DatagramSocket(null).apply {
            reuseAddress = true
            receiveBufferSize = TARGET_SOCKET_RCVBUF_BYTES
            soTimeout = SOCKET_SO_TIMEOUT_MS
            bind(InetSocketAddress(port))
        }
    }

    companion object {
        private const val TAG = "RtpTsDemuxer"

        const val DEFAULT_RTP_PORT = 19000
        const val TARGET_SOCKET_RCVBUF_BYTES = 2 * 1024 * 1024 // 2 MB SO_RCVBUF
        const val TS_PACKET_SIZE = 188
        const val TS_SYNC_BYTE: Byte = 0x47
        const val RTP_FIXED_HEADER_SIZE = 12
        const val PAT_PID = 0x0000

        const val STREAM_TYPE_AAC_ADTS = 0x0F
        const val STREAM_TYPE_H264 = 0x1B
        const val STREAM_TYPE_HEVC = 0x24
        const val STREAM_TYPE_WFD_LPCM = 0x83

        private const val WFD_LPCM_HEADER_SIZE = 4
        private const val SOCKET_SO_TIMEOUT_MS = 500
        private const val UDP_PACKET_BUFFER_SIZE = 4096
        private const val INITIAL_VIDEO_PES_CAPACITY = 256 * 1024
        private const val INITIAL_AUDIO_PES_CAPACITY = 16 * 1024
        private const val MAX_PES_BUFFER_SIZE = 2 * 1024 * 1024
        private const val MAX_AUDIO_PES_BUFFER_SIZE = 128 * 1024
        private const val MAX_REASONABLE_SEQ_GAP = 1000

        private val ADTS_SAMPLE_RATES = intArrayOf(
            96000, 88200, 64000, 48000, 44100, 32000, 24000, 22050, 16000, 12000, 11025, 8000, 7350,
        )

        internal fun hasPesStartCode(buf: ByteArray, length: Int): Boolean {
            return length >= 9 &&
                buf[0] == 0x00.toByte() &&
                buf[1] == 0x00.toByte() &&
                buf[2] == 0x01.toByte()
        }

        /**
         * Extracts 33-bit MPEG-TS PTS (90 kHz clock) from a PES packet header and converts it
         * to microseconds (`pts * 100 / 9`). Returns `0L` if PTS is not present.
         */
        internal fun extractPtsUs(buf: ByteArray, length: Int): Long {
            if (length < 14) return 0L
            val flags2 = buf[7].toInt() and 0xFF
            val ptsDtsFlags = (flags2 ushr 6) and 0x03
            val headerDataLen = buf[8].toInt() and 0xFF
            if ((ptsDtsFlags and 0x02) == 0 || headerDataLen < 5) return 0L

            val p0 = (buf[9].toLong() and 0x0E) shl 29
            val p1 = (buf[10].toLong() and 0xFF) shl 22
            val p2 = (buf[11].toLong() and 0xFE) shl 14
            val p3 = (buf[12].toLong() and 0xFF) shl 7
            val p4 = (buf[13].toLong() and 0xFE) ushr 1
            val pts90k = p0 or p1 or p2 or p3 or p4
            return (pts90k * 100L) / 9L
        }
    }
}
