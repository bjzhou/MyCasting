package com.hinnka.mycasting.ui.util

import com.hinnka.mycasting.core.model.StreamStats
import java.util.Locale

/**
 * Pure formatting helpers for playback timestamps, bitrates, and the live StreamStats HUD.
 */
object UiFormatters {

    data class StreamStatsHudModel(
        val resolutionText: String,
        val fpsText: String,
        val bitrateText: String,
        val codecText: String,
        val isHardwareAccelerated: Boolean,
        val decoderBadgeText: String,
        val droppedFramesText: String,
        val latencyText: String,
        val audioUnderrunsText: String,
        val formattedBody: String,
    )

    /**
     * Formats milliseconds as `HH:mm:ss` (when >= 1 hour or [forceHours] is true)
     * or `mm:ss` (when < 1 hour and [forceHours] is false).
     */
    fun formatTime(ms: Long, forceHours: Boolean = false): String {
        val safeSeconds = (ms.coerceAtLeast(0L)) / 1000L
        val hours = safeSeconds / 3600L
        val minutes = (safeSeconds % 3600L) / 60L
        val seconds = safeSeconds % 60L
        return if (forceHours || hours > 0L) {
            String.format(Locale.US, "%02d:%02d:%02d", hours, minutes, seconds)
        } else {
            String.format(Locale.US, "%02d:%02d", minutes, seconds)
        }
    }

    /**
     * Formats a `position / duration` pair consistently (both `HH:mm:ss` if duration >= 1 hour).
     */
    fun formatProgressPair(positionMs: Long, durationMs: Long): String {
        val useHours = durationMs >= 3_600_000L || positionMs >= 3_600_000L
        val pos = formatTime(positionMs, forceHours = useHours)
        val dur = if (durationMs > 0L) formatTime(durationMs, forceHours = useHours) else "--:--"
        return "$pos / $dur"
    }

    /**
     * Formats bitrate in Kbps as Mbps (e.g., `8.4 Mbps`) or kbps for low-bitrate streams.
     */
    fun formatBitrate(bitrateKbps: Int): String {
        if (bitrateKbps <= 0) return "--"
        return if (bitrateKbps >= 1000) {
            String.format(Locale.US, "%.2f Mbps", bitrateKbps / 1000.0)
        } else {
            "$bitrateKbps kbps"
        }
    }

    /**
     * Normalizes MIME/raw codec names to crisp HUD labels (`H.264`, `HEVC`, etc.).
     */
    fun formatCodecName(rawCodec: String): String {
        val trimmed = rawCodec.trim()
        if (trimmed.isEmpty()) return "--"
        return when {
            trimmed.equals("video/avc", ignoreCase = true) ||
                trimmed.equals("h264", ignoreCase = true) ||
                trimmed.equals("avc", ignoreCase = true) -> "H.264"
            trimmed.equals("video/hevc", ignoreCase = true) ||
                trimmed.equals("h265", ignoreCase = true) ||
                trimmed.equals("hevc", ignoreCase = true) -> "HEVC"
            else -> trimmed.uppercase(Locale.US)
        }
    }

    /**
     * Builds the structured & multi-line formatted live [StreamStats] HUD content.
     */
    fun formatStreamStatsHud(stats: StreamStats): StreamStatsHudModel {
        val resolution = if (stats.width > 0 && stats.height > 0) {
            "${stats.width}×${stats.height}"
        } else {
            "--"
        }
        val fps = if (stats.fps > 0f) {
            String.format(Locale.US, "%.1f FPS", stats.fps)
        } else {
            "-- FPS"
        }
        val bitrate = formatBitrate(stats.bitrateKbps)
        val codec = formatCodecName(stats.codec)
        val decoderBadge = if (stats.isHardwareAccelerated) "HW 硬解" else "SW 软解"
        val dropped = if (stats.totalFrames > 0L) {
            "${stats.droppedFrames} / ${stats.totalFrames}"
        } else {
            "${stats.droppedFrames}"
        }
        val latency = if (stats.latencyMs >= 0L) "${stats.latencyMs} ms" else "--"
        val underruns = "${stats.audioUnderruns}"

        val body = buildString {
            append("分辨率: ").append(resolution).append('\n')
            append("帧  率: ").append(fps).append('\n')
            append("码  率: ").append(bitrate).append('\n')
            append("编  码: ").append(codec).append('\n')
            append("丢  帧: ").append(dropped).append('\n')
            append("延  迟: ").append(latency).append('\n')
            append("音频欠载: ").append(underruns)
        }

        return StreamStatsHudModel(
            resolutionText = resolution,
            fpsText = fps,
            bitrateText = bitrate,
            codecText = codec,
            isHardwareAccelerated = stats.isHardwareAccelerated,
            decoderBadgeText = decoderBadge,
            droppedFramesText = dropped,
            latencyText = latency,
            audioUnderrunsText = underruns,
            formattedBody = body,
        )
    }
}
