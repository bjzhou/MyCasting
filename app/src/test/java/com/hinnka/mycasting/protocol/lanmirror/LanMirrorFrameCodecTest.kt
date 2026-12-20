package com.hinnka.mycasting.protocol.lanmirror

import com.hinnka.mycasting.core.media.ByteBufferPool
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.EOFException

class LanMirrorFrameCodecTest {

    @Test
    fun roundTripsAllMessageTypes0x01Through0x09() {
        val helloPayload = LanMirrorFrameCodec.encodeHelloJson(
            LanMirrorHello(
                ver = 1,
                clientName = "Pixel 8 Pro",
                codec = "h264",
                width = 1920,
                height = 1080,
                fps = 60,
                rotation = 90,
            ),
        )
        val helloAckPayload = LanMirrorFrameCodec.encodeHelloAckJson(
            LanMirrorHelloAck(
                ver = 1,
                accepted = true,
                maxW = 1920,
                maxH = 1080,
                maxFps = 60,
                syncDelayMs = 140,
            ),
        )
        val spsPps = byteArrayOf(0, 0, 0, 1, 0x67, 0x42, 0x00, 0x1E, 0, 0, 0, 1, 0x68, 0xCE.toByte())
        val idr = byteArrayOf(0, 0, 0, 1, 0x65, 0x88.toByte(), 0x84.toByte(), 0x01, 0x02)
        val pFrame = byteArrayOf(0, 0, 0, 1, 0x41, 0x9A.toByte(), 0x03, 0x04)

        val expectedFrames = listOf(
            LanMirrorFrame(type = LanMirrorFrameCodec.TYPE_HELLO, ptsUs = 0L, payload = helloPayload),
            LanMirrorFrame(type = LanMirrorFrameCodec.TYPE_HELLO_ACK, ptsUs = 0L, payload = helloAckPayload),
            LanMirrorFrame(type = LanMirrorFrameCodec.TYPE_VIDEO_CONFIG, ptsUs = 0L, payload = spsPps),
            LanMirrorFrame(type = LanMirrorFrameCodec.TYPE_VIDEO_IDR, ptsUs = 1_000_000L, payload = idr),
            LanMirrorFrame(type = LanMirrorFrameCodec.TYPE_VIDEO_FRAME, ptsUs = 1_033_333L, payload = pFrame),
            LanMirrorFrame(type = LanMirrorFrameCodec.TYPE_REQUEST_IDR, ptsUs = 0L),
            LanMirrorFrame(type = LanMirrorFrameCodec.TYPE_PING, ptsUs = 987_654_321L),
            LanMirrorFrame(type = LanMirrorFrameCodec.TYPE_PONG, ptsUs = 987_654_321L),
            LanMirrorFrame(type = LanMirrorFrameCodec.TYPE_STOP, ptsUs = 0L),
        )

        val out = ByteArrayOutputStream()
        val scratch = ByteArray(LanMirrorFrameCodec.HEADER_SIZE)
        for (frame in expectedFrames) {
            LanMirrorFrameCodec.writeFrame(
                output = out,
                type = frame.type,
                ptsUs = frame.ptsUs,
                payload = frame.payload,
                headerScratch = scratch,
            )
        }
        val wireBytes = out.toByteArray()

        // 1. Verify readFrame()
        val input = ByteArrayInputStream(wireBytes)
        for (expected in expectedFrames) {
            val actual = LanMirrorFrameCodec.readFrame(input, scratch)
            assertNotNull("Expected frame type=${expected.type}", actual)
            assertEquals(expected, actual)
        }
        assertNull("Clean EOF must return null", LanMirrorFrameCodec.readFrame(input, scratch))

        // 2. Verify readPooledFrame() reuses ByteBufferPool cleanly
        val pool = ByteBufferPool()
        val pooledInput = ByteArrayInputStream(wireBytes)
        for (expected in expectedFrames) {
            val pooled = LanMirrorFrameCodec.readPooledFrame(pooledInput, pool, scratch)
            assertNotNull(pooled)
            pooled!!
            try {
                assertEquals(expected.type, pooled.type)
                assertEquals(expected.flags, pooled.flags)
                assertEquals(expected.reserved, pooled.reserved)
                assertEquals(expected.ptsUs, pooled.ptsUs)
                assertEquals(expected.payload.size, pooled.payloadLength)
                assertArrayEquals(expected.payload, pooled.payloadByteArrayCopy())
            } finally {
                pooled.release()
            }
        }
        assertNull(LanMirrorFrameCodec.readPooledFrame(pooledInput, pool, scratch))
        assertTrue("ByteBufferPool should recycle buffers across frames", pool.hits > 0)
    }

    @Test
    fun encodesExact20ByteBigEndianHeaderLayout() {
        val header = ByteArray(LanMirrorFrameCodec.HEADER_SIZE)
        val pts = 0x0102030405060708L
        LanMirrorFrameCodec.encodeHeader(
            dest = header,
            type = LanMirrorFrameCodec.TYPE_VIDEO_IDR,
            flags = 0x00,
            reserved = 0x0000,
            payloadLength = 0x00010203,
            ptsUs = pts,
        )

        val expected = byteArrayOf(
            0x4D, 0x43, 0x53, 0x54, // "MCST"
            0x04, // type = VIDEO_IDR
            0x00, // flags
            0x00, 0x00, // reserved
            0x00, 0x01, 0x02, 0x03, // payloadLength BE
            0x01, 0x02, 0x03, 0x04, 0x05, 0x06, 0x07, 0x08, // ptsUs BE
        )
        assertArrayEquals(expected, header)
    }

    @Test
    fun rejectsBadMagicHeader() {
        val badHeader = ByteArray(LanMirrorFrameCodec.HEADER_SIZE)
        LanMirrorFrameCodec.encodeHeader(badHeader, type = LanMirrorFrameCodec.TYPE_PING)
        badHeader[0] = 0x58 // 'X' instead of 'M'

        try {
            LanMirrorFrameCodec.readFrame(ByteArrayInputStream(badHeader))
            fail("Expected LanMirrorProtocolException for bad magic")
        } catch (expected: LanMirrorProtocolException) {
            assertTrue(expected.message.orEmpty().contains("magic", ignoreCase = true))
        }
    }

    @Test
    fun rejectsPayloadExceeding4MiBCapOnReadAndWrite() {
        // Construct header with payloadLength = 4 MiB + 1 directly
        val oversizedHeader = ByteArray(LanMirrorFrameCodec.HEADER_SIZE)
        oversizedHeader[0] = LanMirrorFrameCodec.MAGIC_0
        oversizedHeader[1] = LanMirrorFrameCodec.MAGIC_1
        oversizedHeader[2] = LanMirrorFrameCodec.MAGIC_2
        oversizedHeader[3] = LanMirrorFrameCodec.MAGIC_3
        oversizedHeader[4] = LanMirrorFrameCodec.TYPE_VIDEO_IDR.toByte()
        val overCap = LanMirrorFrameCodec.MAX_PAYLOAD_BYTES + 1
        oversizedHeader[8] = ((overCap ushr 24) and 0xFF).toByte()
        oversizedHeader[9] = ((overCap ushr 16) and 0xFF).toByte()
        oversizedHeader[10] = ((overCap ushr 8) and 0xFF).toByte()
        oversizedHeader[11] = (overCap and 0xFF).toByte()

        try {
            LanMirrorFrameCodec.readFrame(ByteArrayInputStream(oversizedHeader))
            fail("Expected LanMirrorProtocolException for >4 MiB payloadLength")
        } catch (expected: LanMirrorProtocolException) {
            assertTrue(expected.message.orEmpty().contains("payloadLength"))
        }

        // Negative length (int32 MSB set) must also be rejected
        oversizedHeader[8] = 0xFF.toByte()
        try {
            LanMirrorFrameCodec.readPooledFrame(ByteArrayInputStream(oversizedHeader), ByteBufferPool())
            fail("Expected LanMirrorProtocolException for negative payloadLength")
        } catch (expected: LanMirrorProtocolException) {
            assertTrue(expected.message.orEmpty().contains("payloadLength"))
        }

        // Write side must enforce 4 MiB cap too
        try {
            LanMirrorFrameCodec.writeFrame(
                output = ByteArrayOutputStream(),
                type = LanMirrorFrameCodec.TYPE_VIDEO_FRAME,
                payload = ByteArray(LanMirrorFrameCodec.MAX_PAYLOAD_BYTES + 1),
            )
            fail("Expected LanMirrorProtocolException when writing >4 MiB payload")
        } catch (_: LanMirrorProtocolException) {
            // expected
        }
    }

    @Test
    fun truncatedHeaderOrPayloadThrowsEofException() {
        // Truncated mid-header (10 of 20 bytes)
        val partialHeader = byteArrayOf(0x4D, 0x43, 0x53, 0x54, 0x07, 0, 0, 0, 0, 0)
        try {
            LanMirrorFrameCodec.readFrame(ByteArrayInputStream(partialHeader))
            fail("Expected EOFException on truncated header")
        } catch (_: EOFException) {
            // expected
        }

        // Valid header claiming 16 bytes, but only 4 bytes follow
        val header = ByteArray(LanMirrorFrameCodec.HEADER_SIZE)
        LanMirrorFrameCodec.encodeHeader(header, type = LanMirrorFrameCodec.TYPE_VIDEO_FRAME, payloadLength = 16)
        val truncatedStream = header + byteArrayOf(1, 2, 3, 4)
        val pool = ByteBufferPool()
        try {
            LanMirrorFrameCodec.readPooledFrame(ByteArrayInputStream(truncatedStream), pool)
            fail("Expected EOFException on truncated payload")
        } catch (_: EOFException) {
            // Pooled buffer must have been released back to the pool on error
            assertTrue(pool.currentPooledBytes > 0)
        }
    }

    @Test
    fun jsonCodecsHandleUnicodeEscapesAndRejectReasons() {
        val hello = LanMirrorHello(
            ver = 1,
            clientName = "客厅 \"小米\" \\ 手机",
            codec = "hevc",
            width = 1080,
            height = 2400,
            fps = 60,
            rotation = 270,
        )
        val decodedHello = LanMirrorFrameCodec.parseHelloJson(LanMirrorFrameCodec.encodeHelloJson(hello))
        assertEquals(hello, decodedHello)

        val ackReject = LanMirrorHelloAck(
            ver = 1,
            accepted = false,
            maxW = 1920,
            maxH = 1080,
            maxFps = 30,
            syncDelayMs = 80,
            reason = "Unsupported codec",
        )
        val decodedAck = LanMirrorFrameCodec.parseHelloAckJson(LanMirrorFrameCodec.encodeHelloAckJson(ackReject))
        assertFalse(decodedAck.accepted)
        assertEquals("Unsupported codec", decodedAck.reason)
        assertEquals(80, decodedAck.syncDelayMs)
    }
}
