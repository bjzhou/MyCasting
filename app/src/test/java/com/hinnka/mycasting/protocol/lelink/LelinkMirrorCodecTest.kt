package com.hinnka.mycasting.protocol.lelink

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.ByteBuffer
import java.nio.ByteOrder
import javax.crypto.Cipher
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec

class LelinkMirrorCodecTest {

    @Test
    fun `mirror AES key and IV match the published wire derivation vectors`() {
        assertEquals(
            "89c69b1c25b0aaf889f22875cabdf38e",
            LelinkCrypto.mirrorKey.toHex(),
        )
        assertEquals(
            "fa04b37692f20814344cd910e9803603",
            LelinkCrypto.deriveMirrorIv("12345").toHex(),
        )
    }

    @Test
    fun `128-byte frame header parses little endian fields and keyframe flag`() {
        val header = buildHeader(
            frameLength = 0x1234,
            typeAt4 = 0,
            marker = 262,
            width = 1080,
            height = 1920,
            keyFrame = true,
            timestamp = 0x0102030405060708L,
        )
        val parsed = LelinkMirrorCodec.parseHeader(header)
        assertEquals(0x1234L, parsed.frameLength)
        assertEquals(0, parsed.typeAt4)
        assertEquals(0, parsed.payloadType)
        assertEquals(0, parsed.payloadFlags)
        assertEquals(262, parsed.marker)
        assertEquals(1080, parsed.width)
        assertEquals(1920, parsed.height)
        assertTrue(parsed.keyFrameFlag)
        assertTrue(parsed.encryptionFlag)
        assertEquals(0x0102030405060708L, parsed.timestamp)
    }

    @Test
    fun `payload type and keyframe flag use byte 4 and byte 5 like AirPlay senders`() {
        // A real Lebo phone sends codec config as byte4=1, byte5=0 while bytes 6..7 stay 0x0106.
        val configHeader = buildHeader(
            frameLength = 35,
            typeAt4 = 0x0001,
            marker = 262,
            width = 1920,
            height = 1080,
            keyFrame = false,
        )
        val config = LelinkMirrorCodec.parseHeader(configHeader)
        assertEquals(1, config.payloadType)
        assertEquals(0, config.payloadFlags)
        assertEquals(262, config.marker)
        assertFalse(config.keyFrameFlag)
        assertFalse(config.encryptionFlag)

        // Standard AirPlay layout marks an IDR with byte5 flag 0x10; byte4 remains video type 0.
        val flaggedVideo = buildHeader(
            frameLength = 100,
            typeAt4 = 0x1000,
            marker = 262,
            width = 1920,
            height = 1080,
            keyFrame = false,
        )
        val video = LelinkMirrorCodec.parseHeader(flaggedVideo)
        assertEquals(0, video.payloadType)
        assertEquals(0x10, video.payloadFlags)
        assertTrue(video.keyFrameFlag)
        assertFalse(video.encryptionFlag)
    }

    @Test
    fun `raw NAL keyframe decrypts after the plaintext NAL header and leaves the tail intact`() {
        val iv = LelinkCrypto.deriveMirrorIv("stream-1")
        val tail = ByteArray(31) { (0xA0 + it).toByte() }
        val plain = ByteArray(16) { (it * 7 + 3).toByte() }
        val encrypted = encrypt(plain, iv)
        val rawNal = byteArrayOf(0x65) + encrypted + tail

        val decoded = LelinkMirrorCodec.decodeVideoFrame(rawNal, keyFrameFlag = true, iv = iv)!!
        assertTrue(decoded.isKeyFrame)
        assertArrayEquals(byteArrayOf(0, 0, 0, 1, 0x65) + plain + tail, decoded.annexB)
    }

    @Test
    fun `Annex-B encrypted keyframe is decrypted without adding another start code`() {
        val iv = LelinkCrypto.deriveMirrorIv("12345")
        val tail = ByteArray(31) { it.toByte() }
        val plain = ByteArray(16) { (0x40 + it).toByte() }
        val encrypted = encrypt(plain, iv)
        val annexB = byteArrayOf(0, 0, 0, 1, 0x65) + encrypted + tail

        val decoded = LelinkMirrorCodec.decodeVideoFrame(annexB, keyFrameFlag = false, iv = iv)!!
        assertTrue(decoded.isKeyFrame) // detected from NAL type 5 even when header flag is unset
        assertArrayEquals(byteArrayOf(0, 0, 0, 1, 0x65) + plain + tail, decoded.annexB)
    }

    @Test
    fun `AVCC keyframe is decrypted after its NAL header and converted to Annex-B`() {
        val iv = LelinkCrypto.deriveMirrorIv("abc")
        val tail = ByteArray(31) { (0x20 + it).toByte() }
        val plain = ByteArray(16) { (it * 3).toByte() }
        val encrypted = encrypt(plain, iv)
        val nal = byteArrayOf(0x65) + encrypted + tail
        val avcc = bigEndianInt(nal.size) + nal

        val decoded = LelinkMirrorCodec.decodeVideoFrame(avcc, keyFrameFlag = true, iv = iv)!!
        assertTrue(decoded.isKeyFrame)
        assertArrayEquals(byteArrayOf(0, 0, 0, 1, 0x65) + plain + tail, decoded.annexB)
    }

    @Test
    fun `non-keyframes pass through byte-exact and are never AES-decrypted`() {
        val iv = LelinkCrypto.deriveMirrorIv("xyz")
        val pFrame = byteArrayOf(0, 0, 0, 1, 0x41, 0x9A.toByte(), 0x33, 0x44, 0x55, 0x66)
        val decoded = LelinkMirrorCodec.decodeVideoFrame(pFrame, keyFrameFlag = false, iv = iv)!!
        assertFalse(decoded.isKeyFrame)
        assertArrayEquals(pFrame, decoded.annexB)

        val rawP = byteArrayOf(0x41, 0x9A.toByte(), 0x33, 0x44)
        assertArrayEquals(byteArrayOf(0, 0, 0, 1) + rawP, LelinkMirrorCodec.decodeVideoFrame(rawP, false, iv)!!.annexB)
    }

    @Test
    fun `keyframe without a negotiated IV is left undecrypted`() {
        val nal = byteArrayOf(0x65, 1, 2, 3, 4)
        val decoded = LelinkMirrorCodec.decodeVideoFrame(nal, keyFrameFlag = true, iv = null)!!
        assertArrayEquals(byteArrayOf(0, 0, 0, 1, 0x65, 1, 2, 3, 4), decoded.annexB)
    }

    @Test
    fun `AVC decoder configuration record becomes replayable Annex-B parameter sets`() {
        val record = byteArrayOf(
            1, 0x64, 0x00, 0x28, 0xFF.toByte(), 0xE1.toByte(),
            0, 4, 0x67, 0x64, 0x00, 0x1F,
            1,
            0, 2, 0x68, 0xEE.toByte(),
        )
        val expected = byteArrayOf(
            0, 0, 0, 1, 0x67, 0x64, 0x00, 0x1F,
            0, 0, 0, 1, 0x68, 0xEE.toByte(),
        )
        assertArrayEquals(expected, LelinkMirrorCodec.configRecordToAnnexB(record))
        assertNull(LelinkMirrorCodec.configRecordToAnnexB(byteArrayOf(0, 0, 0, 0)))
        assertNull(LelinkMirrorCodec.configRecordToAnnexB(record.copyOf(record.size - 2)))
    }

    @Test
    fun `RTP AAC-ELD packet parser skips CSRC entries and returns the raw access unit`() {
        val payload = byteArrayOf(0x01, 0x02, 0x03, 0x04, 0x05)
        val packet = byteArrayOf(
            0x81.toByte(), 96, 0x00, 0x2A,
            0x00, 0x00, 0x10, 0x00,
            0x11, 0x22, 0x33, 0x44,
            0xDE.toByte(), 0xAD.toByte(), 0xBE.toByte(), 0xEF.toByte(),
        ) + payload
        val rtp = LelinkMirrorCodec.parseAudioRtp(packet)
        assertNotNull(rtp)
        assertEquals(42, rtp!!.sequenceNumber)
        assertEquals(0x1000L, rtp.timestamp)
        assertEquals(0x11223344L, rtp.ssrc)
        assertArrayEquals(payload, rtp.payload)

        assertNull(LelinkMirrorCodec.parseAudioRtp(packet.copyOf().also { it[1] = 97 }))
        assertNull(LelinkMirrorCodec.parseAudioRtp(packet.copyOf(8)))
    }

    private fun encrypt(plain: ByteArray, iv: ByteArray): ByteArray {
        val cipher = Cipher.getInstance("AES/CBC/NoPadding")
        cipher.init(
            Cipher.ENCRYPT_MODE,
            SecretKeySpec(LelinkCrypto.mirrorKey, "AES"),
            IvParameterSpec(iv),
        )
        return cipher.doFinal(plain)
    }

    companion object {
        fun buildHeader(
            frameLength: Int,
            typeAt4: Int,
            marker: Int,
            width: Int,
            height: Int,
            keyFrame: Boolean,
            timestamp: Long = 0L,
        ): ByteArray {
            val buffer = ByteBuffer.allocate(LelinkProtocol.MIRROR_FRAME_HEADER_SIZE)
                .order(ByteOrder.LITTLE_ENDIAN)
            buffer.putInt(frameLength)
            buffer.putShort(typeAt4.toShort())
            buffer.putShort(marker.toShort())
            buffer.putLong(timestamp)
            buffer.putFloat(width.toFloat())
            buffer.putFloat(height.toFloat())
            val header = buffer.array()
            header[127] = if (keyFrame) 1 else 0
            return header
        }

        fun bigEndianInt(value: Int): ByteArray = ByteBuffer.allocate(4).order(ByteOrder.BIG_ENDIAN).putInt(value).array()

        fun ByteArray.toHex(): String = joinToString("") { "%02x".format(it) }
    }
}
