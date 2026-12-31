package com.hinnka.mycasting.protocol.lelink

import com.hinnka.mycasting.core.model.CastProtocol
import com.hinnka.mycasting.core.bus.ProtocolRegistry
import com.hinnka.mycasting.protocol.airplay.PlistCodec
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.ByteBuffer
import java.nio.ByteOrder

class LelinkProtocolCodecTest {

    private val advertisement = LelinkProtocol.Advertisement(
        deviceName = "客厅电视",
        ip = "192.168.1.25",
        controlPort = 52245,
        mirrorPort = 40105,
        macAddress = "02:AA:BB:CC:DD:EE",
        uuid = "stable-test-uuid",
        width = 1920,
        height = 1080,
    )

    @Test
    fun `discovery envelope and JSON expose every field Lebo receivers advertise`() {
        val envelope = LelinkProtocol.buildDiscoveryEnvelope(advertisement)
        val text = String(envelope, Charsets.UTF_8)
        // Probe magic is PTBL, but the receiver reply magic consumed by real senders is LBTP.
        assertTrue(text.startsWith("magic-number:LBTP\r\nxor-key:0000\r\n{"))
        assertTrue(text.endsWith("}\r\n"))

        val parsed = LelinkProtocol.parseDiscoveryMessage(envelope)
        assertNotNull(parsed)
        assertEquals("", parsed!!.type)
        assertEquals("客厅电视", parsed.fields["devicename"])
        assertEquals("192.168.1.25", parsed.fields["deviceip"])
        assertEquals(52245L, parsed.fields["lelinkport"])
        assertEquals(52245L, parsed.fields["port"])
        assertEquals(52245L, parsed.fields["airplay"])
        assertEquals(52245L, parsed.fields["raop"])
        assertEquals("40105", parsed.fields["mirror"])
        // vv=="2" is the sole V2 selector; an absent member is the legacy record.
        assertFalse(parsed.fields.containsKey("vv"))
        assertEquals("5.0.1", parsed.fields["channel"])
        assertEquals("02AABBCCDDEE", parsed.fields["deviceid"])
        assertEquals("02:AA:BB:CC:DD:EE", parsed.fields["devicemac"])
        assertEquals("stable-test-uuid", parsed.fields["u"])
    }

    @Test
    fun `real sender search parses and non-PTBL or malformed datagrams are ignored`() {
        val search = (
            "magic-number:PTBL\r\n" +
                "xor-key:0000\r\n" +
                "{\"type\":\"search\",\"ver\":\"31899\",\"sign\":\"\",\"md5\":\"\"}"
            ).toByteArray()
        val parsed = LelinkProtocol.parseDiscoveryMessage(search)
        assertEquals("search", parsed?.type)
        assertEquals("31899", parsed?.fields?.get("ver"))

        assertEquals(null, LelinkProtocol.parseDiscoveryMessage("LBTP\r\n0000{}".toByteArray()))
        assertEquals(null, LelinkProtocol.parseDiscoveryMessage("magic-number:PTBL\r\n{bad".toByteArray()))
    }

    @Test
    fun `mDNS TXT has stable identity and both Lelink control and data ports`() {
        val txt = LelinkProtocol.buildTxtRecords(advertisement)
        assertEquals("52245", txt["lelinkport"])
        assertEquals("40105", txt["mirror"])
        assertEquals("52245", txt["raop"])
        assertEquals("52245", txt["airplay"])
        assertFalse(txt.containsKey("vv"))
        assertEquals("stable-test-uuid", txt["u"])
        assertEquals("02:AA:BB:CC:DD:EE", txt["devicemac"])
        assertEquals("客厅电视", txt["devicename"])
        assertEquals("5.0.1", txt["channel"])
        LelinkMdnsAdvertiser.validateTxtRecords(txt)
        assertEquals("客厅电视", LelinkMdnsAdvertiser.sanitizeInstanceName(" 客厅电视. "))
        assertTrue(LelinkMdnsAdvertiser.sanitizeHostName("客厅电视", advertisement.macCompact).startsWith("lelink-"))
    }

    @Test
    fun `send_videoInfo parses JSON headers and clock start positions`() {
        val body = (
            "{\"playUrl\":\"https://cdn.example.com/show.m3u8?token=abc\"," +
                "\"urlId\":\"video-42\",\"mStartPosition\":\"00:01:30.500\"," +
                "\"header\":\"{\\\"Referer\\\":\\\"https://example.com/\\\",\\\"User-Agent\\\":\\\"LeboTest\\\",\\\"Host\\\":\\\"evil\\\",\\\"X-Token\\\":\\\"a,b\\\"}\"}"
            ).toByteArray()
        val request = LelinkProtocol.parseSendVideoInfoBody(body)
        assertNotNull(request)
        assertEquals("https://cdn.example.com/show.m3u8?token=abc", request!!.url)
        assertEquals("video-42", request.mediaId)
        assertEquals(90_500L, request.startPositionMs)
        assertEquals("https://example.com/", request.headers["Referer"])
        assertEquals("LeboTest", request.headers["User-Agent"])
        assertEquals("a,b", request.headers["X-Token"])
        assertFalse(request.headers.containsKey("Host"))
    }

    @Test
    fun `send_videoInfo accepts header objects and raw header lines`() {
        val objectBody = (
            "{\"url\":\"http://example.com/a.mp4\",\"urlID\":99,\"startPosition\":12.5," +
                "\"header\":{\"Referer\":[\"https://a.example\",\"https://b.example\"],\"Cookie\":\"k=v\",\"Connection\":\"keep-alive\"}}"
            ).toByteArray()
        val objectRequest = LelinkProtocol.parseSendVideoInfoBody(objectBody)!!
        assertEquals(99, objectRequest.mediaId.toInt())
        assertEquals(12_500L, objectRequest.startPositionMs)
        assertEquals("https://a.example https://b.example", objectRequest.headers["Referer"])
        assertEquals("k=v", objectRequest.headers["Cookie"])
        assertFalse(objectRequest.headers.containsKey("Connection"))

        val lineBody = (
            "{\"playUrl\":\"http://example.com/b.mp4\"," +
                "\"header\":\"Referer: https://ref.example\\r\\nX-Custom: value\\r\\n\"}"
            ).toByteArray()
        val lineRequest = LelinkProtocol.parseSendVideoInfoBody(lineBody)!!
        assertEquals("https://ref.example", lineRequest.headers["Referer"])
        assertEquals("value", lineRequest.headers["X-Custom"])
    }

    @Test
    fun `play text parameters parse content location case insensitively`() {
        val body = (
            "Content-Location: http://example.com/video.mp4?x=1&y=2\r\n" +
                "Start-Position: 42.25\r\n" +
                "Content-URLID: abc-123\r\n"
            ).toByteArray()
        val request = LelinkProtocol.parsePlayRequestBody(body)!!
        assertEquals("http://example.com/video.mp4?x=1&y=2", request.url)
        assertEquals(42_250L, request.startPositionMs)
        assertEquals("abc-123", request.mediaId)
        assertEquals(null, LelinkProtocol.parsePlayRequestBody("Start-Position: 1".toByteArray()))
    }

    @Test
    fun `XML plist responses carry the fields Lelink senders read`() {
        val serverInfo = LelinkProtocol.buildServerInfoPlist(advertisement)
        val serverMap = PlistCodec.decodeXml(serverInfo) as Map<*, *>
        assertEquals("客厅电视", serverMap["name"])
        assertEquals("PrismCast", serverMap["model"])
        assertEquals(0L, serverMap["vv"])
        assertEquals("02AABBCCDDEE", serverMap["deviceid"])

        val snapshot = LelinkProtocol.PlaybackSnapshot(
            state = "playing",
            mediaId = "video-42",
            positionMs = 5_000,
            durationMs = 60_000,
            volumePercent = 70,
        )
        val playback = PlistCodec.decodeXml(LelinkProtocol.buildPlaybackInfoPlist(snapshot)) as Map<*, *>
        assertEquals(60L, playback["duration"])
        assertEquals(5L, playback["position"])
        assertEquals("video-42", playback["uuid"])
        assertEquals("video-42", playback["playid"])
        assertEquals("playing", playback["state"])

        val scrub = String(LelinkProtocol.buildScrubResponse(snapshot), Charsets.US_ASCII)
        assertEquals("duration: 60.000\r\nposition: 5.000\r\n", scrub)

        val v2 = PlistCodec.decodeXml(LelinkProtocol.buildV2CompatibilityInfoPlist(advertisement)) as Map<*, *>
        assertEquals(223L, v2["features"])
        assertEquals(2L, v2["mst"])
        assertTrue((v2["displays"] as List<*>).isNotEmpty())
    }

    @Test
    fun `default registry now includes Lelink alongside existing protocols`() {
        val protocols = ProtocolRegistry.defaultFactories().map { it.protocol }
        assertTrue(CastProtocol.LELINK in protocols)
        assertTrue(CastProtocol.DLNA in protocols)
        assertTrue(CastProtocol.AIRPLAY in protocols)
        assertTrue(CastProtocol.LAN_MIRROR in protocols)
        assertTrue(CastProtocol.MIRACAST in protocols)
    }

    @Test
    fun `LELINK enum is stable for persisted service routing`() {
        assertEquals("乐播 Lelink", CastProtocol.LELINK.displayName)
    }
}
