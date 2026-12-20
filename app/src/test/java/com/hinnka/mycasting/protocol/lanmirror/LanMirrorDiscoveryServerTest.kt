package com.hinnka.mycasting.protocol.lanmirror

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.Inet4Address
import java.net.InetAddress
import java.net.SocketTimeoutException
import java.nio.charset.StandardCharsets

class LanMirrorDiscoveryServerTest {

    @Test
    fun respondsToUdpDiscoverProbeWithExactSpecJson() {
        var currentInfo = LanMirrorDeviceInfo(
            deviceId = "a1b2c3d4e5f6",
            deviceName = "Living Room Projector",
            maxWidth = 1920,
            maxHeight = 1080,
            maxFps = 60,
            codecs = "h264,hevc",
            audio = "bt",
        )
        val loopback = InetAddress.getLoopbackAddress()
        val server = LanMirrorDiscoveryServer(
            deviceInfoProvider = { currentInfo },
            tcpPortProvider = { 7237 },
            ipAddressProvider = { "192.168.1.50" },
            udpPort = 0, // ephemeral port for deterministic CI execution
            udpBindAddress = loopback,
            enableMdns = false,
        )

        server.start(mdnsBindAddress = null)
        try {
            assertTrue(server.isUdpListening)
            val serverUdpPort = server.udpLocalPort
            assertTrue(serverUdpPort > 0)

            DatagramSocket(0, loopback).use { client ->
                client.soTimeout = 1500

                // 1. Send valid MYCAST_DISCOVER_V1 probe
                val probe = LanMirrorDiscoveryServer.UDP_DISCOVERY_REQUEST.toByteArray(StandardCharsets.UTF_8)
                client.send(DatagramPacket(probe, probe.size, loopback, serverUdpPort))

                val recvBuf = ByteArray(1024)
                val replyPacket = DatagramPacket(recvBuf, recvBuf.size)
                client.receive(replyPacket)

                val parsed = LanMirrorFrameCodec.parseDiscoveryResponseJson(
                    replyPacket.data,
                    replyPacket.offset,
                    replyPacket.length,
                )
                assertEquals(1, parsed.ver)
                assertEquals("a1b2c3d4e5f6", parsed.id)
                assertEquals("Living Room Projector", parsed.name)
                assertEquals("192.168.1.50", parsed.ip)
                assertEquals(7237, parsed.port)
                assertEquals(1920, parsed.maxW)
                assertEquals(1080, parsed.maxH)
                assertEquals(60, parsed.maxFps)
                assertEquals("h264,hevc", parsed.codecs)
                assertEquals("bt", parsed.audio)

                // 2. Live update device info and confirm UDP reply immediately reflects it
                currentInfo = currentInfo.copy(deviceName = "卧室投影", maxWidth = 1280, maxHeight = 720, maxFps = 30)
                client.send(DatagramPacket(probe, probe.size, loopback, serverUdpPort))
                val updatedPacket = DatagramPacket(recvBuf, recvBuf.size)
                client.receive(updatedPacket)
                val updated = LanMirrorFrameCodec.parseDiscoveryResponseJson(
                    updatedPacket.data,
                    updatedPacket.offset,
                    updatedPacket.length,
                )
                assertEquals("卧室投影", updated.name)
                assertEquals(1280, updated.maxW)
                assertEquals(720, updated.maxH)
                assertEquals(30, updated.maxFps)

                // 3. Invalid probe must be ignored (no reply)
                client.soTimeout = 250
                val badProbe = "NOT_MYCAST_PROBE".toByteArray(StandardCharsets.UTF_8)
                client.send(DatagramPacket(badProbe, badProbe.size, loopback, serverUdpPort))
                try {
                    client.receive(DatagramPacket(recvBuf, recvBuf.size))
                    fail("Server should ignore invalid UDP discovery probe")
                } catch (_: SocketTimeoutException) {
                    // expected
                }
            }
        } finally {
            server.stop()
        }
        assertFalse(server.isUdpListening)
    }

    @Test
    fun buildsRequiredMdnsTxtRecordsAndValidatesAddressesAndLabels() {
        val info = LanMirrorDeviceInfo(
            deviceId = "deadbeef1234",
            deviceName = "MyCasting TV",
            maxWidth = 1920,
            maxHeight = 1080,
            maxFps = 60,
        )
        val txt = LanMirrorDiscoveryServer.buildTxtRecords(info)
        LanMirrorDiscoveryServer.validateTxtRecords(txt)

        assertEquals("1", txt["ver"])
        assertEquals("MyCasting TV", txt["name"])
        assertEquals("1920", txt["maxW"])
        assertEquals("1080", txt["maxH"])
        assertEquals("60", txt["maxFps"])
        assertEquals("h264,hevc", txt["codecs"])
        assertEquals("bt", txt["audio"])
        assertEquals("deadbeef1234", txt["id"])

        // DNS-SD instance label sanitization: <= 63 UTF-8 bytes, no dots or control chars
        val longUnicodeName = "客厅超长投影仪名称.".repeat(10)
        val sanitized = LanMirrorDiscoveryServer.sanitizeInstanceName(longUnicodeName)
        assertTrue(sanitized.toByteArray(StandardCharsets.UTF_8).size <= 63)
        assertFalse(sanitized.contains('.'))
        assertEquals("MyCasting TV", LanMirrorDiscoveryServer.sanitizeInstanceName("   ...  "))

        // LAN IPv4 validation rejects loopback, link-local, wildcard; accepts private LAN IPv4
        assertFalse(LanMirrorDiscoveryServer.isValidLanIpv4(InetAddress.getByName("127.0.0.1")))
        assertFalse(LanMirrorDiscoveryServer.isValidLanIpv4(InetAddress.getByName("169.254.10.20")))
        assertFalse(LanMirrorDiscoveryServer.isValidLanIpv4(InetAddress.getByName("0.0.0.0")))
        assertTrue(LanMirrorDiscoveryServer.isValidLanIpv4(InetAddress.getByName("192.168.1.50") as Inet4Address))
    }
}
