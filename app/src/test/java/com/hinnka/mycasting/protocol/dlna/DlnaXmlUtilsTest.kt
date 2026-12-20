package com.hinnka.mycasting.protocol.dlna

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class DlnaXmlUtilsTest {

    @Test
    fun xmlUnescapeOnce_preservesSignedQueryTokensAndDoesNotDoubleUnescape() {
        val escapedUrl =
            "https://upos-sz-mirror.bilivideo.com/v.m3u8?e=1760000000&amp;uipk=5&amp;sign=abc%2Bdef%3D%3D&amp;tag=a%26b"
        val unescaped = DlnaXmlUtils.xmlUnescapeOnce(escapedUrl)
        assertEquals(
            "https://upos-sz-mirror.bilivideo.com/v.m3u8?e=1760000000&uipk=5&sign=abc%2Bdef%3D%3D&tag=a%26b",
            unescaped,
        )

        // Single-pass guarantee: &amp;lt; becomes &lt;, NOT <
        assertEquals("&lt;tag&gt;", DlnaXmlUtils.xmlUnescapeOnce("&amp;lt;tag&amp;gt;"))
        // Numeric character references
        assertEquals("A&B", DlnaXmlUtils.xmlUnescapeOnce("&#65;&#x26;B"))
    }

    @Test
    fun parseSoapRequest_extractsSetAVTransportUriPreservingSignedUrl() {
        val soapXml = """<?xml version="1.0" encoding="utf-8"?>
<s:Envelope xmlns:s="http://schemas.xmlsoap.org/soap/envelope/" s:encodingStyle="http://schemas.xmlsoap.org/soap/encoding/">
  <s:Body>
    <u:SetAVTransportURI xmlns:u="urn:schemas-upnp-org:service:AVTransport:1">
      <InstanceID>0</InstanceID>
      <CurrentURI>https://cdn.example.com/stream.m3u8?expires=99999&amp;token=a%2Bb%3Dc&amp;hd=1</CurrentURI>
      <CurrentURIMetaData>&lt;DIDL-Lite xmlns="urn:schemas-upnp-org:metadata-1-0/DIDL-Lite/" xmlns:dc="http://purl.org/dc/elements/1.1/" xmlns:upnp="urn:schemas-upnp-org:metadata-1-0/upnp/"&gt;&lt;item id="1"&gt;&lt;dc:title&gt;Episode 1 &amp;amp; 2&lt;/dc:title&gt;&lt;upnp:class&gt;object.item.videoItem&lt;/upnp:class&gt;&lt;res protocolInfo="http-get:*:application/vnd.apple.mpegurl:*" duration="00:42:15"&gt;https://cdn.example.com/stream.m3u8&lt;/res&gt;&lt;/item&gt;&lt;/DIDL-Lite&gt;</CurrentURIMetaData>
    </u:SetAVTransportURI>
  </s:Body>
</s:Envelope>"""

        val req = DlnaXmlUtils.parseSoapRequest(
            soapActionHeader = "\"urn:schemas-upnp-org:service:AVTransport:1#SetAVTransportURI\"",
            xmlBody = soapXml,
        )
        assertNotNull(req)
        assertEquals(DlnaConstants.SERVICE_TYPE_AV_TRANSPORT, req!!.serviceType)
        assertEquals("SetAVTransportURI", req.actionName)
        assertEquals("0", req.arguments["InstanceID"])
        assertEquals(
            "https://cdn.example.com/stream.m3u8?expires=99999&token=a%2Bb%3Dc&hd=1",
            req.arguments["CurrentURI"],
        )

        val didl = DlnaXmlUtils.parseDidlLiteMetadata(req.arguments["CurrentURIMetaData"])
        assertEquals("Episode 1 & 2", didl.title)
        assertEquals("application/vnd.apple.mpegurl", didl.mimeType)
        assertEquals((42 * 60 + 15) * 1000L, didl.durationMs)
        assertFalse(didl.isImage)
    }

    @Test
    fun parseDidlLiteMetadata_detectsImageItem() {
        val didlXml = """<DIDL-Lite xmlns="urn:schemas-upnp-org:metadata-1-0/DIDL-Lite/" xmlns:dc="http://purl.org/dc/elements/1.1/" xmlns:upnp="urn:schemas-upnp-org:metadata-1-0/upnp/">
            <item id="img1">
                <dc:title>Vacation Photo</dc:title>
                <dc:creator>Alice</dc:creator>
                <upnp:class>object.item.imageItem.photo</upnp:class>
                <res protocolInfo="http-get:*:image/jpeg:*">http://192.168.1.10/pic.jpg</res>
            </item>
        </DIDL-Lite>"""

        val didl = DlnaXmlUtils.parseDidlLiteMetadata(didlXml)
        assertEquals("Vacation Photo", didl.title)
        assertEquals("Alice", didl.artist)
        assertEquals("image/jpeg", didl.mimeType)
        assertTrue(didl.isImage)
    }

    @Test
    fun formatDuration_alwaysStrictZeroPaddedHhMmSs() {
        assertEquals("00:00:00", DlnaXmlUtils.formatDuration(-1000L))
        assertEquals("00:00:00", DlnaXmlUtils.formatDuration(0L))
        assertEquals("00:00:05", DlnaXmlUtils.formatDuration(5_400L))
        assertEquals("00:04:12", DlnaXmlUtils.formatDuration(252_000L))
        assertEquals("01:23:45", DlnaXmlUtils.formatDuration((3600 + 23 * 60 + 45) * 1000L))
        assertEquals("102:05:09", DlnaXmlUtils.formatDuration((102 * 3600 + 5 * 60 + 9) * 1000L))
    }

    @Test
    fun parseTimeToMs_supportsStandardAndFractionalSeekFormats() {
        assertEquals(0L, DlnaXmlUtils.parseTimeToMs("00:00:00"))
        assertEquals(252_000L, DlnaXmlUtils.parseTimeToMs("0:04:12"))
        assertEquals(5_025_500L, DlnaXmlUtils.parseTimeToMs("01:23:45.5"))
        assertEquals(5_025_123L, DlnaXmlUtils.parseTimeToMs("1:23:45.123"))
        assertEquals(90_000L, DlnaXmlUtils.parseTimeToMs("+00:01:30"))
        assertEquals(125_000L, DlnaXmlUtils.parseTimeToMs("02:05"))
        assertEquals(61_000L, DlnaXmlUtils.parseTimeToMs("00:01:01/24"))

        assertNull(DlnaXmlUtils.parseTimeToMs("NOT_IMPLEMENTED"))
        assertNull(DlnaXmlUtils.parseTimeToMs("-00:01:00"))
        assertNull(DlnaXmlUtils.parseTimeToMs("00:75:00"))
        assertNull(DlnaXmlUtils.parseTimeToMs("invalid"))
        assertNull(DlnaXmlUtils.parseTimeToMs(""))
    }

    @Test
    fun buildDescriptionXml_includesFriendlyNameUdnAndThreeServices() {
        val xml = DlnaXmlUtils.buildDescriptionXml(
            friendlyName = "Living Room <TV> & Projector",
            udn = "abcd-1234",
        )
        assertTrue(xml.contains("<friendlyName>Living Room &lt;TV&gt; &amp; Projector</friendlyName>"))
        assertTrue(xml.contains("<UDN>uuid:abcd-1234</UDN>"))
        assertTrue(xml.contains(DlnaConstants.DEVICE_TYPE_MEDIA_RENDERER))
        assertTrue(xml.contains(DlnaConstants.SERVICE_TYPE_AV_TRANSPORT))
        assertTrue(xml.contains(DlnaConstants.SERVICE_TYPE_RENDERING_CONTROL))
        assertTrue(xml.contains(DlnaConstants.SERVICE_TYPE_CONNECTION_MANAGER))
        assertTrue(xml.contains(DlnaConstants.PATH_SCPD_AV_TRANSPORT))
        assertTrue(xml.contains(DlnaConstants.PATH_CONTROL_AV_TRANSPORT))
        assertTrue(xml.contains(DlnaConstants.PATH_EVENT_AV_TRANSPORT))
    }

    @Test
    fun buildGenaLastChange_includesTransportStateAndAvTransportUri() {
        val lastChange = DlnaXmlUtils.buildAvTransportLastChangeXml(
            transportState = DlnaConstants.STATE_PLAYING,
            avTransportUri = "https://cdn.example.com/a.mp4?x=1&y=2",
        )
        assertTrue(lastChange.contains("<InstanceID val=\"0\">"))
        assertTrue(lastChange.contains("<TransportState val=\"PLAYING\"/>"))
        assertTrue(lastChange.contains("<AVTransportURI val=\"https://cdn.example.com/a.mp4?x=1&amp;y=2\"/>"))

        val propertySet = DlnaXmlUtils.buildGenaPropertySetXml(lastChange)
        assertTrue(propertySet.contains("<e:propertyset"))
        assertTrue(propertySet.contains("<LastChange>"))
        assertTrue(propertySet.contains("&lt;TransportState val=&quot;PLAYING&quot;/&gt;"))
    }
}
