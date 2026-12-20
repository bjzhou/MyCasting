package com.hinnka.mycasting.core.media

import com.hinnka.mycasting.core.model.AudioCodec
import com.hinnka.mycasting.core.model.VideoCodec
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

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
    fun inspectAnnexBDetectsHevcVpsSpsPpsAndIdr() {
        // HEVC nalType = (firstByte >> 1) & 0x3F
        // VPS=32 -> 0x40, SPS=33 -> 0x42, PPS=34 -> 0x44, IDR_W_RADL=19 -> 0x26
        val hevc = byteArrayOf(
            0x00, 0x00, 0x00, 0x01, 0x40, 0x01,
            0x00, 0x00, 0x00, 0x01, 0x42, 0x01,
            0x00, 0x00, 0x00, 0x01, 0x44, 0x01,
            0x00, 0x00, 0x00, 0x01, 0x26, 0x01,
        )
        val analysis = LowLatencyVideoDecoder.inspectAnnexB(hevc, 0, hevc.size, VideoCodec.HEVC)
        assertTrue(analysis.isKeyFrame)
        assertTrue(analysis.containsConfig)
        assertNotNull(analysis.vps)
        assertNotNull(analysis.sps)
        assertNotNull(analysis.pps)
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
}
