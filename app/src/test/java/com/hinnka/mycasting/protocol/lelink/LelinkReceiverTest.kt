package com.hinnka.mycasting.protocol.lelink

import com.hinnka.mycasting.core.bus.CastSessionManager
import com.hinnka.mycasting.core.model.AppSettings
import com.hinnka.mycasting.core.model.AudioCodec
import com.hinnka.mycasting.core.model.CastProtocol
import com.hinnka.mycasting.core.model.MediaSource
import com.hinnka.mycasting.core.model.PlaybackCommand
import com.hinnka.mycasting.core.model.PlaybackState
import com.hinnka.mycasting.core.model.PlaybackStatus
import com.hinnka.mycasting.core.model.ProtocolState
import com.hinnka.mycasting.core.model.ResolutionPreset
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.EOFException
import java.io.InputStream
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import javax.crypto.Cipher
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec

class LelinkReceiverTest {

    private data class RawResponse(
        val statusLine: String,
        val headers: Map<String, String>,
        val body: ByteArray,
    ) {
        val bodyText: String get() = String(body, Charsets.UTF_8)
    }

    private class RecordingSinks {
        val videos = Collections.synchronizedList(mutableListOf<ByteArray>())
        val audios = Collections.synchronizedList(mutableListOf<ByteArray>())
        @Volatile
        var audioLatch: CountDownLatch? = null

        val videoSink = LelinkMirrorVideoSink { data, offset, length, _, _ ->
            videos += data.copyOfRange(offset, offset + length)
        }
        val audioSink = LelinkMirrorAudioSink { data, offset, length, _ ->
            audios += data.copyOfRange(offset, offset + length)
            audioLatch?.countDown()
        }
    }

    private fun createReceiver(
        sessionManager: CastSessionManager,
        sinks: RecordingSinks,
    ): LelinkReceiver {
        return LelinkReceiver(
            sessionManager = sessionManager,
            localIpv4Provider = { InetAddress.getLoopbackAddress() as Inet4Address },
            deviceMacProvider = { "02:AA:BB:CC:DD:EE" },
            deviceUuidProvider = { "lelink-test-uuid" },
            videoSink = sinks.videoSink,
            audioSink = sinks.audioSink,
            multicastLockAcquirer = null,
            preferredControlPort = 0,
            discoveryUdpPort = 0,
            bindAddress = InetAddress.getLoopbackAddress(),
            enableDiscovery = false,
            enableMdns = false,
            enableUdpAnnouncements = false,
        )
    }

    @Test
    fun `HTTP video push controls, playback info, reverse plists and stop work end to end`() = runBlocking {
        val sessionManager = CastSessionManager()
        val sinks = RecordingSinks()
        val receiver = createReceiver(sessionManager, sinks)
        val commands = Collections.synchronizedList(mutableListOf<PlaybackCommand>())
        sessionManager.setLocalCommandHandler { _, command ->
            commands += command
            true
        }
        receiver.start(
            AppSettings(
                deviceName = "Test TV",
                maxResolution = ResolutionPreset.HD_720P,
                maxFps = 30,
            ),
        )
        try {
            assertTrue(receiver.isRunning)
            assertTrue(receiver.localControlPort > 0)
            assertTrue(receiver.localMirrorPort > 0)
            assertEquals(
                ProtocolState.READY,
                sessionManager.state.value.protocolStatuses[CastProtocol.LELINK]?.state,
            )
            val port = receiver.localControlPort

            val serverInfo = request(port, "GET", "/server-info")
            assertTrue(serverInfo.statusLine.startsWith("HTTP/1.1 200"))
            assertTrue(serverInfo.bodyText.contains("<key>model</key>"))
            assertTrue(serverInfo.bodyText.contains("PrismCast"))
            assertTrue(serverInfo.bodyText.contains("<key>vv</key>"))
            assertEquals("0", request(port, "GET", "/scrub").bodyText.substringAfter("duration:").substringBefore(".").trim())

            val pushBody = (
                "{\"playUrl\":\"https://cdn.example.com/show.m3u8?token=abc\"," +
                    "\"urlId\":\"video-42\",\"mStartPosition\":12.5," +
                    "\"header\":{\"Referer\":\"https://example.com/\",\"User-Agent\":\"LeboTest\",\"X-Token\":\"a,b\"}}"
                ).toByteArray()
            val push = request(
                port,
                "POST",
                "/send_videoInfo",
                mapOf("Content-Type" to "application/json"),
                pushBody,
            )
            assertTrue(push.statusLine.startsWith("HTTP/1.1 200"))

            val session = sessionManager.state.value.activeSession
            assertNotNull(session)
            assertEquals(CastProtocol.LELINK, session!!.protocol)
            val source = session.mediaSource as MediaSource.UrlMedia
            assertEquals("https://cdn.example.com/show.m3u8?token=abc", source.url)
            assertEquals(12_500L, source.startPositionMs)
            assertEquals("https://example.com/", source.headers["Referer"])
            assertEquals("LeboTest", source.headers["User-Agent"])
            assertEquals(
                ProtocolState.CONNECTED,
                sessionManager.state.value.protocolStatuses[CastProtocol.LELINK]?.state,
            )
            commands.clear()

            Socket(InetAddress.getLoopbackAddress(), port).use { reverseSocket ->
                reverseSocket.soTimeout = 3_000
                val input = BufferedInputStream(reverseSocket.getInputStream())
                val output = reverseSocket.getOutputStream()
                output.write(
                    ("POST /reverse HTTP/1.1\r\n" +
                        "Host: 127.0.0.1\r\n" +
                        "Upgrade: PTTH/1.0\r\n" +
                        "Connection: Upgrade\r\n\r\n").toByteArray(),
                )
                output.flush()
                val handshake = readHttpHead(input)
                assertTrue(handshake.startsWith("HTTP/1.1 101"))
                assertTrue(handshake.contains("Upgrade: PTTH/1.0", ignoreCase = true))
                val plists = PlistStream(input)
                val initial = plists.nextMatching { it.contains("<string>loading</string>") }
                assertTrue(initial.contains("video-42"))

                sessionManager.updatePlaybackState(session.sessionId) {
                    it.copy(
                        status = PlaybackStatus.PLAYING,
                        positionMs = 5_000,
                        durationMs = 60_000,
                    )
                }
                val playing = plists.nextMatching { it.contains("<string>playing</string>") }
                assertTrue(playing.contains("video-42"))

                assertTrue(request(port, "POST", "/rate?value=0").statusLine.startsWith("HTTP/1.1 200"))
                assertTrue(request(port, "POST", "/rate?value=1").statusLine.startsWith("HTTP/1.1 200"))
                val scrub = request(port, "GET", "/scrub?position=20&volume=40")
                assertTrue(scrub.statusLine.startsWith("HTTP/1.1 200"))
                assertTrue(scrub.headers["content-type"]?.startsWith("text/parameters") == true)
                assertEquals("duration: 60.000\r\nposition: 5.000\r\n", scrub.bodyText)
                assertTrue(request(port, "POST", "/add_volume").statusLine.startsWith("HTTP/1.1 200"))

                val recorded = commands.toList()
                assertTrue(recorded.any { it == PlaybackCommand.Pause })
                assertTrue(recorded.any { it == PlaybackCommand.Play })
                assertTrue(recorded.any { it is PlaybackCommand.SeekTo && it.positionMs == 20_000L })
                assertTrue(recorded.any { it is PlaybackCommand.SetVolume && kotlin.math.abs(it.volume - 0.45f) < 0.001f })

                val playbackInfo = request(port, "GET", "/playback-info")
                assertTrue(playbackInfo.bodyText.contains("<key>duration</key>"))
                assertTrue(playbackInfo.bodyText.contains("<integer>60</integer>"))
                assertTrue(playbackInfo.bodyText.contains("<integer>5</integer>"))
                assertTrue(playbackInfo.bodyText.contains("video-42"))
                assertTrue(playbackInfo.bodyText.contains("<string>playing</string>"))

                assertTrue(request(port, "POST", "/stop").statusLine.startsWith("HTTP/1.1 200"))
                val stopped = plists.nextMatching { it.contains("<string>stopped</string>") }
                assertTrue(stopped.contains("video-42"))
                val hide = plists.nextMatching { it.contains("phonevideohide") }
                assertTrue(hide.contains("phonevideohide"))
            }

            assertTrue(waitUntil { sessionManager.state.value.activeSession == null })
            assertTrue(
                waitUntil {
                    sessionManager.state.value.protocolStatuses[CastProtocol.LELINK]?.state == ProtocolState.READY
                },
            )
        } finally {
            receiver.stop()
        }
    }

    @Test
    fun `v1 mirror handshake decrypts H264, negotiates AAC-ELD UDP audio and tears down`() = runBlocking {
        val sessionManager = CastSessionManager()
        val sinks = RecordingSinks()
        val receiver = createReceiver(sessionManager, sinks)
        receiver.start(
            AppSettings(
                deviceName = "Mirror TV",
                maxResolution = ResolutionPreset.FHD_1080P,
                maxFps = 30,
            ),
        )
        try {
            val controlPort = receiver.localControlPort
            val dataPort = receiver.localMirrorPort
            Socket(InetAddress.getLoopbackAddress(), controlPort).use { control ->
                control.soTimeout = 3_000
                val controlInput = BufferedInputStream(control.getInputStream())
                val controlOutput = control.getOutputStream()
                controlOutput.write("GET /stream RTSP/1.0\r\nCSeq: 1\r\n\r\n".toByteArray())
                controlOutput.flush()
                val streamResponse = readRawResponse(controlInput)
                assertTrue(streamResponse.statusLine.startsWith("RTSP/1.0 200"))
                assertEquals("1", streamResponse.headers["cseq"])
                assertTrue(streamResponse.headers["session"]?.isNotEmpty() == true)
                assertTrue(streamResponse.bodyText.contains("<key>dataPort</key>"))
                assertTrue(streamResponse.bodyText.contains("<integer>$dataPort</integer>"))

                val active = sessionManager.state.value.activeSession
                assertNotNull(active)
                assertEquals(CastProtocol.LELINK, active!!.protocol)
                assertEquals("127.0.0.1", active.clientAddress)
                val rawSource = active.mediaSource as MediaSource.RawStreamMedia
                assertEquals(AudioCodec.AAC_ELD, rawSource.audioCodec)
                assertEquals(44_100, rawSource.audioSampleRate)
                assertEquals(2, rawSource.audioChannels)

                controlOutput.write(
                    ("SETUP /audio RTSP/1.0\r\n" +
                        "CSeq: 2\r\n" +
                        "Transport: RTP/AVP/UDP;unicast;client_port=50000;mode=record\r\n\r\n").toByteArray(),
                )
                controlOutput.flush()
                val setupResponse = readRawResponse(controlInput)
                assertTrue(setupResponse.statusLine.startsWith("RTSP/1.0 200"))
                val transport = setupResponse.headers["transport"].orEmpty()
                val audioPort = Regex("server_port=(\\d+)").find(transport)?.groupValues?.get(1)?.toInt()
                assertNotNull("SETUP response must carry a concrete UDP server_port", audioPort)
                assertTrue(transport.contains("control_port=$audioPort"))
                assertTrue(transport.contains("client_port=50000"))
                assertTrue(transport.startsWith("RTP/AVP/UDP;"))
                assertTrue(transport.contains("mode=record"))

                val audioPayload = byteArrayOf(0x21, 0x22, 0x23, 0x24, 0x25, 0x26)
                val audioLatch = CountDownLatch(1)
                sinks.audioLatch = audioLatch
                val rtp = byteArrayOf(
                    0x80.toByte(), 96, 0x00, 0x01,
                    0x00, 0x00, 0x02, 0x00,
                    0x55, 0x66, 0x77, 0x01,
                ) + audioPayload
                DatagramSocket(null).use { udp ->
                    udp.bind(InetSocketAddress(InetAddress.getLoopbackAddress(), 0))
                    udp.send(
                        DatagramPacket(
                            rtp,
                            rtp.size,
                            InetAddress.getLoopbackAddress(),
                            audioPort!!,
                        ),
                    )
                    assertTrue("Negotiated AAC-ELD RTP should reach the audio sink", audioLatch.await(2, TimeUnit.SECONDS))
                }
                assertTrue(sinks.audios.any { it.contentEquals(audioPayload) })

                Socket(InetAddress.getLoopbackAddress(), dataPort).use { data ->
                    data.soTimeout = 3_000
                    data.tcpNoDelay = true
                    val dataInput = BufferedInputStream(data.getInputStream())
                    val dataOutput = data.getOutputStream()
                    dataOutput.write(
                        ("POST /stream HTTP/1.1\r\n" +
                            "Host: 127.0.0.1\r\n" +
                            "Stream-Time: 12345\r\n" +
                            "Content-Length: 0\r\n\r\n").toByteArray(),
                    )
                    dataOutput.flush()
                    val info = readRawResponse(dataInput)
                    assertTrue(info.statusLine.startsWith("HTTP/1.1 200"))
                    assertEquals("text/x-apple-plist+xml", info.headers["content-type"])
                    assertTrue(info.bodyText.contains("<key>dataPort</key>"))

                    val config = byteArrayOf(
                        1, 0x64, 0x00, 0x28, 0xFF.toByte(), 0xE1.toByte(),
                        0, 4, 0x67, 0x64, 0x00, 0x1F,
                        1, 0, 2, 0x68, 0xEE.toByte(),
                    )
                    dataOutput.write(
                        LelinkMirrorCodecTest.buildHeader(
                            frameLength = config.size,
                            typeAt4 = 0,
                            marker = LelinkMirrorCodec.MARKER_CONFIG_AVCC,
                            width = 1080,
                            height = 1920,
                            keyFrame = false,
                        ),
                    )
                    dataOutput.write(config)
                    val iv = LelinkCrypto.deriveMirrorIv("12345")
                    val plain = ByteArray(16) { (0x50 + it).toByte() }
                    val tail = ByteArray(31) { (0x80 + it).toByte() }
                    val keyNal = byteArrayOf(0x65) + aesEncrypt(plain, iv) + tail
                    dataOutput.write(
                        LelinkMirrorCodecTest.buildHeader(
                            frameLength = keyNal.size,
                            typeAt4 = 0,
                            marker = LelinkMirrorCodec.MARKER_NORMAL,
                            width = 1080,
                            height = 1920,
                            keyFrame = true,
                        ),
                    )
                    dataOutput.write(keyNal)
                    dataOutput.flush()
                    assertTrue(waitUntil { sinks.videos.size >= 2 })
                    val annexConfig = byteArrayOf(
                        0, 0, 0, 1, 0x67, 0x64, 0x00, 0x1F,
                        0, 0, 0, 1, 0x68, 0xEE.toByte(),
                    )
                    assertArrayEquals(annexConfig, sinks.videos[0])
                    assertArrayEquals(
                        annexConfig + byteArrayOf(0, 0, 0, 1, 0x65) + plain + tail,
                        sinks.videos[1],
                    )
                    val resized = sessionManager.state.value.activeSession?.mediaSource as MediaSource.RawStreamMedia
                    assertEquals(1080, resized.width)
                    assertEquals(1920, resized.height)
                    assertEquals(active.sessionId, sessionManager.state.value.activeSession?.sessionId)

                    controlOutput.write("TEARDOWN /stream RTSP/1.0\r\nCSeq: 3\r\n\r\n".toByteArray())
                    controlOutput.flush()
                    val teardown = readRawResponse(controlInput)
                    assertTrue(teardown.statusLine.startsWith("RTSP/1.0 200"))
                    assertTrue(waitUntil { sessionManager.state.value.activeSession == null })
                }
            }
            assertTrue(waitUntil { sessionManager.state.value.activeSession == null })
            assertTrue(
                waitUntil {
                    sessionManager.state.value.protocolStatuses[CastProtocol.LELINK]?.state == ProtocolState.READY
                },
            )
        } finally {
            receiver.stop()
        }
    }

    private fun request(
        port: Int,
        method: String,
        target: String,
        headers: Map<String, String> = emptyMap(),
        body: ByteArray = ByteArray(0),
    ): RawResponse {
        Socket(InetAddress.getLoopbackAddress(), port).use { socket ->
            socket.soTimeout = 3_000
            val head = StringBuilder()
            head.append(method).append(' ').append(target).append(" HTTP/1.1\r\n")
            head.append("Host: 127.0.0.1:").append(port).append("\r\n")
            head.append("Connection: close\r\n")
            for ((name, value) in headers) head.append(name).append(": ").append(value).append("\r\n")
            if (body.isNotEmpty()) head.append("Content-Length: ").append(body.size).append("\r\n")
            head.append("\r\n")
            val output = socket.getOutputStream()
            output.write(head.toString().toByteArray(Charsets.ISO_8859_1))
            if (body.isNotEmpty()) output.write(body)
            output.flush()
            return readRawResponse(BufferedInputStream(socket.getInputStream()))
        }
    }

    private fun readHttpHead(input: InputStream): String {
        val out = ByteArrayOutputStream()
        var marker = 0
        while (marker != 0x0D0A0D0A) {
            val value = input.read()
            if (value < 0) throw EOFException("EOF before header end")
            out.write(value)
            marker = (marker shl 8) or value
        }
        return out.toString(Charsets.ISO_8859_1.name())
    }

    private fun readRawResponse(input: InputStream): RawResponse {
        val head = readHttpHead(input)
        val lines = head.split("\r\n")
        val headers = LinkedHashMap<String, String>()
        for (line in lines.drop(1)) {
            val colon = line.indexOf(':')
            if (colon > 0) headers[line.substring(0, colon).trim().lowercase()] = line.substring(colon + 1).trim()
        }
        val length = headers["content-length"]?.toIntOrNull() ?: 0
        val body = ByteArray(length)
        var offset = 0
        while (offset < length) {
            val read = input.read(body, offset, length - offset)
            if (read < 0) throw EOFException("EOF before body end")
            offset += read
        }
        return RawResponse(lines.first(), headers, body)
    }

    private class PlistStream(private val input: InputStream) {
        private val pending = StringBuilder()

        fun nextMatching(predicate: (String) -> Boolean): String {
            repeat(32) {
                val next = nextDocument()
                if (predicate(next)) return next
            }
            throw AssertionError("Expected XML plist event was not received")
        }

        private fun nextDocument(): String {
            while (true) {
                val end = pending.indexOf("</plist>")
                if (end >= 0) {
                    val document = pending.substring(0, end + "</plist>".length)
                    pending.delete(0, end + "</plist>".length)
                    return document
                }
                val next = input.read()
                if (next < 0) throw EOFException("Reverse channel closed before next plist")
                pending.append(next.toChar())
            }
        }
    }

    private fun waitUntil(timeoutMs: Long = 3_000, condition: () -> Boolean): Boolean {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            if (condition()) return true
            Thread.sleep(10)
        }
        return condition()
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
