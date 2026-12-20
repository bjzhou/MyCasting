package com.hinnka.mycasting.sender.discovery

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test
import java.nio.charset.StandardCharsets

class LanDiscoveryParserTest {

    @Test
    fun parsesValidUdpDiscoveryJson() {
        val json = """
            {"ver":1,"id":"a1b2c3d4","name":"客厅投影仪 TV","ip":"192.168.1.50","port":7237,"maxW":1920,"maxH":1080,"maxFps":60,"codecs":"h264,hevc","audio":"bt"}
        """.trimIndent()

        val receiver = LanDiscoveryParser.parseUdpResponse(json, fallbackIp = "192.168.1.99", nowMs = 1_000L)
        assertNotNull(receiver)
        receiver!!
        assertEquals("a1b2c3d4", receiver.id)
        assertEquals("客厅投影仪 TV", receiver.name)
        assertEquals("192.168.1.50", receiver.ip)
        assertEquals(7237, receiver.port)
        assertEquals(1920, receiver.maxW)
        assertEquals(1080, receiver.maxH)
        assertEquals(60, receiver.maxFps)
        assertEquals(listOf("h264", "hevc"), receiver.codecs)
        assertEquals("bt", receiver.audio)
        assertEquals(DiscoverySource.UDP, receiver.source)
    }

    @Test
    fun fallsBackToPacketIpWhenJsonIpIsBlank() {
        val json = """{"ver":1,"id":"tv01","name":"卧室 TV","ip":"","port":7237,"maxW":1280,"maxH":720,"maxFps":30,"codecs":"h264","audio":"bt"}"""
        val receiver = LanDiscoveryParser.parseUdpResponse(json, fallbackIp = "10.0.0.42", nowMs = 2_000L)
        assertNotNull(receiver)
        assertEquals("10.0.0.42", receiver!!.ip)
        assertEquals(1280, receiver.maxW)
        assertEquals(720, receiver.maxH)
        assertEquals(30, receiver.maxFps)
    }

    @Test
    fun rejectsInvalidVersionOrMalformedUdpJson() {
        assertNull(LanDiscoveryParser.parseUdpResponse("""{"ver":2,"ip":"192.168.1.2","port":7237}""", "192.168.1.2", 10L))
        assertNull(LanDiscoveryParser.parseUdpResponse("""{"ver":1,"ip":"192.168.1.2","port":99999}""", "192.168.1.2", 10L))
        assertNull(LanDiscoveryParser.parseUdpResponse("not json", "192.168.1.2", 10L))
    }

    @Test
    fun parsesNsdTxtAttributes() {
        val attrs = mapOf(
            "ver" to "1".toByteArray(StandardCharsets.UTF_8),
            "name" to "MyCasting TV".toByteArray(StandardCharsets.UTF_8),
            "maxW" to "1920".toByteArray(StandardCharsets.UTF_8),
            "maxH" to "1080".toByteArray(StandardCharsets.UTF_8),
            "maxFps" to "60".toByteArray(StandardCharsets.UTF_8),
            "codecs" to "h264".toByteArray(StandardCharsets.UTF_8),
            "audio" to "bt".toByteArray(StandardCharsets.UTF_8),
            "id" to "deadbeef".toByteArray(StandardCharsets.UTF_8)
        )
        val parsed = LanDiscoveryParser.parseNsdAttributes(
            serviceName = "MyCasting_TV",
            hostIp = "192.168.31.88",
            port = 7237,
            attributes = attrs,
            nowMs = 5_000L
        )
        assertNotNull(parsed)
        parsed!!
        assertEquals("deadbeef", parsed.id)
        assertEquals("MyCasting TV", parsed.name)
        assertEquals("192.168.31.88", parsed.ip)
        assertEquals(7237, parsed.port)
        assertEquals(DiscoverySource.MDNS, parsed.source)
    }

    @Test
    fun parsesManualEndpointWithAndWithoutPort() {
        val defaultPort = LanDiscoveryParser.parseManualEndpoint("192.168.1.50")
        assertNotNull(defaultPort)
        assertEquals("192.168.1.50", defaultPort!!.ip)
        assertEquals(7237, defaultPort.port)

        val customPort = LanDiscoveryParser.parseManualEndpoint("192.168.1.50:8123")
        assertNotNull(customPort)
        assertEquals("192.168.1.50", customPort!!.ip)
        assertEquals(8123, customPort.port)

        assertNull(LanDiscoveryParser.parseManualEndpoint(""))
        assertNull(LanDiscoveryParser.parseManualEndpoint("192.168.1.50:0"))
        assertNull(LanDiscoveryParser.parseManualEndpoint("192.168.1.50:abc"))
        assertNull(LanDiscoveryParser.parseManualEndpoint("bad host name"))
    }

    @Test
    fun deduplicatesMdnsAndUdpByIdAndEndpointAndPrunesStale() {
        val dedup = ReceiverDeduplicator(expiryMs = 10_000L)

        val fromMdns = DiscoveredReceiver(
            id = "A1B2C3D4",
            name = "客厅 TV",
            ip = "192.168.1.50",
            port = 7237,
            source = DiscoverySource.MDNS,
            lastSeenMs = 1_000L
        )
        val fromUdp = DiscoveredReceiver(
            id = "a1b2c3d4",
            name = "客厅 TV",
            ip = "192.168.1.50",
            port = 7237,
            source = DiscoverySource.UDP,
            lastSeenMs = 2_000L
        )
        val secondTvNoId = DiscoveredReceiver(
            id = "",
            name = "卧室投影仪",
            ip = "192.168.1.60",
            port = 7237,
            source = DiscoverySource.UDP,
            lastSeenMs = 3_000L
        )
        val secondTvWithIdSameEndpoint = DiscoveredReceiver(
            id = "ff001122",
            name = "卧室投影仪",
            ip = "192.168.1.60",
            port = 7237,
            source = DiscoverySource.MDNS,
            lastSeenMs = 4_000L
        )

        dedup.upsert(fromMdns)
        assertEquals(1, dedup.upsert(fromUdp).size)
        assertEquals(2, dedup.upsert(secondTvNoId).size)

        val merged = dedup.upsert(secondTvWithIdSameEndpoint)
        assertEquals(2, merged.size)
        val bedroom = merged.first { it.ip == "192.168.1.60" }
        assertEquals("ff001122", bedroom.id)

        // At t=12500: first TV (lastSeen=2000, age=10500 > 10000) pruned, bedroom (lastSeen=4000, age=8500) kept
        val afterPrune = dedup.pruneStale(nowMs = 12_500L)
        assertEquals(1, afterPrune.size)
        assertEquals("192.168.1.60", afterPrune[0].ip)
    }
}
