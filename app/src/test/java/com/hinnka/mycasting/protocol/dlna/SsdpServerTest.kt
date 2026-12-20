package com.hinnka.mycasting.protocol.dlna

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SsdpServerTest {

    private val testUdn = "12345678-1234-5678-90ab-cdef12345678"
    private val testLocation = "http://192.168.1.50:49152/description.xml"

    @Test
    fun parseMSearchRequest_validQuery_extractsStMxAndMan() {
        val raw = "M-SEARCH * HTTP/1.1\r\n" +
            "HOST: 239.255.255.250:1900\r\n" +
            "MAN: \"ssdp:discover\"\r\n" +
            "MX: 3\r\n" +
            "ST: urn:schemas-upnp-org:device:MediaRenderer:1\r\n" +
            "\r\n"

        val parsed = SsdpServer.parseMSearchRequest(raw)
        assertNotNull(parsed)
        assertEquals(DlnaConstants.DEVICE_TYPE_MEDIA_RENDERER, parsed!!.st)
        assertEquals(3, parsed.mxSeconds)
        assertEquals("\"ssdp:discover\"", parsed.man)
    }

    @Test
    fun parseMSearchRequest_clampsMxAndIgnoresNotifyOrInvalidMan() {
        val notify = "NOTIFY * HTTP/1.1\r\nHOST: 239.255.255.250:1900\r\nNT: upnp:rootdevice\r\n\r\n"
        assertNull(SsdpServer.parseMSearchRequest(notify))

        val badMan = "M-SEARCH * HTTP/1.1\r\nMAN: \"wrong\"\r\nST: ssdp:all\r\n\r\n"
        assertNull(SsdpServer.parseMSearchRequest(badMan))

        val hugeMx = "M-SEARCH * HTTP/1.1\r\nMAN: \"ssdp:discover\"\r\nmx: 99\r\nst: ssdp:all\r\n\r\n"
        val parsed = SsdpServer.parseMSearchRequest(hugeMx)
        assertNotNull(parsed)
        assertEquals(5, parsed!!.mxSeconds)
        assertEquals("ssdp:all", parsed.st)
    }

    @Test
    fun resolveMatchingTargets_matchesAllRequiredStTargets() {
        val all = SsdpServer.resolveMatchingTargets("ssdp:all", testUdn)
        assertEquals(6, all.size)
        assertTrue(all.contains(DlnaConstants.NT_ROOT_DEVICE))
        assertTrue(all.contains("uuid:$testUdn"))
        assertTrue(all.contains(DlnaConstants.DEVICE_TYPE_MEDIA_RENDERER))
        assertTrue(all.contains(DlnaConstants.SERVICE_TYPE_AV_TRANSPORT))
        assertTrue(all.contains(DlnaConstants.SERVICE_TYPE_RENDERING_CONTROL))
        assertTrue(all.contains(DlnaConstants.SERVICE_TYPE_CONNECTION_MANAGER))

        assertEquals(
            listOf(DlnaConstants.NT_ROOT_DEVICE),
            SsdpServer.resolveMatchingTargets("upnp:rootdevice", testUdn),
        )
        assertEquals(
            listOf("uuid:$testUdn"),
            SsdpServer.resolveMatchingTargets("uuid:$testUdn", testUdn),
        )
        assertEquals(
            listOf(DlnaConstants.DEVICE_TYPE_MEDIA_RENDERER),
            SsdpServer.resolveMatchingTargets(DlnaConstants.DEVICE_TYPE_MEDIA_RENDERER, testUdn),
        )
        assertEquals(
            listOf(DlnaConstants.SERVICE_TYPE_AV_TRANSPORT),
            SsdpServer.resolveMatchingTargets(DlnaConstants.SERVICE_TYPE_AV_TRANSPORT, testUdn),
        )
        assertEquals(
            listOf(DlnaConstants.SERVICE_TYPE_RENDERING_CONTROL),
            SsdpServer.resolveMatchingTargets(DlnaConstants.SERVICE_TYPE_RENDERING_CONTROL, testUdn),
        )
        assertEquals(
            listOf(DlnaConstants.SERVICE_TYPE_CONNECTION_MANAGER),
            SsdpServer.resolveMatchingTargets(DlnaConstants.SERVICE_TYPE_CONNECTION_MANAGER, testUdn),
        )
        assertTrue(
            SsdpServer.resolveMatchingTargets("urn:schemas-upnp-org:device:InternetGatewayDevice:1", testUdn).isEmpty(),
        )
    }

    @Test
    fun formatUsn_formatsUuidTargetWithoutDoubleColons() {
        assertEquals("uuid:$testUdn", SsdpServer.formatUsn(testUdn, "uuid:$testUdn"))
        assertEquals(
            "uuid:$testUdn::urn:schemas-upnp-org:device:MediaRenderer:1",
            SsdpServer.formatUsn(testUdn, DlnaConstants.DEVICE_TYPE_MEDIA_RENDERER),
        )
        assertEquals(
            "uuid:$testUdn::upnp:rootdevice",
            SsdpServer.formatUsn("uuid:$testUdn", DlnaConstants.NT_ROOT_DEVICE),
        )
    }

    @Test
    fun buildMSearchResponse_containsRequiredHeadersAndLocation() {
        val response = SsdpServer.buildMSearchResponse(
            st = DlnaConstants.SERVICE_TYPE_AV_TRANSPORT,
            udn = testUdn,
            location = testLocation,
            date = "Sun, 20 Dec 2026 09:00:00 GMT",
            bootId = 42,
            configId = 2,
        )

        assertTrue(response.startsWith("HTTP/1.1 200 OK\r\n"))
        assertTrue(response.contains("CACHE-CONTROL: max-age=1800\r\n"))
        assertTrue(response.contains("DATE: Sun, 20 Dec 2026 09:00:00 GMT\r\n"))
        assertTrue(response.contains("EXT:\r\n"))
        assertTrue(response.contains("LOCATION: $testLocation\r\n"))
        assertTrue(response.contains("ST: ${DlnaConstants.SERVICE_TYPE_AV_TRANSPORT}\r\n"))
        assertTrue(response.contains("USN: uuid:$testUdn::${DlnaConstants.SERVICE_TYPE_AV_TRANSPORT}\r\n"))
        assertTrue(response.contains("BOOTID.UPNP.ORG: 42\r\n"))
        assertTrue(response.contains("CONFIGID.UPNP.ORG: 2\r\n"))
        assertTrue(response.endsWith("\r\n\r\n"))
    }

    @Test
    fun buildNotifyAliveAndByeBye_formatCorrectly() {
        val alive = SsdpServer.buildNotifyAlive(
            nt = DlnaConstants.NT_ROOT_DEVICE,
            udn = testUdn,
            location = testLocation,
        )
        assertTrue(alive.startsWith("NOTIFY * HTTP/1.1\r\n"))
        assertTrue(alive.contains("HOST: 239.255.255.250:1900\r\n"))
        assertTrue(alive.contains("LOCATION: $testLocation\r\n"))
        assertTrue(alive.contains("NT: upnp:rootdevice\r\n"))
        assertTrue(alive.contains("NTS: ssdp:alive\r\n"))
        assertTrue(alive.contains("USN: uuid:$testUdn::upnp:rootdevice\r\n"))

        val byebye = SsdpServer.buildNotifyByeBye(
            nt = "uuid:$testUdn",
            udn = testUdn,
        )
        assertTrue(byebye.startsWith("NOTIFY * HTTP/1.1\r\n"))
        assertTrue(byebye.contains("NT: uuid:$testUdn\r\n"))
        assertTrue(byebye.contains("NTS: ssdp:byebye\r\n"))
        assertTrue(byebye.contains("USN: uuid:$testUdn\r\n"))
    }
}
