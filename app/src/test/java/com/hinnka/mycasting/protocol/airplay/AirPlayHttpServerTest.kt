package com.hinnka.mycasting.protocol.airplay

import com.hinnka.mycasting.core.bus.CastSessionManager
import com.hinnka.mycasting.core.model.CastProtocol
import com.hinnka.mycasting.core.model.MediaSource
import com.hinnka.mycasting.core.model.PlaybackCommand
import com.hinnka.mycasting.core.model.PlaybackStatus
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.net.InetAddress
import java.net.Socket

class AirPlayHttpServerTest {

    private lateinit var sessionManager: CastSessionManager
    private lateinit var server: AirPlayHttpServer
    private lateinit var identity: AirPlayCrypto.Ed25519KeyPair
    private val receivedCommands = mutableListOf<PlaybackCommand>()
    private var port: Int = -1

    @Before
    fun setUp() {
        sessionManager = CastSessionManager()
        sessionManager.setLocalCommandHandler { _, cmd ->
            receivedCommands.add(cmd)
            true
        }
        identity = AirPlayCrypto.deriveDeterministicEd25519KeyPair("http-test-device")
        val info = AirPlayDeviceInfo(
            deviceName = "Test TV",
            macAddress = "02:11:22:33:44:55",
            macCompact = "021122334455",
            deviceUuid = "aaaaaaaa-bbbb-cccc-dddd-eeeeeeeeeeee",
            publicKey = identity.publicKey,
            publicKeyHex = identity.publicKeyHex,
            maxWidth = 1280,
            maxHeight = 720,
            maxFps = 30,
        )
        server = AirPlayHttpServer(
            sessionManager = sessionManager,
            deviceInfoProvider = { info },
            identityKeyPair = identity,
            preferredPort = 0, // Ephemeral loopback port
            bindAddress = InetAddress.getLoopbackAddress(),
        )
        port = server.start()
    }

    @After
    fun tearDown() {
        server.stop()
    }

    @Test
    @Suppress("UNCHECKED_CAST")
    fun serverInfoAndInfoEndpointsReturnExpectedCapabilities() {
        val serverInfoResp = sendHttp("GET", "/server-info")
        assertEquals(200, serverInfoResp.statusCode)
        val serverInfo = PlistCodec.decodeXml(serverInfoResp.body) as Map<String, Any?>
        assertEquals("02:11:22:33:44:55", serverInfo["deviceid"])
        assertEquals("AppleTV3,2", serverInfo["model"])
        assertEquals("220.68", serverInfo["srcvers"])
        assertEquals(2L, serverInfo["vv"])

        val infoResp = sendHttp("GET", "/info")
        assertEquals(200, infoResp.statusCode)
        assertTrue(PlistCodec.isBinaryPlist(infoResp.body))
        val info = PlistCodec.decodeBinary(infoResp.body) as Map<String, Any?>
        assertEquals("Test TV", info["name"])
        val displays = info["displays"] as List<Map<String, Any?>>
        assertEquals(1280L, (displays[0]["width"] as Number).toLong())
        assertEquals(720L, (displays[0]["height"] as Number).toLong())
        assertEquals(30L, (displays[0]["maxFPS"] as Number).toLong())
        assertEquals(1.0 / 30.0, displays[0]["refreshRate"] as Double, 1e-6)
        assertEquals(false, displays[0]["rotation"])
        assertEquals(AirPlayMdnsAdvertiser.FEATURES_CLEAN_ROOM_LONG, (info["features"] as Number).toLong())
        assertEquals(AirPlayMdnsAdvertiser.FEATURES_CLEAN_ROOM_LONG, (serverInfo["features"] as Number).toLong())
    }

    @Test
    @Suppress("UNCHECKED_CAST")
    fun port7000HandlesPersistentIosRtspAndHttpVideoFlowWithCSeqEcho() {
        // Simulate a real iOS 15-18 AirPlay client connecting to port 7000 over one persistent socket:
        // 1) GET /info RTSP/1.0 (CSeq: 0, bplist qualifier)
        // 2) POST /pair-setup RTSP/1.0 (CSeq: 1)
        // 3) POST /pair-verify RTSP/1.0 M1 (CSeq: 2) & M2 (CSeq: 3)
        // 4) OPTIONS * RTSP/1.0 (CSeq: 4)
        // 5) POST /play HTTP/1.1 (bplist00 with Content-Location & httpHeaders)
        // 6) GET /playback-info HTTP/1.1 & POST /stop HTTP/1.1
        val clientIdentity = AirPlayCrypto.deriveDeterministicEd25519KeyPair("ios-client-18")
        val clientCurveSecret = AirPlayCrypto.randomBytes(32)
        val clientCurvePub = AirPlayCrypto.x25519Base(clientCurveSecret)

        Socket(InetAddress.getLoopbackAddress(), port).use { sock ->
            sock.soTimeout = 3000
            val out = sock.getOutputStream()
            val input = BufferedInputStream(sock.getInputStream())

            // 1. GET /info RTSP/1.0 with binary plist qualifier body
            val infoReqBody = PlistCodec.encodeBinary(linkedMapOf("qualifier" to listOf("txtAirPlay")))
            writeRaw(
                out,
                "GET /info RTSP/1.0",
                mapOf(
                    "CSeq" to "0",
                    "Content-Type" to "application/x-apple-binary-plist",
                    "User-Agent" to "AirPlay/740.40",
                ),
                infoReqBody,
            )
            val infoResp = readFullResponse(input)
            assertEquals("RTSP/1.0", infoResp.version)
            assertEquals(200, infoResp.statusCode)
            assertEquals("0", infoResp.headers["CSeq"])
            assertTrue(infoResp.headers["Server"]?.startsWith("AirTunes/") == true)
            assertTrue(PlistCodec.isBinaryPlist(infoResp.body))

            // 2. POST /pair-setup RTSP/1.0
            writeRaw(
                out,
                "POST /pair-setup RTSP/1.0",
                mapOf("CSeq" to "1", "Content-Type" to "application/octet-stream"),
                clientIdentity.publicKey,
            )
            val setupResp = readFullResponse(input)
            assertEquals("RTSP/1.0", setupResp.version)
            assertEquals(200, setupResp.statusCode)
            assertEquals("1", setupResp.headers["CSeq"])
            assertArrayEquals(identity.publicKey, setupResp.body)

            // 3. POST /pair-verify M1 RTSP/1.0
            val m1Body = ByteArray(68).apply {
                this[0] = 1
                System.arraycopy(clientCurvePub, 0, this, 4, 32)
                System.arraycopy(clientIdentity.publicKey, 0, this, 36, 32)
            }
            writeRaw(
                out,
                "POST /pair-verify RTSP/1.0",
                mapOf("CSeq" to "2", "Content-Type" to "application/octet-stream"),
                m1Body,
            )
            val m1Resp = readFullResponse(input)
            assertEquals("RTSP/1.0", m1Resp.version)
            assertEquals(200, m1Resp.statusCode)
            assertEquals("2", m1Resp.headers["CSeq"])
            assertEquals(96, m1Resp.body.size)

            val serverCurvePub = m1Resp.body.copyOfRange(0, 32)
            val encServerSig = m1Resp.body.copyOfRange(32, 96)
            val shared = AirPlayCrypto.x25519(clientCurveSecret, serverCurvePub)
            val aesKey = AirPlayCrypto.sha512("Pair-Verify-AES-Key".toByteArray(), shared).copyOfRange(0, 16)
            val aesIv = AirPlayCrypto.sha512("Pair-Verify-AES-IV".toByteArray(), shared).copyOfRange(0, 16)
            val clientCipher = AirPlayCrypto.createAesCtrCipher(aesKey, aesIv)
            val serverSig = clientCipher.update(encServerSig)
            assertTrue(AirPlayCrypto.ed25519Verify(identity.publicKey, serverCurvePub + clientCurvePub, serverSig))

            // POST /pair-verify M2 RTSP/1.0
            val clientSig = AirPlayCrypto.ed25519Sign(clientIdentity.seed, clientCurvePub + serverCurvePub)
            val encClientSig = clientCipher.update(clientSig)
            val m2Body = ByteArray(68).apply {
                this[0] = 0
                System.arraycopy(encClientSig, 0, this, 4, 64)
            }
            writeRaw(
                out,
                "POST /pair-verify RTSP/1.0",
                mapOf("CSeq" to "3", "Content-Type" to "application/octet-stream"),
                m2Body,
            )
            val m2Resp = readFullResponse(input)
            assertEquals("RTSP/1.0", m2Resp.version)
            assertEquals(200, m2Resp.statusCode)
            assertEquals("3", m2Resp.headers["CSeq"])
            assertEquals("0", m2Resp.headers["Content-Length"])

            // 4. OPTIONS * RTSP/1.0 on port 7000
            writeRaw(out, "OPTIONS * RTSP/1.0", mapOf("CSeq" to "4"))
            val optResp = readFullResponse(input)
            assertEquals("RTSP/1.0", optResp.version)
            assertEquals(200, optResp.statusCode)
            assertEquals("4", optResp.headers["CSeq"])
            assertTrue(optResp.headers["Public"]?.contains("SETUP") == true)

            // 5. POST /play HTTP/1.1 on the same persistent socket
            val playBody = PlistCodec.encodeBinary(
                linkedMapOf(
                    "Content-Location" to "https://cdn.example.com/hls/ios-video.m3u8",
                    "Start-Position" to 0.0,
                    "httpHeaders" to linkedMapOf("Referer" to "https://www.bilibili.com/"),
                ),
            )
            writeRaw(
                out,
                "POST /play HTTP/1.1",
                mapOf(
                    "Host" to "127.0.0.1:$port",
                    "Content-Type" to "application/x-apple-binary-plist",
                    "User-Agent" to "MediaControl/1.0",
                    "X-Apple-Session-ID" to "ios-video-sid",
                    "X-Apple-Client-Name" to "My iPhone 16",
                ),
                playBody,
            )
            val playResp = readFullResponse(input)
            assertEquals("HTTP/1.1", playResp.version)
            assertEquals(200, playResp.statusCode)
            val active = sessionManager.state.value.activeSession
            assertNotNull(active)
            assertEquals("My iPhone 16", active!!.clientName)
            val urlMedia = active.mediaSource as MediaSource.UrlMedia
            assertEquals("https://cdn.example.com/hls/ios-video.m3u8", urlMedia.url)
            assertEquals("https://www.bilibili.com/", urlMedia.headers["Referer"])

            // 6. POST /stop keeps connection cleanly usable
            writeRaw(out, "POST /stop HTTP/1.1", mapOf("Host" to "127.0.0.1:$port"))
            val stopResp = readFullResponse(input)
            assertEquals(200, stopResp.statusCode)
            assertNull(sessionManager.state.value.activeSession)
        }
    }

    @Test
    fun photoCacheOnlyDisplayCachedAndExpect100ContinueWork() {
        val jpegBytes = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 0xE0.toByte(), 10, 20, 30, 40)

        // 1. displayCached before caching returns 412 Precondition Failed
        val missResp = sendHttp(
            method = "PUT",
            path = "/photo",
            headers = mapOf(
                "X-Apple-AssetKey" to "missing-key",
                "X-Apple-AssetAction" to "displayCached",
            ),
        )
        assertEquals(412, missResp.statusCode)

        // 2. cacheOnly with Expect: 100-continue caches without displaying
        Socket(InetAddress.getLoopbackAddress(), port).use { sock ->
            sock.soTimeout = 3000
            val out = sock.getOutputStream()
            val input = BufferedInputStream(sock.getInputStream())

            val headersOnly = "PUT /photo HTTP/1.1\r\n" +
                "Host: 127.0.0.1:$port\r\n" +
                "Expect: 100-continue\r\n" +
                "X-Apple-AssetKey: cached-photo-1\r\n" +
                "X-Apple-AssetAction: cacheOnly\r\n" +
                "Content-Length: ${jpegBytes.size}\r\n\r\n"
            out.write(headersOnly.toByteArray(Charsets.ISO_8859_1))
            out.flush()

            // Must receive 100 Continue before sending body
            val contResp = readFullResponse(input)
            assertEquals(100, contResp.statusCode)

            out.write(jpegBytes)
            out.flush()

            val cacheResp = readFullResponse(input)
            assertEquals(200, cacheResp.statusCode)
            assertNull("cacheOnly must not immediately start photo session", sessionManager.state.value.activeSession)

            // 3. displayCached with empty body displays the cached photo
            writeRaw(
                out,
                "PUT /photo HTTP/1.1",
                mapOf(
                    "Host" to "127.0.0.1:$port",
                    "X-Apple-AssetKey" to "cached-photo-1",
                    "X-Apple-AssetAction" to "displayCached",
                    "X-Apple-Session-ID" to "photo-cache-sid",
                ),
            )
            val displayResp = readFullResponse(input)
            assertEquals(200, displayResp.statusCode)
            val active = sessionManager.state.value.activeSession
            assertNotNull(active)
            assertArrayEquals(jpegBytes, (active!!.mediaSource as MediaSource.PhotoMedia).imageBytes)
        }
    }

    @Test
    @Suppress("UNCHECKED_CAST")
    fun playTextParametersAndBinaryPlistAndControlsEndToEnd() {
        // 1. POST /play with text/parameters
        val textBody = "Content-Location: http://192.168.1.20/movie.mp4?sig=abc&t=1\nStart-Position: 15.5\n"
            .toByteArray(Charsets.UTF_8)
        val playResp1 = sendHttp(
            method = "POST",
            path = "/play",
            headers = mapOf("Content-Type" to "text/parameters", "X-Apple-Session-ID" to "sid-text"),
            body = textBody,
        )
        assertEquals(200, playResp1.statusCode)

        val session1 = sessionManager.state.value.activeSession
        assertNotNull(session1)
        assertEquals(CastProtocol.AIRPLAY, session1!!.protocol)
        val urlMedia1 = session1.mediaSource as MediaSource.UrlMedia
        assertEquals("http://192.168.1.20/movie.mp4?sig=abc&t=1", urlMedia1.url)
        assertEquals(15_500L, urlMedia1.startPositionMs)

        // 2. POST /play with binary plist (bplist00)
        val bplistBody = PlistCodec.encodeBinary(
            linkedMapOf(
                "Content-Location" to "https://cdn.example.com/live/stream.m3u8",
                "Start-Position" to 0.0,
            ),
        )
        val playResp2 = sendHttp(
            method = "POST",
            path = "/play",
            headers = mapOf(
                "Content-Type" to "application/x-apple-binary-plist",
                "X-Apple-Session-ID" to "sid-bplist",
            ),
            body = bplistBody,
        )
        assertEquals(200, playResp2.statusCode)
        val session2 = sessionManager.state.value.activeSession
        assertEquals("sid-bplist", session2?.sessionId)
        assertEquals(
            "https://cdn.example.com/live/stream.m3u8",
            (session2?.mediaSource as MediaSource.UrlMedia).url,
        )

        // 3. Simulate player state update & verify GET /playback-info and GET /scrub
        sessionManager.updatePlaybackState("sid-bplist") {
            it.copy(
                status = PlaybackStatus.PLAYING,
                durationMs = 120_000L,
                positionMs = 30_500L,
                bufferedPositionMs = 60_000L,
                playbackSpeed = 1.0f,
            )
        }

        val playbackInfoResp = sendHttp("GET", "/playback-info")
        assertEquals(200, playbackInfoResp.statusCode)
        val pbInfo = PlistCodec.decodeXml(playbackInfoResp.body) as Map<String, Any?>
        assertEquals(120.0, pbInfo["duration"] as Double, 1e-3)
        assertEquals(30.5, pbInfo["position"] as Double, 1e-3)
        assertEquals(1.0, pbInfo["rate"] as Double, 1e-3)
        assertEquals(true, pbInfo["readyToPlay"])
        assertEquals(true, pbInfo["playbackLikelyToKeepUp"])
        assertEquals(false, pbInfo["playbackBufferEmpty"])

        val scrubGetResp = sendHttp("GET", "/scrub")
        assertEquals(200, scrubGetResp.statusCode)
        val scrubMap = PlistCodec.parseTextParameters(String(scrubGetResp.body, Charsets.UTF_8))
        assertEquals(120.0, scrubMap["duration"]!!.toDouble(), 1e-3)
        assertEquals(30.5, scrubMap["position"]!!.toDouble(), 1e-3)

        // 4. POST /scrub, /rate, /volume, /feedback, /stop
        receivedCommands.clear()
        assertEquals(200, sendHttp("POST", "/scrub?position=45.25").statusCode)
        assertEquals(200, sendHttp("POST", "/rate?value=0.0").statusCode)
        assertEquals(200, sendHttp("POST", "/rate?value=1.5").statusCode)
        assertEquals(200, sendHttp("POST", "/volume?volume=0.75").statusCode)
        assertEquals(200, sendHttp("POST", "/feedback").statusCode)

        assertTrue(receivedCommands.contains(PlaybackCommand.SeekTo(45_250L)))
        assertTrue(receivedCommands.contains(PlaybackCommand.Pause))
        assertTrue(receivedCommands.contains(PlaybackCommand.Play))
        assertTrue(receivedCommands.contains(PlaybackCommand.SetPlaybackSpeed(1.5f)))
        assertTrue(receivedCommands.contains(PlaybackCommand.SetVolume(0.75f)))

        assertEquals(200, sendHttp("POST", "/stop").statusCode)
        assertNull(sessionManager.state.value.activeSession)
    }

    @Test
    fun photoPutStartsAndUpdatesPhotoSession() {
        val jpegBytes = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 0xE0.toByte(), 1, 2, 3, 4)
        val resp1 = sendHttp(
            method = "PUT",
            path = "/photo",
            headers = mapOf("X-Apple-AssetKey" to "photo-1", "X-Apple-Session-ID" to "photo-sid"),
            body = jpegBytes,
        )
        assertEquals(200, resp1.statusCode)
        val active1 = sessionManager.state.value.activeSession
        assertNotNull(active1)
        val photo1 = active1!!.mediaSource as MediaSource.PhotoMedia
        assertEquals("image/jpeg", photo1.mimeType)
        assertArrayEquals(jpegBytes, photo1.imageBytes)

        val pngBytes = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A, 9, 9)
        val resp2 = sendHttp(
            method = "PUT",
            path = "/photo",
            headers = mapOf("X-Apple-AssetKey" to "photo-2"),
            body = pngBytes,
        )
        assertEquals(200, resp2.statusCode)
        val active2 = sessionManager.state.value.activeSession
        assertEquals("photo-sid", active2?.sessionId)
        val photo2 = active2?.mediaSource as MediaSource.PhotoMedia
        assertEquals("image/png", photo2.mimeType)
        assertArrayEquals(pngBytes, photo2.imageBytes)
    }

    @Test
    fun reversePtthUpgradeReceivesPushedEvents() {
        Socket(InetAddress.getLoopbackAddress(), port).use { sock ->
            sock.soTimeout = 3000
            val out = sock.getOutputStream()
            val req = "POST /reverse HTTP/1.1\r\n" +
                "Upgrade: PTTH/1.0\r\n" +
                "Connection: Upgrade\r\n" +
                "X-Apple-Purpose: event\r\n" +
                "X-Apple-Session-ID: rev-sid-1\r\n" +
                "Content-Length: 0\r\n\r\n"
            out.write(req.toByteArray(Charsets.ISO_8859_1))
            out.flush()

            val input = BufferedInputStream(sock.getInputStream())
            val upgradeResp = readHttpResponse(input)
            assertEquals(101, upgradeResp.statusCode)

            // Wait briefly for server to register reverse socket, then push an event
            Thread.sleep(50)
            server.pushReverseEvent(category = "video", state = "playing", appleSessionId = "rev-sid-1")

            val pushedReq = HttpRtspParser.readRequest(input)
            assertNotNull(pushedReq)
            assertEquals("POST", pushedReq!!.method)
            assertEquals("/event", pushedReq.path)
            @Suppress("UNCHECKED_CAST")
            val eventMap = PlistCodec.decodeXml(pushedReq.body) as Map<String, Any?>
            assertEquals("video", eventMap["category"])
            assertEquals("playing", eventMap["state"])
        }
    }

    @Test
    fun fpSetupReturnsGraceful501ByDefault() {
        val resp = sendHttp("POST", "/fp-setup", body = byteArrayOf(0x46, 0x50, 0x4C, 0x59, 0x03, 0x01, 0x01, 0x00))
        assertEquals(501, resp.statusCode)
    }

    private data class SimpleHttpResponse(
        val statusCode: Int,
        val headers: Map<String, String>,
        val body: ByteArray,
        val version: String = "HTTP/1.1",
    )

    private fun writeRaw(
        out: java.io.OutputStream,
        requestLine: String,
        headers: Map<String, String>,
        body: ByteArray = ByteArray(0),
    ) {
        val sb = StringBuilder()
        sb.append(requestLine).append("\r\n")
        for ((k, v) in headers) {
            sb.append("$k: $v\r\n")
        }
        sb.append("Content-Length: ${body.size}\r\n\r\n")
        out.write(sb.toString().toByteArray(Charsets.ISO_8859_1))
        if (body.isNotEmpty()) out.write(body)
        out.flush()
    }

    private fun readFullResponse(input: InputStream): SimpleHttpResponse {
        val statusLine = readLine(input)
        val parts = statusLine.split(' ', limit = 3)
        val version = parts[0]
        val statusCode = parts[1].toInt()
        val headers = LinkedHashMap<String, String>()
        while (true) {
            val line = readLine(input)
            if (line.isEmpty()) break
            val idx = line.indexOf(':')
            if (idx > 0) {
                headers[line.substring(0, idx).trim()] = line.substring(idx + 1).trim()
            }
        }
        val contentLength = headers.entries
            .firstOrNull { it.key.equals("Content-Length", ignoreCase = true) }
            ?.value?.toIntOrNull() ?: 0
        val body = ByteArray(contentLength)
        var read = 0
        while (read < contentLength) {
            val n = input.read(body, read, contentLength - read)
            if (n < 0) break
            read += n
        }
        return SimpleHttpResponse(statusCode, headers, body, version)
    }

    private fun sendHttp(
        method: String,
        path: String,
        headers: Map<String, String> = emptyMap(),
        body: ByteArray = ByteArray(0),
    ): SimpleHttpResponse {
        Socket(InetAddress.getLoopbackAddress(), port).use { sock ->
            sock.soTimeout = 3000
            val sb = StringBuilder()
            sb.append("$method $path HTTP/1.1\r\n")
            sb.append("Host: 127.0.0.1:$port\r\n")
            sb.append("Connection: close\r\n")
            for ((k, v) in headers) {
                sb.append("$k: $v\r\n")
            }
            sb.append("Content-Length: ${body.size}\r\n\r\n")
            val out = sock.getOutputStream()
            out.write(sb.toString().toByteArray(Charsets.ISO_8859_1))
            if (body.isNotEmpty()) out.write(body)
            out.flush()

            return readHttpResponse(BufferedInputStream(sock.getInputStream()))
        }
    }

    private fun readHttpResponse(input: InputStream): SimpleHttpResponse {
        val statusLine = readLine(input)
        val statusCode = statusLine.split(' ')[1].toInt()
        val headers = LinkedHashMap<String, String>()
        while (true) {
            val line = readLine(input)
            if (line.isEmpty()) break
            val idx = line.indexOf(':')
            if (idx > 0) {
                headers[line.substring(0, idx).trim()] = line.substring(idx + 1).trim()
            }
        }
        val contentLength = headers.entries
            .firstOrNull { it.key.equals("Content-Length", ignoreCase = true) }
            ?.value?.toIntOrNull() ?: 0
        val body = ByteArray(contentLength)
        var read = 0
        while (read < contentLength) {
            val n = input.read(body, read, contentLength - read)
            if (n < 0) break
            read += n
        }
        return SimpleHttpResponse(statusCode, headers, body)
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
