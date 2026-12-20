package com.hinnka.mycasting.protocol.dlna

import com.hinnka.mycasting.core.bus.CastSessionManager
import com.hinnka.mycasting.core.model.MediaSource
import com.hinnka.mycasting.core.model.PlaybackCommand
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

class DlnaHttpServerEndToEndTest {

    private lateinit var testScope: CoroutineScope
    private lateinit var sessionManager: CastSessionManager
    private lateinit var volumeController: InMemoryDlnaVolumeController
    private lateinit var genaEventManager: GenaEventManager
    private lateinit var controlHandler: DlnaControlHandler
    private lateinit var server: DlnaHttpServer

    @Volatile
    private var deviceName: String = "MyCasting Test TV"

    private val testUdn = "11111111-2222-3333-4444-555555555555"
    private var port: Int = -1

    @Before
    fun setUp() {
        testScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        sessionManager = CastSessionManager(testScope)
        volumeController = InMemoryDlnaVolumeController(initialVolume = 80, initialMuted = false)

        lateinit var handlerRef: DlnaControlHandler
        genaEventManager = GenaEventManager(
            initialEventProvider = { path -> handlerRef.buildInitialEventPropertySet(path) },
            scope = testScope,
        )
        handlerRef = DlnaControlHandler(
            sessionManager = sessionManager,
            volumeController = volumeController,
            genaEventManager = genaEventManager,
            scope = testScope,
        )
        controlHandler = handlerRef

        server = DlnaHttpServer(
            udn = testUdn,
            friendlyNameProvider = { deviceName },
            soapHandler = controlHandler,
            genaEventManager = genaEventManager,
            preferredPort = 0, // Ephemeral loopback port
        )
        port = server.start()
        assertTrue(port > 0)
    }

    @After
    fun tearDown() {
        server.stop()
        genaEventManager.shutdown()
        testScope.cancel()
    }

    @Test
    fun getDescriptionAndScpdEndpoints_returnValidXml() {
        val desc = httpRequest("GET", DlnaConstants.PATH_DESCRIPTION)
        assertEquals(200, desc.statusCode)
        assertTrue(desc.body.contains("<friendlyName>MyCasting Test TV</friendlyName>"))
        assertTrue(desc.body.contains("<UDN>uuid:$testUdn</UDN>"))
        assertTrue(desc.body.contains(DlnaConstants.SERVICE_TYPE_AV_TRANSPORT))
        assertTrue(desc.body.contains(DlnaConstants.SERVICE_TYPE_RENDERING_CONTROL))
        assertTrue(desc.body.contains(DlnaConstants.SERVICE_TYPE_CONNECTION_MANAGER))

        // Dynamic friendlyName change is reflected immediately
        deviceName = "Bedroom Projector"
        val updatedDesc = httpRequest("GET", DlnaConstants.PATH_DESCRIPTION)
        assertEquals(200, updatedDesc.statusCode)
        assertTrue(updatedDesc.body.contains("<friendlyName>Bedroom Projector</friendlyName>"))

        val avtScpd = httpRequest("GET", DlnaConstants.PATH_SCPD_AV_TRANSPORT)
        assertEquals(200, avtScpd.statusCode)
        assertTrue(avtScpd.body.contains("<name>SetAVTransportURI</name>"))
        assertTrue(avtScpd.body.contains("<name>GetPositionInfo</name>"))

        val rcsScpd = httpRequest("GET", DlnaConstants.PATH_SCPD_RENDERING_CONTROL)
        assertEquals(200, rcsScpd.statusCode)
        assertTrue(rcsScpd.body.contains("<name>SetVolume</name>"))
        assertTrue(rcsScpd.body.contains("<name>GetVolumeDBRange</name>"))

        val cmScpd = httpRequest("GET", DlnaConstants.PATH_SCPD_CONNECTION_MANAGER)
        assertEquals(200, cmScpd.statusCode)
        assertTrue(cmScpd.body.contains("<name>GetProtocolInfo</name>"))

        val notFound = httpRequest("GET", "/nonexistent")
        assertEquals(404, notFound.statusCode)
    }

    @Test
    fun connectionManagerSoapActions_returnProtocolInfoAndConnections() {
        val protoInfo = soapCall(
            DlnaConstants.PATH_CONTROL_CONNECTION_MANAGER,
            DlnaConstants.SERVICE_TYPE_CONNECTION_MANAGER,
            "GetProtocolInfo",
        )
        assertEquals(200, protoInfo.statusCode)
        assertTrue(protoInfo.body.contains("video/mp4"))
        assertTrue(protoInfo.body.contains("application/vnd.apple.mpegurl"))
        assertTrue(protoInfo.body.contains("video/x-matroska"))
        assertTrue(protoInfo.body.contains("video/x-flv"))
        assertTrue(protoInfo.body.contains("audio/flac"))
        assertTrue(protoInfo.body.contains("image/jpeg"))

        val connIds = soapCall(
            DlnaConstants.PATH_CONTROL_CONNECTION_MANAGER,
            DlnaConstants.SERVICE_TYPE_CONNECTION_MANAGER,
            "GetCurrentConnectionIDs",
        )
        assertEquals(200, connIds.statusCode)
        assertTrue(connIds.body.contains("<ConnectionIDs>0</ConnectionIDs>"))

        val connInfo = soapCall(
            DlnaConstants.PATH_CONTROL_CONNECTION_MANAGER,
            DlnaConstants.SERVICE_TYPE_CONNECTION_MANAGER,
            "GetCurrentConnectionInfo",
            listOf("ConnectionID" to "0"),
        )
        assertEquals(200, connInfo.statusCode)
        assertTrue(connInfo.body.contains("<Status>OK</Status>"))
    }

    @Test
    fun fullPlaybackAndVolumeLifecycle_overLoopbackHttpSoap() {
        val signedUrl = "https://cdn.example.com/movie.m3u8?expires=1799999&token=abc%2B123&sig=xyz"
        val didl = """<DIDL-Lite xmlns="urn:schemas-upnp-org:metadata-1-0/DIDL-Lite/" xmlns:dc="http://purl.org/dc/elements/1.1/"><item id="1"><dc:title>Test Movie</dc:title><res protocolInfo="http-get:*:application/vnd.apple.mpegurl:*" duration="01:30:00">$signedUrl</res></item></DIDL-Lite>"""

        // 1. SetAVTransportURI (must return 200 OK immediately)
        val setUri = soapCall(
            DlnaConstants.PATH_CONTROL_AV_TRANSPORT,
            DlnaConstants.SERVICE_TYPE_AV_TRANSPORT,
            "SetAVTransportURI",
            listOf(
                "InstanceID" to "0",
                "CurrentURI" to signedUrl,
                "CurrentURIMetaData" to didl,
            ),
        )
        assertEquals(200, setUri.statusCode)

        // Wait briefly for async CastSession start
        waitUntil { sessionManager.state.value.activeSession != null }
        val active = sessionManager.state.value.activeSession
        assertNotNull(active)
        val media = active!!.mediaSource as MediaSource.UrlMedia
        assertEquals(signedUrl, media.url)
        assertEquals("Test Movie", media.title)
        assertEquals("application/vnd.apple.mpegurl", media.mimeType)

        // 2. Play
        val play = soapCall(
            DlnaConstants.PATH_CONTROL_AV_TRANSPORT,
            DlnaConstants.SERVICE_TYPE_AV_TRANSPORT,
            "Play",
            listOf("InstanceID" to "0", "Speed" to "1"),
        )
        assertEquals(200, play.statusCode)
        waitUntil {
            val info = soapCall(
                DlnaConstants.PATH_CONTROL_AV_TRANSPORT,
                DlnaConstants.SERVICE_TYPE_AV_TRANSPORT,
                "GetTransportInfo",
                listOf("InstanceID" to "0"),
            )
            info.body.contains("<CurrentTransportState>PLAYING</CurrentTransportState>")
        }

        // 3. GetPositionInfo (initial 00:00:00 + TrackDuration from DIDL 01:30:00)
        val posInitial = soapCall(
            DlnaConstants.PATH_CONTROL_AV_TRANSPORT,
            DlnaConstants.SERVICE_TYPE_AV_TRANSPORT,
            "GetPositionInfo",
            listOf("InstanceID" to "0"),
        )
        assertEquals(200, posInitial.statusCode)
        assertTrue(posInitial.body.contains("<Track>1</Track>"))
        assertTrue(posInitial.body.contains("<RelTime>00:00:00</RelTime>"))
        assertTrue(posInitial.body.contains("<AbsTime>00:00:00</AbsTime>"))
        assertTrue(posInitial.body.contains("<TrackDuration>01:30:00</TrackDuration>"))
        assertTrue(posInitial.body.contains(DlnaXmlUtils.xmlEscape(signedUrl)))

        // 4. Seek with REL_TIME
        val seekRel = soapCall(
            DlnaConstants.PATH_CONTROL_AV_TRANSPORT,
            DlnaConstants.SERVICE_TYPE_AV_TRANSPORT,
            "Seek",
            listOf("InstanceID" to "0", "Unit" to "REL_TIME", "Target" to "0:05:30.500"),
        )
        assertEquals(200, seekRel.statusCode)
        waitUntil { sessionManager.state.value.activeSession?.playbackState?.positionMs == 330_500L }

        val posAfterRel = soapCall(
            DlnaConstants.PATH_CONTROL_AV_TRANSPORT,
            DlnaConstants.SERVICE_TYPE_AV_TRANSPORT,
            "GetPositionInfo",
            listOf("InstanceID" to "0"),
        )
        assertTrue(posAfterRel.body.contains("<RelTime>00:05:30</RelTime>"))
        assertTrue(posAfterRel.body.contains("<AbsTime>00:05:30</AbsTime>"))

        // 5. Seek with ABS_TIME
        val seekAbs = soapCall(
            DlnaConstants.PATH_CONTROL_AV_TRANSPORT,
            DlnaConstants.SERVICE_TYPE_AV_TRANSPORT,
            "Seek",
            listOf("InstanceID" to "0", "Unit" to "ABS_TIME", "Target" to "00:12:04"),
        )
        assertEquals(200, seekAbs.statusCode)
        waitUntil { sessionManager.state.value.activeSession?.playbackState?.positionMs == 724_000L }

        val posAfterAbs = soapCall(
            DlnaConstants.PATH_CONTROL_AV_TRANSPORT,
            DlnaConstants.SERVICE_TYPE_AV_TRANSPORT,
            "GetPositionInfo",
            listOf("InstanceID" to "0"),
        )
        assertTrue(posAfterAbs.body.contains("<RelTime>00:12:04</RelTime>"))

        // Invalid seek target returns UPnP SOAP Fault 711
        val badSeek = soapCall(
            DlnaConstants.PATH_CONTROL_AV_TRANSPORT,
            DlnaConstants.SERVICE_TYPE_AV_TRANSPORT,
            "Seek",
            listOf("InstanceID" to "0", "Unit" to "REL_TIME", "Target" to "NOT_A_TIME"),
        )
        assertEquals(500, badSeek.statusCode)
        assertTrue(badSeek.body.contains("<errorCode>711</errorCode>"))

        // 6. Pause
        val pause = soapCall(
            DlnaConstants.PATH_CONTROL_AV_TRANSPORT,
            DlnaConstants.SERVICE_TYPE_AV_TRANSPORT,
            "Pause",
            listOf("InstanceID" to "0"),
        )
        assertEquals(200, pause.statusCode)
        waitUntil {
            soapCall(
                DlnaConstants.PATH_CONTROL_AV_TRANSPORT,
                DlnaConstants.SERVICE_TYPE_AV_TRANSPORT,
                "GetTransportInfo",
                listOf("InstanceID" to "0"),
            ).body.contains("<CurrentTransportState>PAUSED_PLAYBACK</CurrentTransportState>")
        }

        // 7. RenderingControl: SetVolume / GetVolume / SetMute / GetMute / GetVolumeDBRange / Presets
        val setVol = soapCall(
            DlnaConstants.PATH_CONTROL_RENDERING_CONTROL,
            DlnaConstants.SERVICE_TYPE_RENDERING_CONTROL,
            "SetVolume",
            listOf("InstanceID" to "0", "Channel" to "Master", "DesiredVolume" to "65"),
        )
        assertEquals(200, setVol.statusCode)

        val getVol = soapCall(
            DlnaConstants.PATH_CONTROL_RENDERING_CONTROL,
            DlnaConstants.SERVICE_TYPE_RENDERING_CONTROL,
            "GetVolume",
            listOf("InstanceID" to "0", "Channel" to "Master"),
        )
        assertEquals(200, getVol.statusCode)
        assertTrue(getVol.body.contains("<CurrentVolume>65</CurrentVolume>"))

        val setMute = soapCall(
            DlnaConstants.PATH_CONTROL_RENDERING_CONTROL,
            DlnaConstants.SERVICE_TYPE_RENDERING_CONTROL,
            "SetMute",
            listOf("InstanceID" to "0", "Channel" to "Master", "DesiredMute" to "1"),
        )
        assertEquals(200, setMute.statusCode)
        val getMute = soapCall(
            DlnaConstants.PATH_CONTROL_RENDERING_CONTROL,
            DlnaConstants.SERVICE_TYPE_RENDERING_CONTROL,
            "GetMute",
            listOf("InstanceID" to "0", "Channel" to "Master"),
        )
        assertTrue(getMute.body.contains("<CurrentMute>1</CurrentMute>"))

        val dbRange = soapCall(
            DlnaConstants.PATH_CONTROL_RENDERING_CONTROL,
            DlnaConstants.SERVICE_TYPE_RENDERING_CONTROL,
            "GetVolumeDBRange",
            listOf("InstanceID" to "0", "Channel" to "Master"),
        )
        assertTrue(dbRange.body.contains("<MinValue>0</MinValue>"))
        assertTrue(dbRange.body.contains("<MaxValue>100</MaxValue>"))

        val presets = soapCall(
            DlnaConstants.PATH_CONTROL_RENDERING_CONTROL,
            DlnaConstants.SERVICE_TYPE_RENDERING_CONTROL,
            "ListPresets",
            listOf("InstanceID" to "0"),
        )
        assertTrue(presets.body.contains("<CurrentPresetNameList>FactoryDefaults</CurrentPresetNameList>"))

        // 8. SetNextAVTransportURI + GetMediaInfo + DeviceCapabilities + TransportSettings
        val nextUrl = "https://cdn.example.com/ep2.mp4?part=2"
        val setNext = soapCall(
            DlnaConstants.PATH_CONTROL_AV_TRANSPORT,
            DlnaConstants.SERVICE_TYPE_AV_TRANSPORT,
            "SetNextAVTransportURI",
            listOf("InstanceID" to "0", "NextURI" to nextUrl, "NextURIMetaData" to ""),
        )
        assertEquals(200, setNext.statusCode)

        val mediaInfo = soapCall(
            DlnaConstants.PATH_CONTROL_AV_TRANSPORT,
            DlnaConstants.SERVICE_TYPE_AV_TRANSPORT,
            "GetMediaInfo",
            listOf("InstanceID" to "0"),
        )
        assertTrue(mediaInfo.body.contains("<NextURI>${DlnaXmlUtils.xmlEscape(nextUrl)}</NextURI>"))
        assertTrue(mediaInfo.body.contains("<PlayMedium>NETWORK</PlayMedium>"))

        val caps = soapCall(
            DlnaConstants.PATH_CONTROL_AV_TRANSPORT,
            DlnaConstants.SERVICE_TYPE_AV_TRANSPORT,
            "GetDeviceCapabilities",
            listOf("InstanceID" to "0"),
        )
        assertTrue(caps.body.contains("<PlayMedia>NETWORK</PlayMedia>"))

        val settingsResp = soapCall(
            DlnaConstants.PATH_CONTROL_AV_TRANSPORT,
            DlnaConstants.SERVICE_TYPE_AV_TRANSPORT,
            "GetTransportSettings",
            listOf("InstanceID" to "0"),
        )
        assertTrue(settingsResp.body.contains("<PlayMode>NORMAL</PlayMode>"))

        // 9. Stop
        val stop = soapCall(
            DlnaConstants.PATH_CONTROL_AV_TRANSPORT,
            DlnaConstants.SERVICE_TYPE_AV_TRANSPORT,
            "Stop",
            listOf("InstanceID" to "0"),
        )
        assertEquals(200, stop.statusCode)
        waitUntil { sessionManager.state.value.activeSession == null }
        assertNull(sessionManager.state.value.activeSession)

        val transportAfterStop = soapCall(
            DlnaConstants.PATH_CONTROL_AV_TRANSPORT,
            DlnaConstants.SERVICE_TYPE_AV_TRANSPORT,
            "GetTransportInfo",
            listOf("InstanceID" to "0"),
        )
        assertTrue(transportAfterStop.body.contains("<CurrentTransportState>STOPPED</CurrentTransportState>"))
    }

    @Test
    fun genaSubscribeNotifyRenewAndUnsubscribe_deliversLastChangeEvents() {
        val receivedNotifications = CopyOnWriteArrayList<ReceivedNotify>()
        val initialLatch = CountDownLatch(1)
        val updateLatch = CountDownLatch(2) // Initial SEQ=0 + SetAVTransportURI SEQ=1

        val callbackServer = ServerSocket(0)
        val callbackPort = callbackServer.localPort
        val callbackThread = Thread {
            while (!callbackServer.isClosed) {
                val sock = try {
                    callbackServer.accept()
                } catch (_: Exception) {
                    break
                }
                sock.use { client ->
                    val parsed = readIncomingHttpRequest(client)
                    if (parsed != null) {
                        receivedNotifications.add(parsed)
                        initialLatch.countDown()
                        updateLatch.countDown()
                        val ok = "HTTP/1.1 200 OK\r\nContent-Length: 0\r\nConnection: close\r\n\r\n"
                        client.getOutputStream().write(ok.toByteArray(Charsets.UTF_8))
                        client.getOutputStream().flush()
                    }
                }
            }
        }.apply {
            isDaemon = true
            start()
        }

        try {
            // 1. Initial SUBSCRIBE
            val subResp = httpRequest(
                method = "SUBSCRIBE",
                path = DlnaConstants.PATH_EVENT_AV_TRANSPORT,
                headers = mapOf(
                    "CALLBACK" to "<http://127.0.0.1:$callbackPort/gena-cb>",
                    "NT" to "upnp:event",
                    "TIMEOUT" to "Second-600",
                ),
            )
            assertEquals(200, subResp.statusCode)
            val sid = subResp.headers["sid"]
            assertNotNull(sid)
            assertTrue(sid!!.startsWith("uuid:"))
            assertEquals("Second-600", subResp.headers["timeout"])

            // Verify initial SEQ: 0 NOTIFY arrives
            assertTrue("Timed out waiting for initial GENA NOTIFY", initialLatch.await(3, TimeUnit.SECONDS))
            val first = receivedNotifications[0]
            assertEquals("NOTIFY", first.method)
            assertEquals("/gena-cb", first.path)
            assertEquals(sid, first.headers["sid"])
            assertEquals("0", first.headers["seq"])
            assertEquals("upnp:event", first.headers["nt"])
            assertEquals("upnp:propchange", first.headers["nts"])
            assertTrue(first.body.contains("<e:propertyset"))
            assertTrue(first.body.contains("TransportState"))
            assertTrue(first.body.contains("AVTransportURI"))

            // 2. Trigger state change via SetAVTransportURI -> verify SEQ: 1 NOTIFY carries new URI & state
            val targetUrl = "https://cdn.example.com/gena_test.mp4?k=1&v=2"
            val setUri = soapCall(
                DlnaConstants.PATH_CONTROL_AV_TRANSPORT,
                DlnaConstants.SERVICE_TYPE_AV_TRANSPORT,
                "SetAVTransportURI",
                listOf("InstanceID" to "0", "CurrentURI" to targetUrl, "CurrentURIMetaData" to ""),
            )
            assertEquals(200, setUri.statusCode)

            assertTrue("Timed out waiting for update GENA NOTIFY", updateLatch.await(3, TimeUnit.SECONDS))
            val second = receivedNotifications.first { it.headers["seq"] != "0" }
            assertEquals(sid, second.headers["sid"])
            assertTrue(second.body.contains("<LastChange>"))
            assertTrue(second.body.contains("TRANSITIONING"))
            assertTrue(second.body.contains("gena_test.mp4"))

            // 3. Renew subscription
            val renewResp = httpRequest(
                method = "SUBSCRIBE",
                path = DlnaConstants.PATH_EVENT_AV_TRANSPORT,
                headers = mapOf(
                    "SID" to sid,
                    "TIMEOUT" to "Second-900",
                ),
            )
            assertEquals(200, renewResp.statusCode)
            assertEquals(sid, renewResp.headers["sid"])
            assertEquals("Second-900", renewResp.headers["timeout"])

            // 4. UNSUBSCRIBE
            val unsubResp = httpRequest(
                method = "UNSUBSCRIBE",
                path = DlnaConstants.PATH_EVENT_AV_TRANSPORT,
                headers = mapOf("SID" to sid),
            )
            assertEquals(200, unsubResp.statusCode)

            // Renewal after UNSUBSCRIBE must return 412 Precondition Failed
            val staleRenew = httpRequest(
                method = "SUBSCRIBE",
                path = DlnaConstants.PATH_EVENT_AV_TRANSPORT,
                headers = mapOf("SID" to sid),
            )
            assertEquals(412, staleRenew.statusCode)
        } finally {
            callbackServer.close()
            callbackThread.join(1000)
        }
    }

    @Test
    fun chunkedTransferEncodingSoapPost_isParsedCleanly() {
        val body = buildSoapEnvelope(
            DlnaConstants.SERVICE_TYPE_RENDERING_CONTROL,
            "GetVolume",
            listOf("InstanceID" to "0", "Channel" to "Master"),
        )
        val bodyBytes = body.toByteArray(Charsets.UTF_8)
        val chunkedPayload = "${Integer.toHexString(bodyBytes.size)}\r\n$body\r\n0\r\n\r\n"

        Socket().use { socket ->
            socket.connect(InetSocketAddress("127.0.0.1", port), 3000)
            socket.soTimeout = 3000
            val rawReq = "POST ${DlnaConstants.PATH_CONTROL_RENDERING_CONTROL} HTTP/1.1\r\n" +
                "Host: 127.0.0.1:$port\r\n" +
                "Content-Type: text/xml; charset=\"utf-8\"\r\n" +
                "SOAPACTION: \"${DlnaConstants.SERVICE_TYPE_RENDERING_CONTROL}#GetVolume\"\r\n" +
                "Transfer-Encoding: chunked\r\n" +
                "Connection: close\r\n\r\n" +
                chunkedPayload
            socket.getOutputStream().write(rawReq.toByteArray(Charsets.UTF_8))
            socket.getOutputStream().flush()

            val resp = readHttpResponse(socket)
            assertEquals(200, resp.statusCode)
            assertTrue(resp.body.contains("<CurrentVolume>80</CurrentVolume>"))
        }
    }

    @Test
    fun setVolumeAndMute_avoidDoubleAttenuationAndDuplicateGenaNotify() {
        val dispatchedCommands = CopyOnWriteArrayList<PlaybackCommand>()
        sessionManager.setLocalCommandHandler { _, cmd ->
            dispatchedCommands.add(cmd)
            true
        }

        // Start an active DLNA session first
        val setUri = soapCall(
            DlnaConstants.PATH_CONTROL_AV_TRANSPORT,
            DlnaConstants.SERVICE_TYPE_AV_TRANSPORT,
            "SetAVTransportURI",
            listOf(
                "InstanceID" to "0",
                "CurrentURI" to "https://cdn.example.com/vol_test.mp4",
                "CurrentURIMetaData" to "",
            ),
        )
        assertEquals(200, setUri.statusCode)
        waitUntil { sessionManager.state.value.activeSession != null }

        // Subscribe to RenderingControl GENA events
        val received = CopyOnWriteArrayList<ReceivedNotify>()
        val expectedLatch = CountDownLatch(3) // SEQ 0 initial + 1 for SetVolume + 1 for SetMute
        val callbackServer = ServerSocket(0)
        val callbackPort = callbackServer.localPort
        val callbackThread = Thread {
            while (!callbackServer.isClosed) {
                val sock = try {
                    callbackServer.accept()
                } catch (_: Exception) {
                    break
                }
                sock.use { client ->
                    val parsed = readIncomingHttpRequest(client)
                    if (parsed != null) {
                        received.add(parsed)
                        expectedLatch.countDown()
                        val ok = "HTTP/1.1 200 OK\r\nContent-Length: 0\r\nConnection: close\r\n\r\n"
                        client.getOutputStream().write(ok.toByteArray(Charsets.UTF_8))
                        client.getOutputStream().flush()
                    }
                }
            }
        }.apply {
            isDaemon = true
            start()
        }

        try {
            val subResp = httpRequest(
                method = "SUBSCRIBE",
                path = DlnaConstants.PATH_EVENT_RENDERING_CONTROL,
                headers = mapOf(
                    "CALLBACK" to "<http://127.0.0.1:$callbackPort/rcs-cb>",
                    "NT" to "upnp:event",
                    "TIMEOUT" to "Second-300",
                ),
            )
            assertEquals(200, subResp.statusCode)
            waitUntil { received.size >= 1 }

            val setVol = soapCall(
                DlnaConstants.PATH_CONTROL_RENDERING_CONTROL,
                DlnaConstants.SERVICE_TYPE_RENDERING_CONTROL,
                "SetVolume",
                listOf("InstanceID" to "0", "Channel" to "Master", "DesiredVolume" to "50"),
            )
            assertEquals(200, setVol.statusCode)

            val setMute = soapCall(
                DlnaConstants.PATH_CONTROL_RENDERING_CONTROL,
                DlnaConstants.SERVICE_TYPE_RENDERING_CONTROL,
                "SetMute",
                listOf("InstanceID" to "0", "Channel" to "Master", "DesiredMute" to "1"),
            )
            assertEquals(200, setMute.statusCode)

            assertTrue("Expected 3 GENA notifications (initial + SetVolume + SetMute)", expectedLatch.await(3, TimeUnit.SECONDS))
            waitUntil {
                val state = sessionManager.state.value.activeSession?.playbackState
                state != null && state.volume == 0.5f && state.muted
            }

            // Give any stray duplicate async notification a moment to show up
            Thread.sleep(150)

            assertEquals(3, received.size)
            assertTrue(
                "SetVolume/SetMute must not dispatch PlaybackCommand.SetVolume/SetMute to avoid double attenuation",
                dispatchedCommands.none { it is PlaybackCommand.SetVolume || it is PlaybackCommand.SetMute },
            )
        } finally {
            callbackServer.close()
            callbackThread.join(1000)
        }
    }

    // ---- Test HTTP Helpers ----

    private data class SimpleHttpResponse(
        val statusCode: Int,
        val headers: Map<String, String>,
        val body: String,
    )

    private data class ReceivedNotify(
        val method: String,
        val path: String,
        val headers: Map<String, String>,
        val body: String,
    )

    private fun soapCall(
        controlPath: String,
        serviceType: String,
        action: String,
        args: List<Pair<String, String>> = emptyList(),
    ): SimpleHttpResponse {
        val body = buildSoapEnvelope(serviceType, action, args)
        return httpRequest(
            method = "POST",
            path = controlPath,
            headers = mapOf(
                "Content-Type" to "text/xml; charset=\"utf-8\"",
                "SOAPACTION" to "\"$serviceType#$action\"",
            ),
            body = body,
        )
    }

    private fun buildSoapEnvelope(
        serviceType: String,
        action: String,
        args: List<Pair<String, String>>,
    ): String {
        val argsXml = args.joinToString("") { (k, v) -> "<$k>${DlnaXmlUtils.xmlEscape(v)}</$k>" }
        return """<?xml version="1.0" encoding="utf-8"?>
<s:Envelope xmlns:s="http://schemas.xmlsoap.org/soap/envelope/" s:encodingStyle="http://schemas.xmlsoap.org/soap/encoding/">
  <s:Body>
    <u:$action xmlns:u="$serviceType">$argsXml</u:$action>
  </s:Body>
</s:Envelope>"""
    }

    private fun httpRequest(
        method: String,
        path: String,
        headers: Map<String, String> = emptyMap(),
        body: String = "",
    ): SimpleHttpResponse {
        val bodyBytes = body.toByteArray(Charsets.UTF_8)
        Socket().use { socket ->
            socket.connect(InetSocketAddress("127.0.0.1", port), 3000)
            socket.soTimeout = 3000
            val req = buildString {
                append("$method $path HTTP/1.1\r\n")
                append("Host: 127.0.0.1:$port\r\n")
                for ((k, v) in headers) {
                    append("$k: $v\r\n")
                }
                if (bodyBytes.isNotEmpty() || method == "POST") {
                    append("Content-Length: ${bodyBytes.size}\r\n")
                }
                append("Connection: close\r\n\r\n")
            }
            val out = socket.getOutputStream()
            out.write(req.toByteArray(Charsets.UTF_8))
            if (bodyBytes.isNotEmpty()) out.write(bodyBytes)
            out.flush()
            return readHttpResponse(socket)
        }
    }

    private fun readHttpResponse(socket: Socket): SimpleHttpResponse {
        val input = BufferedInputStream(socket.getInputStream())
        val statusLine = readLine(input) ?: error("Empty HTTP response")
        val statusCode = statusLine.split(' ')[1].toInt()
        val headers = mutableMapOf<String, String>()
        while (true) {
            val line = readLine(input) ?: break
            if (line.isEmpty()) break
            val idx = line.indexOf(':')
            if (idx > 0) {
                headers[line.substring(0, idx).trim().lowercase()] = line.substring(idx + 1).trim()
            }
        }
        val contentLength = headers["content-length"]?.toIntOrNull() ?: 0
        val bodyBytes = if (contentLength > 0) readExact(input, contentLength) else ByteArray(0)
        return SimpleHttpResponse(statusCode, headers, String(bodyBytes, Charsets.UTF_8))
    }

    private fun readIncomingHttpRequest(socket: Socket): ReceivedNotify? {
        val input = BufferedInputStream(socket.getInputStream())
        val reqLine = readLine(input) ?: return null
        val parts = reqLine.split(' ')
        if (parts.size < 2) return null
        val headers = mutableMapOf<String, String>()
        while (true) {
            val line = readLine(input) ?: break
            if (line.isEmpty()) break
            val idx = line.indexOf(':')
            if (idx > 0) {
                headers[line.substring(0, idx).trim().lowercase()] = line.substring(idx + 1).trim()
            }
        }
        val contentLength = headers["content-length"]?.toIntOrNull() ?: 0
        val bodyBytes = if (contentLength > 0) readExact(input, contentLength) else ByteArray(0)
        return ReceivedNotify(parts[0], parts[1], headers, String(bodyBytes, Charsets.UTF_8))
    }

    private fun readLine(input: BufferedInputStream): String? {
        val out = ByteArrayOutputStream()
        var b = input.read()
        if (b == -1) return null
        while (b != -1) {
            if (b == '\n'.code) break
            if (b != '\r'.code) out.write(b)
            b = input.read()
        }
        return out.toString(Charsets.ISO_8859_1.name())
    }

    private fun readExact(input: BufferedInputStream, length: Int): ByteArray {
        val buf = ByteArray(length)
        var off = 0
        while (off < length) {
            val n = input.read(buf, off, length - off)
            if (n == -1) break
            off += n
        }
        return buf
    }

    private fun waitUntil(timeoutMs: Long = 3_000L, condition: () -> Boolean) {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            if (condition()) return
            Thread.sleep(20)
        }
        assertTrue("Condition not met within ${timeoutMs}ms", condition())
    }
}
