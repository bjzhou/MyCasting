package com.hinnka.mycasting.sender.stream

import android.media.MediaCodecInfo
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class EncoderAndStatsTest {

    @Test
    fun formatSpecsPreferCbrAndHardwareFpsCapOnApi29PlusWithVbrFallback() {
        val specs = HardwareVideoEncoder.buildFormatSpecs(
            width = 1080,
            height = 2336,
            fps = 60,
            bitrateBps = 8_000_000,
            sdkInt = 34
        )
        assertTrue(specs.size >= 4)

        val primary = specs[0]
        assertEquals("cbr_low_latency", primary.tierName)
        assertEquals(MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_CBR, primary.bitrateMode)
        assertEquals(60f, primary.maxFpsToEncoder)
        assertEquals(60, primary.captureRate)
        assertEquals(60, primary.operatingRate)
        assertEquals(0, primary.maxBFrames)
        assertEquals(2, primary.iFrameIntervalSec)
        assertEquals(1, primary.latency)

        val cbrStandard = specs[1]
        assertEquals("cbr_standard", cbrStandard.tierName)
        assertEquals(MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_CBR, cbrStandard.bitrateMode)
        assertEquals(60f, cbrStandard.maxFpsToEncoder)
        assertEquals(0, cbrStandard.maxBFrames)

        val vbrFallback = specs[2]
        assertEquals("vbr_fallback", vbrFallback.tierName)
        assertEquals(MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_VBR, vbrFallback.bitrateMode)
        // Even if CBR is rejected, hardware FPS cap MUST remain enforced!
        assertEquals(60f, vbrFallback.maxFpsToEncoder)
        assertEquals(0, vbrFallback.maxBFrames)
    }

    @Test
    fun formatSpecsOmitApi29AndApi30KeysOnOlderSdk() {
        val specsApi28 = HardwareVideoEncoder.buildFormatSpecs(
            width = 720,
            height = 1560,
            fps = 30,
            bitrateBps = 4_000_000,
            sdkInt = 28
        )
        val primary = specsApi28.first()
        assertEquals(MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_CBR, primary.bitrateMode)
        assertNull(primary.maxFpsToEncoder)
        assertNull(primary.maxBFrames)
        assertNull(primary.latency)
        assertEquals(30, primary.captureRate)

        val specsApi29 = HardwareVideoEncoder.buildFormatSpecs(
            width = 720,
            height = 1560,
            fps = 30,
            bitrateBps = 4_000_000,
            sdkInt = 29
        )
        assertEquals(30f, specsApi29.first().maxFpsToEncoder)
        assertEquals(0, specsApi29.first().maxBFrames)
        assertNull(specsApi29.first().latency)
    }

    @Test
    fun statsTrackerExcludesCodecConfigAndRequiresFull1SecondWindow() {
        val tracker = StreamStatsTracker(minWindowMs = 1_000L)
        tracker.reset(nowMs = 10_000L)

        // Feed codec config packets — must NOT count toward FPS or bitrate
        repeat(10) {
            tracker.recordVideoFrame(sizeBytes = 64, nowMs = 10_100L, isCodecConfig = true)
        }

        // Feed 30 video frames (~16.6 KB each = 500_000 bytes) over 500ms
        repeat(30) { idx ->
            tracker.recordVideoFrame(sizeBytes = 16_666, nowMs = 10_000L + idx * 16L, isCodecConfig = false)
        }

        // Sub-1000ms window must return null (prevents wild sub-second spikes)
        assertNull(tracker.sampleIfReady(nowMs = 10_500L))
        assertNull(tracker.sampleIfReady(nowMs = 10_999L))

        // Feed another 30 video frames up to 1000ms (total 60 frames, 1_000_000 bytes)
        repeat(29) { idx ->
            tracker.recordVideoFrame(sizeBytes = 16_666, nowMs = 10_500L + idx * 16L, isCodecConfig = false)
        }
        tracker.recordVideoFrame(sizeBytes = 16_706, nowMs = 10_990L, isCodecConfig = false)

        val sample = tracker.sampleIfReady(nowMs = 11_000L)
        assertNotNull(sample)
        assertEquals(60, sample!!.fps)
        assertEquals(8_000_000L, sample.bitrateBps)
        assertEquals(8.0f, sample.bitrateMbps, 0.01f)
        assertEquals(1_000L, sample.elapsedMs)
    }

    @Test
    fun statsTrackerNormalizesOverActualElapsedWindowWhenDelayed() {
        val tracker = StreamStatsTracker(minWindowMs = 1_000L)
        tracker.reset(nowMs = 5_000L)

        // 75 frames and 1_250_000 bytes over 1250ms => exact 60 FPS and 8.0 Mbps (NOT 75 FPS / 10 Mbps!)
        repeat(75) { idx ->
            val bytes = if (idx == 74) 16_716 else 16_666
            tracker.recordVideoFrame(sizeBytes = bytes, nowMs = 5_000L + idx * 16L)
        }
        val sample = tracker.sampleIfReady(nowMs = 6_250L)
        assertNotNull(sample)
        assertEquals(60, sample!!.fps)
        assertEquals(8.0f, sample.bitrateMbps, 0.01f)
    }

    @Test
    fun bitrateFeedbackControllerClampsOvershootAndRecoversSmoothly() {
        val controller = BitrateFeedbackController(targetBitrateBps = 8_000_000, targetFps = 60)

        // Normal CBR within 15% tolerance: no adjustment
        val normal = controller.evaluate(
            StreamRateSample(fps = 60, bitrateMbps = 8.4f, bitrateBps = 8_400_000L, elapsedMs = 1_000L)
        )
        assertNull(normal)
        assertEquals(8_000_000, controller.appliedBitrateBps)

        // Severe 2x scrolling overshoot (16 Mbps): trims dynamically to ~4 Mbps
        val trimmed = controller.evaluate(
            StreamRateSample(fps = 118, bitrateMbps = 16.0f, bitrateBps = 16_000_000L, elapsedMs = 1_000L)
        )
        assertNotNull(trimmed)
        assertEquals(4_000_000, trimmed!!)
        assertEquals(4_000_000, controller.appliedBitrateBps)

        // Once wire throughput drops back under budget, smoothly recovers toward 8 Mbps
        var previous = controller.appliedBitrateBps
        repeat(10) {
            val next = controller.evaluate(
                StreamRateSample(fps = 60, bitrateMbps = 6.0f, bitrateBps = 6_000_000L, elapsedMs = 1_000L)
            )
            if (next != null) {
                assertTrue(next > previous)
                assertTrue(next <= 8_000_000)
                previous = next
            }
        }
        assertEquals(8_000_000, controller.appliedBitrateBps)
    }

    @Test
    fun supports2KAt25MbpsPresetAndMigratesLegacyBitrate() {
        assertEquals(25, MirrorConfig.MAX_BITRATE_MBPS)
        assertEquals(listOf(4, 8, 16, 25), MirrorConfig.BITRATE_PRESETS_MBPS)
        assertEquals(25, MirrorConfig.normalizeSavedBitrate(25))
        assertEquals(16, MirrorConfig.normalizeSavedBitrate(12))
        assertEquals(8, MirrorConfig.normalizeSavedBitrate(99))

        val specs2K = HardwareVideoEncoder.buildFormatSpecs(
            width = 2560,
            height = 1440,
            fps = 60,
            bitrateBps = 25_000_000,
            sdkInt = 34
        )
        assertEquals(2560, specs2K.first().width)
        assertEquals(1440, specs2K.first().height)
        assertEquals(25_000_000, specs2K.first().bitrateBps)
    }
}
