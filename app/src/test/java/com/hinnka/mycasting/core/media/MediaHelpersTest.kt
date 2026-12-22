package com.hinnka.mycasting.core.media

import com.hinnka.mycasting.core.model.AudioCodec
import com.hinnka.mycasting.core.model.VideoCodec
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.atomic.AtomicLong

class MediaHelpersTest {

    @Test
    fun convertAvccToAnnexBReplacesLengthPrefixes() {
        // Two NAL units: [len=2, 0x67, 0x42] and [len=3, 0x68, 0xCE, 0x3C]
        val avcc = byteArrayOf(
            0x00, 0x00, 0x00, 0x02, 0x67, 0x42,
            0x00, 0x00, 0x00, 0x03, 0x68, 0xCE.toByte(), 0x3C,
        )
        val expected = byteArrayOf(
            0x00, 0x00, 0x00, 0x01, 0x67, 0x42,
            0x00, 0x00, 0x00, 0x01, 0x68, 0xCE.toByte(), 0x3C,
        )
        assertArrayEquals(expected, LowLatencyVideoDecoder.convertAvccToAnnexB(avcc))
    }

    @Test
    fun inspectAnnexBDetectsH264SpsPpsAndIdr() {
        val frame = byteArrayOf(
            0x00, 0x00, 0x00, 0x01, 0x67, 0x42, 0x00, 0x1F, // SPS (type 7)
            0x00, 0x00, 0x00, 0x01, 0x68, 0xCE.toByte(), 0x3C, // PPS (type 8)
            0x00, 0x00, 0x00, 0x01, 0x65, 0x88.toByte(), 0x84.toByte(), // IDR (type 5)
        )
        val analysis = LowLatencyVideoDecoder.inspectAnnexB(frame, 0, frame.size, VideoCodec.H264)
        assertTrue(analysis.isKeyFrame)
        assertTrue(analysis.containsConfig)
        assertFalse(analysis.isConfigOnly)
        assertNotNull(analysis.sps)
        assertNotNull(analysis.pps)
    }

    @Test
    fun inspectAnnexBDetectsH264IdrPrecededByAudAndSei() {
        val audSeiIdr = byteArrayOf(
            0x00, 0x00, 0x00, 0x01, 0x09, 0xF0.toByte(), // AUD (type 9)
            0x00, 0x00, 0x00, 0x01, 0x06, 0x05, 0x01, 0xAA.toByte(), // SEI (type 6)
            0x00, 0x00, 0x00, 0x01, 0x65, 0x88.toByte(), 0x84.toByte(), // IDR (type 5)
        )
        val analysis = LowLatencyVideoDecoder.inspectAnnexB(audSeiIdr, 0, audSeiIdr.size, VideoCodec.H264)
        assertTrue("AUD + SEI + IDR must be recognized as IDR keyframe", analysis.isKeyFrame)
        assertFalse(analysis.containsConfig)
        assertFalse(analysis.isConfigOnly)

        // Same prefix with 3-byte start codes and full AUD + SEI + SPS + PPS + IDR
        val fullMultiNal = byteArrayOf(
            0x00, 0x00, 0x01, 0x09, 0xF0.toByte(),
            0x00, 0x00, 0x01, 0x06, 0x01, 0x02,
            0x00, 0x00, 0x01, 0x67, 0x42, 0x00, 0x28,
            0x00, 0x00, 0x01, 0x68, 0xCE.toByte(), 0x3C,
            0x00, 0x00, 0x01, 0x65, 0x88.toByte(),
        )
        val fullAnalysis = LowLatencyVideoDecoder.inspectAnnexB(fullMultiNal, 0, fullMultiNal.size, VideoCodec.H264)
        assertTrue(fullAnalysis.isKeyFrame)
        assertTrue(fullAnalysis.containsConfig)
        assertFalse(fullAnalysis.isConfigOnly)
        assertNotNull(fullAnalysis.sps)
        assertNotNull(fullAnalysis.pps)

        // AUD + SEI + non-IDR P-slice (type 1) must NOT be misclassified as keyframe
        val audSeiPFrame = byteArrayOf(
            0x00, 0x00, 0x00, 0x01, 0x09, 0xF0.toByte(),
            0x00, 0x00, 0x00, 0x01, 0x06, 0x05, 0x00,
            0x00, 0x00, 0x00, 0x01, 0x41, 0x9A.toByte(), 0x22,
        )
        val pAnalysis = LowLatencyVideoDecoder.inspectAnnexB(audSeiPFrame, 0, audSeiPFrame.size, VideoCodec.H264)
        assertFalse(pAnalysis.isKeyFrame)
        assertFalse(pAnalysis.isConfigOnly)
    }

    @Test
    fun inspectAnnexBDetectsConfigOnlyPacket() {
        val configOnly = byteArrayOf(
            0x00, 0x00, 0x01, 0x67, 0x42,
            0x00, 0x00, 0x01, 0x68, 0xCE.toByte(),
        )
        val analysis = LowLatencyVideoDecoder.inspectAnnexB(configOnly, 0, configOnly.size, VideoCodec.H264)
        assertFalse(analysis.isKeyFrame)
        assertTrue(analysis.containsConfig)
        assertTrue(analysis.isConfigOnly)
    }

    @Test
    fun inspectAnnexBDetectsHevcVpsSpsPpsAndIdrWithAudAndSei() {
        // HEVC nalType = (firstByte >> 1) & 0x3F
        // AUD=35 -> 0x46, PREFIX_SEI=39 -> 0x4E, VPS=32 -> 0x40, SPS=33 -> 0x42, PPS=34 -> 0x44
        // IDR_W_RADL=19 -> 0x26, IDR_N_LP=20 -> 0x28
        val hevc = byteArrayOf(
            0x00, 0x00, 0x00, 0x01, 0x46, 0x01, 0x50,
            0x00, 0x00, 0x00, 0x01, 0x4E, 0x01, 0x05,
            0x00, 0x00, 0x00, 0x01, 0x40, 0x01,
            0x00, 0x00, 0x00, 0x01, 0x42, 0x01,
            0x00, 0x00, 0x00, 0x01, 0x44, 0x01,
            0x00, 0x00, 0x00, 0x01, 0x26, 0x01,
        )
        val analysis = LowLatencyVideoDecoder.inspectAnnexB(hevc, 0, hevc.size, VideoCodec.HEVC)
        assertTrue(analysis.isKeyFrame)
        assertTrue(analysis.containsConfig)
        assertFalse(analysis.isConfigOnly)
        assertNotNull(analysis.vps)
        assertNotNull(analysis.sps)
        assertNotNull(analysis.pps)

        val hevcIdrNLp = byteArrayOf(
            0x00, 0x00, 0x00, 0x01, 0x46, 0x01, 0x50,
            0x00, 0x00, 0x00, 0x01, 0x28, 0x01, 0xAF.toByte(),
        )
        val idr20Analysis = LowLatencyVideoDecoder.inspectAnnexB(hevcIdrNLp, 0, hevcIdrNLp.size, VideoCodec.HEVC)
        assertTrue("HEVC AUD + IDR_N_LP (20) must be recognized as keyframe", idr20Analysis.isKeyFrame)
    }

    @Test
    fun videoInputQueueEnforcesZeroBrokenGopAndPreventsBufferAliasing() {
        val pool = ByteBufferPool()
        val dropped = AtomicLong(0L)
        val queue = LowLatencyVideoDecoder.VideoInputQueue(pool, dropped)

        // Initially awaits IDR: P-frame must be suppressed
        val pBytes = byteArrayOf(0, 0, 0, 1, 0x41, 1)
        assertEquals(
            LowLatencyVideoDecoder.EnqueueOutcome.DROPPED_AWAITING_KEYFRAME,
            queue.enqueueMedia(pBytes, 0, pBytes.size, ptsUs = 10L, flags = 0, isKeyFrame = false, maxQueue = 3, nowMs = 100L),
        )
        assertTrue(queue.waitingForKeyFrame)
        assertEquals(1L, dropped.get())

        // Enqueue IDR + 2 P-frames up to maxQueue = 3; mutate source buffer immediately after enqueue
        val idrSrc = byteArrayOf(0, 0, 0, 1, 0x65, 0x11, 0x22)
        assertEquals(
            LowLatencyVideoDecoder.EnqueueOutcome.ENQUEUED,
            queue.enqueueMedia(idrSrc, 0, idrSrc.size, ptsUs = 100L, flags = 1, isKeyFrame = true, maxQueue = 3, nowMs = 110L),
        )
        idrSrc.fill(0x7F) // Overwrite caller's array to verify independent pooled copy

        assertEquals(
            LowLatencyVideoDecoder.EnqueueOutcome.ENQUEUED,
            queue.enqueueMedia(byteArrayOf(0, 0, 0, 1, 0x41, 1), 0, 6, ptsUs = 116L, flags = 0, isKeyFrame = false, maxQueue = 3, nowMs = 126L),
        )
        assertEquals(
            LowLatencyVideoDecoder.EnqueueOutcome.ENQUEUED,
            queue.enqueueMedia(byteArrayOf(0, 0, 0, 1, 0x41, 2), 0, 6, ptsUs = 133L, flags = 0, isKeyFrame = false, maxQueue = 3, nowMs = 143L),
        )
        assertFalse(queue.waitingForKeyFrame)

        // 4th frame (P-frame) overflows maxQueue = 3 -> MUST tail-drop, set waitingForKeyFrame, keep intact prefix!
        assertEquals(
            LowLatencyVideoDecoder.EnqueueOutcome.DROPPED_OVERFLOW_REQUEST_KEYFRAME,
            queue.enqueueMedia(byteArrayOf(0, 0, 0, 1, 0x41, 3), 0, 6, ptsUs = 150L, flags = 0, isKeyFrame = false, maxQueue = 3, nowMs = 160L),
        )
        assertTrue("Queue overflow on P-frame must enter waitingForKeyFrame", queue.waitingForKeyFrame)

        // Subsequent P-frame MUST be suppressed cleanly
        assertEquals(
            LowLatencyVideoDecoder.EnqueueOutcome.DROPPED_AWAITING_KEYFRAME,
            queue.enqueueMedia(byteArrayOf(0, 0, 0, 1, 0x41, 4), 0, 6, ptsUs = 166L, flags = 0, isKeyFrame = false, maxQueue = 3, nowMs = 176L),
        )

        // Verify intact prefix [100, 116, 133] and zero buffer aliasing on IDR bytes
        val first = queue.pollNext()!!
        val copiedBack = ByteArray(first.length)
        first.pooledBuffer.buffer.duplicate().get(copiedBack)
        assertArrayEquals(byteArrayOf(0, 0, 0, 1, 0x65, 0x11, 0x22), copiedBack)
        first.pooledBuffer.release()
        val second = queue.pollNext()!!.also { assertEquals(116L, it.ptsUs); it.pooledBuffer.release() }
        assertNotNull(second)
        val third = queue.pollNext()!!.also { assertEquals(133L, it.ptsUs); it.pooledBuffer.release() }
        assertNotNull(third)
        assertNull(queue.pollNext())

        // Still awaiting IDR after queue drained; next P-frame still dropped, next IDR resumes cleanly!
        assertEquals(
            LowLatencyVideoDecoder.EnqueueOutcome.DROPPED_AWAITING_KEYFRAME,
            queue.enqueueMedia(byteArrayOf(0, 0, 0, 1, 0x41, 5), 0, 6, ptsUs = 183L, flags = 0, isKeyFrame = false, maxQueue = 3, nowMs = 193L),
        )
        assertEquals(
            LowLatencyVideoDecoder.EnqueueOutcome.ENQUEUED,
            queue.enqueueMedia(byteArrayOf(0, 0, 0, 1, 0x65, 0x33), 0, 6, ptsUs = 200L, flags = 1, isKeyFrame = true, maxQueue = 3, nowMs = 210L),
        )
        assertFalse("Fresh IDR must clear waitingForKeyFrame", queue.waitingForKeyFrame)
        queue.clear()
    }

    @Test
    fun videoInputQueueCodecBoundaryDropPurgesBrokenGopUntilNextIdr() {
        val queue = LowLatencyVideoDecoder.VideoInputQueue(ByteBufferPool())
        queue.enqueueMedia(byteArrayOf(0, 0, 0, 1, 0x65), 0, 5, ptsUs = 1L, flags = 1, isKeyFrame = true, maxQueue = 16, nowMs = 10L)
        queue.enqueueMedia(byteArrayOf(0, 0, 0, 1, 0x41, 1), 0, 6, ptsUs = 2L, flags = 0, isKeyFrame = false, maxQueue = 16, nowMs = 20L)
        queue.enqueueMedia(byteArrayOf(0, 0, 0, 1, 0x41, 2), 0, 6, ptsUs = 3L, flags = 0, isKeyFrame = false, maxQueue = 16, nowMs = 30L)

        // Simulate IDR popped and dropped at codec boundary (e.g. oversized input buffer)
        queue.pollNext()!!.pooledBuffer.release()
        val needsIdr = queue.onFrameDroppedAtCodecBoundary(wasConfig = false)
        assertTrue("Should request IDR when no newer IDR is queued", needsIdr)
        assertTrue(queue.waitingForKeyFrame)
        assertTrue("Dependent P-frames of the broken GOP must be purged", queue.isEmpty())
    }

    @Test
    fun videoInputQueuePrependsCsdAheadOfColdStartBufferedIdrOnce() {
        val queue = LowLatencyVideoDecoder.VideoInputQueue(ByteBufferPool())
        val idr = byteArrayOf(0, 0, 0, 1, 0x65, 0x10)
        val pFrame = byteArrayOf(0, 0, 0, 1, 0x41, 0x20)
        val csd = byteArrayOf(0, 0, 0, 1, 0x67, 0x42, 0, 0, 0, 1, 0x68, 0xCE.toByte())

        // Prepending into empty queue is a no-op
        queue.prependConfigIfNeeded(csd, 0, csd.size, nowMs = 5L)
        assertTrue(queue.isEmpty())

        // Buffer initial IDR + P-frame while waiting for Surface
        assertEquals(
            LowLatencyVideoDecoder.EnqueueOutcome.ENQUEUED,
            queue.enqueueMedia(idr, 0, idr.size, ptsUs = 100L, flags = 1, isKeyFrame = true, maxQueue = 16, nowMs = 10L),
        )
        assertEquals(
            LowLatencyVideoDecoder.EnqueueOutcome.ENQUEUED,
            queue.enqueueMedia(pFrame, 0, pFrame.size, ptsUs = 116L, flags = 0, isKeyFrame = false, maxQueue = 16, nowMs = 20L),
        )

        // Prepend CSD once; second call must not duplicate CSD
        queue.prependConfigIfNeeded(csd, 0, csd.size, nowMs = 30L)
        queue.prependConfigIfNeeded(csd, 0, csd.size, nowMs = 35L)
        assertEquals(3, queue.size)

        val first = queue.pollNext()!!
        assertTrue(first.isConfig)
        first.pooledBuffer.release()

        val second = queue.pollNext()!!
        assertTrue(second.isKeyFrame)
        assertEquals(100L, second.ptsUs)
        second.pooledBuffer.release()

        val third = queue.pollNext()!!
        assertFalse(third.isKeyFrame)
        assertEquals(116L, third.ptsUs)
        third.pooledBuffer.release()
    }

    @Test
    fun rankDecoderCandidatesPrioritizesSizeSupportForPortrait1080x2336() {
        val hwSupportingPortrait = LowLatencyVideoDecoder.DecoderCandidateInfo(
            name = "c2.amlogic.avc.decoder",
            isHardware = true,
            isSizeSupported = true,
            vendorScore = 0,
        )
        val swSupportingPortrait = LowLatencyVideoDecoder.DecoderCandidateInfo(
            name = "c2.android.avc.decoder",
            isHardware = false,
            isSizeSupported = true,
            vendorScore = 1,
        )
        val legacyHwRejectingPortrait = LowLatencyVideoDecoder.DecoderCandidateInfo(
            name = "OMX.rk.video_decoder.avc",
            isHardware = true,
            isSizeSupported = false,
            vendorScore = 0,
        )

        // Case 1: HW supports 1080x2336 -> HW wins over SW
        val rankedWithCapableHw = LowLatencyVideoDecoder.rankDecoderCandidates(
            listOf(swSupportingPortrait, hwSupportingPortrait),
            preferHw = true,
        )
        assertEquals("c2.amlogic.avc.decoder", rankedWithCapableHw.first().name)

        // Case 2: Legacy HW caps height at 2160/1088 (rejects 1080x2336), SW supports 1080x2336 -> SW wins cleanly!
        val rankedFallbackToSw = LowLatencyVideoDecoder.rankDecoderCandidates(
            listOf(legacyHwRejectingPortrait, swSupportingPortrait),
            preferHw = true,
        )
        assertEquals("c2.android.avc.decoder", rankedFallbackToSw.first().name)
        assertEquals("OMX.rk.video_decoder.avc", rankedFallbackToSw.last().name)

        // Verify generous KEY_MAX_INPUT_SIZE for 1080x2336 and 2336x1080
        val portraitMaxBytes = LowLatencyVideoDecoder.computeMaxInputBufferBytes(1080, 2336)
        assertTrue("Expected >= 1.5 MiB for 1080x2336, got $portraitMaxBytes", portraitMaxBytes >= 1_500_000)
        assertEquals(portraitMaxBytes, LowLatencyVideoDecoder.computeMaxInputBufferBytes(2336, 1080))
    }

    @Test
    fun stallWatchdogDoesNotFalseTriggerAfterStaticScreenScrollBurst() {
        // Screen was static for 5 seconds (lastOutputAtMs = 1_000ms, nowMs = 6_000ms).
        // User scrolls suddenly and 25 frames queue up quickly (in=125, out=100 -> diff=25 > 20).
        val firstBurstCheck = LowLatencyVideoDecoder.evaluateStallWatchdog(
            queuedInputCount = 125L,
            renderedOutputCount = 100L,
            lastOutputAtMs = 1_000L,
            stallCandidateSinceMs = 0L,
            nowMs = 6_000L,
        )
        assertFalse("Must NOT false-trigger stall on first burst after static screen", firstBurstCheck.stalled)
        assertEquals(6_000L, firstBurstCheck.nextStallCandidateSinceMs)

        // 1 second into backlog: still below STALL_WATCHDOG_MS (2500ms) -> not stalled
        val midwayCheck = LowLatencyVideoDecoder.evaluateStallWatchdog(
            queuedInputCount = 130L,
            renderedOutputCount = 100L,
            lastOutputAtMs = 1_000L,
            stallCandidateSinceMs = firstBurstCheck.nextStallCandidateSinceMs,
            nowMs = 7_000L,
        )
        assertFalse(midwayCheck.stalled)
        assertEquals(6_000L, midwayCheck.nextStallCandidateSinceMs)

        // Sustained backlog for >= 2500ms with zero output -> genuine stall detected!
        val genuineStall = LowLatencyVideoDecoder.evaluateStallWatchdog(
            queuedInputCount = 140L,
            renderedOutputCount = 100L,
            lastOutputAtMs = 1_000L,
            stallCandidateSinceMs = midwayCheck.nextStallCandidateSinceMs,
            nowMs = 8_600L,
        )
        assertTrue("Sustained >=2500ms decode backlog must trigger stall recovery", genuineStall.stalled)
        assertEquals(0L, genuineStall.nextStallCandidateSinceMs)
    }

    @Test
    fun buildAacAudioSpecificConfigMatchesStandardProfiles() {
        // AAC-LC 44100Hz stereo -> objectType=2 (00010), freqIdx=4 (0100), ch=2 (0010) => 0x12, 0x10
        val lc44100 = LowLatencyAudioPlayer.buildAacAudioSpecificConfig(AudioCodec.AAC_LC, 44100, 2)
        assertArrayEquals(byteArrayOf(0x12, 0x10), lc44100)

        // AAC-ELD 44100Hz stereo standard AirPlay ASC
        val eld44100 = LowLatencyAudioPlayer.buildAacAudioSpecificConfig(AudioCodec.AAC_ELD, 44100, 2)
        assertArrayEquals(byteArrayOf(0xF8.toByte(), 0xE8.toByte(), 0x50, 0x00), eld44100)
    }

    @Test
    fun rankAacDecoderNamesPrefersAndroidSoftwareDecodersForAacEld() {
        val available = listOf(
            "OMX.amlogic.aac.decoder.secure",
            "OMX.amlogic.aac.decoder",
            "OMX.google.aac.decoder",
            "c2.android.aac.decoder",
            "c2.amlogic.aac.decoder",
        )

        val eldRanked = LowLatencyAudioPlayer.rankAacDecoderNames(available, AudioCodec.AAC_ELD)
        assertFalse(eldRanked.any { it.endsWith(".secure") })
        assertEquals("c2.android.aac.decoder", eldRanked[0])
        assertEquals("OMX.google.aac.decoder", eldRanked[1])
        assertEquals(4, eldRanked.size)

        val lcRanked = LowLatencyAudioPlayer.rankAacDecoderNames(available, AudioCodec.AAC_LC)
        assertFalse(lcRanked.any { it.endsWith(".secure") })
        assertEquals("OMX.amlogic.aac.decoder", lcRanked[0])
    }
}
