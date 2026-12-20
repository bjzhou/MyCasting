package com.hinnka.mycasting.protocol.miracast

import com.hinnka.mycasting.core.model.AppSettings
import com.hinnka.mycasting.core.model.AudioCodec
import com.hinnka.mycasting.core.model.ResolutionPreset
import com.hinnka.mycasting.core.model.VideoCodec
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class WfdCapabilitiesTest {

    @Test
    fun `buildVideoFormats caps 720p30 preset strictly to 720p and 30fps`() {
        val formatted = WfdCapabilities.buildVideoFormats(ResolutionPreset.HD_720P, maxFps = 30)
        val tokens = formatted.split(" ")
        assertEquals(13, tokens.size)

        // Native CEA index 5 (1280x720p30) -> (5 << 3) = 0x28
        assertEquals("28", tokens[0])
        assertEquals("00", tokens[1])
        assertEquals("03", tokens[2]) // CBP + CHP
        assertEquals("01", tokens[3]) // Level 3.1

        val ceaMask = tokens[4].toLong(16)
        val vesaMask = tokens[5].toLong(16)
        val hhMask = tokens[6].toLong(16)

        // Mandatory 640x480p60 (bit 0) and 720p30 (bit 5) enabled
        assertTrue((ceaMask and (1L shl 0)) != 0L)
        assertTrue((ceaMask and (1L shl 5)) != 0L)
        // 720p60 (bit 6), 1080p30 (bit 7), 1080p60 (bit 8) MUST be excluded
        assertEquals(0L, ceaMask and (1L shl 6))
        assertEquals(0L, ceaMask and (1L shl 7))
        assertEquals(0L, ceaMask and (1L shl 8))

        // VESA 60fps bit 1 (800x600p60) and >720p heights excluded; 800x600p30 (bit 0) included
        assertTrue((vesaMask and (1L shl 0)) != 0L)
        assertEquals(0L, vesaMask and (1L shl 1))
        assertEquals(0L, vesaMask and (1L shl 2)) // 1024x768 > 720 height

        // HH 30fps modes included, 60fps odd bits excluded
        assertTrue((hhMask and (1L shl 0)) != 0L)
        assertEquals(0L, hhMask and (1L shl 1))
    }

    @Test
    fun `buildVideoFormats configures 1080p30 preset correctly`() {
        val formatted = WfdCapabilities.buildVideoFormats(ResolutionPreset.FHD_1080P, maxFps = 30)
        val tokens = formatted.split(" ")
        assertEquals(13, tokens.size)

        // Native CEA index 7 (1920x1080p30) -> (7 << 3) = 0x38
        assertEquals("38", tokens[0])
        assertEquals("0f", tokens[3]) // Up to Level 4.1

        val ceaMask = tokens[4].toLong(16)
        assertTrue((ceaMask and (1L shl 5)) != 0L) // 720p30
        assertTrue((ceaMask and (1L shl 7)) != 0L) // 1080p30
        assertEquals(0L, ceaMask and (1L shl 6))   // 720p60 excluded
        assertEquals(0L, ceaMask and (1L shl 8))   // 1080p60 excluded
    }

    @Test
    fun `buildVideoFormats configures 1080p60 preset with 60fps and Level 4_2`() {
        val formatted = WfdCapabilities.buildVideoFormats(ResolutionPreset.FHD_1080P, maxFps = 60)
        val tokens = formatted.split(" ")
        assertEquals(13, tokens.size)

        // Native CEA index 8 (1920x1080p60) -> (8 << 3) = 0x40
        assertEquals("40", tokens[0])
        assertEquals("1f", tokens[3]) // Up to Level 4.2

        val ceaMask = tokens[4].toLong(16)
        assertTrue((ceaMask and (1L shl 5)) != 0L) // 720p30
        assertTrue((ceaMask and (1L shl 6)) != 0L) // 720p60
        assertTrue((ceaMask and (1L shl 7)) != 0L) // 1080p30
        assertTrue((ceaMask and (1L shl 8)) != 0L) // 1080p60

        val hhMask = tokens[6].toLong(16)
        assertTrue((hhMask and (1L shl 9)) != 0L) // 960x540p60
    }

    @Test
    fun `buildM3Parameters contains all required WFD capability entries`() {
        val settings = AppSettings(maxResolution = ResolutionPreset.FHD_1080P, maxFps = 60)
        val params = WfdCapabilities.buildM3Parameters(settings, localRtpPort = 19123)

        assertEquals(WfdCapabilities.buildVideoFormats(settings), params["wfd_video_formats"])
        assertEquals("LPCM 00000003 00, AAC 00000001 00", params["wfd_audio_codecs"])
        assertEquals("RTP/AVP/UDP;unicast 19123 0 mode=play", params["wfd_client_rtp_ports"])
        assertEquals("none", params["wfd_content_protection"])
        assertEquals("none", params["wfd_uibc_capability"])
        assertEquals("none", params["wfd_coupled_sink"])
        assertEquals("none", params["wfd_standby_resume_capability"])
    }

    @Test
    fun `parseNegotiatedVideoFormat and AudioCodec extract exact M4 selections`() {
        val video1080p60 = WfdCapabilities.parseNegotiatedVideoFormat(
            "40 00 02 10 00000100 00000000 00000000 00 0000 0000 00 none none",
        )
        assertEquals(VideoCodec.H264, video1080p60.codec)
        assertEquals(1920, video1080p60.width)
        assertEquals(1080, video1080p60.height)
        assertEquals(60, video1080p60.fps)

        val video720p30 = WfdCapabilities.parseNegotiatedVideoFormat(
            "28 00 01 01 00000020 00000000 00000000 00 0000 0000 00 none none",
        )
        assertEquals(1280, video720p30.width)
        assertEquals(720, video720p30.height)
        assertEquals(30, video720p30.fps)

        val lpcm48 = WfdCapabilities.parseNegotiatedAudioCodec("LPCM 00000002 00")
        assertEquals(AudioCodec.PCM, lpcm48.codec)
        assertEquals(48000, lpcm48.sampleRate)
        assertEquals(2, lpcm48.channels)

        val lpcm44 = WfdCapabilities.parseNegotiatedAudioCodec("LPCM 00000001 00")
        assertEquals(AudioCodec.PCM, lpcm44.codec)
        assertEquals(44100, lpcm44.sampleRate)

        val aac = WfdCapabilities.parseNegotiatedAudioCodec("AAC 00000001 00")
        assertEquals(AudioCodec.AAC_LC, aac.codec)
        assertEquals(48000, aac.sampleRate)
        assertEquals(2, aac.channels)
    }

    @Test
    fun `parseArpTableForPeerIp finds matching MAC or p2p subnet peer and ignores GO IP`() {
        val arp = """
            IP address       HW type     Flags       HW address            Mask     Device
            192.168.1.1      0x1         0x2         aa:bb:cc:dd:ee:01     *        wlan0
            192.168.49.1     0x1         0x2         12:34:56:78:9a:00     *        p2p-wlan0-0
            192.168.49.42    0x1         0x0         00:00:00:00:00:00     *        p2p-wlan0-0
            192.168.49.88    0x1         0x2         de:ad:be:ef:00:11     *        p2p-wlan0-0
        """.trimIndent()

        assertEquals(
            "192.168.49.88",
            WifiP2pSinkController.parseArpTableForPeerIp(arp, "DE:AD:BE:EF:00:11"),
        )
        assertEquals(
            "192.168.49.88",
            WifiP2pSinkController.parseArpTableForPeerIp(arp, null),
        )
        assertNotEquals(
            "192.168.49.1",
            WifiP2pSinkController.parseArpTableForPeerIp(arp, null),
        )

        val emptyArp = "IP address       HW type     Flags       HW address            Mask     Device\n"
        assertNull(WifiP2pSinkController.parseArpTableForPeerIp(emptyArp, null))
    }
}
