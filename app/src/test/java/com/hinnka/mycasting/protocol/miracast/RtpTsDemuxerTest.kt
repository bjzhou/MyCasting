package com.hinnka.mycasting.protocol.miracast

import com.hinnka.mycasting.core.media.ByteBufferPool
import com.hinnka.mycasting.core.model.AudioCodec
import com.hinnka.mycasting.core.model.VideoCodec
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

class RtpTsDemuxerTest {

    private data class CapturedVideo(
        val data: ByteArray,
        val ptsUs: Long,
        val isAvcc: Boolean,
    )

    private data class CapturedAac(
        val data: ByteArray,
        val ptsUs: Long,
        val sampleRate: Int,
        val channels: Int,
    )

    @Test
    fun `demuxes PAT, PMT, multi-packet H264 PES with 90kHz PTS, and WFD LPCM with endian swap`() {
        val videos = mutableListOf<CapturedVideo>()
        val pcms = mutableListOf<ByteArray>()
        val detectedStreams = mutableListOf<Pair<VideoCodec?, AudioCodec?>>()
        val pool = ByteBufferPool()

        val demuxer = RtpTsDemuxer(
            sink = object : RtpTsMediaSink {
                override fun onVideoAccessUnit(
                    data: ByteArray,
                    offset: Int,
                    length: Int,
                    ptsUs: Long,
                    isAvcc: Boolean,
                ) {
                    videos.add(CapturedVideo(data.copyOfRange(offset, offset + length), ptsUs, isAvcc))
                }

                override fun onAudioPcm(data: ByteArray, offset: Int, length: Int) {
                    pcms.add(data.copyOfRange(offset, offset + length))
                }

                override fun onAudioCompressed(
                    data: ByteArray,
                    offset: Int,
                    length: Int,
                    ptsUs: Long,
                    sampleRate: Int,
                    channels: Int,
                ) = Unit

                override fun onStreamInfoChanged(videoCodec: VideoCodec?, audioCodec: AudioCodec?) {
                    detectedStreams.add(videoCodec to audioCodec)
                }
            },
            bufferPool = pool,
            packetLossNotifyCooldownMs = 0L,
        )

        val pmtPid = 0x1000
        val videoPid = 0x1011
        val audioPid = 0x1100

        // 1. PAT + PMT inside RTP packet seq=1
        val patTs = buildPatTsPacket(pmtPid)
        val pmtTs = buildPmtTsPacket(
            pmtPid = pmtPid,
            streams = listOf(
                RtpTsDemuxer.STREAM_TYPE_H264 to videoPid,
                RtpTsDemuxer.STREAM_TYPE_WFD_LPCM to audioPid,
            ),
        )
        demuxer.feedRtpPacket(wrapInRtp(seq = 1, tsPackets = listOf(patTs, pmtTs)))

        assertEquals(pmtPid, demuxer.pmtPid)
        assertEquals(videoPid, demuxer.videoPid)
        assertEquals(audioPid, demuxer.audioPid)
        assertEquals(VideoCodec.H264, demuxer.detectedVideoCodec)
        assertEquals(AudioCodec.PCM, demuxer.detectedAudioCodec)
        assertEquals(listOf(VideoCodec.H264 to AudioCodec.PCM), detectedStreams)

        // 2. Multi-packet H.264 Annex-B video PES spanning 3 TS packets (400 bytes payload)
        // Use a large 33-bit PTS > 2^31 to verify 33-bit extraction math without sign overflow.
        val pts90k = 4_500_000_000L // 50_000_000_000 us
        val expectedPtsUs = (pts90k * 100L) / 9L
        val h264Frame = ByteArray(400) { idx ->
            when (idx) {
                0, 1, 2 -> 0x00
                3 -> 0x01
                4 -> 0x65 // IDR slice
                else -> ((idx * 7) and 0xFF).toByte()
            }
        }
        val videoPes = buildPesPacket(
            streamId = 0xE0,
            pts90k = pts90k,
            payload = h264Frame,
            unboundedLength = true,
        )
        val videoTsPackets = packetizePesToTs(videoPid, videoPes, startCc = 0)
        assertTrue(videoTsPackets.size >= 3)
        demuxer.feedRtpPacket(wrapInRtp(seq = 2, tsPackets = videoTsPackets))

        // Next PUSI flushes the unbounded video PES immediately
        val secondFrame = byteArrayOf(0x00, 0x00, 0x00, 0x01, 0x41, 0x11, 0x22, 0x33)
        val secondPts90k = 90_000L // 1_000_000 us
        val secondPes = buildPesPacket(
            streamId = 0xE0,
            pts90k = secondPts90k,
            payload = secondFrame,
            unboundedLength = false, // bounded -> dispatches immediately without waiting for flush()
        )
        val secondTs = packetizePesToTs(videoPid, secondPes, startCc = videoTsPackets.size and 0x0F)
        demuxer.feedRtpPacket(wrapInRtp(seq = 3, tsPackets = secondTs))

        assertEquals(2, videos.size)
        assertArrayEquals(h264Frame, videos[0].data)
        assertEquals(expectedPtsUs, videos[0].ptsUs)
        assertFalse(videos[0].isAvcc)

        assertArrayEquals(secondFrame, videos[1].data)
        assertEquals(1_000_000L, videos[1].ptsUs)

        // 3. WFD LPCM (0x83): 4-byte WFD sub-header + big-endian 16-bit stereo samples
        val wfdSubHeader = byteArrayOf(0xA0.toByte(), 0x01, 0x00, 0x21)
        val bigEndianPcm = byteArrayOf(
            0x12, 0x34,
            0xAB.toByte(), 0xCD.toByte(),
            0x7F, 0xFF.toByte(),
            0x80.toByte(), 0x01,
        )
        val expectedLittleEndianPcm = byteArrayOf(
            0x34, 0x12,
            0xCD.toByte(), 0xAB.toByte(),
            0xFF.toByte(), 0x7F,
            0x01, 0x80.toByte(),
        )
        val lpcmPes = buildPesPacket(
            streamId = 0xBD,
            pts90k = 180_000L,
            payload = wfdSubHeader + bigEndianPcm,
            unboundedLength = false,
        )
        val lpcmTs = packetizePesToTs(audioPid, lpcmPes, startCc = 0)
        // Test RTP packet with CSRC + extension + padding simultaneously
        demuxer.feedRtpPacket(
            wrapInRtp(
                seq = 4,
                tsPackets = lpcmTs,
                csrcCount = 1,
                includeExtension = true,
                paddingBytes = 4,
            ),
        )

        assertEquals(1, pcms.size)
        assertArrayEquals(expectedLittleEndianPcm, pcms[0])

        demuxer.stop()
        assertTrue(pool.currentPooledBytes > 0L)
    }

    @Test
    fun `demuxes HEVC and ADTS AAC with 7-byte and 9-byte headers`() {
        val videos = mutableListOf<CapturedVideo>()
        val aacFrames = mutableListOf<CapturedAac>()

        val demuxer = RtpTsDemuxer(
            sink = object : RtpTsMediaSink {
                override fun onVideoAccessUnit(
                    data: ByteArray,
                    offset: Int,
                    length: Int,
                    ptsUs: Long,
                    isAvcc: Boolean,
                ) {
                    videos.add(CapturedVideo(data.copyOfRange(offset, offset + length), ptsUs, isAvcc))
                }

                override fun onAudioPcm(data: ByteArray, offset: Int, length: Int) = Unit

                override fun onAudioCompressed(
                    data: ByteArray,
                    offset: Int,
                    length: Int,
                    ptsUs: Long,
                    sampleRate: Int,
                    channels: Int,
                ) {
                    aacFrames.add(
                        CapturedAac(
                            data = data.copyOfRange(offset, offset + length),
                            ptsUs = ptsUs,
                            sampleRate = sampleRate,
                            channels = channels,
                        ),
                    )
                }
            },
        )

        val pmtPid = 0x0100
        val videoPid = 0x0101
        val audioPid = 0x0102

        demuxer.feedRtpPacket(
            wrapInRtp(
                seq = 10,
                tsPackets = listOf(
                    buildPatTsPacket(pmtPid),
                    buildPmtTsPacket(
                        pmtPid,
                        listOf(
                            RtpTsDemuxer.STREAM_TYPE_HEVC to videoPid,
                            RtpTsDemuxer.STREAM_TYPE_AAC_ADTS to audioPid,
                        ),
                    ),
                ),
            ),
        )
        assertEquals(VideoCodec.HEVC, demuxer.detectedVideoCodec)
        assertEquals(AudioCodec.AAC_LC, demuxer.detectedAudioCodec)

        // Two concatenated ADTS frames: first 7-byte (no CRC), second 9-byte (CRC present)
        val rawAac1 = byteArrayOf(0x21, 0x10, 0x04, 0x60, 0x8C.toByte(), 0x1C)
        val rawAac2 = byteArrayOf(0x21, 0x20, 0x08, 0x70, 0x9D.toByte())
        val adts1 = buildAdtsFrame(rawAac1, sampleRateIndex = 3, channelConfig = 2, hasCrc = false) // 48kHz stereo
        val adts2 = buildAdtsFrame(rawAac2, sampleRateIndex = 3, channelConfig = 2, hasCrc = true)  // 48kHz stereo

        val aacPes = buildPesPacket(
            streamId = 0xC0,
            pts90k = 270_000L, // 3_000_000 us
            payload = adts1 + adts2,
            unboundedLength = false,
        )
        demuxer.feedRtpPacket(wrapInRtp(seq = 11, tsPackets = packetizePesToTs(audioPid, aacPes, startCc = 0)))

        assertEquals(2, aacFrames.size)
        assertArrayEquals(rawAac1, aacFrames[0].data)
        assertEquals(48000, aacFrames[0].sampleRate)
        assertEquals(2, aacFrames[0].channels)
        assertEquals(3_000_000L, aacFrames[0].ptsUs)

        assertArrayEquals(rawAac2, aacFrames[1].data)
        assertEquals(48000, aacFrames[1].sampleRate)
        assertEquals(2, aacFrames[1].channels)
        assertTrue(aacFrames[1].ptsUs > aacFrames[0].ptsUs)

        demuxer.stop()
    }

    @Test
    fun `detects RTP packet loss gap and discards partial corrupted video PES`() {
        val videos = mutableListOf<CapturedVideo>()
        val lossEvents = mutableListOf<Int>()

        val demuxer = RtpTsDemuxer(
            sink = object : RtpTsMediaSink {
                override fun onVideoAccessUnit(
                    data: ByteArray,
                    offset: Int,
                    length: Int,
                    ptsUs: Long,
                    isAvcc: Boolean,
                ) {
                    videos.add(CapturedVideo(data.copyOfRange(offset, offset + length), ptsUs, isAvcc))
                }

                override fun onAudioPcm(data: ByteArray, offset: Int, length: Int) = Unit

                override fun onAudioCompressed(
                    data: ByteArray,
                    offset: Int,
                    length: Int,
                    ptsUs: Long,
                    sampleRate: Int,
                    channels: Int,
                ) = Unit

                override fun onPacketLoss(lostPackets: Int) {
                    lossEvents.add(lostPackets)
                }
            },
            packetLossNotifyCooldownMs = 0L,
        )

        val pmtPid = 0x1000
        val videoPid = 0x1011
        demuxer.feedRtpPacket(
            wrapInRtp(
                seq = 100,
                tsPackets = listOf(
                    buildPatTsPacket(pmtPid),
                    buildPmtTsPacket(pmtPid, listOf(RtpTsDemuxer.STREAM_TYPE_H264 to videoPid)),
                ),
            ),
        )

        // Start a multi-packet video PES (send only first packet with seq=101)
        val corruptedPayload = ByteArray(350) { 0x55 }
        val corruptedPes = buildPesPacket(0xE0, 90_000L, corruptedPayload, unboundedLength = true)
        val corruptedTs = packetizePesToTs(videoPid, corruptedPes, startCc = 0)
        demuxer.feedRtpPacket(wrapInRtp(seq = 101, tsPackets = listOf(corruptedTs[0])))

        // Drop seq 102 and 103 -> jump directly to seq 104 carrying a clean IDR frame!
        val cleanIdr = byteArrayOf(0x00, 0x00, 0x00, 0x01, 0x65, 0xAA.toByte(), 0xBB.toByte())
        val cleanPes = buildPesPacket(0xE0, 180_000L, cleanIdr, unboundedLength = false)
        val cleanTs = packetizePesToTs(videoPid, cleanPes, startCc = 5)
        demuxer.feedRtpPacket(wrapInRtp(seq = 104, tsPackets = cleanTs))

        assertEquals(listOf(2), lossEvents)
        assertEquals(2L, demuxer.lostRtpPackets)
        // Corrupted partial frame was dropped; only clean recovery IDR was emitted!
        assertEquals(1, videos.size)
        assertArrayEquals(cleanIdr, videos[0].data)
        assertEquals(2_000_000L, videos[0].ptsUs)

        demuxer.stop()
    }

    @Test
    fun `receives and demuxes live RTP MPEG-TS over UDP loopback socket`() {
        val videoLatch = CountDownLatch(1)
        val receivedVideos = CopyOnWriteArrayList<ByteArray>()

        val demuxer = RtpTsDemuxer(
            sink = object : RtpTsMediaSink {
                override fun onVideoAccessUnit(
                    data: ByteArray,
                    offset: Int,
                    length: Int,
                    ptsUs: Long,
                    isAvcc: Boolean,
                ) {
                    receivedVideos.add(data.copyOfRange(offset, offset + length))
                    videoLatch.countDown()
                }

                override fun onAudioPcm(data: ByteArray, offset: Int, length: Int) = Unit
                override fun onAudioCompressed(
                    data: ByteArray,
                    offset: Int,
                    length: Int,
                    ptsUs: Long,
                    sampleRate: Int,
                    channels: Int,
                ) = Unit
            },
        )

        val port = demuxer.start(preferredPort = 0)
        assertTrue(port > 0)

        try {
            val pmtPid = 0x1000
            val videoPid = 0x1011
            val payload = byteArrayOf(0x00, 0x00, 0x00, 0x01, 0x67, 0x42, 0x00, 0x1E)
            val rtp1 = wrapInRtp(
                seq = 1,
                tsPackets = listOf(
                    buildPatTsPacket(pmtPid),
                    buildPmtTsPacket(pmtPid, listOf(RtpTsDemuxer.STREAM_TYPE_H264 to videoPid)),
                ),
            )
            val rtp2 = wrapInRtp(
                seq = 2,
                tsPackets = packetizePesToTs(
                    videoPid,
                    buildPesPacket(0xE0, 45_000L, payload, unboundedLength = false),
                    startCc = 0,
                ),
            )

            DatagramSocket().use { sender ->
                val localhost = InetAddress.getByName("127.0.0.1")
                sender.send(DatagramPacket(rtp1, rtp1.size, localhost, port))
                sender.send(DatagramPacket(rtp2, rtp2.size, localhost, port))
            }

            assertTrue("Expected video access unit via UDP", videoLatch.await(3, TimeUnit.SECONDS))
            assertEquals(1, receivedVideos.size)
            assertArrayEquals(payload, receivedVideos[0])
        } finally {
            demuxer.stop()
        }
    }

    // --- Synthetic MPEG-TS / RTP Packet Builders ---

    private fun wrapInRtp(
        seq: Int,
        tsPackets: List<ByteArray>,
        csrcCount: Int = 0,
        includeExtension: Boolean = false,
        paddingBytes: Int = 0,
    ): ByteArray {
        val out = ByteArrayOutputStream()
        var b0 = 0x80 or (csrcCount and 0x0F)
        if (paddingBytes > 0) b0 = b0 or 0x20
        if (includeExtension) b0 = b0 or 0x10

        out.write(b0)
        out.write(33) // Payload type 33 = MP2T
        out.write((seq ushr 8) and 0xFF)
        out.write(seq and 0xFF)
        // Timestamp (4B) + SSRC (4B)
        out.write(ByteArray(8))
        // CSRC list
        repeat(csrcCount) { out.write(byteArrayOf(0x01, 0x02, 0x03, 0x04)) }
        // Optional RTP header extension (1 word = 4 bytes payload)
        if (includeExtension) {
            out.write(byteArrayOf(0xBE.toByte(), 0xDE.toByte(), 0x00, 0x01, 0x11, 0x22, 0x33, 0x44))
        }
        for (ts in tsPackets) {
            out.write(ts)
        }
        if (paddingBytes > 0) {
            repeat(paddingBytes - 1) { out.write(0x00) }
            out.write(paddingBytes and 0xFF)
        }
        return out.toByteArray()
    }

    private fun buildPatTsPacket(pmtPid: Int): ByteArray {
        val ts = ByteArray(188) { 0xFF.toByte() }
        ts[0] = 0x47
        ts[1] = 0x40 // PUSI=1, PID=0x0000
        ts[2] = 0x00
        ts[3] = 0x10 // payload only, cc=0
        ts[4] = 0x00 // pointer_field

        val secLen = 13 // 5 header + 4 program entry + 4 CRC
        ts[5] = 0x00 // table_id = PAT
        ts[6] = (0xB0 or ((secLen ushr 8) and 0x0F)).toByte()
        ts[7] = (secLen and 0xFF).toByte()
        ts[8] = 0x00 // transport_stream_id
        ts[9] = 0x01
        ts[10] = 0xC1.toByte() // version 0, current_next=1
        ts[11] = 0x00 // section_number
        ts[12] = 0x00 // last_section_number
        // Program 1 -> pmtPid
        ts[13] = 0x00
        ts[14] = 0x01
        ts[15] = (0xE0 or ((pmtPid ushr 8) and 0x1F)).toByte()
        ts[16] = (pmtPid and 0xFF).toByte()
        // Dummy 4-byte CRC32
        ts[17] = 0x00
        ts[18] = 0x00
        ts[19] = 0x00
        ts[20] = 0x00
        return ts
    }

    private fun buildPmtTsPacket(pmtPid: Int, streams: List<Pair<Int, Int>>): ByteArray {
        val ts = ByteArray(188) { 0xFF.toByte() }
        ts[0] = 0x47
        ts[1] = (0x40 or ((pmtPid ushr 8) and 0x1F)).toByte()
        ts[2] = (pmtPid and 0xFF).toByte()
        ts[3] = 0x10 // payload only, cc=0
        ts[4] = 0x00 // pointer_field

        val secLen = 9 + streams.size * 5 + 4
        ts[5] = 0x02 // table_id = PMT
        ts[6] = (0xB0 or ((secLen ushr 8) and 0x0F)).toByte()
        ts[7] = (secLen and 0xFF).toByte()
        ts[8] = 0x00 // program_number = 1
        ts[9] = 0x01
        ts[10] = 0xC1.toByte()
        ts[11] = 0x00
        ts[12] = 0x00
        ts[13] = 0xE0.toByte() // PCR_PID
        ts[14] = 0x00
        ts[15] = 0xF0.toByte() // program_info_length = 0
        ts[16] = 0x00

        var pos = 17
        for ((streamType, esPid) in streams) {
            ts[pos++] = (streamType and 0xFF).toByte()
            ts[pos++] = (0xE0 or ((esPid ushr 8) and 0x1F)).toByte()
            ts[pos++] = (esPid and 0xFF).toByte()
            ts[pos++] = 0xF0.toByte()
            ts[pos++] = 0x00
        }
        // Dummy CRC32
        repeat(4) { ts[pos++] = 0x00 }
        return ts
    }

    private fun buildPesPacket(
        streamId: Int,
        pts90k: Long,
        payload: ByteArray,
        unboundedLength: Boolean,
    ): ByteArray {
        val out = ByteArrayOutputStream()
        out.write(0x00)
        out.write(0x00)
        out.write(0x01)
        out.write(streamId and 0xFF)

        val pesLen = if (unboundedLength) 0 else (3 + 5 + payload.size)
        out.write((pesLen ushr 8) and 0xFF)
        out.write(pesLen and 0xFF)

        out.write(0x80) // marker bits '10'
        out.write(0x80) // PTS only (pts_dts_flags = 10)
        out.write(0x05) // pes_header_data_length = 5

        // Encode 33-bit PTS in 5 bytes
        val b0 = (0x21L or (((pts90k ushr 30) and 0x07L) shl 1)).toInt()
        val b1 = ((pts90k ushr 22) and 0xFFL).toInt()
        val b2 = (0x01L or (((pts90k ushr 15) and 0x7FL) shl 1)).toInt()
        val b3 = ((pts90k ushr 7) and 0xFFL).toInt()
        val b4 = (0x01L or ((pts90k and 0x7FL) shl 1)).toInt()
        out.write(b0)
        out.write(b1)
        out.write(b2)
        out.write(b3)
        out.write(b4)

        out.write(payload)
        return out.toByteArray()
    }

    private fun packetizePesToTs(pid: Int, pes: ByteArray, startCc: Int): List<ByteArray> {
        val packets = mutableListOf<ByteArray>()
        var offset = 0
        var cc = startCc and 0x0F
        var first = true

        while (offset < pes.size) {
            val remaining = pes.size - offset
            val ts = ByteArray(188) { 0xFF.toByte() }
            ts[0] = 0x47
            ts[1] = ((if (first) 0x40 else 0x00) or ((pid ushr 8) and 0x1F)).toByte()
            ts[2] = (pid and 0xFF).toByte()

            if (remaining >= 184) {
                ts[3] = (0x10 or (cc and 0x0F)).toByte() // payload only
                System.arraycopy(pes, offset, ts, 4, 184)
                offset += 184
            } else {
                // Adaptation field padding for final short packet
                val stuffingTotal = 184 - remaining
                ts[3] = (0x30 or (cc and 0x0F)).toByte() // adaptation + payload
                val adaptLen = stuffingTotal - 1
                ts[4] = (adaptLen and 0xFF).toByte()
                if (adaptLen > 0) {
                    ts[5] = 0x00 // adaptation flags
                }
                System.arraycopy(pes, offset, ts, 4 + stuffingTotal, remaining)
                offset += remaining
            }

            packets.add(ts)
            cc = (cc + 1) and 0x0F
            first = false
        }
        return packets
    }

    private fun buildAdtsFrame(
        rawAac: ByteArray,
        sampleRateIndex: Int,
        channelConfig: Int,
        hasCrc: Boolean,
    ): ByteArray {
        val headerLen = if (hasCrc) 9 else 7
        val frameLen = headerLen + rawAac.size
        val frame = ByteArray(frameLen)
        frame[0] = 0xFF.toByte()
        frame[1] = (0xF0 or (if (hasCrc) 0x00 else 0x01)).toByte() // MPEG-4, layer 0, protection_absent
        // profile = AAC-LC (1) -> bits 7..6; sampleRateIndex -> bits 5..2; channelConfig high bit -> bit 0
        frame[2] = ((1 shl 6) or ((sampleRateIndex and 0x0F) shl 2) or ((channelConfig ushr 2) and 0x01)).toByte()
        frame[3] = (((channelConfig and 0x03) shl 6) or ((frameLen ushr 11) and 0x03)).toByte()
        frame[4] = ((frameLen ushr 3) and 0xFF).toByte()
        frame[5] = (((frameLen and 0x07) shl 5) or 0x1F).toByte()
        frame[6] = 0xFC.toByte()
        if (hasCrc) {
            frame[7] = 0x12
            frame[8] = 0x34
        }
        System.arraycopy(rawAac, 0, frame, headerLen, rawAac.size)
        return frame
    }
}
