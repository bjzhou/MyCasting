package com.hinnka.mycasting.protocol.lanmirror

import com.hinnka.mycasting.core.bus.CastSessionManager
import com.hinnka.mycasting.core.media.ByteBufferPool
import com.hinnka.mycasting.core.model.AppSettings
import com.hinnka.mycasting.core.model.CastProtocol
import com.hinnka.mycasting.core.model.MediaSource
import com.hinnka.mycasting.core.model.PlaybackCommand
import com.hinnka.mycasting.core.model.ProtocolState
import com.hinnka.mycasting.core.model.ResolutionPreset
import com.hinnka.mycasting.core.model.VideoCodec
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.net.InetAddress
import java.net.Socket
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

class LanMirrorReceiverTest {

    private class RecordingVideoSink : LanMirrorVideoSink {
        data class RecordedUnit(
            val data: ByteArray,
            val ptsUs: Long,
            val isAvcc: Boolean,
        )

        val units: MutableList<RecordedUnit> = Collections.synchronizedList(mutableListOf())
        @Volatile
        var latch: CountDownLatch? = null

        override fun submitVideoAccessUnit(
            data: ByteArray,
            offset: Int,
            length: Int,
            ptsUs: Long,
            isAvcc: Boolean,
        ) {
            units.add(RecordedUnit(data.copyOfRange(offset, offset + length), ptsUs, isAvcc))
            latch?.countDown()
        }
    }

    private fun createTestReceiver(
        sessionManager: CastSessionManager,
        sink: RecordingVideoSink,
        pacerMaxFrames: Int = VideoSyncPacer.DEFAULT_MAX_FRAMES,
        pacerMaxBytes: Long = VideoSyncPacer.DEFAULT_MAX_BYTES,
    ): LanMirrorReceiver {
        return LanMirrorReceiver(
            sessionManager = sessionManager,
            videoSink = sink,
            bufferPool = ByteBufferPool(),
            localIpv4Provider = { null },
            deviceIdProvider = { "a1b2c3d4e5f6" },
            preferredTcpPort = 0, // ephemeral port for deterministic parallel tests
            tcpBindAddress = InetAddress.getLoopbackAddress(),
            enableDiscovery = false,
            enableMdns = false,
            pacerMaxFrames = pacerMaxFrames,
            pacerMaxBytes = pacerMaxBytes,
        )
    }

    private fun waitUntil(timeoutMs: Long = 2_000L, condition: () -> Boolean): Boolean {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            if (condition()) return true
            Thread.sleep(10)
        }
        return condition()
    }

    @Test
    fun fullLoopbackStreamingPingRequestIdrRotationAndStop() = runBlocking {
        val sessionManager = CastSessionManager()
        val sink = RecordingVideoSink()
        val receiver = createTestReceiver(sessionManager, sink)
        val initialSettings = AppSettings(
            deviceName = "Test Projector",
            maxResolution = ResolutionPreset.FHD_1080P,
            maxFps = 60,
            btAudioSyncDelayMs = 0,
        )

        receiver.start(initialSettings)
        try {
            assertTrue(receiver.isRunning)
            val port = receiver.localTcpPort
            assertTrue(port > 0)
            assertEquals(
                ProtocolState.READY,
                sessionManager.state.value.protocolStatuses[CastProtocol.LAN_MIRROR]?.state,
            )

            Socket(InetAddress.getLoopbackAddress(), port).use { client ->
                client.tcpNoDelay = true
                client.soTimeout = 3_000
                val clientOut = BufferedOutputStream(client.getOutputStream())
                val clientIn = BufferedInputStream(client.getInputStream())

                // 1. HELLO -> HELLO_ACK
                val helloBytes = LanMirrorFrameCodec.encodeHelloJson(
                    LanMirrorHello(
                        ver = 1,
                        clientName = "Pixel 9",
                        codec = "h264",
                        width = 1080,
                        height = 1920,
                        fps = 60,
                        rotation = 0,
                    ),
                )
                LanMirrorFrameCodec.writeFrame(clientOut, LanMirrorFrameCodec.TYPE_HELLO, 0L, helloBytes)

                val ackFrame = LanMirrorFrameCodec.readFrame(clientIn)
                assertNotNull(ackFrame)
                assertEquals(LanMirrorFrameCodec.TYPE_HELLO_ACK, ackFrame!!.type)
                val ack = LanMirrorFrameCodec.parseHelloAckJson(ackFrame.payload)
                assertEquals(1, ack.ver)
                assertTrue(ack.accepted)
                assertEquals(1920, ack.maxW)
                assertEquals(1080, ack.maxH)
                assertEquals(60, ack.maxFps)
                assertEquals(0, ack.syncDelayMs)

                // Verify active CastSession is video-only RawStreamMedia (audioCodec = null)
                val activeSession = sessionManager.state.value.activeSession
                assertNotNull(activeSession)
                assertEquals(CastProtocol.LAN_MIRROR, activeSession!!.protocol)
                assertEquals("Pixel 9", activeSession.clientName)
                val initialMedia = activeSession.mediaSource as MediaSource.RawStreamMedia
                assertEquals(VideoCodec.H264, initialMedia.videoCodec)
                assertEquals(1080, initialMedia.width)
                assertEquals(1920, initialMedia.height)
                assertEquals(60, initialMedia.fps)
                assertNull("LAN Mirror must be video-only (audioCodec == null)", initialMedia.audioCodec)

                // 2. VIDEO_CONFIG + VIDEO_IDR + VIDEO_FRAME delivery to sink
                val spsPps = byteArrayOf(0, 0, 0, 1, 0x67, 0x64, 0x00, 0x28, 0, 0, 0, 1, 0x68, 0xEE.toByte())
                val idr = byteArrayOf(0, 0, 0, 1, 0x65, 0x88.toByte(), 0x10, 0x20)
                val pFrame = byteArrayOf(0, 0, 0, 1, 0x41, 0x9A.toByte(), 0x30, 0x40)

                val frameLatch = CountDownLatch(3)
                sink.latch = frameLatch
                LanMirrorFrameCodec.writeFrame(clientOut, LanMirrorFrameCodec.TYPE_VIDEO_CONFIG, 0L, spsPps)
                LanMirrorFrameCodec.writeFrame(clientOut, LanMirrorFrameCodec.TYPE_VIDEO_IDR, 10_000L, idr)
                LanMirrorFrameCodec.writeFrame(clientOut, LanMirrorFrameCodec.TYPE_VIDEO_FRAME, 26_666L, pFrame)

                assertTrue("Expected 3 Annex-B video units delivered to sink", frameLatch.await(2, TimeUnit.SECONDS))
                assertEquals(3, sink.units.size)
                assertArrayEquals(spsPps, sink.units[0].data)
                assertEquals(0L, sink.units[0].ptsUs)
                assertFalse(sink.units[0].isAvcc)
                assertArrayEquals(idr, sink.units[1].data)
                assertEquals(10_000L, sink.units[1].ptsUs)
                assertFalse(sink.units[1].isAvcc)
                assertArrayEquals(pFrame, sink.units[2].data)
                assertEquals(26_666L, sink.units[2].ptsUs)
                assertFalse(sink.units[2].isAvcc)

                // 3. PING -> PONG echoing ptsUs verbatim
                val pingTs = 123_456_789L
                LanMirrorFrameCodec.writeControlFrame(clientOut, LanMirrorFrameCodec.TYPE_PING, pingTs)
                val pongFrame = LanMirrorFrameCodec.readFrame(clientIn)
                assertNotNull(pongFrame)
                assertEquals(LanMirrorFrameCodec.TYPE_PONG, pongFrame!!.type)
                assertEquals(pingTs, pongFrame.ptsUs)
                assertEquals(0, pongFrame.payload.size)

                // 4. PlaybackCommand.RequestKeyFrame -> mock sender receives REQUEST_IDR (0x06)
                assertTrue(receiver.handleCommand(PlaybackCommand.RequestKeyFrame))
                val reqIdrFrame = LanMirrorFrameCodec.readFrame(clientIn)
                assertNotNull(reqIdrFrame)
                assertEquals(LanMirrorFrameCodec.TYPE_REQUEST_IDR, reqIdrFrame!!.type)
                assertEquals(0L, reqIdrFrame.ptsUs)
                assertEquals(0, reqIdrFrame.payload.size)

                // 5. Live onSettingsChanged updates VideoSyncPacer.delayMs mid-stream without disconnecting
                receiver.onSettingsChanged(initialSettings.copy(btAudioSyncDelayMs = 180))
                assertEquals(180, receiver.activeSyncDelayMs)
                assertEquals(activeSession.sessionId, sessionManager.state.value.activeSession?.sessionId)

                // 6. Mid-stream rotation HELLO (portrait 1080x1920 -> landscape 1920x1080, HEVC)
                val rotatedHelloBytes = LanMirrorFrameCodec.encodeHelloJson(
                    LanMirrorHello(
                        ver = 1,
                        clientName = "Pixel 9",
                        codec = "hevc",
                        width = 1920,
                        height = 1080,
                        fps = 60,
                        rotation = 90,
                    ),
                )
                LanMirrorFrameCodec.writeFrame(clientOut, LanMirrorFrameCodec.TYPE_HELLO, 0L, rotatedHelloBytes)

                val rotatedAckFrame = LanMirrorFrameCodec.readFrame(clientIn)
                assertNotNull(rotatedAckFrame)
                assertEquals(LanMirrorFrameCodec.TYPE_HELLO_ACK, rotatedAckFrame!!.type)
                val rotatedAck = LanMirrorFrameCodec.parseHelloAckJson(rotatedAckFrame.payload)
                assertTrue(rotatedAck.accepted)
                assertEquals(180, rotatedAck.syncDelayMs)

                // Same session ID, updated MediaSource dimensions & codec!
                val rotatedSession = sessionManager.state.value.activeSession
                assertNotNull(rotatedSession)
                assertEquals(activeSession.sessionId, rotatedSession!!.sessionId)
                val rotatedMedia = rotatedSession.mediaSource as MediaSource.RawStreamMedia
                assertEquals(VideoCodec.HEVC, rotatedMedia.videoCodec)
                assertEquals(1920, rotatedMedia.width)
                assertEquals(1080, rotatedMedia.height)
                assertNull(rotatedMedia.audioCodec)

                // Reset delay to 0 and verify post-rotation video frame still flows on the same TCP socket
                receiver.onSettingsChanged(initialSettings.copy(btAudioSyncDelayMs = 0))
                val postRotateLatch = CountDownLatch(1)
                sink.latch = postRotateLatch
                val newIdr = byteArrayOf(0, 0, 0, 1, 0x26, 0x01, 0xAF.toByte())
                LanMirrorFrameCodec.writeFrame(clientOut, LanMirrorFrameCodec.TYPE_VIDEO_IDR, 50_000L, newIdr)
                assertTrue(postRotateLatch.await(2, TimeUnit.SECONDS))
                assertArrayEquals(newIdr, sink.units.last().data)

                // Forward compatibility: unknown message type (0x7F) is skipped cleanly without disconnecting
                LanMirrorFrameCodec.writeFrame(clientOut, 0x7F, 0L, byteArrayOf(1, 2, 3, 4))

                // 7. Graceful STOP from sender ends session cleanly
                LanMirrorFrameCodec.writeControlFrame(clientOut, LanMirrorFrameCodec.TYPE_STOP)
                assertTrue("Session should end after STOP", waitUntil { sessionManager.state.value.activeSession == null })
                assertTrue(
                    "Protocol status should return to READY",
                    waitUntil {
                        sessionManager.state.value.protocolStatuses[CastProtocol.LAN_MIRROR]?.state == ProtocolState.READY
                    },
                )
            }
        } finally {
            receiver.stop()
        }
    }

    @Test
    fun disconnectActiveClientSendsStopAndEndsSession() = runBlocking {
        val sessionManager = CastSessionManager()
        val sink = RecordingVideoSink()
        val receiver = createTestReceiver(sessionManager, sink)

        receiver.start(AppSettings())
        try {
            Socket(InetAddress.getLoopbackAddress(), receiver.localTcpPort).use { client ->
                client.soTimeout = 3_000
                val out = BufferedOutputStream(client.getOutputStream())
                val input = BufferedInputStream(client.getInputStream())

                val hello = LanMirrorFrameCodec.encodeHelloJson(
                    LanMirrorHello(ver = 1, clientName = "Galaxy S24", codec = "h264", width = 1280, height = 720, fps = 30),
                )
                LanMirrorFrameCodec.writeFrame(out, LanMirrorFrameCodec.TYPE_HELLO, 0L, hello)
                val ack = LanMirrorFrameCodec.readFrame(input)
                assertNotNull(ack)
                assertTrue(LanMirrorFrameCodec.parseHelloAckJson(ack!!.payload).accepted)
                assertNotNull(sessionManager.state.value.activeSession)

                receiver.disconnectActiveClient()

                val stopFrame = LanMirrorFrameCodec.readFrame(input)
                assertNotNull("TV must send STOP (0x09) on disconnectActiveClient", stopFrame)
                assertEquals(LanMirrorFrameCodec.TYPE_STOP, stopFrame!!.type)
                assertNull(sessionManager.state.value.activeSession)
            }
        } finally {
            receiver.stop()
        }
    }

    @Test
    fun rejectsUnsupportedHelloAndSupportsClientPreemption() = runBlocking {
        val sessionManager = CastSessionManager()
        val sink = RecordingVideoSink()
        val receiver = createTestReceiver(sessionManager, sink)

        receiver.start(AppSettings())
        try {
            // 1. Bad version HELLO gets rejected cleanly
            Socket(InetAddress.getLoopbackAddress(), receiver.localTcpPort).use { badClient ->
                badClient.soTimeout = 2_000
                val out = BufferedOutputStream(badClient.getOutputStream())
                val input = BufferedInputStream(badClient.getInputStream())
                val badHello = LanMirrorFrameCodec.encodeHelloJson(
                    LanMirrorHello(ver = 99, clientName = "Old Phone", codec = "h264", width = 1280, height = 720, fps = 30),
                )
                LanMirrorFrameCodec.writeFrame(out, LanMirrorFrameCodec.TYPE_HELLO, 0L, badHello)
                val ackFrame = LanMirrorFrameCodec.readFrame(input)
                assertNotNull(ackFrame)
                val ack = LanMirrorFrameCodec.parseHelloAckJson(ackFrame!!.payload)
                assertFalse(ack.accepted)
                assertNotNull(ack.reason)
                assertNull(sessionManager.state.value.activeSession)
            }

            // 2. Client A connects, then Client B preempts Client A
            Socket(InetAddress.getLoopbackAddress(), receiver.localTcpPort).use { clientA ->
                clientA.soTimeout = 3_000
                val outA = BufferedOutputStream(clientA.getOutputStream())
                val inA = BufferedInputStream(clientA.getInputStream())
                val helloA = LanMirrorFrameCodec.encodeHelloJson(
                    LanMirrorHello(ver = 1, clientName = "Phone A", codec = "h264", width = 1280, height = 720, fps = 30),
                )
                LanMirrorFrameCodec.writeFrame(outA, LanMirrorFrameCodec.TYPE_HELLO, 0L, helloA)
                assertNotNull(LanMirrorFrameCodec.readFrame(inA))
                assertEquals("Phone A", sessionManager.state.value.activeSession?.clientName)

                Socket(InetAddress.getLoopbackAddress(), receiver.localTcpPort).use { clientB ->
                    clientB.soTimeout = 3_000
                    val outB = BufferedOutputStream(clientB.getOutputStream())
                    val inB = BufferedInputStream(clientB.getInputStream())
                    val helloB = LanMirrorFrameCodec.encodeHelloJson(
                        LanMirrorHello(ver = 1, clientName = "Phone B", codec = "h264", width = 1920, height = 1080, fps = 60),
                    )
                    LanMirrorFrameCodec.writeFrame(outB, LanMirrorFrameCodec.TYPE_HELLO, 0L, helloB)
                    val ackB = LanMirrorFrameCodec.readFrame(inB)
                    assertNotNull(ackB)
                    assertTrue(LanMirrorFrameCodec.parseHelloAckJson(ackB!!.payload).accepted)
                    assertEquals("Phone B", sessionManager.state.value.activeSession?.clientName)

                    // Client A must receive STOP when preempted
                    val stopA = LanMirrorFrameCodec.readFrame(inA)
                    assertNotNull(stopA)
                    assertEquals(LanMirrorFrameCodec.TYPE_STOP, stopA!!.type)
                }
            }
        } finally {
            receiver.stop()
        }
    }

    @Test
    fun pacerBackpressureAutomaticallySendsRequestIdrAndSupportsShortEdge1080pPortrait() = runBlocking {
        val sessionManager = CastSessionManager()
        val sink = RecordingVideoSink()
        val receiver = createTestReceiver(
            sessionManager = sessionManager,
            sink = sink,
            pacerMaxFrames = 3,
            pacerMaxBytes = 1024L * 1024L,
        )

        receiver.start(
            AppSettings(
                deviceName = "Test TV",
                maxResolution = ResolutionPreset.FHD_1080P,
                maxFps = 60,
                btAudioSyncDelayMs = 400,
            ),
        )
        try {
            Socket(InetAddress.getLoopbackAddress(), receiver.localTcpPort).use { client ->
                client.tcpNoDelay = true
                client.soTimeout = 3_000
                val out = BufferedOutputStream(client.getOutputStream())
                val input = BufferedInputStream(client.getInputStream())

                // Negotiate short-edge 1080p portrait 1080x2336
                val helloBytes = LanMirrorFrameCodec.encodeHelloJson(
                    LanMirrorHello(
                        ver = 1,
                        clientName = "Phone Portrait",
                        codec = "h264",
                        width = 1080,
                        height = 2336,
                        fps = 60,
                        rotation = 0,
                    ),
                )
                LanMirrorFrameCodec.writeFrame(out, LanMirrorFrameCodec.TYPE_HELLO, 0L, helloBytes)
                val ackFrame = LanMirrorFrameCodec.readFrame(input)
                assertNotNull(ackFrame)
                assertTrue(LanMirrorFrameCodec.parseHelloAckJson(ackFrame!!.payload).accepted)

                val media = sessionManager.state.value.activeSession?.mediaSource as MediaSource.RawStreamMedia
                assertEquals(1080, media.width)
                assertEquals(2336, media.height)

                // Fill 3-frame pacer buffer and overflow with a P-frame -> TV must immediately send REQUEST_IDR (0x06)
                LanMirrorFrameCodec.writeFrame(out, LanMirrorFrameCodec.TYPE_VIDEO_CONFIG, 0L, byteArrayOf(0, 0, 0, 1, 0x67))
                LanMirrorFrameCodec.writeFrame(out, LanMirrorFrameCodec.TYPE_VIDEO_IDR, 1_000L, byteArrayOf(0, 0, 0, 1, 0x65))
                LanMirrorFrameCodec.writeFrame(out, LanMirrorFrameCodec.TYPE_VIDEO_FRAME, 17_666L, byteArrayOf(0, 0, 0, 1, 0x41, 1))
                LanMirrorFrameCodec.writeFrame(out, LanMirrorFrameCodec.TYPE_VIDEO_FRAME, 34_333L, byteArrayOf(0, 0, 0, 1, 0x41, 2))

                val reqIdr = LanMirrorFrameCodec.readFrame(input)
                assertNotNull("Expected automatic REQUEST_IDR upon pacer overflow", reqIdr)
                assertEquals(LanMirrorFrameCodec.TYPE_REQUEST_IDR, reqIdr!!.type)
            }
        } finally {
            receiver.stop()
        }
    }
}
