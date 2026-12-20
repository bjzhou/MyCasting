package com.hinnka.mycasting.protocol.miracast

import com.hinnka.mycasting.core.model.AppSettings
import com.hinnka.mycasting.core.model.AudioCodec
import com.hinnka.mycasting.core.model.ResolutionPreset
import com.hinnka.mycasting.core.model.VideoCodec
import java.util.Locale

/**
 * Negotiated Miracast video stream parameters parsed from M4 `wfd_video_formats`.
 */
data class NegotiatedVideoFormat(
    val codec: VideoCodec = VideoCodec.H264,
    val width: Int = 1920,
    val height: Int = 1080,
    val fps: Int = 30,
)

/**
 * Negotiated Miracast audio stream parameters parsed from M4 `wfd_audio_codecs`.
 */
data class NegotiatedAudioFormat(
    val codec: AudioCodec = AudioCodec.PCM,
    val sampleRate: Int = 48000,
    val channels: Int = 2,
)

/**
 * Wi-Fi Display (WFD 1.0) capability builder and negotiator.
 *
 * Encodes `wfd_video_formats` CEA/VESA/HH resolution bitmasks strictly capped to
 * [AppSettings.maxResolution] and [AppSettings.maxFps], and parses Source M4 selections.
 */
object WfdCapabilities {

    const val DEFAULT_CONTROL_PORT = 7236
    const val DEFAULT_AUDIO_CODECS = "LPCM 00000003 00, AAC 00000001 00"

    private data class ResolutionMode(
        val bitIndex: Int,
        val width: Int,
        val height: Int,
        val fps: Int,
        val interlaced: Boolean = false,
    )

    // WFA Wi-Fi Display Spec Table 5-14: CEA Resolutions
    private val CEA_MODES = listOf(
        ResolutionMode(0, 640, 480, 60),
        ResolutionMode(1, 720, 480, 60),
        ResolutionMode(2, 720, 480, 60, interlaced = true),
        ResolutionMode(3, 720, 576, 50),
        ResolutionMode(4, 720, 576, 50, interlaced = true),
        ResolutionMode(5, 1280, 720, 30),
        ResolutionMode(6, 1280, 720, 60),
        ResolutionMode(7, 1920, 1080, 30),
        ResolutionMode(8, 1920, 1080, 60),
        ResolutionMode(9, 1920, 1080, 60, interlaced = true),
        ResolutionMode(10, 1280, 720, 25),
        ResolutionMode(11, 1280, 720, 50),
        ResolutionMode(12, 1920, 1080, 25),
        ResolutionMode(13, 1920, 1080, 50),
        ResolutionMode(14, 1920, 1080, 50, interlaced = true),
        ResolutionMode(15, 1280, 720, 24),
        ResolutionMode(16, 1920, 1080, 24),
    )

    // WFA Wi-Fi Display Spec Table 5-15: VESA Resolutions
    private val VESA_MODES = listOf(
        ResolutionMode(0, 800, 600, 30),
        ResolutionMode(1, 800, 600, 60),
        ResolutionMode(2, 1024, 768, 30),
        ResolutionMode(3, 1024, 768, 60),
        ResolutionMode(4, 1152, 864, 30),
        ResolutionMode(5, 1152, 864, 60),
        ResolutionMode(6, 1280, 768, 30),
        ResolutionMode(7, 1280, 768, 60),
        ResolutionMode(8, 1280, 800, 30),
        ResolutionMode(9, 1280, 800, 60),
        ResolutionMode(10, 1360, 768, 30),
        ResolutionMode(11, 1360, 768, 60),
        ResolutionMode(12, 1366, 768, 30),
        ResolutionMode(13, 1366, 768, 60),
        ResolutionMode(14, 1280, 1024, 30),
        ResolutionMode(15, 1280, 1024, 60),
        ResolutionMode(16, 1400, 1050, 30),
        ResolutionMode(17, 1400, 1050, 60),
        ResolutionMode(18, 1440, 900, 30),
        ResolutionMode(19, 1440, 900, 60),
        ResolutionMode(20, 1600, 900, 30),
        ResolutionMode(21, 1600, 900, 60),
        ResolutionMode(22, 1600, 1200, 30),
        ResolutionMode(23, 1600, 1200, 60),
        ResolutionMode(24, 1680, 1024, 30),
        ResolutionMode(25, 1680, 1024, 60),
        ResolutionMode(26, 1680, 1050, 30),
        ResolutionMode(27, 1680, 1050, 60),
        ResolutionMode(28, 1920, 1200, 30),
    )

    // WFA Wi-Fi Display Spec Table 5-16: Handheld (HH) Resolutions
    private val HH_MODES = listOf(
        ResolutionMode(0, 800, 480, 30),
        ResolutionMode(1, 800, 480, 60),
        ResolutionMode(2, 854, 480, 30),
        ResolutionMode(3, 854, 480, 60),
        ResolutionMode(4, 864, 480, 30),
        ResolutionMode(5, 864, 480, 60),
        ResolutionMode(6, 640, 360, 30),
        ResolutionMode(7, 640, 360, 60),
        ResolutionMode(8, 960, 540, 30),
        ResolutionMode(9, 960, 540, 60),
        ResolutionMode(10, 848, 480, 30),
        ResolutionMode(11, 848, 480, 60),
    )

    // H.264 profiles: bit 0 = CBP, bit 1 = CHP
    private const val PROFILE_CBP_CHP = 0x03

    // H.264 level masks: bit 0=3.1, bit 1=3.2, bit 2=4.0, bit 3=4.1, bit 4=4.2
    private const val LEVEL_MASK_3_1 = 0x01
    private const val LEVEL_MASK_3_2 = 0x03
    private const val LEVEL_MASK_4_1 = 0x0F
    private const val LEVEL_MASK_4_2 = 0x1F

    /**
     * Builds the WFD 1.0 `wfd_video_formats` parameter value capped to [settings.maxResolution]
     * (720p or 1080p for WFD 1.0) and [settings.maxFps] (30 or 60 fps).
     */
    fun buildVideoFormats(settings: AppSettings): String {
        return buildVideoFormats(settings.maxResolution, settings.maxFps)
    }

    fun buildVideoFormats(maxResolution: ResolutionPreset, maxFps: Int): String {
        val allow1080p = maxResolution != ResolutionPreset.HD_720P
        val allow60fps = maxFps >= 60
        val capWidth = if (allow1080p) 1920 else 1280
        val capHeight = if (allow1080p) 1080 else 720
        val capFps = if (allow60fps) 60 else 30

        // Native mode byte: bits[7:3] = CEA index, bits[2:0] = 0b000 (CEA table)
        val nativeCeaIndex = when {
            allow1080p && allow60fps -> 8 // 1920x1080 p60
            allow1080p -> 7               // 1920x1080 p30
            allow60fps -> 6               // 1280x720 p60
            else -> 5                     // 1280x720 p30
        }
        val nativeByte = (nativeCeaIndex shl 3) and 0xFF

        val levelMask = when {
            allow1080p && allow60fps -> LEVEL_MASK_4_2
            allow1080p -> LEVEL_MASK_4_1
            allow60fps -> LEVEL_MASK_3_2
            else -> LEVEL_MASK_3_1
        }

        // CEA bit 0 (640x480 p60) is mandatory per WFD 1.0 specification.
        var ceaMask = 1L shl 0
        for (mode in CEA_MODES) {
            if (mode.interlaced) continue
            if (mode.width <= capWidth && mode.height <= capHeight && mode.fps <= capFps) {
                ceaMask = ceaMask or (1L shl mode.bitIndex)
            }
        }

        var vesaMask = 0L
        for (mode in VESA_MODES) {
            if (mode.width <= capWidth && mode.height <= capHeight && mode.fps <= capFps) {
                vesaMask = vesaMask or (1L shl mode.bitIndex)
            }
        }

        var hhMask = 0L
        for (mode in HH_MODES) {
            if (mode.width <= capWidth && mode.height <= capHeight && mode.fps <= capFps) {
                hhMask = hhMask or (1L shl mode.bitIndex)
            }
        }

        return String.format(
            Locale.US,
            "%02x 00 %02x %02x %08x %08x %08x 00 0000 0000 00 none none",
            nativeByte,
            PROFILE_CBP_CHP,
            levelMask,
            ceaMask,
            vesaMask,
            hhMask,
        )
    }

    /**
     * Builds the full map of WFD Sink capabilities for M3 `GET_PARAMETER` responses.
     */
    fun buildM3Parameters(settings: AppSettings, localRtpPort: Int): Map<String, String> {
        return linkedMapOf(
            "wfd_video_formats" to buildVideoFormats(settings),
            "wfd_audio_codecs" to DEFAULT_AUDIO_CODECS,
            "wfd_client_rtp_ports" to "RTP/AVP/UDP;unicast $localRtpPort 0 mode=play",
            "wfd_content_protection" to "none",
            "wfd_uibc_capability" to "none",
            "wfd_coupled_sink" to "none",
            "wfd_standby_resume_capability" to "none",
            "wfd_3d_video_formats" to "none",
            "wfd_display_edid" to "none",
            "wfd_connector_type" to "05",
            "wfd_I2C" to "none",
        )
    }

    /**
     * Parses the Source's M4 `wfd_video_formats` line to extract negotiated resolution and FPS.
     */
    fun parseNegotiatedVideoFormat(
        value: String,
        fallback: NegotiatedVideoFormat = NegotiatedVideoFormat(),
    ): NegotiatedVideoFormat {
        val trimmed = value.trim()
        if (trimmed.isEmpty() || trimmed.equals("none", ignoreCase = true)) {
            return fallback
        }
        val tokens = trimmed.split(Regex("\\s+"))
        // Standard H.264 descriptor has at least 7 tokens:
        // [0]=native [1]=preferred [2]=profile [3]=level [4]=cea [5]=vesa [6]=hh ...
        if (tokens.size < 7) return fallback

        val ceaMask = tokens[4].toLongOrNull(16) ?: 0L
        val vesaMask = tokens[5].toLongOrNull(16) ?: 0L
        val hhMask = tokens[6].toLongOrNull(16) ?: 0L

        val selected = findHighestMode(CEA_MODES, ceaMask)
            ?: findHighestMode(VESA_MODES, vesaMask)
            ?: findHighestMode(HH_MODES, hhMask)

        return if (selected != null) {
            NegotiatedVideoFormat(
                codec = VideoCodec.H264,
                width = selected.width,
                height = selected.height,
                fps = selected.fps,
            )
        } else {
            fallback
        }
    }

    /**
     * Parses the Source's M4 `wfd_audio_codecs` line (e.g. `LPCM 00000002 00` or `AAC 00000001 00`).
     */
    fun parseNegotiatedAudioCodec(
        value: String,
        fallback: NegotiatedAudioFormat = NegotiatedAudioFormat(),
    ): NegotiatedAudioFormat {
        val trimmed = value.trim()
        if (trimmed.isEmpty() || trimmed.equals("none", ignoreCase = true)) {
            return fallback
        }
        val firstCodec = trimmed.substringBefore(",").trim()
        val tokens = firstCodec.split(Regex("\\s+"))
        if (tokens.size < 2) return fallback

        val name = tokens[0].uppercase(Locale.US)
        val modeMask = tokens[1].toLongOrNull(16) ?: 0L

        return when (name) {
            "LPCM" -> {
                // Bit 0 = 44.1 kHz 16-bit 2ch; Bit 1 = 48 kHz 16-bit 2ch
                val sampleRate = if ((modeMask and 0x02L) != 0L) 48000 else 44100
                NegotiatedAudioFormat(AudioCodec.PCM, sampleRate = sampleRate, channels = 2)
            }
            "AAC" -> {
                // Bit 0 = 48 kHz 2ch; Bit 1 = 48 kHz 4ch; Bit 2 = 48 kHz 6ch; Bit 3 = 48 kHz 8ch
                NegotiatedAudioFormat(AudioCodec.AAC_LC, sampleRate = 48000, channels = 2)
            }
            else -> fallback
        }
    }

    private fun findHighestMode(modes: List<ResolutionMode>, mask: Long): ResolutionMode? {
        if (mask == 0L) return null
        var best: ResolutionMode? = null
        for (mode in modes) {
            if ((mask and (1L shl mode.bitIndex)) != 0L) {
                if (best == null ||
                    mode.width * mode.height > best.width * best.height ||
                    (mode.width * mode.height == best.width * best.height && mode.fps > best.fps)
                ) {
                    best = mode
                }
            }
        }
        return best
    }
}
