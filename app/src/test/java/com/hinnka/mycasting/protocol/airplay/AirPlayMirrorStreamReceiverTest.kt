package com.hinnka.mycasting.protocol.airplay

import com.hinnka.mycasting.core.bus.CastSessionManager
import com.hinnka.mycasting.core.media.ByteBufferPool
import com.hinnka.mycasting.core.model.AudioCodec
import com.hinnka.mycasting.core.model.MediaSource
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.BufferedInputStream
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.net.InetAddress
import java.net.Socket
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

class AirPlayMirrorStreamReceiverTest {

    private class RecordingVideoSink : AirPlayVideoSink {
        data class RecordedFrame(val data: ByteArray, val ptsUs: Long, val isAvcc: Boolean)

        val configs = mutableListOf<Triple<ByteArray, Int, Int>>()
        val frames = mutableListOf<RecordedFrame>()
        var frameLatch: CountDownLatch? = null

        override fun onVideoConfig(spsPpsAnnexB: ByteArray, width: Int, height: Int) {
            configs.add(Triple(spsPpsAnnexB.copyOf(), width, height))
        }

        override fun onVideoFrame(data: ByteArray, offset: Int, length: Int, ptsUs: Long, isAvcc: Boolean) {
            frames.add(RecordedFrame(data.copyOfRange(offset, offset + length), ptsUs, isAvcc))
            frameLatch?.countDown()
        }
    }

    private class RecordingAudioSink : AirPlayAudioSink {
        var configuredCodec: AudioCodec? = null
        var configureCallCount: Int = 0
        val pcmChunks = mutableListOf<ByteArray>()
        val compressedChunks = mutableListOf<ByteArray>()

        override fun onConfigure(codec: AudioCodec, sampleRate: Int, channels: Int, audioSpecificConfig: ByteArray?) {
            configuredCodec = codec
            configureCallCount++
        }

        override fun onPcmAudio(data: ByteArray, offset: Int, length: Int) {
            pcmChunks.add(data.copyOfRange(offset, offset + length))
        }

        override fun onCompressedAudio(data: ByteArray, offset: Int, length: Int, ptsUs: Long) {
            compressedChunks.add(data.copyOfRange(offset, offset + length))
        }
    }

    @Test
    fun parses128ByteHeaderAvccConfigAndUnencryptedVideoFrames() {
        val sps = byteArrayOf(0x67, 0x64, 0x00, 0x28, 0xAC.toByte())
        val pps = byteArrayOf(0x68, 0xEE.toByte(), 0x3C, 0x80.toByte())
        val avccRecord = buildSampleAvccRecord(sps, pps)

        // 4-byte length-prefixed AVCC IDR frame
        val idrNalu = byteArrayOf(0x65, 0x88.toByte(), 0x84.toByte(), 0x21, 0x43, 0x65)
        val avccFrame = ByteArray(4 + idrNalu.size).apply {
            this[3] = idrNalu.size.toByte()
            System.arraycopy(idrNalu, 0, this, 4, idrNalu.size)
        }

        val streamBytes = ByteArrayOutputStream().apply {
            // Packet 1: AVCC SPS/PPS config (payloadType = 1)
            write(
                AirPlayMirrorStreamReceiver.buildHeader(
                    payloadSize = avccRecord.size,
                    payloadType = AirPlayMirrorStreamReceiver.PAYLOAD_TYPE_CODEC_CONFIG,
                    width = 1920,
                    height = 1080,
                ),
            )
            write(avccRecord)

            // Packet 2: Heartbeat (payloadType = 2, size = 0)
            write(
                AirPlayMirrorStreamReceiver.buildHeader(
                    payloadSize = 0,
                    payloadType = AirPlayMirrorStreamReceiver.PAYLOAD_TYPE_HEARTBEAT,
                ),
            )

            // Packet 3: Video frame (payloadType = 0)
            write(
                AirPlayMirrorStreamReceiver.buildHeader(
                    payloadSize = avccFrame.size,
                    payloadType = AirPlayMirrorStreamReceiver.PAYLOAD_TYPE_VIDEO_FRAME,
                    rawTimestamp = 33_333L,
                ),
            )
            write(avccFrame)
        }.toByteArray()

        val sink = RecordingVideoSink()
        val receiver = AirPlayMirrorStreamReceiver(videoSink = sink, bufferPool = ByteBufferPool())
        receiver.processStream(ByteArrayInputStream(streamBytes))

        assertEquals(1, sink.configs.size)
        val expectedAnnexB = byteArrayOf(0, 0, 0, 1) + sps + byteArrayOf(0, 0, 0, 1) + pps
        assertArrayEquals(expectedAnnexB, sink.configs[0].first)
        assertEquals(1920, sink.configs[0].second)
        assertEquals(1080, sink.configs[0].third)

        assertEquals(1, sink.frames.size)
        assertTrue(sink.frames[0].isAvcc)
        assertEquals(33_333L, sink.frames[0].ptsUs)
        assertArrayEquals(avccFrame, sink.frames[0].data)
    }

    @Test
    fun iosIdrFrameHeaderUsesByte4Type0AndByte5Flag0x10() {
        // Real iOS/macOS mirror headers carry 00 10 in bytes 4..5 for an encrypted IDR frame.
        val header = AirPlayMirrorStreamReceiver.buildHeader(
            payloadSize = 9,
            payloadType = AirPlayMirrorStreamReceiver.PAYLOAD_TYPE_VIDEO_FRAME,
            rawTimestamp = 10_000L,
            width = 1920,
            height = 1080,
            payloadFlags = 0x10,
        )
        assertEquals(0x00, header[4].toInt() and 0xFF)
        assertEquals(0x10, header[5].toInt() and 0xFF)

        val parsed = AirPlayMirrorStreamReceiver.parseHeader(header)
        assertEquals(AirPlayMirrorStreamReceiver.PAYLOAD_TYPE_VIDEO_FRAME, parsed.payloadType)
        assertEquals(0x10, parsed.payloadFlags)
        assertEquals(1920, parsed.width)
        assertEquals(1080, parsed.height)
    }

    @Test
    fun decryptsIdrFrameCarryingIosFlagByte0x10() {
        val aesKey = ByteArray(16) { (it + 3).toByte() }
        val aesIv = ByteArray(16) { (it + 9).toByte() }
        val plainFrame = byteArrayOf(0, 0, 0, 5, 0x65, 0x21, 0x32, 0x43, 0x54)
        val encryptedFrame = AirPlayCrypto.createAesCtrCipher(aesKey, aesIv).update(plainFrame)

        val streamBytes = ByteArrayOutputStream().apply {
            write(
                AirPlayMirrorStreamReceiver.buildHeader(
                    payloadSize = encryptedFrame.size,
                    payloadType = AirPlayMirrorStreamReceiver.PAYLOAD_TYPE_VIDEO_FRAME,
                    rawTimestamp = 66_666L,
                    payloadFlags = 0x10,
                ),
            )
            write(encryptedFrame)
        }.toByteArray()

        val sink = RecordingVideoSink()
        val receiver = AirPlayMirrorStreamReceiver(videoSink = sink, aesKey16 = aesKey, aesIv16 = aesIv)
        receiver.processStream(ByteArrayInputStream(streamBytes))

        assertEquals(1, sink.frames.size)
        assertArrayEquals(plainFrame, sink.frames[0].data)
        assertEquals(66_666L, sink.frames[0].ptsUs)
    }

    @Test
    fun decryptsAesCtrMirrorVideoFramesOverLiveLoopbackSocket() {
        val eaesKey = ByteArray(16) { (it + 1).toByte() }
        val streamConnId = 987654321L
        val (aesKey, aesIv) = AirPlayCrypto.deriveMirrorStreamKeyIv(eaesKey, streamConnId)

        val plainFrame1 = byteArrayOf(0, 0, 0, 4, 0x65, 0x11, 0x22, 0x33)
        val plainFrame2 = byteArrayOf(0, 0, 0, 4, 0x41, 0x44, 0x55, 0x66)

        val encryptor = AirPlayCrypto.createAesCtrCipher(aesKey, aesIv)
        val encFrame1 = encryptor.update(plainFrame1)
        val encFrame2 = encryptor.update(plainFrame2)

        val sink = RecordingVideoSink().apply { frameLatch = CountDownLatch(2) }
        val receiver = AirPlayMirrorStreamReceiver(
            videoSink = sink,
            aesKey16 = aesKey,
            aesIv16 = aesIv,
            preferredPort = 0,
            bindAddress = InetAddress.getLoopbackAddress(),
        )
        val port = receiver.start()
        try {
            Socket(InetAddress.getLoopbackAddress(), port).use { sock ->
                val out = sock.getOutputStream()
                out.write(AirPlayMirrorStreamReceiver.buildHeader(encFrame1.size, 0, rawTimestamp = 1000L))
                out.write(encFrame1)
                out.write(AirPlayMirrorStreamReceiver.buildHeader(encFrame2.size, 0, rawTimestamp = 2000L))
                out.write(encFrame2)
                out.flush()
            }
            assertTrue("Timed out waiting for decrypted frames", sink.frameLatch!!.await(3, TimeUnit.SECONDS))
            assertEquals(2, sink.frames.size)
            assertArrayEquals(plainFrame1, sink.frames[0].data)
            assertArrayEquals(plainFrame2, sink.frames[1].data)
        } finally {
            receiver.stop()
        }
    }

    @Test
    fun audioReceiverReordersRtpPacketsAndConvertsBigEndianL16Pcm() {
        val sink = RecordingAudioSink()
        val receiver = AirPlayAudioReceiver(
            audioSink = sink,
            codec = AudioCodec.PCM,
            sampleRate = 44100,
            channels = 2,
        )

        val pkt1 = AirPlayAudioReceiver.RtpAudioPacket(96, sequenceNumber = 10, timestamp = 0L, payload = byteArrayOf(0x12, 0x34))
        val pkt2 = AirPlayAudioReceiver.RtpAudioPacket(96, sequenceNumber = 11, timestamp = 480L, payload = byteArrayOf(0x56, 0x78))
        val pkt3 = AirPlayAudioReceiver.RtpAudioPacket(96, sequenceNumber = 12, timestamp = 960L, payload = byteArrayOf(0x9A.toByte(), 0xBC.toByte()))

        // Deliver packet 10, then out-of-order 12, then missing 11
        receiver.handleIncomingRtpPacket(pkt1)
        receiver.handleIncomingRtpPacket(pkt3)
        assertEquals(1, sink.pcmChunks.size)

        receiver.handleIncomingRtpPacket(pkt2)
        assertEquals(3, sink.pcmChunks.size)
        // Verify big-endian to little-endian byte swap in exact sequence order 10 -> 11 -> 12
        assertArrayEquals(byteArrayOf(0x34, 0x12), sink.pcmChunks[0])
        assertArrayEquals(byteArrayOf(0x78, 0x56), sink.pcmChunks[1])
        assertArrayEquals(byteArrayOf(0xBC.toByte(), 0x9A.toByte()), sink.pcmChunks[2])
    }

    @Test
    fun audioReceiverFlushesOverflowInWrapAware16BitSequenceOrder() {
        val sink = RecordingAudioSink()
        val receiver = AirPlayAudioReceiver(
            audioSink = sink,
            codec = AudioCodec.PCM,
            sampleRate = 44100,
            channels = 2,
        )

        // Start at 65532, drop 65533, then buffer 12 packets spanning 65534..65535 -> 0..9
        receiver.handleIncomingRtpPacket(
            AirPlayAudioReceiver.RtpAudioPacket(96, sequenceNumber = 65532, timestamp = 0L, payload = byteArrayOf(0x00, 0x00)),
        )
        assertEquals(1, sink.pcmChunks.size)

        val expectedOrder = (0 until 12).map { (65534 + it) and 0xFFFF }
        // Feed in shuffled order across the 65535 -> 0 boundary
        for (seq in expectedOrder.reversed()) {
            val tag = expectedOrder.indexOf(seq).toByte()
            receiver.handleIncomingRtpPacket(
                AirPlayAudioReceiver.RtpAudioPacket(96, sequenceNumber = seq, timestamp = 0L, payload = byteArrayOf(0x00, tag)),
            )
        }

        // All 12 buffered packets should have flushed in wrap-aware order (65534, 65535, 0, 1, ..., 9)
        assertEquals(13, sink.pcmChunks.size)
        for (i in expectedOrder.indices) {
            // BE [0x00, tag] -> LE [tag, 0x00]
            assertEquals("Misordered packet at index $i", i.toByte(), sink.pcmChunks[i + 1][0])
        }
    }

    @Test
    @Suppress("UNCHECKED_CAST")
    fun rtspMirrorServerHandlesFullSetupRecordFeedbackTeardownLifecycle() {
        val sessionManager = CastSessionManager()
        val identity = AirPlayCrypto.deriveDeterministicEd25519KeyPair("rtsp-test-tv")
        val info = AirPlayDeviceInfo(
            deviceName = "RTSP Test TV",
            macAddress = "02:AA:BB:CC:DD:FF",
            macCompact = "02AABBCCDDFF",
            deviceUuid = "12345678-1234-1234-1234-123456789abc",
            publicKey = identity.publicKey,
            publicKeyHex = identity.publicKeyHex,
            maxWidth = 1920,
            maxHeight = 1080,
            maxFps = 60,
        )
        val server = AirPlayRtspMirrorServer(
            sessionManager = sessionManager,
            deviceInfoProvider = { info },
            identityKeyPair = identity,
            videoSinkFactory = { RecordingVideoSink() },
            audioSinkFactory = { RecordingAudioSink() },
            preferredPort = 0,
            bindAddress = InetAddress.getLoopbackAddress(),
        )
        val rtspPort = server.start()
        try {
            Socket(InetAddress.getLoopbackAddress(), rtspPort).use { sock ->
                sock.soTimeout = 3000
                val out = sock.getOutputStream()
                val input = BufferedInputStream(sock.getInputStream())

                // 1. OPTIONS
                writeRtsp(out, "OPTIONS * RTSP/1.0", mapOf("CSeq" to "1"))
                val optResp = readRtsp(input)
                assertEquals(200, optResp.first)
                assertEquals("1", optResp.second["CSeq"])

                // 2. SETUP Phase 1 (session metadata)
                val phase1Body = PlistCodec.encodeBinary(
                    linkedMapOf("name" to "Alice iPad", "timingPort" to 55000),
                )
                writeRtsp(
                    out,
                    "SETUP rtsp://127.0.0.1/100 RTSP/1.0",
                    mapOf("CSeq" to "2", "Content-Type" to "application/x-apple-binary-plist"),
                    phase1Body,
                )
                val phase1Resp = readRtsp(input)
                assertEquals(200, phase1Resp.first)
                val phase1Map = PlistCodec.decodeBinary(phase1Resp.third) as Map<String, Any?>
                val eventPort = (phase1Map["eventPort"] as Number).toInt()
                assertTrue(eventPort > 0)
                assertTrue((phase1Map["timingPort"] as Number).toInt() > 0)

                // Verify Phase 1 eventPort actively accepts connections and responds to keepalive requests
                Socket(InetAddress.getLoopbackAddress(), eventPort).use { evtSock ->
                    evtSock.soTimeout = 2000
                    writeRtsp(evtSock.getOutputStream(), "POST /feedback HTTP/1.1", mapOf("CSeq" to "99"))
                    val evtResp = readRtsp(BufferedInputStream(evtSock.getInputStream()))
                    assertEquals(200, evtResp.first)
                    assertEquals("99", evtResp.second["CSeq"])
                }

                // 3. SETUP Video stream (type = 110)
                val videoSetupBody = PlistCodec.encodeBinary(
                    linkedMapOf(
                        "streams" to listOf(
                            linkedMapOf("type" to 110, "streamConnectionID" to 424242L),
                        ),
                    ),
                )
                writeRtsp(
                    out,
                    "SETUP rtsp://127.0.0.1/100 RTSP/1.0",
                    mapOf("CSeq" to "3", "Content-Type" to "application/x-apple-binary-plist"),
                    videoSetupBody,
                )
                val videoResp = readRtsp(input)
                assertEquals(200, videoResp.first)
                val videoStreams = (PlistCodec.decodeBinary(videoResp.third) as Map<String, Any?>)["streams"]
                    as List<Map<String, Any?>>
                val videoDataPort = (videoStreams[0]["dataPort"] as Number).toInt()
                assertTrue("Expected valid TCP video dataPort", videoDataPort > 0)

                val activeSession = sessionManager.state.value.activeSession
                assertNotNull(activeSession)
                assertEquals("Alice iPad", activeSession!!.clientName)
                assertTrue(activeSession.mediaSource is MediaSource.RawStreamMedia)

                // 4. SETUP Audio stream (type = 96, AAC-ELD)
                val audioSetupBody = PlistCodec.encodeBinary(
                    linkedMapOf(
                        "streams" to listOf(
                            linkedMapOf("type" to 96, "ct" to 8, "sr" to 44100, "spf" to 480),
                        ),
                    ),
                )
                writeRtsp(
                    out,
                    "SETUP rtsp://127.0.0.1/100 RTSP/1.0",
                    mapOf("CSeq" to "4", "Content-Type" to "application/x-apple-binary-plist"),
                    audioSetupBody,
                )
                val audioResp = readRtsp(input)
                assertEquals(200, audioResp.first)
                val audioStreams = (PlistCodec.decodeBinary(audioResp.third) as Map<String, Any?>)["streams"]
                    as List<Map<String, Any?>>
                assertTrue((audioStreams[0]["dataPort"] as Number).toInt() > 0)
                assertTrue((audioStreams[0]["controlPort"] as Number).toInt() > 0)

                // 5. RECORD + POST /feedback + TEARDOWN
                writeRtsp(out, "RECORD rtsp://127.0.0.1/100 RTSP/1.0", mapOf("CSeq" to "5"))
                assertEquals(200, readRtsp(input).first)

                writeRtsp(out, "POST /feedback RTSP/1.0", mapOf("CSeq" to "6"))
                assertEquals(200, readRtsp(input).first)

                writeRtsp(out, "TEARDOWN rtsp://127.0.0.1/100 RTSP/1.0", mapOf("CSeq" to "7"))
                assertEquals(200, readRtsp(input).first)
                assertNull(sessionManager.state.value.activeSession)
            }
        } finally {
            server.stop()
        }
    }

    @Test
    fun unencryptedRaopAudioHandshakeWorksOnBothPort5000AndDelegatedPort7000() {
        val sessionManager = CastSessionManager()
        val identity = AirPlayCrypto.deriveDeterministicEd25519KeyPair("raop-audio-tv")
        val info = AirPlayDeviceInfo(
            deviceName = "Audio TV",
            macAddress = "02:AA:BB:CC:DD:11",
            macCompact = "02AABBCCDD11",
            deviceUuid = "12345678-1234-1234-1234-123456789def",
            publicKey = identity.publicKey,
            publicKeyHex = identity.publicKeyHex,
            maxWidth = 1920,
            maxHeight = 1080,
            maxFps = 60,
        )
        val audioSink = RecordingAudioSink()
        val rtspServer = AirPlayRtspMirrorServer(
            sessionManager = sessionManager,
            deviceInfoProvider = { info },
            identityKeyPair = identity,
            videoSinkFactory = { RecordingVideoSink() },
            audioSinkFactory = { audioSink },
            preferredPort = 0,
            bindAddress = InetAddress.getLoopbackAddress(),
        )
        val httpServer = AirPlayHttpServer(
            sessionManager = sessionManager,
            deviceInfoProvider = { info },
            identityKeyPair = identity,
            preferredPort = 0,
            bindAddress = InetAddress.getLoopbackAddress(),
            rtspHandlerFactory = { sock, pairing, fp -> rtspServer.createSessionHandler(sock, pairing, fp) },
        )

        val raopPort = rtspServer.start()
        val airplayPort = httpServer.start()
        try {
            // Verify classic unencrypted RAOP PCM handshake works over BOTH port 5000 and port 7000
            for (targetPort in listOf(raopPort, airplayPort)) {
                Socket(InetAddress.getLoopbackAddress(), targetPort).use { sock ->
                    sock.soTimeout = 3000
                    val out = sock.getOutputStream()
                    val input = BufferedInputStream(sock.getInputStream())

                    // 1. OPTIONS
                    writeRtsp(out, "OPTIONS * RTSP/1.0", mapOf("CSeq" to "1", "X-Apple-Client-Name" to "iPhone 15 Pro"))
                    val opt = readRtsp(input)
                    assertEquals(200, opt.first)
                    assertEquals("1", opt.second["CSeq"])

                    // 2. ANNOUNCE (unencrypted L16 PCM, no rsaaeskey / no fp-setup)
                    val sdp = (
                        "v=0\r\n" +
                            "o=iTunes 12345 0 IN IP4 127.0.0.1\r\n" +
                            "s=iTunes\r\n" +
                            "c=IN IP4 127.0.0.1\r\n" +
                            "t=0 0\r\n" +
                            "m=audio 0 RTP/AVP 96\r\n" +
                            "a=rtpmap:96 L16/44100/2\r\n"
                        ).toByteArray(Charsets.UTF_8)
                    writeRtsp(
                        out,
                        "ANNOUNCE rtsp://127.0.0.1/12345 RTSP/1.0",
                        mapOf("CSeq" to "2", "Content-Type" to "application/sdp"),
                        sdp,
                    )
                    val ann = readRtsp(input)
                    assertEquals(200, ann.first)
                    assertEquals("2", ann.second["CSeq"])

                    // 3. SETUP with Transport header
                    writeRtsp(
                        out,
                        "SETUP rtsp://127.0.0.1/12345 RTSP/1.0",
                        mapOf(
                            "CSeq" to "3",
                            "Transport" to "RTP/AVP/UDP;unicast;interleaved=0-1;mode=record;control_port=6001;timing_port=6002",
                        ),
                    )
                    val setup = readRtsp(input)
                    assertEquals(200, setup.first)
                    assertEquals("3", setup.second["CSeq"])
                    val replyTransport = setup.second["Transport"].orEmpty()
                    assertTrue("Expected server_port in Transport: $replyTransport", replyTransport.contains("server_port="))
                    assertTrue("Expected control_port in Transport: $replyTransport", replyTransport.contains("control_port="))
                    assertTrue("Expected timing_port in Transport: $replyTransport", replyTransport.contains("timing_port="))
                    assertEquals(AudioCodec.PCM, audioSink.configuredCodec)
                    assertEquals("iPhone 15 Pro", sessionManager.state.value.activeSession?.clientName)

                    // 4. RECORD -> SET_PARAMETER -> GET_PARAMETER -> PAUSE -> TEARDOWN
                    writeRtsp(out, "RECORD rtsp://127.0.0.1/12345 RTSP/1.0", mapOf("CSeq" to "4"))
                    assertEquals(200, readRtsp(input).first)

                    writeRtsp(
                        out,
                        "SET_PARAMETER rtsp://127.0.0.1/12345 RTSP/1.0",
                        mapOf("CSeq" to "5", "Content-Type" to "text/parameters"),
                        "volume: -12.000000\r\n".toByteArray(Charsets.UTF_8),
                    )
                    assertEquals(200, readRtsp(input).first)

                    writeRtsp(out, "GET_PARAMETER rtsp://127.0.0.1/12345 RTSP/1.0", mapOf("CSeq" to "6"))
                    val getParam = readRtsp(input)
                    assertEquals(200, getParam.first)
                    assertTrue(String(getParam.third, Charsets.UTF_8).contains("-12.000000"))

                    writeRtsp(out, "PAUSE rtsp://127.0.0.1/12345 RTSP/1.0", mapOf("CSeq" to "7"))
                    assertEquals(200, readRtsp(input).first)

                    writeRtsp(out, "TEARDOWN rtsp://127.0.0.1/12345 RTSP/1.0", mapOf("CSeq" to "8"))
                    assertEquals(200, readRtsp(input).first)
                    assertNull(sessionManager.state.value.activeSession)
                }
            }
        } finally {
            httpServer.stop()
            rtspServer.stop()
        }
    }

    @Test
    @Suppress("UNCHECKED_CAST")
    fun audioSetupBeforeVideoSetupDoesNotRestartSessionOrClobberAudioConfig() {
        val sessionManager = CastSessionManager()
        var sessionStartCount = 0
        sessionManager.addLifecycleListener { prev, curr ->
            if (curr != null && (prev?.sessionId != curr.sessionId || prev.mediaSource != curr.mediaSource)) {
                sessionStartCount++
            }
        }
        val identity = AirPlayCrypto.deriveDeterministicEd25519KeyPair("setup-order-tv")
        val info = AirPlayDeviceInfo(
            deviceName = "Order Test TV",
            macAddress = "02:AA:BB:CC:DD:44",
            macCompact = "02AABBCCDD44",
            deviceUuid = "12345678-1234-1234-1234-123456789044",
            publicKey = identity.publicKey,
            publicKeyHex = identity.publicKeyHex,
            maxWidth = 1920,
            maxHeight = 1080,
            maxFps = 60,
        )
        val audioSink = RecordingAudioSink()
        val server = AirPlayRtspMirrorServer(
            sessionManager = sessionManager,
            deviceInfoProvider = { info },
            identityKeyPair = identity,
            videoSinkFactory = { RecordingVideoSink() },
            audioSinkFactory = { audioSink },
            preferredPort = 0,
            bindAddress = InetAddress.getLoopbackAddress(),
        )
        val port = server.start()
        try {
            Socket(InetAddress.getLoopbackAddress(), port).use { sock ->
                sock.soTimeout = 3000
                val out = sock.getOutputStream()
                val input = BufferedInputStream(sock.getInputStream())

                // 1. SETUP Audio FIRST (type = 96, AAC-LC ct = 4)
                val audioBody = PlistCodec.encodeBinary(
                    linkedMapOf("streams" to listOf(linkedMapOf("type" to 96, "ct" to 4, "sr" to 44100, "spf" to 1024))),
                )
                writeRtsp(
                    out,
                    "SETUP rtsp://127.0.0.1/200 RTSP/1.0",
                    mapOf("CSeq" to "1", "Content-Type" to "application/x-apple-binary-plist"),
                    audioBody,
                )
                assertEquals(200, readRtsp(input).first)
                val sidAfterAudio = sessionManager.state.value.activeSession?.sessionId
                assertNotNull(sidAfterAudio)
                assertEquals(AudioCodec.AAC_LC, audioSink.configuredCodec)
                assertEquals(1, audioSink.configureCallCount)
                assertEquals(1, sessionStartCount)

                // 2. SETUP Video SECOND (type = 110) must NOT change MediaSource or trigger audio reset
                val videoBody = PlistCodec.encodeBinary(
                    linkedMapOf("streams" to listOf(linkedMapOf("type" to 110, "streamConnectionID" to 777L))),
                )
                writeRtsp(
                    out,
                    "SETUP rtsp://127.0.0.1/200 RTSP/1.0",
                    mapOf("CSeq" to "2", "Content-Type" to "application/x-apple-binary-plist"),
                    videoBody,
                )
                assertEquals(200, readRtsp(input).first)
                assertEquals(sidAfterAudio, sessionManager.state.value.activeSession?.sessionId)
                assertEquals("Video SETUP must not restart the session and clobber audio", 1, sessionStartCount)
                assertEquals(1, audioSink.configureCallCount)

                // 3. Binary plist POST /feedback returns binary plist 200 OK
                val fbBody = PlistCodec.encodeBinary(emptyMap<String, Any?>())
                writeRtsp(
                    out,
                    "POST /feedback RTSP/1.0",
                    mapOf("CSeq" to "3", "Content-Type" to "application/x-apple-binary-plist"),
                    fbBody,
                )
                val fbResp = readRtsp(input)
                assertEquals(200, fbResp.first)
                assertTrue(PlistCodec.isBinaryPlist(fbResp.third))
            }
        } finally {
            server.stop()
        }
    }

    @Test
    fun parseHeaderFallsBackToDisplayDimensionsAtOffset40And44() {
        val header = AirPlayMirrorStreamReceiver.buildHeader(
            payloadSize = 16,
            payloadType = AirPlayMirrorStreamReceiver.PAYLOAD_TYPE_CODEC_CONFIG,
            width = 0,
            height = 0,
        )
        val bb = java.nio.ByteBuffer.wrap(header).order(java.nio.ByteOrder.LITTLE_ENDIAN)
        bb.putFloat(40, 888f)
        bb.putFloat(44, 1920f)

        val parsed = AirPlayMirrorStreamReceiver.parseHeader(header)
        assertEquals(888, parsed.width)
        assertEquals(1920, parsed.height)
    }

    private fun buildSampleAvccRecord(sps: ByteArray, pps: ByteArray): ByteArray {
        val out = ByteArrayOutputStream()
        out.write(1) // configurationVersion
        out.write(sps[1].toInt())
        out.write(sps[2].toInt())
        out.write(sps[3].toInt())
        out.write(0xFF) // lengthSizeMinusOne = 3 (4 bytes)
        out.write(0xE1) // numSps = 1
        out.write((sps.size ushr 8) and 0xFF)
        out.write(sps.size and 0xFF)
        out.write(sps)
        out.write(1) // numPps = 1
        out.write((pps.size ushr 8) and 0xFF)
        out.write(pps.size and 0xFF)
        out.write(pps)
        return out.toByteArray()
    }

    private fun writeRtsp(
        out: java.io.OutputStream,
        requestLine: String,
        headers: Map<String, String>,
        body: ByteArray = ByteArray(0),
    ) {
        val sb = StringBuilder()
        sb.append(requestLine).append("\r\n")
        for ((k, v) in headers) sb.append("$k: $v\r\n")
        sb.append("Content-Length: ${body.size}\r\n\r\n")
        out.write(sb.toString().toByteArray(Charsets.ISO_8859_1))
        if (body.isNotEmpty()) out.write(body)
        out.flush()
    }

    private fun readRtsp(input: InputStream): Triple<Int, Map<String, String>, ByteArray> {
        val statusLine = readLine(input)
        val status = statusLine.split(' ')[1].toInt()
        val headers = LinkedHashMap<String, String>()
        while (true) {
            val line = readLine(input)
            if (line.isEmpty()) break
            val idx = line.indexOf(':')
            if (idx > 0) headers[line.substring(0, idx).trim()] = line.substring(idx + 1).trim()
        }
        val len = headers.entries.firstOrNull { it.key.equals("Content-Length", ignoreCase = true) }
            ?.value?.toIntOrNull() ?: 0
        val body = ByteArray(len)
        var read = 0
        while (read < len) {
            val n = input.read(body, read, len - read)
            if (n < 0) break
            read += n
        }
        return Triple(status, headers, body)
    }

    private fun readLine(input: InputStream): String {
        val out = ByteArrayOutputStream()
        while (true) {
            val b = input.read()
            if (b == -1 || b == '\n'.code) break
            out.write(b)
        }
        return String(out.toByteArray(), Charsets.ISO_8859_1).trimEnd('\r')
    }
}
