package com.hinnka.mycasting.sender.stream

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

class LanMirrorClientLoopbackTest {

    @Test
    fun fullSessionLifecycleOverLoopbackSocket() {
        val server = ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))
        val port = server.localPort

        val serverError = AtomicReference<Throwable?>(null)
        val receivedHello = AtomicReference<HelloRequest?>(null)
        val receivedFrames = mutableListOf<LanMirrorFrame>()
        val serverDone = CountDownLatch(1)

        val spsPps = byteArrayOf(0x00, 0x00, 0x00, 0x01, 0x67, 0x42, 0xE0.toByte(), 0x1E)
        val idrUnit = byteArrayOf(0x00, 0x00, 0x00, 0x01, 0x65, 0x88.toByte(), 0x84.toByte())
        val pUnit = byteArrayOf(0x00, 0x00, 0x00, 0x01, 0x41, 0x9A.toByte(), 0x01)

        val serverThread = Thread {
            try {
                server.accept().use { clientSocket ->
                    clientSocket.tcpNoDelay = true
                    val input = BufferedInputStream(clientSocket.getInputStream())
                    val output = BufferedOutputStream(clientSocket.getOutputStream())

                    // 1. Read HELLO
                    val helloFrame = LanMirrorFrameCodec.readFrame(input)!!
                    assertEquals(LanMirrorProtocol.TYPE_HELLO, helloFrame.type)
                    receivedHello.set(LanMirrorFrameCodec.decodeHello(helloFrame.payload))

                    // 2. Reply HELLO_ACK
                    val ackPayload = LanMirrorFrameCodec.encodeHelloAck(
                        HelloAck(
                            ver = 1,
                            accepted = true,
                            maxW = 1920,
                            maxH = 1080,
                            maxFps = 60,
                            syncDelayMs = 120
                        )
                    )
                    LanMirrorFrameCodec.writeFrame(output, LanMirrorProtocol.TYPE_HELLO_ACK, 0L, ackPayload)

                    // 3. Receive VIDEO_CONFIG, VIDEO_IDR, VIDEO_FRAME
                    receivedFrames.add(LanMirrorFrameCodec.readFrame(input)!!)
                    receivedFrames.add(LanMirrorFrameCodec.readFrame(input)!!)
                    receivedFrames.add(LanMirrorFrameCodec.readFrame(input)!!)

                    // 4. Send REQUEST_IDR to sender
                    LanMirrorFrameCodec.writeFrame(output, LanMirrorProtocol.TYPE_REQUEST_IDR, 0L)

                    // 5. Read PING from sender and echo PONG with identical ptsUs
                    val pingFrame = LanMirrorFrameCodec.readFrame(input)!!
                    assertEquals(LanMirrorProtocol.TYPE_PING, pingFrame.type)
                    LanMirrorFrameCodec.writeFrame(output, LanMirrorProtocol.TYPE_PONG, pingFrame.ptsUs)

                    // 6. Send STOP to sender
                    LanMirrorFrameCodec.writeFrame(output, LanMirrorProtocol.TYPE_STOP, 0L)
                }
            } catch (t: Throwable) {
                serverError.set(t)
            } finally {
                serverDone.countDown()
            }
        }.apply { start() }

        val fakeClock = AtomicLong(10_000L)
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val idrLatch = CountDownLatch(1)
        val pongLatch = CountDownLatch(1)
        val stopLatch = CountDownLatch(1)
        val measuredRtt = AtomicLong(-1L)
        val clientError = AtomicReference<Throwable?>(null)

        LanMirrorClient(clockMs = { fakeClock.get() }).use { client ->
            val ack = client.connectAndHandshake(
                host = "127.0.0.1",
                port = port,
                hello = HelloRequest(
                    ver = 1,
                    clientName = "TestPhone",
                    codec = "h264",
                    width = 1280,
                    height = 720,
                    fps = 60,
                    rotation = 0
                )
            )
            assertTrue(ack.accepted)
            assertEquals(1920, ack.maxW)
            assertEquals(1080, ack.maxH)
            assertEquals(60, ack.maxFps)
            assertEquals(120, ack.syncDelayMs)

            client.startSessionLoops(
                scope = scope,
                pingIntervalMs = 60_000L, // manual PING below for deterministic RTT check
                pongTimeoutMs = 15_000L,
                onRequestIdr = { idrLatch.countDown() },
                onPong = { rttMs ->
                    measuredRtt.set(rttMs)
                    pongLatch.countDown()
                },
                onRemoteStop = { stopLatch.countDown() },
                onError = { err -> clientError.set(err) }
            )

            client.sendVideoConfig(spsPps)
            client.sendVideoFrame(idrUnit, ptsUs = 1_000_000L, isKeyFrame = true)
            client.sendVideoFrame(pUnit, ptsUs = 1_016_667L, isKeyFrame = false)

            assertTrue("Expected REQUEST_IDR callback", idrLatch.await(3, TimeUnit.SECONDS))

            // Advance clock by 18ms between PING and PONG receipt
            val pingSentAt = fakeClock.get()
            fakeClock.set(pingSentAt + 18L)
            client.sendPing(pingSentAt)

            assertTrue("Expected PONG callback", pongLatch.await(3, TimeUnit.SECONDS))
            assertEquals(18L, measuredRtt.get())

            assertTrue("Expected remote STOP callback", stopLatch.await(3, TimeUnit.SECONDS))
        }

        assertTrue("Mock TV thread did not finish", serverDone.await(3, TimeUnit.SECONDS))
        serverThread.join(1_000L)
        server.close()
        scope.cancel()

        if (serverError.get() != null) {
            throw AssertionError("Mock TV server error", serverError.get())
        }
        if (clientError.get() != null) {
            throw AssertionError("Client error", clientError.get())
        }

        assertEquals("TestPhone", receivedHello.get()?.clientName)
        assertEquals(3, receivedFrames.size)
        assertEquals(LanMirrorProtocol.TYPE_VIDEO_CONFIG, receivedFrames[0].type)
        assertArrayEquals(spsPps, receivedFrames[0].payload)
        assertEquals(LanMirrorProtocol.TYPE_VIDEO_IDR, receivedFrames[1].type)
        assertEquals(1_000_000L, receivedFrames[1].ptsUs)
        assertArrayEquals(idrUnit, receivedFrames[1].payload)
        assertEquals(LanMirrorProtocol.TYPE_VIDEO_FRAME, receivedFrames[2].type)
        assertEquals(1_016_667L, receivedFrames[2].ptsUs)
        assertArrayEquals(pUnit, receivedFrames[2].payload)
    }

    @Test
    fun rejectedHandshakeThrowsProtocolExceptionWithReason() {
        val server = ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))
        val port = server.localPort

        val serverThread = Thread {
            server.accept().use { sock ->
                val input = BufferedInputStream(sock.getInputStream())
                val output = BufferedOutputStream(sock.getOutputStream())
                LanMirrorFrameCodec.readFrame(input)
                val rejectAck = LanMirrorFrameCodec.encodeHelloAck(
                    HelloAck(ver = 1, accepted = false, reason = "Unsupported version")
                )
                LanMirrorFrameCodec.writeFrame(output, LanMirrorProtocol.TYPE_HELLO_ACK, 0L, rejectAck)
            }
        }.apply { start() }

        try {
            LanMirrorClient().use { client ->
                client.connectAndHandshake(
                    host = "127.0.0.1",
                    port = port,
                    hello = HelloRequest(
                        ver = 1,
                        clientName = "TestPhone",
                        codec = "h264",
                        width = 1280,
                        height = 720,
                        fps = 30
                    )
                )
                fail("Expected LanMirrorProtocolException when TV rejects handshake")
            }
        } catch (e: LanMirrorProtocolException) {
            assertTrue(e.message.orEmpty().contains("Unsupported version"))
        } finally {
            serverThread.join(1_000L)
            server.close()
        }
    }
}
