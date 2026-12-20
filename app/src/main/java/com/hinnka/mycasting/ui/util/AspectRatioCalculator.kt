package com.hinnka.mycasting.ui.util

import kotlin.math.roundToInt

/**
 * Pure geometry helpers for aspect-ratio preserving video surface sizing and
 * memory-safe bitmap downsampling on low-RAM Android TV / projector devices.
 */
object AspectRatioCalculator {

    data class VideoDimensions(
        val width: Int,
        val height: Int,
    )

    /**
     * Computes letterboxed/pillarboxed [VideoDimensions] that fit [videoWidth] x [videoHeight]
     * inside [containerWidth] x [containerHeight] while preserving the exact aspect ratio.
     */
    fun calculateFit(
        containerWidth: Int,
        containerHeight: Int,
        videoWidth: Int,
        videoHeight: Int,
    ): VideoDimensions {
        if (containerWidth <= 0 || containerHeight <= 0) {
            return VideoDimensions(0, 0)
        }
        if (videoWidth <= 0 || videoHeight <= 0) {
            return VideoDimensions(containerWidth, containerHeight)
        }

        val containerRatio = containerWidth.toDouble() / containerHeight.toDouble()
        val videoRatio = videoWidth.toDouble() / videoHeight.toDouble()

        return if (videoRatio > containerRatio) {
            // Video is wider than container -> fit width, letterbox top/bottom
            val targetHeight = (containerWidth / videoRatio).roundToInt().coerceIn(1, containerHeight)
            VideoDimensions(containerWidth, targetHeight)
        } else {
            // Video is taller/narrower than container -> fit height, pillarbox left/right
            val targetWidth = (containerHeight * videoRatio).roundToInt().coerceIn(1, containerWidth)
            VideoDimensions(targetWidth, containerHeight)
        }
    }

    /**
     * Computes a power-of-two `BitmapFactory.Options.inSampleSize` so decoded bitmaps fit
     * comfortably within [reqWidth] x [reqHeight] without causing OOM on 1 GB RAM projectors.
     */
    fun calculateSampleSize(
        srcWidth: Int,
        srcHeight: Int,
        reqWidth: Int,
        reqHeight: Int,
    ): Int {
        if (srcWidth <= 0 || srcHeight <= 0 || reqWidth <= 0 || reqHeight <= 0) {
            return 1
        }
        var inSampleSize = 1
        while ((srcWidth / inSampleSize) > reqWidth * 2 || (srcHeight / inSampleSize) > reqHeight * 2) {
            inSampleSize *= 2
        }
        if ((srcWidth / inSampleSize) > reqWidth || (srcHeight / inSampleSize) > reqHeight) {
            // Keep one extra step if still strictly larger than target display bounds
            if ((srcWidth / (inSampleSize * 2)) >= reqWidth / 2 && (srcHeight / (inSampleSize * 2)) >= reqHeight / 2) {
                inSampleSize *= 2
            }
        }
        return inSampleSize.coerceAtLeast(1)
    }
}
