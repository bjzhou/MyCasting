package com.hinnka.mycasting.sender.stream

import kotlin.math.floor

data class VideoSize(
    val width: Int,
    val height: Int
)

/**
 * Calculates short-edge-based, 8-pixel-aligned encoder dimensions that preserve phone
 * portrait/landscape aspect ratios without shrinking portrait phones down to 16:9 landscape height.
 *
 * Resolution presets (`720p` -> 720, `1080p` -> 1080) and TV capabilities (`min(tvMaxW, tvMaxH)`)
 * cap the **short edge** of the phone screen (`scale = min(1.0, targetShort / srcShort)`), so:
 * - Portrait `1080x2340` @ 1080p -> `1080x2336`
 * - Portrait `1440x3120` @ 1080p -> `1080x2336`
 * - Portrait `1080x2340` @ 720p  -> `720x1560`
 * - Landscape `2340x1080` @ 1080p -> `2336x1080`
 * - Landscape `2340x1080` @ 720p  -> `1560x720`
 */
object VideoDimensionCalculator {

    const val DEFAULT_ALIGNMENT = 8
    const val MIN_DIMENSION = 16
    private const val FLOAT_EPSILON = 1e-6

    fun calculate(
        sourceWidth: Int,
        sourceHeight: Int,
        qualityMaxWidth: Int,
        qualityMaxHeight: Int,
        tvMaxWidth: Int,
        tvMaxHeight: Int,
        alignment: Int = DEFAULT_ALIGNMENT
    ): VideoSize {
        require(sourceWidth > 0 && sourceHeight > 0) {
            "Source dimensions must be positive: ${sourceWidth}x$sourceHeight"
        }
        require(qualityMaxWidth > 0 && qualityMaxHeight > 0) {
            "Quality bounds must be positive: ${qualityMaxWidth}x$qualityMaxHeight"
        }
        require(tvMaxWidth > 0 && tvMaxHeight > 0) {
            "TV bounds must be positive: ${tvMaxWidth}x$tvMaxHeight"
        }
        require(alignment >= 2 && alignment % 2 == 0) {
            "Alignment must be a positive even integer: $alignment"
        }

        val minDim = alignment.coerceAtLeast(MIN_DIMENSION)
        val presetShortEdge = minOf(qualityMaxWidth, qualityMaxHeight)
        val tvShortCap = minOf(tvMaxWidth, tvMaxHeight)
        val srcShort = minOf(sourceWidth, sourceHeight)

        val targetShort = minOf(presetShortEdge, tvShortCap, srcShort).coerceAtLeast(minDim)
        val scale = minOf(1.0, targetShort.toDouble() / srcShort.toDouble())

        val rawW = sourceWidth * scale
        val rawH = sourceHeight * scale

        val width = floorToMultiple(rawW, alignment).coerceAtLeast(minDim)
        val height = floorToMultiple(rawH, alignment).coerceAtLeast(minDim)

        return VideoSize(width = width, height = height)
    }

    /**
     * Fallback safety guard: leaves [desired] completely untouched when the device's hardware
     * encoder supports it, and only scales down uniformly (preserving aspect ratio and alignment)
     * when [isSupported] literally rejects `(desired.width, desired.height)`.
     */
    fun clampToSupportedSize(
        desired: VideoSize,
        alignment: Int = DEFAULT_ALIGNMENT,
        isSupported: (width: Int, height: Int) -> Boolean
    ): VideoSize {
        require(desired.width > 0 && desired.height > 0) {
            "Desired dimensions must be positive: ${desired.width}x${desired.height}"
        }
        require(alignment >= 2 && alignment % 2 == 0) {
            "Alignment must be a positive even integer: $alignment"
        }

        if (isSupported(desired.width, desired.height)) {
            return desired
        }

        val minDim = alignment.coerceAtLeast(MIN_DIMENSION)
        var low = minOf(
            minDim.toDouble() / desired.width.toDouble(),
            minDim.toDouble() / desired.height.toDouble()
        ).coerceIn(0.05, 1.0)
        var high = 1.0
        var best: VideoSize? = null

        repeat(24) {
            val mid = (low + high) * 0.5
            val candW = floorToMultiple(desired.width * mid, alignment).coerceAtLeast(minDim)
            val candH = floorToMultiple(desired.height * mid, alignment).coerceAtLeast(minDim)
            if (isSupported(candW, candH)) {
                best = VideoSize(candW, candH)
                low = mid
            } else {
                high = mid
            }
        }

        return best ?: desired
    }

    /**
     * Resolves display bounds against the panel's natural [modePhysicalWidth]x[modePhysicalHeight]
     * and live [rotationDegrees] so portrait <-> landscape rotations immediately report accurate
     * dimensions even if a Service's WindowMetrics Configuration lags by one callback.
     */
    fun resolveOrientedBounds(
        boundsWidth: Int,
        boundsHeight: Int,
        modePhysicalWidth: Int,
        modePhysicalHeight: Int,
        rotationDegrees: Int
    ): VideoSize {
        val safeW = boundsWidth.coerceAtLeast(MIN_DIMENSION)
        val safeH = boundsHeight.coerceAtLeast(MIN_DIMENSION)
        if (modePhysicalWidth <= 0 || modePhysicalHeight <= 0 || modePhysicalWidth == modePhysicalHeight) {
            return VideoSize(safeW, safeH)
        }

        val naturalPortrait = modePhysicalHeight > modePhysicalWidth
        val isRotated90Or270 = rotationDegrees == 90 || rotationDegrees == 270
        val expectedPortrait = if (isRotated90Or270) !naturalPortrait else naturalPortrait
        val boundsPortrait = safeH > safeW

        return if (safeW != safeH && boundsPortrait != expectedPortrait) {
            VideoSize(width = safeH, height = safeW)
        } else {
            VideoSize(width = safeW, height = safeH)
        }
    }

    private fun floorToMultiple(value: Double, multiple: Int): Int {
        return (floor((value + FLOAT_EPSILON) / multiple) * multiple).toInt()
    }
}
