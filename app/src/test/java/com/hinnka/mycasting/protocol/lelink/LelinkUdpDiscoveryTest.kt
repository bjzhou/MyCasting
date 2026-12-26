package com.hinnka.mycasting.protocol.lelink

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.SocketTimeoutException

class LelinkUdpDiscoveryTest {

    private val advertisement = LelinkProtocol.Advertisement(
        deviceName = "测试电视",
        ip = "127.0.0.1",
        controlPort = 52245,
        mirrorPort = 40105,
        macAddress = "02:11:22:33:44:55",
        uuid = "udp-test-uuid",
    )

    @Test
    fun `responds to search at the exact source port and ignores receiver announcements`() {
        val discovery = LelinkUdpDiscovery(
            responseProvider = { LelinkProtocol.buildDiscoveryEnvelope(advertisement) },
            preferredPort = 0,
            bindAddress = InetAddress.getLoopbackAddress(),
            enableAnnouncements = false,
            localAddressesProvider = { setOf("127.0.0.1") },
        )
        assertTrue(discovery.start())
        val responderPort = discovery.localPort
        assertTrue(responderPort > 0)
        DatagramSocket(null).use { client ->
            client.reuseAddress = true
            client.bind(InetSocketAddress(InetAddress.getLoopbackAddress(), 0))
            client.soTimeout = 2_000
            val search = (
                "magic-number:PTBL\r\nxor-key:0000\r\n" +
                    "{\"type\":\"search\",\"ver\":\"31899\",\"sign\":\"\",\"md5\":\"\"}"
                ).toByteArray()
            client.send(
                DatagramPacket(
                    search,
                    search.size,
                    InetAddress.getLoopbackAddress(),
                    responderPort,
                ),
            )
            val buffer = ByteArray(4096)
            val response = DatagramPacket(buffer, buffer.size)
            client.receive(response)
            assertEquals(responderPort, response.port)
            val parsed = LelinkProtocol.parseDiscoveryMessage(response.data, response.offset, response.length)
            assertEquals(52245L, parsed?.fields?.get("lelinkport"))
            assertEquals("测试电视", parsed?.fields?.get("devicename"))

            // A receiver advertisement must never be answered (it would otherwise loop forever).
            val announcement = LelinkProtocol.buildDiscoveryEnvelope(advertisement)
            client.send(
                DatagramPacket(
                    announcement,
                    announcement.size,
                    InetAddress.getLoopbackAddress(),
                    responderPort,
                ),
            )
            client.soTimeout = 250
            var gotReply = false
            try {
                client.receive(DatagramPacket(ByteArray(64), 64))
                gotReply = true
            } catch (_: SocketTimeoutException) {
                // Expected.
            }
            assertFalse("Receiver must ignore non-search announcements", gotReply)
        }
        discovery.stop()
        assertFalse(discovery.isRunning)
        assertEquals(-1, discovery.localPort)
    }

    @Test
    fun `stop is idempotent when never started`() {
        val discovery = LelinkUdpDiscovery(
            responseProvider = { ByteArray(0) },
            preferredPort = 0,
            enableAnnouncements = false,
        )
        discovery.stop()
        assertFalse(discovery.isRunning)
    }
}
