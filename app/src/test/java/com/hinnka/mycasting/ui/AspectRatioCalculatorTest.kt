package com.hinnka.mycasting.ui

import com.hinnka.mycasting.ui.util.AspectRatioCalculator
import com.hinnka.mycasting.ui.util.AspectRatioCalculator.VideoDimensions
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class AspectRatioCalculatorTest {

    @Test
    fun `exact 16 by 9 video fills 1080p screen completely`() {
        val result = AspectRatioCalculator.calculateFit(
            containerWidth = 1920,
            containerHeight = 1080,
            videoWidth = 1280,
            videoHeight = 720,
        )
        assertEquals(VideoDimensions(1920, 1080), result)
    }

    @Test
    fun `ultrawide 21 by 9 video letterboxes vertically inside 16 by 9 TV`() {
        val result = AspectRatioCalculator.calculateFit(
            containerWidth = 1920,
            containerHeight = 1080,
            videoWidth = 2560,
            videoHeight = 1080,
        )
        assertEquals(1920, result.width)
        assertEquals(810, result.height)
    }

    @Test
    fun `portrait phone mirroring 9 by 16 pillarboxes cleanly inside 16 by 9 TV`() {
        val result = AspectRatioCalculator.calculateFit(
            containerWidth = 1920,
            containerHeight = 1080,
            videoWidth = 1080,
            videoHeight = 1920,
        )
        assertEquals(608, result.width)
        assertEquals(1080, result.height)
    }

    @Test
    fun `4 by 3 video pillarboxes inside 16 by 9 TV`() {
        val result = AspectRatioCalculator.calculateFit(
            containerWidth = 1280,
            containerHeight = 720,
            videoWidth = 640,
            videoHeight = 480,
        )
        assertEquals(VideoDimensions(960, 720), result)
    }

    @Test
    fun `invalid video dimensions fall back to full container`() {
        assertEquals(
            VideoDimensions(1920, 1080),
            AspectRatioCalculator.calculateFit(1920, 1080, 0, 0),
        )
        assertEquals(
            VideoDimensions(1920, 1080),
            AspectRatioCalculator.calculateFit(1920, 1080, -100, 720),
        )
    }

    @Test
    fun `invalid container dimensions return zero safely`() {
        assertEquals(
            VideoDimensions(0, 0),
            AspectRatioCalculator.calculateFit(0, 1080, 1920, 1080),
        )
    }

    @Test
    fun `calculateSampleSize downsamples large photos by power of two`() {
        // 4032x3024 (12MP iPhone photo) on 1920x1080 TV -> sampleSize >= 2
        val sample4k = AspectRatioCalculator.calculateSampleSize(4032, 3024, 1920, 1080)
        assertTrue("Expected sampleSize >= 2, got $sample4k", sample4k >= 2)
        assertEquals(0, sample4k and (sample4k - 1)) // Power of two

        // Small image already fits -> sampleSize == 1
        assertEquals(1, AspectRatioCalculator.calculateSampleSize(1280, 720, 1920, 1080))
        // Invalid bounds -> safe default 1
        assertEquals(1, AspectRatioCalculator.calculateSampleSize(0, 0, 1920, 1080))
    }
}
