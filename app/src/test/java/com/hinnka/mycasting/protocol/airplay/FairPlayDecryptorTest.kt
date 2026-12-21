package com.hinnka.mycasting.protocol.airplay

import com.hinnka.mycasting.core.bus.CastSessionManager
import com.hinnka.mycasting.core.media.ByteBufferPool
import com.hinnka.mycasting.core.model.AudioCodec
import com.hinnka.mycasting.core.model.CastProtocol
import com.hinnka.mycasting.core.model.PlaybackStatus
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.net.InetAddress
import java.net.Socket
import java.security.SecureRandom
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * Verifies the FairPlayDecryptor state machine (selector-2 v2 + legacy SAP v3) against the
 * same C reference vectors used by [PlayFairCryptoTest] / [FairPlayV2CryptoTest], and drives
 * an encrypted AirPlay mirror stream through the RTSP server using the decrypted ekey.
 */
class FairPlayDecryptorTest {

    private fun hex(s: String): ByteArray {
        val out = ByteArray(s.length / 2)
        for (i in out.indices) {
            out[i] = ((Character.digit(s[i * 2], 16) shl 4) or Character.digit(s[i * 2 + 1], 16)).toByte()
        }
        return out
    }

    private fun ByteArray.toHex(): String = joinToString("") { "%02x".format(it) }

    /** SecureRandom stub that feeds a fixed byte stream (used to reproduce a C vector). */
    private class FixedSecureRandom(private val source: ByteArray) : SecureRandom() {
        override fun nextBytes(bytes: ByteArray) {
            require(bytes.size <= source.size)
            System.arraycopy(source, 0, bytes, 0, bytes.size)
        }
    }

    private val v3MessageHex = "46504c590301030000000098008f1a9c737a81888f969da4abb2b9c0c7ced5dce3eaf1f8ff060d141b222930373e454c535a61686f767d848b9299a0a7aeb5bcc3cad1d8dfe6edf4fb020910171e252c333a41484f565d646b727980878e959ca3aab1b8bfc6cdd4dbe2e9f0f7fe050c131a21282f363d444b525960676e757c838a91989fa6adb4bbc2c9d0d7dee5ecf3fa01080f161d242b323940474e555c636a7178"
    private val v3EkeyHex = "05101b26313c47525d68737e89949faab5c0cbd6e1ecf7020d18232e39444f5a65707b86919ca7b2bdc8d3dee9f4ff0a15202b36414c57626d78838e99a4afbac5d0dbe6f1fc0712"
    private val v3RawKeyHex = "9ec928cad0fddb8afbacb875f4169e0e"

    private val v2ReceiverSapHex = "00011b222930373e454c535a61686f767d848b9299a0a7aeb5bcc3cad1d8dfe6edf4fb020910171e252c333a41484f565d646b727980878e959ca3aab1b8bfc6cdd4dbe2e9f0f7fe050c131a21282f363d444b525960676e757c838a91989fa6adb4bbc2c9d0d7dee5ecf3fa01080f161d242b323940474e555c636a71787f86"
    private val v2SetupReqHex = "46504c590201010000000004020002bb"
    private val v2SetupRespHex = "46504c59020102000000008202021090f55260ba36eec99f4bf7656e31db79bf208f11840414506112b0b36aaf2418858d527fa30f7540791c821c77df579adf92548b2af664bf7c802375d284994d3c0f770a13654b5b1de0fb1c3d463db4c84ad179cc83dfdd20c19b72ea39144ac668cdc67b16c05ca5d55c43ab6f8efb0b383e820d7cf4abde868fd4852fd5"
    private val v2HandshakeReqHex = "46504c590201030000000098028f1a9c8fae2508198c332aec30d4591d983188adbfbf163279ced8cab3adf9bfdd180400836171fa66878d05790979448df67afb687f31df37414f346693aac3824ed5b5792bf2398cc64482a58fa999c6b1c6bebebb5e8b93ea987ac470b235cd8400cd853fab9b978ba65f2c6ec86582d04d543e8e99a1926006ab04e39be5446255b7b6d91832e9346f74be17552516846d20e4a369"
    private val v2HandshakeRespHex = "46504c590201040000000014b7b6d91832e9346f74be17552516846d20e4a369"
    private val v2EkeyHex = "46504c59010201000000003c000000000928476685a4c3e201203f5e7d9cbbda000000105bf71e6ed4278306274356b691ea95fa677e152fdcccea17ee6adc83c34bcde6d2dfc3b6"
    private val v2RawKeyHex = "071e354c637a91a8bfd6ed041b324960"

    @Test
    fun defaultDecryptorReportsFairPlaySupportAndLegacySapV3Works() {
        val decryptor = AirPlayFairPlayDecryptor()
        assertTrue(decryptor.isSupported)

        val setup16 = ByteArray(16).also {
            it[0] = 0x46; it[1] = 0x50; it[2] = 0x4c; it[3] = 0x59
            it[4] = 0x03; it[5] = 0x01; it[6] = 0x01; it[11] = 0x14
            it[12] = 0x02; it[14] = 0x00
        }
        val setupResponse = decryptor.handleFpSetup(setup16)
        assertNotNull(setupResponse)
        assertEquals(142, setupResponse!!.size)
        assertArrayEquals(AirPlayFairPlayDecryptor.V3_SETUP_REPLIES[0], setupResponse)
        assertEquals(0x46, setupResponse[0].toInt() and 0xFF)
        assertEquals(0x82, setupResponse[11].toInt() and 0xFF)

        val handshakeRequest = hex(v3MessageHex)
        val handshakeResponse = decryptor.handleFpSetup(handshakeRequest)
        assertNotNull(handshakeResponse)
        assertEquals(32, handshakeResponse!!.size)
        assertArrayEquals(AirPlayFairPlayDecryptor.V3_HANDSHAKE_HEADER, handshakeResponse.copyOfRange(0, 12))
        assertArrayEquals(handshakeRequest.copyOfRange(144, 164), handshakeResponse.copyOfRange(12, 32))

        val rawKey = decryptor.decryptAudioVideoKey(hex(v3EkeyHex))
        assertEquals(v3RawKeyHex, rawKey?.toHex())

        decryptor.reset()
        assertNull("reset must clear the captured handshake", decryptor.decryptAudioVideoKey(hex(v3EkeyHex)))
    }

    @Test
    fun legacySapV3SupportsAllFourSetupModes() {
        val decryptor = AirPlayFairPlayDecryptor()
        for (mode in 0 until 4) {
            val setup16 = ByteArray(16).also {
                it[4] = 0x03
                it[14] = mode.toByte()
            }
            val response = decryptor.handleFpSetup(setup16)
            assertEquals(142, response?.size)
            assertEquals(mode, response!![13].toInt() and 0xFF)
            assertArrayEquals(AirPlayFairPlayDecryptor.V3_SETUP_REPLIES[mode], response)
        }
        assertNull("unsupported selector must be rejected", decryptor.handleFpSetup(ByteArray(16).also { it[4] = 1 }))
    }

    @Test
    fun fairPlayV2SessionFlowsThroughDecryptorWithFixedRandom() {
        val randomBytes = hex(v2ReceiverSapHex).copyOfRange(2, 128)
        val decryptor = AirPlayFairPlayDecryptor(FixedSecureRandom(randomBytes))
        assertTrue(decryptor.isSupported)

        val setupResponse = decryptor.handleFpSetup(hex(v2SetupReqHex))
        assertEquals(v2SetupRespHex, setupResponse?.toHex())

        val handshakeResponse = decryptor.handleFpSetup(hex(v2HandshakeReqHex))
        assertEquals(v2HandshakeRespHex, handshakeResponse?.toHex())

        val rawKey = decryptor.decryptAudioVideoKey(hex(v2EkeyHex))
        assertEquals(v2RawKeyHex, rawKey?.toHex())
        assertEquals(16, rawKey?.size)
    }

    @Test
    fun invalidFairPlayPayloadsAreRejected() {
        val decryptor = AirPlayFairPlayDecryptor()
        assertNull(decryptor.handleFpSetup(ByteArray(8)))
        assertNull(decryptor.handleFpSetup(ByteArray(16).also { it[4] = 0x02 })) // malformed FPLY v2 record
        assertNull(decryptor.decryptAudioVideoKey(hex(v3EkeyHex))) // no handshake negotiated
        decryptor.handleFpSetup(ByteArray(164).also { it[4] = 0x03; it[12] = 9 })
        assertNull("mode >= 4 must be rejected", decryptor.decryptAudioVideoKey(hex(v3EkeyHex)))
    }

    @Test
    fun httpServerFpSetupEndpointUsesInjectedFairPlayDecryptor() {
        val sessionManager = CastSessionManager()
        val identity = AirPlayCrypto.deriveDeterministicEd25519KeyPair("fp-http-test")
        val info = AirPlayDeviceInfo(
            deviceName = "FP HTTP TV",
            macAddress = "02:AA:BB:CC:DD:21",
            macCompact = "02AABBCCDD21",
            deviceUuid = "12345678-1234-1234-1234-123456789a21",
            publicKey = identity.publicKey,
            publicKeyHex = identity.publicKeyHex,
            fairPlaySupported = true,
        )
        val decryptor = AirPlayFairPlayDecryptor()
        val server = AirPlayHttpServer(
            sessionManager = sessionManager,
            deviceInfoProvider = { info },
            identityKeyPair = identity,
            fairPlayDecryptor = decryptor,
            preferredPort = 0,
            bindAddress = InetAddress.getLoopbackAddress(),
        )
        val port = server.start()
        try {
            val setup16 = ByteArray(16).also { it[4] = 0x03; it[14] = 0x00 }
            val response = postRaw(port, "/fp-setup", setup16)
            assertEquals(200, response.first)
            assertEquals(142, response.second.size)
            assertArrayEquals(AirPlayFairPlayDecryptor.V3_SETUP_REPLIES[0], response.second)

            val handshake = postRaw(port, "/fp-setup", hex(v3MessageHex))
            assertEquals(200, handshake.first)
            assertEquals(32, handshake.second.size)
            assertEquals(v3RawKeyHex, decryptor.decryptAudioVideoKey(hex(v3EkeyHex))?.toHex())

            // /fp-setup2 is routed to the same decryptor path as /fp-setup.
            val setup2 = postRaw(port, "/fp-setup2", setup16)
            assertEquals(200, setup2.first)
            assertEquals(142, setup2.second.size)
        } finally {
            server.stop()
        }
    }

    @Test
    fun rtspFpSetupEkeyDrivesEncryptedMirrorStream() {
        val sessionManager = CastSessionManager()
        val identity = AirPlayCrypto.deriveDeterministicEd25519KeyPair("fp-rtsp-test")
        val info = AirPlayDeviceInfo(
            deviceName = "FP RTSP TV",
            macAddress = "02:AA:BB:CC:DD:22",
            macCompact = "02AABBCCDD22",
            deviceUuid = "12345678-1234-1234-1234-123456789a22",
            publicKey = identity.publicKey,
            publicKeyHex = identity.publicKeyHex,
            fairPlaySupported = true,
        )
        val frameLatch = CountDownLatch(1)
        var receivedFrame: ByteArray? = null
        val sink = object : AirPlayVideoSink {
            override fun onVideoConfig(spsPpsAnnexB: ByteArray, width: Int, height: Int) = Unit
            override fun onVideoFrame(data: ByteArray, offset: Int, length: Int, ptsUs: Long, isAvcc: Boolean) {
                receivedFrame = data.copyOfRange(offset, offset + length)
                frameLatch.countDown()
            }
        }
        val audioSink = object : AirPlayAudioSink {
            override fun onConfigure(codec: AudioCodec, sampleRate: Int, channels: Int, audioSpecificConfig: ByteArray?) = Unit
            override fun onPcmAudio(data: ByteArray, offset: Int, length: Int) = Unit
            override fun onCompressedAudio(data: ByteArray, offset: Int, length: Int, ptsUs: Long) = Unit
        }
        val server = AirPlayRtspMirrorServer(
            sessionManager = sessionManager,
            deviceInfoProvider = { info },
            identityKeyPair = identity,
            videoSinkFactory = { sink },
            audioSinkFactory = { audioSink },
            bufferPool = ByteBufferPool(),
            fairPlayDecryptor = AirPlayFairPlayDecryptor(),
            preferredPort = 0,
            bindAddress = InetAddress.getLoopbackAddress(),
        )
        val port = server.start()
        try {
            Socket(InetAddress.getLoopbackAddress(), port).use { sock ->
                sock.soTimeout = 5000
                val out = sock.getOutputStream()
                val input = BufferedInputStream(sock.getInputStream())

                // 1. selector-3 /fp-setup handshake
                writeRtsp(
                    out,
                    "POST /fp-setup RTSP/1.0",
                    mapOf("CSeq" to "1", "Content-Type" to "application/octet-stream"),
                    ByteArray(16).also { it[4] = 0x03; it[14] = 0x00 },
                )
                val fp1 = readRtsp(input)
                assertEquals(200, fp1.first)
                assertEquals(142, fp1.third.size)

                writeRtsp(
                    out,
                    "POST /fp-setup RTSP/1.0",
                    mapOf("CSeq" to "2", "Content-Type" to "application/octet-stream"),
                    hex(v3MessageHex),
                )
                val fp2 = readRtsp(input)
                assertEquals(200, fp2.first)
                assertEquals(32, fp2.third.size)

                // 2. SETUP video stream with the FairPlay ekey
                val streamConnectionId = 424242L
                val setupBody = PlistCodec.encodeBinary(
                    linkedMapOf(
                        "ekey" to hex(v3EkeyHex),
                        "streams" to listOf(
                            linkedMapOf("type" to 110, "streamConnectionID" to streamConnectionId),
                        ),
                    ),
                )
                writeRtsp(
                    out,
                    "SETUP rtsp://127.0.0.1/100 RTSP/1.0",
                    mapOf("CSeq" to "3", "Content-Type" to "application/x-apple-binary-plist"),
                    setupBody,
                )
                val setupResp = readRtsp(input)
                assertEquals(200, setupResp.first)
                @Suppress("UNCHECKED_CAST")
                val responseMap = PlistCodec.decodeBinary(setupResp.third) as Map<String, Any?>
                @Suppress("UNCHECKED_CAST")
                val streams = responseMap["streams"] as List<Map<String, Any?>>
                val dataPort = (streams[0]["dataPort"] as Number).toInt()
                assertTrue(dataPort > 0)

                val activeSession = sessionManager.state.value.activeSession
                assertNotNull(activeSession)
                assertEquals(CastProtocol.AIRPLAY, activeSession!!.protocol)
                assertEquals(PlaybackStatus.PLAYING, activeSession.playbackState.status)

                // 3. The server must derive the mirror AES-CTR key from the FairPlay-decrypted
                //    ekey (no pair-verify secret here -> EAES key = raw FairPlay key).
                val rawKey = hex(v3RawKeyHex)
                val (aesKey, aesIv) = AirPlayCrypto.deriveMirrorStreamKeyIv(rawKey, streamConnectionId)
                val plaintextFrame = byteArrayOf(0, 0, 0, 5, 0x65, 0x11, 0x22, 0x33, 0x44)
                val cipher = AirPlayCrypto.createAesCtrCipher(aesKey, aesIv)
                val ciphertextFrame = cipher.update(plaintextFrame)
                // iOS marks IDR frames with flag byte 0x10: header bytes 4..5 = 00 10.
                val header = AirPlayMirrorStreamReceiver.buildHeader(
                    payloadSize = ciphertextFrame.size,
                    payloadType = AirPlayMirrorStreamReceiver.PAYLOAD_TYPE_VIDEO_FRAME,
                    rawTimestamp = 33_333L,
                    payloadFlags = 0x10,
                )
                Socket(InetAddress.getLoopbackAddress(), dataPort).use { mirror ->
                    mirror.getOutputStream().apply {
                        write(header)
                        write(ciphertextFrame)
                        flush()
                    }
                    assertTrue("Timed out waiting for decrypted mirror frame", frameLatch.await(3, TimeUnit.SECONDS))
                }
                assertArrayEquals(plaintextFrame, receivedFrame)

                // 4. TEARDOWN cleans the session
                writeRtsp(out, "TEARDOWN rtsp://127.0.0.1/100 RTSP/1.0", mapOf("CSeq" to "4"))
                assertEquals(200, readRtsp(input).first)
                assertNull(sessionManager.state.value.activeSession)
            }
        } finally {
            server.stop()
        }
    }

    @Test
    fun perConnectionFairPlayFactoryIsolatesConcurrentClients() {
        val sessionManager = CastSessionManager()
        val identity = AirPlayCrypto.deriveDeterministicEd25519KeyPair("fp-isolation-test")
        val info = AirPlayDeviceInfo(
            deviceName = "FP Isolation TV",
            macAddress = "02:AA:BB:CC:DD:23",
            macCompact = "02AABBCCDD23",
            deviceUuid = "12345678-1234-1234-1234-123456789a23",
            publicKey = identity.publicKey,
            publicKeyHex = identity.publicKeyHex,
            fairPlaySupported = true,
        )
        val frameLatch = CountDownLatch(1)
        var receivedFrame: ByteArray? = null
        val sink = object : AirPlayVideoSink {
            override fun onVideoConfig(spsPpsAnnexB: ByteArray, width: Int, height: Int) = Unit
            override fun onVideoFrame(data: ByteArray, offset: Int, length: Int, ptsUs: Long, isAvcc: Boolean) {
                receivedFrame = data.copyOfRange(offset, offset + length)
                frameLatch.countDown()
            }
        }
        val audioSink = object : AirPlayAudioSink {
            override fun onConfigure(codec: AudioCodec, sampleRate: Int, channels: Int, audioSpecificConfig: ByteArray?) = Unit
            override fun onPcmAudio(data: ByteArray, offset: Int, length: Int) = Unit
            override fun onCompressedAudio(data: ByteArray, offset: Int, length: Int, ptsUs: Long) = Unit
        }
        val server = AirPlayRtspMirrorServer(
            sessionManager = sessionManager,
            deviceInfoProvider = { info },
            identityKeyPair = identity,
            videoSinkFactory = { sink },
            audioSinkFactory = { audioSink },
            bufferPool = ByteBufferPool(),
            fairPlayDecryptorFactory = { AirPlayFairPlayDecryptor() },
            preferredPort = 0,
            bindAddress = InetAddress.getLoopbackAddress(),
        )
        val port = server.start()
        try {
            Socket(InetAddress.getLoopbackAddress(), port).use { clientA ->
                clientA.soTimeout = 5000
                val outA = clientA.getOutputStream()
                val inA = BufferedInputStream(clientA.getInputStream())

                // Client A completes selector-3 /fp-setup handshake
                writeRtsp(
                    outA,
                    "POST /fp-setup RTSP/1.0",
                    mapOf("CSeq" to "1", "Content-Type" to "application/octet-stream"),
                    ByteArray(16).also { it[4] = 0x03; it[14] = 0x00 },
                )
                assertEquals(200, readRtsp(inA).first)

                writeRtsp(
                    outA,
                    "POST /fp-setup RTSP/1.0",
                    mapOf("CSeq" to "2", "Content-Type" to "application/octet-stream"),
                    hex(v3MessageHex),
                )
                assertEquals(200, readRtsp(inA).first)

                // Client B connects concurrently, runs a conflicting /fp-setup setup packet (which would
                // wipe a shared decryptor's keyMsg), and disconnects immediately.
                Socket(InetAddress.getLoopbackAddress(), port).use { clientB ->
                    clientB.soTimeout = 3000
                    writeRtsp(
                        clientB.getOutputStream(),
                        "POST /fp-setup RTSP/1.0",
                        mapOf("CSeq" to "1", "Content-Type" to "application/octet-stream"),
                        ByteArray(16).also { it[4] = 0x03; it[14] = 0x02 },
                    )
                    assertEquals(200, readRtsp(BufferedInputStream(clientB.getInputStream())).first)
                }

                // Client A must still decrypt its ekey cleanly using its own isolated FairPlay state
                val streamConnectionId = 515151L
                val setupBody = PlistCodec.encodeBinary(
                    linkedMapOf(
                        "ekey" to hex(v3EkeyHex),
                        "streams" to listOf(
                            linkedMapOf("type" to 110, "streamConnectionID" to streamConnectionId),
                        ),
                    ),
                )
                writeRtsp(
                    outA,
                    "SETUP rtsp://127.0.0.1/100 RTSP/1.0",
                    mapOf("CSeq" to "3", "Content-Type" to "application/x-apple-binary-plist"),
                    setupBody,
                )
                val setupResp = readRtsp(inA)
                assertEquals(200, setupResp.first)
                @Suppress("UNCHECKED_CAST")
                val streams = (PlistCodec.decodeBinary(setupResp.third) as Map<String, Any?>)["streams"]
                    as List<Map<String, Any?>>
                val dataPort = (streams[0]["dataPort"] as Number).toInt()

                val rawKey = hex(v3RawKeyHex)
                val (aesKey, aesIv) = AirPlayCrypto.deriveMirrorStreamKeyIv(rawKey, streamConnectionId)
                val plaintextFrame = byteArrayOf(0, 0, 0, 5, 0x65, 0x77, 0x88.toByte(), 0x99.toByte(), 0xAA.toByte())
                val ciphertextFrame = AirPlayCrypto.createAesCtrCipher(aesKey, aesIv).update(plaintextFrame)
                val header = AirPlayMirrorStreamReceiver.buildHeader(
                    payloadSize = ciphertextFrame.size,
                    payloadType = AirPlayMirrorStreamReceiver.PAYLOAD_TYPE_VIDEO_FRAME,
                    rawTimestamp = 16_666L,
                    payloadFlags = 0x10,
                )
                Socket(InetAddress.getLoopbackAddress(), dataPort).use { mirror ->
                    mirror.getOutputStream().apply {
                        write(header)
                        write(ciphertextFrame)
                        flush()
                    }
                    assertTrue("Timed out waiting for Client A decrypted frame", frameLatch.await(3, TimeUnit.SECONDS))
                }
                assertArrayEquals(plaintextFrame, receivedFrame)
            }
        } finally {
            server.stop()
        }
    }

    private fun postRaw(port: Int, path: String, body: ByteArray): Pair<Int, ByteArray> {
        Socket(InetAddress.getLoopbackAddress(), port).use { sock ->
            sock.soTimeout = 3000
            val out = sock.getOutputStream()
            out.write(
                ("POST $path HTTP/1.1\r\n" +
                    "Host: 127.0.0.1:$port\r\n" +
                    "Connection: close\r\n" +
                    "Content-Type: application/octet-stream\r\n" +
                    "Content-Length: ${body.size}\r\n\r\n").toByteArray(Charsets.ISO_8859_1),
            )
            out.write(body)
            out.flush()
            val input = BufferedInputStream(sock.getInputStream())
            val status = readLine(input).split(' ')[1].toInt()
            val headers = LinkedHashMap<String, String>()
            while (true) {
                val line = readLine(input)
                if (line.isEmpty()) break
                val idx = line.indexOf(':')
                if (idx > 0) headers[line.substring(0, idx).trim()] = line.substring(idx + 1).trim()
            }
            val len = headers.entries.firstOrNull { it.key.equals("Content-Length", ignoreCase = true) }
                ?.value?.toIntOrNull() ?: 0
            val resp = ByteArray(len)
            var read = 0
            while (read < len) {
                val n = input.read(resp, read, len - read)
                if (n < 0) break
                read += n
            }
            return status to resp
        }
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
