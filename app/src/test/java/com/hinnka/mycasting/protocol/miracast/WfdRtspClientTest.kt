package com.hinnka.mycasting.protocol.miracast

import com.hinnka.mycasting.core.model.AppSettings
import com.hinnka.mycasting.core.model.AudioCodec
import com.hinnka.mycasting.core.model.ResolutionPreset
import com.hinnka.mycasting.core.model.VideoCodec
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.util.Locale
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger

class WfdRtspClientTest {

    private data class RawRtspMsg(
        val startLine: String,
        val headers: Map<String, String>,
        val body: String,
    )

    @Test
    fun `full M1 to M7 plus M16 keepalive plus M13 IDR plus Sink TEARDOWN handshake`() = runBlocking {
        val server = ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))
        val port = server.localPort
        val localRtpPort = 19444

        val streamingStarted = CompletableDeferred<WfdNegotiatedSession>()
        val keepAliveReceived = CompletableDeferred<Unit>()
        val sessionEnded = CompletableDeferred<String>()
        val m3ReplyBody = CompletableDeferred<String>()
        val idrReceivedOnSource = CompletableDeferred<String>()
        val teardownReceivedOnSource = CompletableDeferred<String>()
        val observedSteps = CopyOnWriteArrayList<String>()

        // Mock Miracast Source TCP Server
        val serverJob = launch(Dispatchers.IO) {
            server.use { srv ->
                val sock = srv.accept()
                sock.soTimeout = 5000
                sock.use { conn ->
                    val input = BufferedInputStream(conn.getInputStream())
                    val out = conn.getOutputStream()

                    // M1: Source -> Sink OPTIONS *
                    writeRtsp(
                        out,
                        "OPTIONS * RTSP/1.0\r\nCSeq: 1\r\nRequire: org.wfa.wfd1.0\r\n\r\n",
                    )

                    // Expect M1 200 OK and M2 OPTIONS * (may arrive in order)
                    val m1Resp = readRtsp(input)
                    assertTrue(m1Resp.startLine.startsWith("RTSP/1.0 200"))
                    assertTrue(m1Resp.headers["public"].orEmpty().contains("org.wfa.wfd1.0"))
                    observedSteps.add("M1_OK")

                    val m2Req = readRtsp(input)
                    assertTrue(m2Req.startLine.startsWith("OPTIONS *"))
                    assertEquals("org.wfa.wfd1.0", m2Req.headers["require"])
                    observedSteps.add("M2_REQ")

                    // Reply M2 200 OK
                    writeRtsp(
                        out,
                        "RTSP/1.0 200 OK\r\nCSeq: ${m2Req.headers["cseq"]}\r\nPublic: org.wfa.wfd1.0, SETUP, TEARDOWN, PLAY, PAUSE, GET_PARAMETER, SET_PARAMETER\r\n\r\n",
                    )

                    // M3: Source -> Sink GET_PARAMETER
                    val m3Query = listOf(
                        "wfd_video_formats",
                        "wfd_audio_codecs",
                        "wfd_client_rtp_ports",
                        "wfd_content_protection",
                        "wfd_uibc_capability",
                        "wfd_coupled_sink",
                        "wfd_standby_resume_capability",
                    ).joinToString("\r\n", postfix = "\r\n")
                    writeRtsp(
                        out,
                        "GET_PARAMETER rtsp://localhost/wfd1.0 RTSP/1.0\r\n" +
                            "CSeq: 2\r\n" +
                            "Content-Type: text/parameters\r\n" +
                            "Content-Length: ${m3Query.length}\r\n\r\n$m3Query",
                    )

                    val m3Resp = readRtsp(input)
                    assertTrue(m3Resp.startLine.startsWith("RTSP/1.0 200"))
                    m3ReplyBody.complete(m3Resp.body)
                    observedSteps.add("M3_OK")

                    // M4: Source -> Sink SET_PARAMETER with presentation URL and selected formats
                    val m4Body =
                        "wfd_video_formats: 38 00 02 08 00000080 00000000 00000000 00 0000 0000 00 none none\r\n" +
                            "wfd_audio_codecs: LPCM 00000002 00\r\n" +
                            "wfd_presentation_URL: rtsp://127.0.0.1/wfd1.0/streamid=0 none\r\n" +
                            "wfd_client_rtp_ports: RTP/AVP/UDP;unicast $localRtpPort 0 mode=play\r\n"
                    writeRtsp(
                        out,
                        "SET_PARAMETER rtsp://localhost/wfd1.0 RTSP/1.0\r\n" +
                            "CSeq: 3\r\n" +
                            "Content-Type: text/parameters\r\n" +
                            "Content-Length: ${m4Body.length}\r\n\r\n$m4Body",
                    )
                    val m4Resp = readRtsp(input)
                    assertTrue(m4Resp.startLine.startsWith("RTSP/1.0 200"))
                    observedSteps.add("M4_OK")

                    // M5: Source -> Sink SET_PARAMETER wfd_trigger_method: SETUP
                    val m5Body = "wfd_trigger_method: SETUP\r\n"
                    writeRtsp(
                        out,
                        "SET_PARAMETER rtsp://localhost/wfd1.0 RTSP/1.0\r\n" +
                            "CSeq: 4\r\n" +
                            "Content-Type: text/parameters\r\n" +
                            "Content-Length: ${m5Body.length}\r\n\r\n$m5Body",
                    )
                    val m5Resp = readRtsp(input)
                    assertTrue(m5Resp.startLine.startsWith("RTSP/1.0 200"))
                    observedSteps.add("M5_OK")

                    // M6: Expect Sink -> Source SETUP
                    val m6Req = readRtsp(input)
                    assertTrue(m6Req.startLine.startsWith("SETUP rtsp://127.0.0.1/wfd1.0/streamid=0"))
                    assertTrue(m6Req.headers["transport"].orEmpty().contains("client_port=$localRtpPort"))
                    observedSteps.add("M6_SETUP")
                    writeRtsp(
                        out,
                        "RTSP/1.0 200 OK\r\n" +
                            "CSeq: ${m6Req.headers["cseq"]}\r\n" +
                            "Session: WFD-SESS-42;timeout=60\r\n" +
                            "Transport: RTP/AVP/UDP;unicast;client_port=$localRtpPort;server_port=15550\r\n\r\n",
                    )

                    // M7: Expect Sink -> Source PLAY
                    val m7Req = readRtsp(input)
                    assertTrue(m7Req.startLine.startsWith("PLAY rtsp://127.0.0.1/wfd1.0/streamid=0"))
                    assertEquals("WFD-SESS-42", m7Req.headers["session"])
                    observedSteps.add("M7_PLAY")
                    writeRtsp(
                        out,
                        "RTSP/1.0 200 OK\r\n" +
                            "CSeq: ${m7Req.headers["cseq"]}\r\n" +
                            "Session: WFD-SESS-42\r\n\r\n",
                    )

                    // M16: Source -> Sink keepalive GET_PARAMETER (empty body)
                    writeRtsp(
                        out,
                        "GET_PARAMETER rtsp://localhost/wfd1.0 RTSP/1.0\r\n" +
                            "CSeq: 5\r\n" +
                            "Session: WFD-SESS-42\r\n\r\n",
                    )
                    val m16Resp = readRtsp(input)
                    assertTrue(m16Resp.startLine.startsWith("RTSP/1.0 200"))
                    assertEquals("5", m16Resp.headers["cseq"])
                    observedSteps.add("M16_OK")

                    // Expect M13 IDR request from Sink
                    val idrReq = readRtsp(input)
                    assertTrue(idrReq.startLine.startsWith("SET_PARAMETER"))
                    assertEquals("WFD-SESS-42", idrReq.headers["session"])
                    idrReceivedOnSource.complete(idrReq.body.trim())
                    writeRtsp(
                        out,
                        "RTSP/1.0 200 OK\r\nCSeq: ${idrReq.headers["cseq"]}\r\nSession: WFD-SESS-42\r\n\r\n",
                    )

                    // Expect Sink-initiated M8 TEARDOWN
                    val teardownReq = readRtsp(input)
                    teardownReceivedOnSource.complete(teardownReq.startLine)
                    writeRtsp(
                        out,
                        "RTSP/1.0 200 OK\r\nCSeq: ${teardownReq.headers["cseq"]}\r\nSession: WFD-SESS-42\r\n\r\n",
                    )
                }
            }
        }

        val settings = AppSettings(
            maxResolution = ResolutionPreset.FHD_1080P,
            maxFps = 30,
        )
        val client = WfdRtspClient(
            sourceHost = "127.0.0.1",
            sourcePort = port,
            localRtpPort = localRtpPort,
            settings = settings,
            listener = object : WfdRtspListener {
                override fun onStreamingStarted(session: WfdNegotiatedSession) {
                    streamingStarted.complete(session)
                }

                override fun onKeepAlive() {
                    keepAliveReceived.complete(Unit)
                }

                override fun onSessionEnded(reason: String, error: Throwable?) {
                    sessionEnded.complete(reason)
                }
            },
            connectMaxDurationMs = 3000L,
            socketReadTimeoutMs = 2000,
        )

        val clientJob = launch(Dispatchers.IO) {
            client.runSession()
        }

        val negotiated = withTimeout(5000L) { streamingStarted.await() }
        assertEquals("WFD-SESS-42", negotiated.rtspSessionId)
        assertEquals("rtsp://127.0.0.1/wfd1.0/streamid=0", negotiated.presentationUrl)
        assertEquals(VideoCodec.H264, negotiated.videoFormat.codec)
        assertEquals(1920, negotiated.videoFormat.width)
        assertEquals(1080, negotiated.videoFormat.height)
        assertEquals(30, negotiated.videoFormat.fps)
        assertEquals(AudioCodec.PCM, negotiated.audioFormat.codec)
        assertEquals(48000, negotiated.audioFormat.sampleRate)

        val m3Body = withTimeout(5000L) { m3ReplyBody.await() }
        assertTrue(m3Body.contains("wfd_video_formats: ${WfdCapabilities.buildVideoFormats(settings)}"))
        assertTrue(m3Body.contains("wfd_audio_codecs: LPCM 00000003 00, AAC 00000001 00"))
        assertTrue(m3Body.contains("wfd_client_rtp_ports: RTP/AVP/UDP;unicast $localRtpPort 0 mode=play"))
        assertTrue(m3Body.contains("wfd_content_protection: none"))

        withTimeout(5000L) { keepAliveReceived.await() }

        // Trigger M13 IDR keyframe request
        assertTrue(client.requestIdr())
        assertEquals("wfd_idr_request", withTimeout(5000L) { idrReceivedOnSource.await() })

        // Trigger Sink-initiated M8 TEARDOWN
        client.sendTeardownAndClose()
        val teardownLine = withTimeout(5000L) { teardownReceivedOnSource.await() }
        assertTrue(teardownLine.startsWith("TEARDOWN rtsp://127.0.0.1/wfd1.0/streamid=0"))

        assertNotNull(withTimeout(5000L) { sessionEnded.await() })
        clientJob.join()
        serverJob.join()

        assertEquals(
            listOf("M1_OK", "M2_REQ", "M3_OK", "M4_OK", "M5_OK", "M6_SETUP", "M7_PLAY", "M16_OK"),
            observedSteps,
        )
    }

    @Test
    fun `source-initiated M5 PAUSE, PLAY, and TEARDOWN triggers work cleanly`() = runBlocking {
        val server = ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))
        val port = server.localPort
        val streamingStarted = CompletableDeferred<Unit>()
        val paused = CompletableDeferred<Unit>()
        val resumed = CompletableDeferred<Unit>()
        val ended = CompletableDeferred<String>()
        val teardownSeen = CompletableDeferred<Boolean>()

        val serverJob = launch(Dispatchers.IO) {
            server.use { srv ->
                srv.accept().use { conn ->
                    conn.soTimeout = 5000
                    val input = BufferedInputStream(conn.getInputStream())
                    val out = conn.getOutputStream()

                    // M1..M7 abbreviated valid handshake
                    writeRtsp(out, "OPTIONS * RTSP/1.0\r\nCSeq: 1\r\n\r\n")
                    readRtsp(input) // M1 resp
                    val m2 = readRtsp(input) // M2 req
                    writeRtsp(out, "RTSP/1.0 200 OK\r\nCSeq: ${m2.headers["cseq"]}\r\n\r\n")

                    val m4Body = "wfd_presentation_URL: rtsp://127.0.0.1/wfd1.0/streamid=0 none\r\n"
                    writeRtsp(
                        out,
                        "SET_PARAMETER rtsp://localhost/wfd1.0 RTSP/1.0\r\nCSeq: 2\r\nContent-Length: ${m4Body.length}\r\n\r\n$m4Body",
                    )
                    readRtsp(input) // M4 resp

                    val m5Setup = "wfd_trigger_method: SETUP\r\n"
                    writeRtsp(
                        out,
                        "SET_PARAMETER rtsp://localhost/wfd1.0 RTSP/1.0\r\nCSeq: 3\r\nContent-Length: ${m5Setup.length}\r\n\r\n$m5Setup",
                    )
                    readRtsp(input) // M5 resp

                    val m6 = readRtsp(input) // SETUP
                    writeRtsp(out, "RTSP/1.0 200 OK\r\nCSeq: ${m6.headers["cseq"]}\r\nSession: S99\r\n\r\n")

                    val m7 = readRtsp(input) // PLAY
                    writeRtsp(out, "RTSP/1.0 200 OK\r\nCSeq: ${m7.headers["cseq"]}\r\nSession: S99\r\n\r\n")

                    // M5 PAUSE trigger
                    val m5Pause = "wfd_trigger_method: PAUSE\r\n"
                    writeRtsp(
                        out,
                        "SET_PARAMETER rtsp://localhost/wfd1.0 RTSP/1.0\r\nCSeq: 4\r\nContent-Length: ${m5Pause.length}\r\n\r\n$m5Pause",
                    )
                    readRtsp(input) // 200 OK
                    val pauseReq = readRtsp(input)
                    assertTrue(pauseReq.startLine.startsWith("PAUSE"))
                    writeRtsp(out, "RTSP/1.0 200 OK\r\nCSeq: ${pauseReq.headers["cseq"]}\r\nSession: S99\r\n\r\n")

                    // M5 PLAY trigger
                    val m5Play = "wfd_trigger_method: PLAY\r\n"
                    writeRtsp(
                        out,
                        "SET_PARAMETER rtsp://localhost/wfd1.0 RTSP/1.0\r\nCSeq: 5\r\nContent-Length: ${m5Play.length}\r\n\r\n$m5Play",
                    )
                    readRtsp(input) // 200 OK
                    val playReq = readRtsp(input)
                    assertTrue(playReq.startLine.startsWith("PLAY"))
                    writeRtsp(out, "RTSP/1.0 200 OK\r\nCSeq: ${playReq.headers["cseq"]}\r\nSession: S99\r\n\r\n")

                    // M5 TEARDOWN trigger
                    val m5Td = "wfd_trigger_method: TEARDOWN\r\n"
                    writeRtsp(
                        out,
                        "SET_PARAMETER rtsp://localhost/wfd1.0 RTSP/1.0\r\nCSeq: 6\r\nContent-Length: ${m5Td.length}\r\n\r\n$m5Td",
                    )
                    readRtsp(input) // 200 OK
                    val tdReq = readRtsp(input)
                    teardownSeen.complete(tdReq.startLine.startsWith("TEARDOWN"))
                    writeRtsp(out, "RTSP/1.0 200 OK\r\nCSeq: ${tdReq.headers["cseq"]}\r\nSession: S99\r\n\r\n")
                }
            }
        }

        val client = WfdRtspClient(
            sourceHost = "127.0.0.1",
            sourcePort = port,
            localRtpPort = 19555,
            settings = AppSettings(),
            listener = object : WfdRtspListener {
                override fun onStreamingStarted(session: WfdNegotiatedSession) {
                    streamingStarted.complete(Unit)
                }

                override fun onPaused() {
                    paused.complete(Unit)
                }

                override fun onResumed() {
                    resumed.complete(Unit)
                }

                override fun onSessionEnded(reason: String, error: Throwable?) {
                    ended.complete(reason)
                }
            },
            connectMaxDurationMs = 3000L,
            socketReadTimeoutMs = 2000,
        )

        val clientJob = launch(Dispatchers.IO) { client.runSession() }

        withTimeout(5000L) { streamingStarted.await() }
        withTimeout(5000L) { paused.await() }
        withTimeout(5000L) { resumed.await() }
        assertTrue(withTimeout(5000L) { teardownSeen.await() })
        withTimeout(5000L) { ended.await() }

        clientJob.join()
        serverJob.join()
    }

    @Test
    fun `connectWithBackoff retries until delayed source server binds port`() = runBlocking {
        // Reserve a free port, close it, then re-open after 400ms to simulate Android Source delay.
        val reservedPort = ServerSocket(0, 1, InetAddress.getByName("127.0.0.1")).use { it.localPort }
        val connected = CompletableDeferred<Unit>()
        val endedCount = AtomicInteger(0)

        val delayedServerJob = launch(Dispatchers.IO) {
            delay(400L)
            ServerSocket(reservedPort, 1, InetAddress.getByName("127.0.0.1")).use { srv ->
                srv.accept().use { sock ->
                    // Keep open briefly then close
                    delay(150L)
                    sock.close()
                }
            }
        }

        val client = WfdRtspClient(
            sourceHost = "127.0.0.1",
            sourcePort = reservedPort,
            localRtpPort = 19666,
            settings = AppSettings(),
            listener = object : WfdRtspListener {
                override fun onConnected(sourceHost: String, sourcePort: Int) {
                    connected.complete(Unit)
                }

                override fun onStreamingStarted(session: WfdNegotiatedSession) = Unit

                override fun onSessionEnded(reason: String, error: Throwable?) {
                    endedCount.incrementAndGet()
                }
            },
            connectMaxDurationMs = 4000L,
            socketReadTimeoutMs = 1000,
        )

        val clientJob = launch(Dispatchers.IO) { client.runSession() }
        withTimeout(4000L) { connected.await() }
        clientJob.join()
        delayedServerJob.join()
        assertEquals(1, endedCount.get())
    }

    private fun writeRtsp(out: OutputStream, text: String) {
        out.write(text.toByteArray(Charsets.UTF_8))
        out.flush()
    }

    private fun readRtsp(input: BufferedInputStream): RawRtspMsg {
        var startLine: String
        while (true) {
            startLine = readLine(input)
            if (startLine.isNotEmpty()) break
        }
        val headers = LinkedHashMap<String, String>()
        while (true) {
            val line = readLine(input)
            if (line.isEmpty()) break
            val idx = line.indexOf(':')
            if (idx > 0) {
                headers[line.substring(0, idx).trim().lowercase(Locale.US)] =
                    line.substring(idx + 1).trim()
            }
        }
        val contentLen = headers["content-length"]?.toIntOrNull() ?: 0
        val body = if (contentLen > 0) {
            val buf = ByteArray(contentLen)
            var off = 0
            while (off < contentLen) {
                val n = input.read(buf, off, contentLen - off)
                if (n < 0) break
                off += n
            }
            String(buf, 0, off, Charsets.UTF_8)
        } else {
            ""
        }
        return RawRtspMsg(startLine, headers, body)
    }

    private fun readLine(input: BufferedInputStream): String {
        val baos = ByteArrayOutputStream()
        while (true) {
            val ch = input.read()
            if (ch == -1) break
            if (ch == '\n'.code) break
            if (ch != '\r'.code) baos.write(ch)
        }
        return baos.toString(Charsets.UTF_8.name())
    }
}
