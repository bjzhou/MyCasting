package com.hinnka.mycasting.sender.stream

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.EOFException

class LanMirrorFrameCodecTest {

    @Test
    fun headerWireLayoutMatchesSpecByteForByte() {
        val payload = byteArrayOf(0x00, 0x00, 0x00, 0x01, 0x67, 0x42)
        val ptsUs = 0x0102_0304_0506_0708L
        val out = ByteArrayOutputStream()

        LanMirrorFrameCodec.writeFrame(
            output = out,
            type = LanMirrorProtocol.TYPE_VIDEO_IDR,
            ptsUs = ptsUs,
            payload = payload
        )

        val wire = out.toByteArray()
        assertEquals(20 + payload.size, wire.size)

        // Bytes 0..3: "MCST"
        assertEquals(0x4D.toByte(), wire[0])
        assertEquals(0x43.toByte(), wire[1])
        assertEquals(0x53.toByte(), wire[2])
        assertEquals(0x54.toByte(), wire[3])
        // Byte 4: type = 0x04 (VIDEO_IDR)
        assertEquals(0x04.toByte(), wire[4])
        // Byte 5: flags = 0x00
        assertEquals(0x00.toByte(), wire[5])
        // Bytes 6..7: reserved = 0x0000
        assertEquals(0x00.toByte(), wire[6])
        assertEquals(0x00.toByte(), wire[7])
        // Bytes 8..11: payloadLength = 6 (Big-Endian)
        assertArrayEquals(byteArrayOf(0x00, 0x00, 0x00, 0x06), wire.copyOfRange(8, 12))
        // Bytes 12..19: ptsUs (Big-Endian int64)
        assertArrayEquals(
            byteArrayOf(0x01, 0x02, 0x03, 0x04, 0x05, 0x06, 0x07, 0x08),
            wire.copyOfRange(12, 20)
        )
        // Bytes 20..: payload
        assertArrayEquals(payload, wire.copyOfRange(20, wire.size))

        val decoded = LanMirrorFrameCodec.readFrame(ByteArrayInputStream(wire))
        assertEquals(LanMirrorProtocol.TYPE_VIDEO_IDR, decoded?.type)
        assertEquals(0, decoded?.flags)
        assertEquals(ptsUs, decoded?.ptsUs)
        assertArrayEquals(payload, decoded?.payload)
    }

    @Test
    fun roundTripAllProtocolMessageTypes() {
        val out = ByteArrayOutputStream()
        val hello = HelloRequest(
            ver = 1,
            clientName = "Pixel \"9\" Pro \\ 中文",
            codec = "h264",
            width = 1920,
            height = 1072,
            fps = 60,
            rotation = 90
        )
        val helloAck = HelloAck(
            ver = 1,
            accepted = true,
            maxW = 1920,
            maxH = 1080,
            maxFps = 60,
            syncDelayMs = 140
        )
        val spsPps = byteArrayOf(0x00, 0x00, 0x00, 0x01, 0x67, 0x42, 0x00, 0x1F)
        val idr = byteArrayOf(0x00, 0x00, 0x00, 0x01, 0x65, 0x88.toByte())
        val pFrame = byteArrayOf(0x00, 0x00, 0x00, 0x01, 0x41, 0x9A.toByte())

        LanMirrorFrameCodec.writeFrame(out, LanMirrorProtocol.TYPE_HELLO, 0L, LanMirrorFrameCodec.encodeHello(hello))
        LanMirrorFrameCodec.writeFrame(out, LanMirrorProtocol.TYPE_HELLO_ACK, 0L, LanMirrorFrameCodec.encodeHelloAck(helloAck))
        LanMirrorFrameCodec.writeFrame(out, LanMirrorProtocol.TYPE_VIDEO_CONFIG, 0L, spsPps)
        LanMirrorFrameCodec.writeFrame(out, LanMirrorProtocol.TYPE_VIDEO_IDR, 100_000L, idr)
        LanMirrorFrameCodec.writeFrame(out, LanMirrorProtocol.TYPE_VIDEO_FRAME, 116_666L, pFrame)
        LanMirrorFrameCodec.writeFrame(out, LanMirrorProtocol.TYPE_REQUEST_IDR, 0L)
        LanMirrorFrameCodec.writeFrame(out, LanMirrorProtocol.TYPE_PING, 987_654L)
        LanMirrorFrameCodec.writeFrame(out, LanMirrorProtocol.TYPE_PONG, 987_654L)
        LanMirrorFrameCodec.writeFrame(out, LanMirrorProtocol.TYPE_STOP, 0L)

        val input = ByteArrayInputStream(out.toByteArray())

        val f1 = LanMirrorFrameCodec.readFrame(input)!!
        assertEquals(LanMirrorProtocol.TYPE_HELLO, f1.type)
        assertEquals(hello, LanMirrorFrameCodec.decodeHello(f1.payload))

        val f2 = LanMirrorFrameCodec.readFrame(input)!!
        assertEquals(LanMirrorProtocol.TYPE_HELLO_ACK, f2.type)
        assertEquals(helloAck, LanMirrorFrameCodec.decodeHelloAck(f2.payload))

        val f3 = LanMirrorFrameCodec.readFrame(input)!!
        assertEquals(LanMirrorProtocol.TYPE_VIDEO_CONFIG, f3.type)
        assertArrayEquals(spsPps, f3.payload)

        val f4 = LanMirrorFrameCodec.readFrame(input)!!
        assertEquals(LanMirrorProtocol.TYPE_VIDEO_IDR, f4.type)
        assertEquals(100_000L, f4.ptsUs)
        assertArrayEquals(idr, f4.payload)

        val f5 = LanMirrorFrameCodec.readFrame(input)!!
        assertEquals(LanMirrorProtocol.TYPE_VIDEO_FRAME, f5.type)
        assertEquals(116_666L, f5.ptsUs)
        assertArrayEquals(pFrame, f5.payload)

        val f6 = LanMirrorFrameCodec.readFrame(input)!!
        assertEquals(LanMirrorProtocol.TYPE_REQUEST_IDR, f6.type)
        assertEquals(0, f6.payload.size)

        val f7 = LanMirrorFrameCodec.readFrame(input)!!
        assertEquals(LanMirrorProtocol.TYPE_PING, f7.type)
        assertEquals(987_654L, f7.ptsUs)

        val f8 = LanMirrorFrameCodec.readFrame(input)!!
        assertEquals(LanMirrorProtocol.TYPE_PONG, f8.type)
        assertEquals(987_654L, f8.ptsUs)

        val f9 = LanMirrorFrameCodec.readFrame(input)!!
        assertEquals(LanMirrorProtocol.TYPE_STOP, f9.type)

        // Clean EOF returns null
        assertNull(LanMirrorFrameCodec.readFrame(input))
    }

    @Test
    fun skipsUnknownMessageTypesForForwardCompatibility() {
        val out = ByteArrayOutputStream()
        LanMirrorFrameCodec.writeFrame(out, 0x7F, 123L, byteArrayOf(1, 2, 3, 4, 5))
        LanMirrorFrameCodec.writeFrame(out, LanMirrorProtocol.TYPE_PONG, 42_000L)

        val frame = LanMirrorFrameCodec.readFrame(ByteArrayInputStream(out.toByteArray()))!!
        assertEquals(LanMirrorProtocol.TYPE_PONG, frame.type)
        assertEquals(42_000L, frame.ptsUs)
    }

    @Test
    fun rejectsBadMagicAndOversizedPayloadAndTruncatedStream() {
        val badMagic = ByteArray(20)
        badMagic[0] = 'X'.code.toByte()
        try {
            LanMirrorFrameCodec.readFrame(ByteArrayInputStream(badMagic))
            fail("Expected LanMirrorProtocolException for bad magic")
        } catch (_: LanMirrorProtocolException) {
            // expected
        }

        val oversizedHeader = ByteArray(20).apply {
            this[0] = 0x4D; this[1] = 0x43; this[2] = 0x53; this[3] = 0x54
            this[4] = 0x05
            // payloadLength = 4_194_305 (1 byte above 4 MiB limit)
            this[8] = 0x00; this[9] = 0x40; this[10] = 0x00; this[11] = 0x01
        }
        try {
            LanMirrorFrameCodec.readFrame(ByteArrayInputStream(oversizedHeader))
            fail("Expected LanMirrorProtocolException for oversized payload")
        } catch (_: LanMirrorProtocolException) {
            // expected
        }

        val truncatedHeader = byteArrayOf(0x4D, 0x43, 0x53, 0x54, 0x09)
        try {
            LanMirrorFrameCodec.readFrame(ByteArrayInputStream(truncatedHeader))
            fail("Expected EOFException for truncated header")
        } catch (_: EOFException) {
            // expected
        }
    }

    @Test
    fun rejectedHelloAckPreservesReason() {
        val ack = HelloAck(
            ver = 1,
            accepted = false,
            maxW = 1920,
            maxH = 1080,
            maxFps = 60,
            syncDelayMs = 0,
            reason = "Unsupported codec"
        )
        val decoded = LanMirrorFrameCodec.decodeHelloAck(LanMirrorFrameCodec.encodeHelloAck(ack))
        assertFalse(decoded.accepted)
        assertEquals("Unsupported codec", decoded.reason)
        assertTrue(decoded.ver == 1)
    }
}
