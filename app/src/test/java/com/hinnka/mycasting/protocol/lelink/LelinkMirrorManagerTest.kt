package com.hinnka.mycasting.protocol.lelink

import com.hinnka.mycasting.protocol.lelink.LelinkMirrorCodecTest.Companion.buildHeader
import com.hinnka.mycasting.protocol.lelink.LelinkMirrorCodecTest.Companion.bigEndianInt
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.BufferedInputStream
import java.io.InputStream
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.nio.ByteBuffer
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import javax.crypto.Cipher
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec

class LelinkMirrorManagerTest {

    private data class RecordedVideo(
        val bytes: ByteArray,
        val ptsUs: Long,
        val isAvcc: Boolean,
    )

    @Test
    fun `mirror data socket decrypts, converts and replays config then ends on disconnect`() {
        val videos = Collections.synchronizedList(mutableListOf<RecordedVideo>())
        val startedLatch = CountDownLatch(1)
        val stoppedLatch = CountDownLatch(1)
        val dimensionsLatch = CountDownLatch(1)
        var startedWidth = -1
        var startedHeight = -1
        var dimWidth = -1
        var dimHeight = -1
        val manager = LelinkMirrorManager(
            videoSink = LelinkMirrorVideoSink { data, offset, length, ptsUs, isAvcc ->
                videos += RecordedVideo(data.copyOfRange(offset, offset + length), ptsUs, isAvcc)
            },
            audioSink = null,
            callbacks = object : LelinkMirrorManager.Callbacks {
                override fun onMirrorStarted(remoteIp: String, width: Int, height: Int) {
                    startedWidth = width
                    startedHeight = height
                    startedLatch.countDown()
                }

                override fun onMirrorStopped() {
                    stoppedLatch.countDown()
                }

                override fun onMirrorDimensionsChanged(width: Int, height: Int) {
                    dimWidth = width
                    dimHeight = height
                    dimensionsLatch.countDown()
                }
            },
            defaultWidthProvider = { 1280 },
            defaultHeightProvider = { 720 },
        )
        val port = manager.start(InetAddress.getLoopbackAddress(), 0)
        assertTrue(port > 0)
        try {
            Socket(InetAddress.getLoopbackAddress(), port).use { socket ->
                socket.soTimeout = 3_000
                socket.tcpNoDelay = true
                val input = BufferedInputStream(socket.getInputStream())
                val output = socket.getOutputStream()
                val handshake = (
                    "GET /stream.xml HTTP/1.1\r\n" +
                        "Host: 127.0.0.1\r\n" +
                        "Stream-Time: 12345\r\n\r\n"
                    ).toByteArray()
                output.write(handshake)
                output.flush()
                val response = readRawHttpResponse(input)
                assertTrue(response.status.startsWith("HTTP/1.1 200"))
                assertTrue(response.headers["session"]?.isNotEmpty() == true)
                assertTrue(response.body.contains("<key>dataPort</key>"))
                assertTrue(response.body.contains("<integer>$port</integer>"))
                assertTrue(startedLatch.await(2, TimeUnit.SECONDS))
                assertEquals(1280, startedWidth)
                assertEquals(720, startedHeight)

                val config = byteArrayOf(
                    1, 0x64, 0x00, 0x28, 0xFF.toByte(), 0xE1.toByte(),
                    0, 4, 0x67, 0x64, 0x00, 0x1F,
                    1, 0, 2, 0x68, 0xEE.toByte(),
                )
                output.write(
                    buildHeader(
                        frameLength = config.size,
                        typeAt4 = 0,
                        marker = LelinkMirrorCodec.MARKER_CONFIG_AVCC,
                        width = 720,
                        height = 1280,
                        keyFrame = false,
                    ),
                )
                output.write(config)

                val iv = LelinkCrypto.deriveMirrorIv("12345")
                val plain = ByteArray(16) { (it * 5 + 1).toByte() }
                val tail = ByteArray(31) { (0x60 + it).toByte() }
                val encrypted = aesEncrypt(plain, iv)
                val keyNal = byteArrayOf(0x65) + encrypted + tail
                output.write(
                    buildHeader(
                        frameLength = keyNal.size,
                        typeAt4 = 0,
                        marker = LelinkMirrorCodec.MARKER_NORMAL,
                        width = 720,
                        height = 1280,
                        keyFrame = true,
                    ),
                )
                output.write(keyNal)

                val pNal = byteArrayOf(0x41, 0x9A.toByte(), 0x33, 0x44, 0x55, 0x66, 0x77, 0x12)
                output.write(
                    buildHeader(
                        frameLength = pNal.size + 4,
                        typeAt4 = 0,
                        marker = LelinkMirrorCodec.MARKER_NORMAL,
                        width = 720,
                        height = 1280,
                        keyFrame = false,
                    ),
                )
                output.write(bigEndianInt(pNal.size))
                output.write(pNal)
                output.flush()

                val deadline = System.currentTimeMillis() + 3_000
                while (videos.size < 3 && System.currentTimeMillis() < deadline) Thread.sleep(10)
                assertEquals(3, videos.size)
                assertTrue(dimensionsLatch.await(1, TimeUnit.SECONDS))
                assertEquals(720, dimWidth)
                assertEquals(1280, dimHeight)

                val annexConfig = byteArrayOf(
                    0, 0, 0, 1, 0x67, 0x64, 0x00, 0x1F,
                    0, 0, 0, 1, 0x68, 0xEE.toByte(),
                )
                assertArrayEquals(annexConfig, videos[0].bytes)
                assertEquals(0L, videos[0].ptsUs)
                assertFalse(videos[0].isAvcc)
                assertArrayEquals(
                    annexConfig + byteArrayOf(0, 0, 0, 1, 0x65) + plain + tail,
                    videos[1].bytes,
                )
                assertFalse(videos[1].isAvcc)
                assertTrue(videos[1].ptsUs >= 0L)
                assertArrayEquals(byteArrayOf(0, 0, 0, 1) + pNal, videos[2].bytes)

                // Heartbeat-shaped frame (marker 262, zero length) must not reach the decoder.
                output.write(
                    buildHeader(
                        frameLength = 0,
                        typeAt4 = 0,
                        marker = LelinkMirrorCodec.MARKER_NORMAL,
                        width = 720,
                        height = 1280,
                        keyFrame = false,
                    ),
                )
                output.flush()

                // Closing the sender socket tears down the active mirror session.
            }
            assertTrue("Mirror disconnect should notify the receiver", stoppedLatch.await(3, TimeUnit.SECONDS))
            assertFalse(manager.isActive)
        } finally {
            manager.stop()
        }
    }

    @Test
    fun `AAC-ELD RTP packets reach the compressed audio sink`() {
        val audioLatch = CountDownLatch(1)
        var received: ByteArray? = null
        val manager = LelinkMirrorManager(
            videoSink = LelinkMirrorVideoSink { _, _, _, _, _ -> },
            audioSink = LelinkMirrorAudioSink { data, offset, length, _ ->
                received = data.copyOfRange(offset, offset + length)
                audioLatch.countDown()
            },
            callbacks = object : LelinkMirrorManager.Callbacks {
                override fun onMirrorStarted(remoteIp: String, width: Int, height: Int) = Unit
                override fun onMirrorStopped() = Unit
            },
        )
        manager.start(InetAddress.getLoopbackAddress(), 0)
        try {
            assertTrue(manager.ensureStarted("127.0.0.1"))
            val audioPort = manager.ensureAudioPort()
            assertTrue(audioPort > 0)
            val payload = byteArrayOf(0x11, 0x22, 0x33, 0x44, 0x55, 0x66)
            val rtp = byteArrayOf(
                0x80.toByte(), 96, 0x00, 0x07,
                0x00, 0x00, 0x01, 0x00,
                0x12, 0x34, 0x56, 0x78,
            ) + payload
            DatagramSocket(null).use { udp ->
                udp.bind(InetSocketAddress(InetAddress.getLoopbackAddress(), 0))
                udp.send(
                    DatagramPacket(
                        rtp,
                        rtp.size,
                        InetAddress.getLoopbackAddress(),
                        audioPort,
                    ),
                )
                assertTrue("RTP audio should reach decoder sink", audioLatch.await(2, TimeUnit.SECONDS))
            }
            assertArrayEquals(payload, received)
            assertTrue(manager.receivedAudioPackets >= 1L)
        } finally {
            manager.stop()
        }
    }

    @Test
    fun `real phone payloadType config with legacy marker 262 becomes SPS PPS before first IDR`() {
        val videos = Collections.synchronizedList(mutableListOf<ByteArray>())
        val manager = LelinkMirrorManager(
            videoSink = LelinkMirrorVideoSink { data, offset, length, _, _ ->
                videos += data.copyOfRange(offset, offset + length)
            },
            audioSink = null,
            callbacks = object : LelinkMirrorManager.Callbacks {
                override fun onMirrorStarted(remoteIp: String, width: Int, height: Int) = Unit
                override fun onMirrorStopped() = Unit
            },
            defaultWidthProvider = { 1920 },
            defaultHeightProvider = { 1080 },
        )
        val port = manager.start(InetAddress.getLoopbackAddress(), 0)
        try {
            Socket(InetAddress.getLoopbackAddress(), port).use { socket ->
                socket.soTimeout = 3_000
                socket.tcpNoDelay = true
                val output = socket.getOutputStream()
                // Exact 128-byte header pattern captured from a real Lebo phone: payloadType=1
                // at byte4, flags=0 at byte5, but marker bytes6..7 remain 0x0106 (262).
                val configRecord = byteArrayOf(
                    1, 0x64, 0x00, 0x2A, 0xFF.toByte(), 0xE1.toByte(),
                    0, 0x13,
                    0x67, 0x64, 0x00, 0x2A, 0xAC.toByte(), 0xB4.toByte(), 0x03, 0xC0.toByte(),
                    0x11, 0x3F, 0x2C, 0xD4.toByte(), 0x14, 0x18, 0x14, 0x1B,
                    0x42, 0x84.toByte(), 0xD4.toByte(),
                    1, 0, 5, 0x68, 0xCB.toByte(), 0x8C.toByte(), 0xB2.toByte(), 0x2D,
                )
                output.write(
                    buildHeader(
                        frameLength = configRecord.size,
                        typeAt4 = 1,
                        marker = 262,
                        width = 1920,
                        height = 1080,
                        keyFrame = false,
                    ),
                )
                output.write(configRecord)

                // The captured phone leaves header[127] zero for IDRs; NAL type 5 identifies them.
                val idr = byteArrayOf(0x65, 0x30, 0x72, 0x4D, 0x25, 0x09, 0x32, 0x3C)
                output.write(
                    buildHeader(
                        frameLength = idr.size,
                        typeAt4 = 0,
                        marker = 262,
                        width = 1920,
                        height = 1080,
                        keyFrame = false,
                    ),
                )
                output.write(idr)
                output.flush()

                val deadline = System.currentTimeMillis() + 3_000
                while (videos.size < 2 && System.currentTimeMillis() < deadline) Thread.sleep(10)
                assertEquals(2, videos.size)
                val annexConfig = byteArrayOf(
                    0, 0, 0, 1, 0x67, 0x64, 0x00, 0x2A, 0xAC.toByte(), 0xB4.toByte(), 0x03, 0xC0.toByte(),
                    0x11, 0x3F, 0x2C, 0xD4.toByte(), 0x14, 0x18, 0x14, 0x1B,
                    0x42, 0x84.toByte(), 0xD4.toByte(),
                    0, 0, 0, 1, 0x68, 0xCB.toByte(), 0x8C.toByte(), 0xB2.toByte(), 0x2D,
                )
                assertArrayEquals(annexConfig, videos[0])
                assertArrayEquals(annexConfig + byteArrayOf(0, 0, 0, 1) + idr, videos[1])
            }
        } finally {
            manager.stop()
        }
    }

    private data class RawHttpResponse(
        val status: String,
        val headers: Map<String, String>,
        val body: String,
    )

    private fun readRawHttpResponse(input: InputStream): RawHttpResponse {
        val header = java.io.ByteArrayOutputStream()
        var marker = 0
        while (marker != 0x0D0A0D0A) {
            val b = input.read()
            assertTrue("EOF before HTTP response header", b >= 0)
            header.write(b)
            marker = (marker shl 8) or b
        }
        val lines = header.toString(Charsets.ISO_8859_1.name()).split("\r\n")
        val headers = LinkedHashMap<String, String>()
        for (line in lines.drop(1)) {
            val colon = line.indexOf(':')
            if (colon > 0) headers[line.substring(0, colon).trim().lowercase()] = line.substring(colon + 1).trim()
        }
        val length = headers["content-length"]?.toInt() ?: 0
        val body = ByteArray(length)
        var offset = 0
        while (offset < length) {
            val count = input.read(body, offset, length - offset)
            assertTrue("EOF before HTTP response body", count > 0)
            offset += count
        }
        return RawHttpResponse(lines.first(), headers, String(body, Charsets.UTF_8))
    }

    private fun aesEncrypt(plain: ByteArray, iv: ByteArray): ByteArray {
        val cipher = Cipher.getInstance("AES/CBC/NoPadding")
        cipher.init(
            Cipher.ENCRYPT_MODE,
            SecretKeySpec(LelinkCrypto.mirrorKey, "AES"),
            IvParameterSpec(iv),
        )
        return cipher.doFinal(plain)
    }
}
