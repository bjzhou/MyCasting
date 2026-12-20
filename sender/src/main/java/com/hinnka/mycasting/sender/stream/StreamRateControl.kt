package com.hinnka.mycasting.sender.stream

import kotlin.math.roundToInt
import kotlin.math.roundToLong

data class StreamRateSample(
    val fps: Int,
    val bitrateMbps: Float,
    val bitrateBps: Long,
    val elapsedMs: Long
)

/**
 * Thread-safe telemetry tracker computing wire FPS and bitrate over clean monotonic
 * windows of at least [minWindowMs] (default 1000 ms).
 *
 * Strictly excludes codec configuration buffers (`BUFFER_FLAG_CODEC_CONFIG`) so SPS/PPS
 * announcements never inflate FPS or throughput readings.
 */
class StreamStatsTracker(
    private val minWindowMs: Long = DEFAULT_MIN_WINDOW_MS
) {
    private val lock = Any()
    private var windowStartMs: Long = -1L
    private var frameCount: Int = 0
    private var byteCount: Long = 0L

    fun reset(nowMs: Long) {
        synchronized(lock) {
            windowStartMs = nowMs
            frameCount = 0
            byteCount = 0L
        }
    }

    fun recordVideoFrame(sizeBytes: Int, nowMs: Long, isCodecConfig: Boolean = false) {
        if (isCodecConfig || sizeBytes <= 0) return
        synchronized(lock) {
            if (windowStartMs < 0L) {
                windowStartMs = nowMs
            }
            frameCount += 1
            byteCount += sizeBytes.toLong()
        }
    }

    fun sampleIfReady(nowMs: Long): StreamRateSample? {
        synchronized(lock) {
            if (windowStartMs < 0L) {
                windowStartMs = nowMs
                return null
            }
            val elapsedMs = nowMs - windowStartMs
            if (elapsedMs < minWindowMs) {
                return null
            }
            val frames = frameCount
            val bytes = byteCount
            windowStartMs = nowMs
            frameCount = 0
            byteCount = 0L

            val fps = ((frames * 1_000.0) / elapsedMs.toDouble()).roundToInt()
            val bitrateBps = ((bytes * 8_000.0) / elapsedMs.toDouble()).roundToLong()
            val bitrateMbps = bitrateBps.toFloat() / 1_000_000f
            return StreamRateSample(
                fps = fps,
                bitrateMbps = bitrateMbps,
                bitrateBps = bitrateBps,
                elapsedMs = elapsedMs
            )
        }
    }

    companion object {
        const val DEFAULT_MIN_WINDOW_MS = 1_000L
    }
}

/**
 * Closed-loop bitrate guard using `MediaCodec.PARAMETER_KEY_VIDEO_BITRATE`.
 *
 * Never drops already-encoded P-frames (which would corrupt H.264 GOPs and cause TV artifacts).
 * Instead, if an OEM encoder overshoots [targetBitrateBps] or ignores `KEY_MAX_FPS_TO_ENCODER`
 * during fast scrolling on 90/120/144 Hz screens, this controller trims the encoder's dynamic
 * bitrate target and smoothly restores it once wire throughput settles back within budget.
 */
class BitrateFeedbackController(
    val targetBitrateBps: Int,
    val targetFps: Int
) {
    private val minBitrateBps: Int = (targetBitrateBps * MIN_BITRATE_RATIO).roundToInt()
        .coerceAtLeast(ABSOLUTE_MIN_BITRATE_BPS)
    private var currentAppliedBitrateBps: Int = targetBitrateBps

    val appliedBitrateBps: Int
        get() = currentAppliedBitrateBps

    fun reset() {
        currentAppliedBitrateBps = targetBitrateBps
    }

    fun evaluate(sample: StreamRateSample): Int? {
        val target = targetBitrateBps.toLong()
        val overshootThreshold = (target * OVERSHOOT_TRIGGER_RATIO).roundToLong()

        if (sample.bitrateBps > overshootThreshold && sample.bitrateBps > 0L) {
            val ratio = target.toDouble() / sample.bitrateBps.toDouble()
            val next = (currentAppliedBitrateBps * ratio).roundToInt()
                .coerceIn(minBitrateBps, targetBitrateBps)
            if (next < currentAppliedBitrateBps) {
                currentAppliedBitrateBps = next
                return next
            }
            return null
        }

        val fpsOvershoot = targetFps > 0 && sample.fps > (targetFps * FPS_OVERSHOOT_RATIO).roundToInt()
        if (fpsOvershoot && sample.bitrateBps > (target * RECOVERY_THRESHOLD_RATIO).roundToLong()) {
            val fpsRatio = targetFps.toDouble() / sample.fps.toDouble()
            val next = (targetBitrateBps * fpsRatio).roundToInt()
                .coerceIn(minBitrateBps, currentAppliedBitrateBps)
            if (next < currentAppliedBitrateBps) {
                currentAppliedBitrateBps = next
                return next
            }
            return null
        }

        val recoveryThreshold = (target * RECOVERY_THRESHOLD_RATIO).roundToLong()
        if (currentAppliedBitrateBps < targetBitrateBps && sample.bitrateBps <= recoveryThreshold) {
            val step = ((targetBitrateBps - currentAppliedBitrateBps) * RECOVERY_STEP_RATIO)
                .roundToInt()
                .coerceAtLeast((targetBitrateBps * MIN_RECOVERY_STEP_RATIO).roundToInt())
            val next = (currentAppliedBitrateBps + step).coerceAtMost(targetBitrateBps)
            if (next != currentAppliedBitrateBps) {
                currentAppliedBitrateBps = next
                return next
            }
        }

        return null
    }

    companion object {
        const val OVERSHOOT_TRIGGER_RATIO = 1.15
        const val FPS_OVERSHOOT_RATIO = 1.25
        const val RECOVERY_THRESHOLD_RATIO = 0.95
        const val RECOVERY_STEP_RATIO = 0.35
        const val MIN_RECOVERY_STEP_RATIO = 0.08
        const val MIN_BITRATE_RATIO = 0.35
        const val ABSOLUTE_MIN_BITRATE_BPS = 500_000
    }
}
