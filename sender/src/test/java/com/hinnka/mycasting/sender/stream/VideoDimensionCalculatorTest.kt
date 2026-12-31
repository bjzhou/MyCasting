package com.hinnka.mycasting.sender.stream

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs

class VideoDimensionCalculatorTest {

    @Test
    fun portrait1080x2340UsesShortEdgeResolutionAt1080pAnd720p() {
        val p1080 = VideoDimensionCalculator.calculate(
            sourceWidth = 1080,
            sourceHeight = 2340,
            qualityMaxWidth = QualityPreset.P1080.maxWidth,
            qualityMaxHeight = QualityPreset.P1080.maxHeight,
            tvMaxWidth = 1920,
            tvMaxHeight = 1080
        )
        assertEquals(1080, p1080.width)
        assertEquals(2336, p1080.height)
        assertEquals(0, p1080.width % 8)
        assertEquals(0, p1080.height % 8)

        val p720 = VideoDimensionCalculator.calculate(
            sourceWidth = 1080,
            sourceHeight = 2340,
            qualityMaxWidth = QualityPreset.P720.maxWidth,
            qualityMaxHeight = QualityPreset.P720.maxHeight,
            tvMaxWidth = 1920,
            tvMaxHeight = 1080
        )
        assertEquals(720, p720.width)
        assertEquals(1560, p720.height)
        assertEquals(0, p720.width % 8)
        assertEquals(0, p720.height % 8)
    }

    @Test
    fun portrait1440x3120ScalesDownByShortEdgeAt1080p() {
        val p1080 = VideoDimensionCalculator.calculate(
            sourceWidth = 1440,
            sourceHeight = 3120,
            qualityMaxWidth = QualityPreset.P1080.maxWidth,
            qualityMaxHeight = QualityPreset.P1080.maxHeight,
            tvMaxWidth = 1920,
            tvMaxHeight = 1080
        )
        assertEquals(1080, p1080.width)
        assertEquals(2336, p1080.height)
        assertEquals(0, p1080.width % 8)
        assertEquals(0, p1080.height % 8)
    }

    @Test
    fun landscape2340x1080UsesShortEdgeResolutionAt1080pAnd720p() {
        val p1080 = VideoDimensionCalculator.calculate(
            sourceWidth = 2340,
            sourceHeight = 1080,
            qualityMaxWidth = QualityPreset.P1080.maxWidth,
            qualityMaxHeight = QualityPreset.P1080.maxHeight,
            tvMaxWidth = 1920,
            tvMaxHeight = 1080
        )
        assertEquals(2336, p1080.width)
        assertEquals(1080, p1080.height)
        assertEquals(0, p1080.width % 8)
        assertEquals(0, p1080.height % 8)

        val p720 = VideoDimensionCalculator.calculate(
            sourceWidth = 2340,
            sourceHeight = 1080,
            qualityMaxWidth = QualityPreset.P720.maxWidth,
            qualityMaxHeight = QualityPreset.P720.maxHeight,
            tvMaxWidth = 1920,
            tvMaxHeight = 1080
        )
        assertEquals(1560, p720.width)
        assertEquals(720, p720.height)
        assertEquals(0, p720.width % 8)
        assertEquals(0, p720.height % 8)
    }

    @Test
    fun landscape16x9KeepsExact1080pAnd720pWith8PixelAlignment() {
        val p1080 = VideoDimensionCalculator.calculate(
            sourceWidth = 2560,
            sourceHeight = 1440,
            qualityMaxWidth = QualityPreset.P1080.maxWidth,
            qualityMaxHeight = QualityPreset.P1080.maxHeight,
            tvMaxWidth = 1920,
            tvMaxHeight = 1080
        )
        assertEquals(1920, p1080.width)
        assertEquals(1080, p1080.height)

        val p720 = VideoDimensionCalculator.calculate(
            sourceWidth = 2560,
            sourceHeight = 1440,
            qualityMaxWidth = QualityPreset.P720.maxWidth,
            qualityMaxHeight = QualityPreset.P720.maxHeight,
            tvMaxWidth = 1920,
            tvMaxHeight = 1080
        )
        assertEquals(1280, p720.width)
        assertEquals(720, p720.height)

        // 2K preset with 4K-capable TV preserves full 2560x1440 and portrait 1440x3120
        val p1440Landscape = VideoDimensionCalculator.calculate(
            sourceWidth = 2560,
            sourceHeight = 1440,
            qualityMaxWidth = QualityPreset.P1440.maxWidth,
            qualityMaxHeight = QualityPreset.P1440.maxHeight,
            tvMaxWidth = 3840,
            tvMaxHeight = 2160
        )
        assertEquals(2560, p1440Landscape.width)
        assertEquals(1440, p1440Landscape.height)

        val p1440Portrait = VideoDimensionCalculator.calculate(
            sourceWidth = 1440,
            sourceHeight = 3120,
            qualityMaxWidth = QualityPreset.P1440.maxWidth,
            qualityMaxHeight = QualityPreset.P1440.maxHeight,
            tvMaxWidth = 3840,
            tvMaxHeight = 2160
        )
        assertEquals(1440, p1440Portrait.width)
        assertEquals(3120, p1440Portrait.height)
        assertEquals(QualityPreset.P1440, QualityPreset.fromId("1440p"))
        assertEquals(QualityPreset.P1440, QualityPreset.fromId("2k"))
    }

    @Test
    fun capsShortEdgeToLowerTvMaxResolutionAndNeverUpscales() {
        // User chose 1080p, but TV only allows 1280x720 (short cap = 720)
        val portraitCapped = VideoDimensionCalculator.calculate(
            sourceWidth = 1080,
            sourceHeight = 2340,
            qualityMaxWidth = QualityPreset.P1080.maxWidth,
            qualityMaxHeight = QualityPreset.P1080.maxHeight,
            tvMaxWidth = 1280,
            tvMaxHeight = 720
        )
        assertEquals(720, portraitCapped.width)
        assertEquals(1560, portraitCapped.height)

        // Small 540x960 screen must never be upscaled to 1080p
        val noUpscale = VideoDimensionCalculator.calculate(
            sourceWidth = 540,
            sourceHeight = 960,
            qualityMaxWidth = QualityPreset.P1080.maxWidth,
            qualityMaxHeight = QualityPreset.P1080.maxHeight,
            tvMaxWidth = 1920,
            tvMaxHeight = 1080
        )
        assertTrue(noUpscale.width <= 540)
        assertTrue(noUpscale.height <= 960)
        assertEquals(536, noUpscale.width)
        assertEquals(960, noUpscale.height)
    }

    @Test
    fun clampToSupportedSizeOnlyClampsWhenHardwareEncoderRejectsSize() {
        val desired = VideoSize(1080, 2336)

        // Supported encoder: untouched!
        val untouched = VideoDimensionCalculator.clampToSupportedSize(desired) { _, _ -> true }
        assertEquals(desired, untouched)

        // Hardware encoder rejecting height > 2048: uniformly scales down while preserving aspect ratio
        val clamped = VideoDimensionCalculator.clampToSupportedSize(desired) { w, h ->
            w <= 2048 && h <= 2048
        }
        assertEquals(0, clamped.width % 8)
        assertEquals(0, clamped.height % 8)
        assertTrue(clamped.width <= 2048)
        assertTrue(clamped.height <= 2048)
        assertEquals(2048, clamped.height)
        val srcAspect = 1080.0 / 2336.0
        val outAspect = clamped.width.toDouble() / clamped.height.toDouble()
        assertTrue("Aspect drifted: src=$srcAspect out=$outAspect", abs(srcAspect - outAspect) < 0.01)
    }

    @Test
    fun resolveOrientedBoundsHandlesStaleServiceConfigurationOnRotation() {
        // Portrait phone rotated 90 degrees while WindowMetrics still reports stale portrait bounds
        val rotatedFromStale = VideoDimensionCalculator.resolveOrientedBounds(
            boundsWidth = 1080,
            boundsHeight = 2340,
            modePhysicalWidth = 1080,
            modePhysicalHeight = 2340,
            rotationDegrees = 90
        )
        assertEquals(VideoSize(2340, 1080), rotatedFromStale)

        // Portrait phone rotated 90 degrees with already-updated landscape bounds
        val rotatedFresh = VideoDimensionCalculator.resolveOrientedBounds(
            boundsWidth = 2340,
            boundsHeight = 1080,
            modePhysicalWidth = 1080,
            modePhysicalHeight = 2340,
            rotationDegrees = 90
        )
        assertEquals(VideoSize(2340, 1080), rotatedFresh)

        // Portrait phone back at 0 degrees while WindowMetrics still reports stale landscape bounds
        val portraitFromStale = VideoDimensionCalculator.resolveOrientedBounds(
            boundsWidth = 2340,
            boundsHeight = 1080,
            modePhysicalWidth = 1080,
            modePhysicalHeight = 2340,
            rotationDegrees = 0
        )
        assertEquals(VideoSize(1080, 2340), portraitFromStale)
    }
}
