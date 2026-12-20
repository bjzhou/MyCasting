package com.hinnka.mycasting.protocol.lanmirror

import com.hinnka.mycasting.core.media.ByteBufferPool
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

class VideoSyncPacerTest {

    private data class EmittedFrame(
        val data: ByteArray,
        val ptsUs: Long,
        val emittedAtNs: Long,
        val emitterThread: Thread,
    )

    @Test
    fun zeroDelayPassesThroughImmediatelyWithoutPoolOverhead() {
        val emitted = mutableListOf<EmittedFrame>()
        val pool = ByteBufferPool()
        val callerThread = Thread.currentThread()

        val pacer = VideoSyncPacer(
            initialDelayMs = 0,
            bufferPool = pool,
            onEmit = { data, offset, length, ptsUs ->
                emitted.add(
                    EmittedFrame(
                        data = data.copyOfRange(offset, offset + length),
                        ptsUs = ptsUs,
                        emittedAtNs = System.nanoTime(),
                        emitterThread = Thread.currentThread(),
                    ),
                )
            },
        )

        try {
            val payload = byteArrayOf(0, 0, 0, 1, 0x65, 0x11, 0x22)
            pacer.submit(payload, ptsUs = 12_345L, frameType = VideoSyncPacer.FrameType.IDR)

            assertEquals(1, emitted.size)
            assertArrayEquals(payload, emitted[0].data)
            assertEquals(12_345L, emitted[0].ptsUs)
            assertSame(callerThread, emitted[0].emitterThread)
            assertEquals(0L, pool.hits)
            assertEquals(0L, pool.misses)
            assertEquals(0, pacer.queuedFrameCount)
        } finally {
            pacer.stop()
        }
    }

    @Test
    fun hundredMsDelayPacesDeliveryAccuratelyInFifoOrder() {
        val emitted = Collections.synchronizedList(mutableListOf<EmittedFrame>())
        val latch = CountDownLatch(3)

        val pacer = VideoSyncPacer(
            initialDelayMs = 100,
            onEmit = { data, offset, length, ptsUs ->
                emitted.add(
                    EmittedFrame(
                        data = data.copyOfRange(offset, offset + length),
                        ptsUs = ptsUs,
                        emittedAtNs = System.nanoTime(),
                        emitterThread = Thread.currentThread(),
                    ),
                )
                latch.countDown()
            },
        )

        try {
            val t0 = System.nanoTime()
            pacer.submit(byteArrayOf(0, 0, 0, 1, 0x67), ptsUs = 0L, frameType = VideoSyncPacer.FrameType.CONFIG)
            pacer.submit(byteArrayOf(0, 0, 0, 1, 0x65), ptsUs = 1000L, frameType = VideoSyncPacer.FrameType.IDR)
            pacer.submit(byteArrayOf(0, 0, 0, 1, 0x41), ptsUs = 34_000L, frameType = VideoSyncPacer.FrameType.FRAME)

            // Immediately after submit, frames must still be held (not emitted prematurely)
            assertEquals(0, emitted.size)

            assertTrue("Expected 3 paced frames within 1s", latch.await(1, TimeUnit.SECONDS))
            val elapsedMs = (emitted[0].emittedAtNs - t0) / 1_000_000L
            assertTrue("Expected >= 85ms delay, got ${elapsedMs}ms", elapsedMs >= 85L)
            assertTrue("Expected <= 300ms delay, got ${elapsedMs}ms", elapsedMs <= 300L)

            assertEquals(listOf(0L, 1000L, 34_000L), emitted.map { it.ptsUs })
        } finally {
            pacer.stop()
        }
    }

    @Test
    fun reducingDelayMidStreamFlushesQueuedFramesImmediately() {
        val emitted = Collections.synchronizedList(mutableListOf<EmittedFrame>())
        val latch = CountDownLatch(2)

        val pacer = VideoSyncPacer(
            initialDelayMs = 450,
            onEmit = { data, offset, length, ptsUs ->
                emitted.add(
                    EmittedFrame(
                        data = data.copyOfRange(offset, offset + length),
                        ptsUs = ptsUs,
                        emittedAtNs = System.nanoTime(),
                        emitterThread = Thread.currentThread(),
                    ),
                )
                latch.countDown()
            },
        )

        try {
            val submittedAtNs = System.nanoTime()
            pacer.submit(byteArrayOf(1, 2, 3), ptsUs = 100L, frameType = VideoSyncPacer.FrameType.IDR)
            pacer.submit(byteArrayOf(4, 5, 6), ptsUs = 200L, frameType = VideoSyncPacer.FrameType.FRAME)
            assertEquals(2, pacer.queuedFrameCount)

            // Dynamically drop delay from 450ms -> 0ms mid-stream
            pacer.delayMs = 0
            assertEquals(0, pacer.delayMs)

            assertTrue("Queued frames should flush immediately when delay drops to 0", latch.await(250, TimeUnit.MILLISECONDS))
            val elapsedMs = (emitted.last().emittedAtNs - submittedAtNs) / 1_000_000L
            assertTrue("Expected fast flush well under 450ms, took ${elapsedMs}ms", elapsedMs < 250L)
            assertEquals(listOf(100L, 200L), emitted.map { it.ptsUs })
        } finally {
            pacer.stop()
        }
    }

    @Test
    fun backpressureEnforcesZeroBrokenGopAndRequestsIdrUntilRecovery() {
        val emittedPts = Collections.synchronizedList(mutableListOf<Long>())
        val pool = ByteBufferPool()
        val fakeClockNs = AtomicLong(1_000_000_000L)
        val keyFrameRequests = AtomicInteger(0)

        val pacer = VideoSyncPacer(
            initialDelayMs = 400,
            maxFrames = 5,
            maxBytes = 1024L * 1024L,
            bufferPool = pool,
            clockNanoProvider = { fakeClockNs.get() },
            onKeyFrameNeeded = { keyFrameRequests.incrementAndGet() },
            onEmit = { _, _, _, ptsUs ->
                emittedPts.add(ptsUs)
            },
        )

        try {
            // Submit CONFIG (pts=0), IDR (pts=1), and 8 P-frames (pts=10..17) into a 5-frame cap.
            // Intact prefix [CONFIG(0), IDR(1), P(10), P(11), P(12)] fills the 5-frame cap;
            // P(13)..P(17) MUST be tail-dropped and awaitingKeyFrame MUST trigger onKeyFrameNeeded.
            pacer.submit(byteArrayOf(0, 0, 0, 1, 0x67), ptsUs = 0L, frameType = VideoSyncPacer.FrameType.CONFIG)
            pacer.submit(byteArrayOf(0, 0, 0, 1, 0x65), ptsUs = 1L, frameType = VideoSyncPacer.FrameType.IDR)
            for (i in 0 until 8) {
                pacer.submit(byteArrayOf(0, 0, 0, 1, 0x41, i.toByte()), ptsUs = 10L + i, frameType = VideoSyncPacer.FrameType.FRAME)
            }

            assertTrue("Expected queued count <= 5, got ${pacer.queuedFrameCount}", pacer.queuedFrameCount <= 5)
            assertEquals("Expected 5 tail P-frames dropped", 5L, pacer.droppedFrameCount)
            assertTrue("Pacer must enter awaitingKeyFrame after P-frame drop", pacer.isAwaitingKeyFrame)
            assertEquals("onKeyFrameNeeded must fire once (rate-limited within 500ms)", 1, keyFrameRequests.get())

            // Advance clock by 600ms and submit another P-frame: still suppressed, and rate-limited callback fires again.
            fakeClockNs.addAndGet(600_000_000L)
            pacer.submit(byteArrayOf(0, 0, 0, 1, 0x41, 99), ptsUs = 18L, frameType = VideoSyncPacer.FrameType.FRAME)
            assertEquals(6L, pacer.droppedFrameCount)
            assertEquals(2, keyFrameRequests.get())

            // Flush immediately by reducing delay to 0 and verify intact prefix [0, 1, 10, 11, 12] emitted (ZERO broken GOPs!).
            pacer.delayMs = 0
            val deadline = System.currentTimeMillis() + 500L
            while (emittedPts.size < 5 && System.currentTimeMillis() < deadline) {
                Thread.sleep(10)
            }

            assertEquals(listOf(0L, 1L, 10L, 11L, 12L), emittedPts)

            // Even at delayMs = 0 fast path, subsequent P-frames stay suppressed until a fresh IDR arrives!
            pacer.submit(byteArrayOf(0, 0, 0, 1, 0x41, 100), ptsUs = 19L, frameType = VideoSyncPacer.FrameType.FRAME)
            assertEquals(5, emittedPts.size)
            assertTrue(pacer.isAwaitingKeyFrame)

            // Fresh IDR clears awaitingKeyFrame and resumes clean delivery!
            pacer.submit(byteArrayOf(0, 0, 0, 1, 0x65, 1), ptsUs = 200L, frameType = VideoSyncPacer.FrameType.IDR)
            pacer.submit(byteArrayOf(0, 0, 0, 1, 0x41, 2), ptsUs = 216_666L, frameType = VideoSyncPacer.FrameType.FRAME)
            assertFalse("IDR must clear awaitingKeyFrame", pacer.isAwaitingKeyFrame)
            assertEquals(listOf(0L, 1L, 10L, 11L, 12L, 200L, 216_666L), emittedPts)
        } finally {
            pacer.stop()
        }
    }

    @Test
    fun clearDropsQueuedFramesAndReleasesPooledBuffers() {
        val emitted = Collections.synchronizedList(mutableListOf<Long>())
        val pool = ByteBufferPool()
        val pacer = VideoSyncPacer(
            initialDelayMs = 500,
            bufferPool = pool,
            onEmit = { _, _, _, ptsUs -> emitted.add(ptsUs) },
        )

        try {
            pacer.submit(ByteArray(2048), ptsUs = 1L, frameType = VideoSyncPacer.FrameType.IDR)
            pacer.submit(ByteArray(2048), ptsUs = 2L, frameType = VideoSyncPacer.FrameType.FRAME)
            assertEquals(2, pacer.queuedFrameCount)
            assertEquals(4096L, pacer.queuedBytes)

            pacer.clear()
            assertEquals(0, pacer.queuedFrameCount)
            assertEquals(0L, pacer.queuedBytes)
            assertTrue("Cleared buffers should be returned to ByteBufferPool", pool.currentPooledBytes >= 4096L)
            assertEquals(0, emitted.size)
        } finally {
            pacer.stop()
        }
    }

    @Test
    fun byteCapBackpressureEnforcesZeroBrokenGopAndRequestsIdr() {
        val emittedPts = Collections.synchronizedList(mutableListOf<Long>())
        val keyFrameRequests = AtomicInteger(0)
        val pacer = VideoSyncPacer(
            initialDelayMs = 400,
            maxFrames = 60,
            maxBytes = 4096L,
            onKeyFrameNeeded = { keyFrameRequests.incrementAndGet() },
            onEmit = { _, _, _, ptsUs -> emittedPts.add(ptsUs) },
        )

        try {
            // 512B CONFIG + 1024B IDR + four 1024B P-frames (total 5632B > 4096B cap).
            // First 2 P-frames fit (3584B <= 4096B); 3rd & 4th P-frames overflow and trigger awaitingKeyFrame.
            pacer.submit(ByteArray(512), ptsUs = 0L, frameType = VideoSyncPacer.FrameType.CONFIG)
            pacer.submit(ByteArray(1024), ptsUs = 1L, frameType = VideoSyncPacer.FrameType.IDR)
            for (i in 0 until 4) {
                pacer.submit(ByteArray(1024), ptsUs = 10L + i, frameType = VideoSyncPacer.FrameType.FRAME)
            }

            assertTrue("Queued bytes must respect 4096B cap", pacer.queuedBytes <= 4096L)
            assertEquals(2L, pacer.droppedFrameCount)
            assertTrue(pacer.isAwaitingKeyFrame)
            assertEquals(1, keyFrameRequests.get())

            pacer.delayMs = 0
            val deadline = System.currentTimeMillis() + 500L
            while (emittedPts.size < 4 && System.currentTimeMillis() < deadline) {
                Thread.sleep(10)
            }

            assertEquals("Only intact prefix [CONFIG, IDR, P0, P1] may be emitted", listOf(0L, 1L, 10L, 11L), emittedPts)
        } finally {
            pacer.stop()
        }
    }

    @Test
    fun backpressureEvictsSupersededOlderGopCleanlyWithoutBreakingNewerGop() {
        val emittedPts = Collections.synchronizedList(mutableListOf<Long>())
        val keyFrameRequests = AtomicInteger(0)
        val pacer = VideoSyncPacer(
            initialDelayMs = 400,
            maxFrames = 6,
            maxBytes = 1024L * 1024L,
            onKeyFrameNeeded = { keyFrameRequests.incrementAndGet() },
            onEmit = { _, _, _, ptsUs -> emittedPts.add(ptsUs) },
        )

        try {
            // Queue two complete GOPs up to maxFrames=6: [CONFIG(0), IDR1(1), P1(2), P2(3), IDR2(100), P3(101)]
            pacer.submit(byteArrayOf(0, 0, 0, 1, 0x67), ptsUs = 0L, frameType = VideoSyncPacer.FrameType.CONFIG)
            pacer.submit(byteArrayOf(0, 0, 0, 1, 0x65), ptsUs = 1L, frameType = VideoSyncPacer.FrameType.IDR)
            pacer.submit(byteArrayOf(0, 0, 0, 1, 0x41), ptsUs = 2L, frameType = VideoSyncPacer.FrameType.FRAME)
            pacer.submit(byteArrayOf(0, 0, 0, 1, 0x41), ptsUs = 3L, frameType = VideoSyncPacer.FrameType.FRAME)
            pacer.submit(byteArrayOf(0, 0, 0, 1, 0x65), ptsUs = 100L, frameType = VideoSyncPacer.FrameType.IDR)
            pacer.submit(byteArrayOf(0, 0, 0, 1, 0x41), ptsUs = 101L, frameType = VideoSyncPacer.FrameType.FRAME)

            // Submitting P4(102) overflows maxFrames=6 -> entire superseded older GOP [IDR1, P1, P2] is dropped!
            pacer.submit(byteArrayOf(0, 0, 0, 1, 0x41), ptsUs = 102L, frameType = VideoSyncPacer.FrameType.FRAME)

            assertFalse("Newer GOP is completely intact, no IDR request needed", pacer.isAwaitingKeyFrame)
            assertEquals(0, keyFrameRequests.get())
            assertEquals(3L, pacer.droppedFrameCount)

            pacer.delayMs = 0
            val deadline = System.currentTimeMillis() + 500L
            while (emittedPts.size < 4 && System.currentTimeMillis() < deadline) {
                Thread.sleep(10)
            }
            assertEquals(listOf(0L, 100L, 101L, 102L), emittedPts)
        } finally {
            pacer.stop()
        }
    }

    @Test
    fun concurrentPooledWritesAndPacedReadsHaveZeroBufferAliasingCorruption() {
        val pool = ByteBufferPool(maxTotalBytes = 512L * 1024L)
        val totalFrames = 200
        val payloadSize = 4096
        val corruptionCount = AtomicInteger(0)
        val latch = CountDownLatch(totalFrames)

        val pacer = VideoSyncPacer(
            initialDelayMs = 20,
            maxFrames = 256,
            maxBytes = 10L * 1024L * 1024L,
            bufferPool = pool,
            onEmit = { data, offset, length, ptsUs ->
                val expectedByte = (ptsUs and 0xFFL).toByte()
                if (length != payloadSize) {
                    corruptionCount.incrementAndGet()
                } else {
                    for (i in 0 until length) {
                        if (data[offset + i] != expectedByte) {
                            corruptionCount.incrementAndGet()
                            break
                        }
                    }
                }
                latch.countDown()
            },
        )

        try {
            for (seq in 1..totalFrames) {
                val pooled = pool.acquire(payloadSize)
                val fill = (seq and 0xFF).toByte()
                val arr = pooled.buffer.array()
                val off = pooled.buffer.arrayOffset()
                java.util.Arrays.fill(arr, off, off + payloadSize, fill)
                pooled.buffer.position(0)
                pooled.buffer.limit(payloadSize)
                pacer.submitPooled(
                    pooledBuffer = pooled,
                    length = payloadSize,
                    ptsUs = seq.toLong(),
                    frameType = if (seq == 1) VideoSyncPacer.FrameType.IDR else VideoSyncPacer.FrameType.FRAME,
                )
                if (seq % 10 == 0) {
                    Thread.sleep(2)
                }
            }

            assertTrue("Expected all $totalFrames frames to emit", latch.await(3, TimeUnit.SECONDS))
            assertEquals("Zero buffer aliasing corruption permitted", 0, corruptionCount.get())
            assertEquals(totalFrames.toLong(), pacer.emittedFrameCount)
        } finally {
            pacer.stop()
        }
    }

    @Test
    fun ptsAnchoredPacingSmoothsWifiBurstIntoSpacedEmissions() {
        val emitted = Collections.synchronizedList(mutableListOf<EmittedFrame>())
        val latch = CountDownLatch(4)

        val pacer = VideoSyncPacer(
            initialDelayMs = 160,
            onEmit = { data, offset, length, ptsUs ->
                emitted.add(
                    EmittedFrame(
                        data = data.copyOfRange(offset, offset + length),
                        ptsUs = ptsUs,
                        emittedAtNs = System.nanoTime(),
                        emitterThread = Thread.currentThread(),
                    ),
                )
                latch.countDown()
            },
        )

        try {
            // Anchor frame arrives on time at t=0 (pts=100_000us)
            pacer.submit(byteArrayOf(0, 0, 0, 1, 0x65), ptsUs = 100_000L, frameType = VideoSyncPacer.FrameType.IDR)
            // Simulate a 60ms Wi-Fi stall followed by a 3-frame TCP burst arriving simultaneously
            Thread.sleep(60)
            pacer.submit(byteArrayOf(0, 0, 0, 1, 0x41, 1), ptsUs = 120_000L, frameType = VideoSyncPacer.FrameType.FRAME)
            pacer.submit(byteArrayOf(0, 0, 0, 1, 0x41, 2), ptsUs = 140_000L, frameType = VideoSyncPacer.FrameType.FRAME)
            pacer.submit(byteArrayOf(0, 0, 0, 1, 0x41, 3), ptsUs = 160_000L, frameType = VideoSyncPacer.FrameType.FRAME)

            assertTrue("Expected all 4 frames emitted", latch.await(1, TimeUnit.SECONDS))
            assertEquals(listOf(100_000L, 120_000L, 140_000L, 160_000L), emitted.map { it.ptsUs })

            // Burst frames (indices 1..3) have PTS span = 40ms; verify they were smoothed apart rather than dumped in 1ms
            val burstEmitSpanMs = (emitted[3].emittedAtNs - emitted[1].emittedAtNs) / 1_000_000L
            assertTrue(
                "Expected PTS-smoothed burst emission span >= 25ms, got ${burstEmitSpanMs}ms",
                burstEmitSpanMs >= 25L,
            )
        } finally {
            pacer.stop()
        }
    }
}
