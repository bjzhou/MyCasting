package com.hinnka.mycasting.ui

import com.hinnka.mycasting.core.model.AppSettings
import com.hinnka.mycasting.core.model.StreamStats
import com.hinnka.mycasting.ui.util.UiFormatters
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class UiFormattersTest {

    @Test
    fun `formatTime formats mm ss for under one hour and HH mm ss for one hour plus`() {
        assertEquals("00:00", UiFormatters.formatTime(0L))
        assertEquals("00:00", UiFormatters.formatTime(-5_000L))
        assertEquals("00:09", UiFormatters.formatTime(9_400L))
        assertEquals("04:12", UiFormatters.formatTime(252_000L))
        assertEquals("59:59", UiFormatters.formatTime(3_599_000L))
        assertEquals("01:00:00", UiFormatters.formatTime(3_600_000L))
        assertEquals("02:05:09", UiFormatters.formatTime(7_509_000L))
    }

    @Test
    fun `formatTime honors forceHours flag`() {
        assertEquals("00:00:00", UiFormatters.formatTime(0L, forceHours = true))
        assertEquals("00:04:12", UiFormatters.formatTime(252_000L, forceHours = true))
    }

    @Test
    fun `formatProgressPair keeps hour format consistent between position and duration`() {
        assertEquals("04:12 / 24:30", UiFormatters.formatProgressPair(252_000L, 1_470_000L))
        assertEquals("00:04:12 / 01:30:00", UiFormatters.formatProgressPair(252_000L, 5_400_000L))
        assertEquals("01:20 / --:--", UiFormatters.formatProgressPair(80_000L, 0L))
    }

    @Test
    fun `formatBitrate formats Mbps and kbps cleanly`() {
        assertEquals("--", UiFormatters.formatBitrate(0))
        assertEquals("--", UiFormatters.formatBitrate(-100))
        assertEquals("640 kbps", UiFormatters.formatBitrate(640))
        assertEquals("8.45 Mbps", UiFormatters.formatBitrate(8450))
    }

    @Test
    fun `formatCodecName normalizes mime types`() {
        assertEquals("H.264", UiFormatters.formatCodecName("video/avc"))
        assertEquals("HEVC", UiFormatters.formatCodecName("video/hevc"))
        assertEquals("H.264", UiFormatters.formatCodecName("h264"))
        assertEquals("--", UiFormatters.formatCodecName("  "))
    }

    @Test
    fun `formatStreamStatsHud builds complete HW and SW HUD summaries`() {
        val hwStats = StreamStats(
            fps = 59.8f,
            bitrateKbps = 8420,
            codec = "video/avc",
            width = 1920,
            height = 1080,
            droppedFrames = 2,
            totalFrames = 1200,
            latencyMs = 36,
            isHardwareAccelerated = true,
            audioUnderruns = 1,
        )
        val hwModel = UiFormatters.formatStreamStatsHud(hwStats)
        assertEquals("1920×1080", hwModel.resolutionText)
        assertEquals("59.8 FPS", hwModel.fpsText)
        assertEquals("8.42 Mbps", hwModel.bitrateText)
        assertEquals("H.264", hwModel.codecText)
        assertTrue(hwModel.isHardwareAccelerated)
        assertEquals("HW 硬解", hwModel.decoderBadgeText)
        assertEquals("2 / 1200", hwModel.droppedFramesText)
        assertEquals("36 ms", hwModel.latencyText)
        assertEquals("1", hwModel.audioUnderrunsText)
        assertTrue(hwModel.formattedBody.contains("1920×1080"))
        assertTrue(hwModel.formattedBody.contains("59.8 FPS"))
        assertTrue(hwModel.formattedBody.contains("8.42 Mbps"))
        assertTrue(hwModel.formattedBody.contains("H.264"))
        assertTrue(hwModel.formattedBody.contains("36 ms"))

        val swStats = StreamStats(
            fps = 29.5f,
            bitrateKbps = 900,
            codec = "video/hevc",
            width = 1280,
            height = 720,
            isHardwareAccelerated = false,
        )
        val swModel = UiFormatters.formatStreamStatsHud(swStats)
        assertFalse(swModel.isHardwareAccelerated)
        assertEquals("SW 软解", swModel.decoderBadgeText)
        assertEquals("HEVC", swModel.codecText)
        assertEquals("900 kbps", swModel.bitrateText)
        assertNull(swModel.btSyncDelayText)
        assertFalse(swModel.formattedBody.contains("同步延迟"))
    }

    @Test
    fun `stepBtSyncDelay steps cleanly and clamps within 0 to 500 ms`() {
        val step = AppSettings.BT_SYNC_DELAY_STEP_MS
        assertEquals(20, UiFormatters.stepBtSyncDelay(0, step))
        assertEquals(0, UiFormatters.stepBtSyncDelay(0, -step))
        assertEquals(0, UiFormatters.stepBtSyncDelay(10, -step))
        assertEquals(160, UiFormatters.stepBtSyncDelay(180, -step))
        assertEquals(200, UiFormatters.stepBtSyncDelay(180, step))
        assertEquals(500, UiFormatters.stepBtSyncDelay(500, step))
        assertEquals(500, UiFormatters.stepBtSyncDelay(490, step))
        assertEquals(480, UiFormatters.stepBtSyncDelay(500, -step))
    }

    @Test
    fun `cycleBtSyncDelayPreset walks curated presets and wraps cleanly`() {
        var current = 0
        val visited = mutableListOf(current)
        repeat(UiFormatters.BT_SYNC_DELAY_PRESETS_MS.size) {
            current = UiFormatters.cycleBtSyncDelayPreset(current)
            visited.add(current)
        }
        assertEquals(
            UiFormatters.BT_SYNC_DELAY_PRESETS_MS + listOf(0),
            visited,
        )
        // Intermediate non-preset value jumps to next preset cleanly
        assertEquals(140, UiFormatters.cycleBtSyncDelayPreset(120))
        assertEquals(0, UiFormatters.cycleBtSyncDelayPreset(600))
    }

    @Test
    fun `BT sync delay formatters produce crisp Settings, OSD, banner, and HUD strings`() {
        assertEquals("0 ms", UiFormatters.formatBtSyncDelayValue(0))
        assertEquals("180 ms", UiFormatters.formatBtSyncDelayValue(180))
        assertEquals("500 ms", UiFormatters.formatBtSyncDelayValue(800))

        assertEquals("同步延迟: 160ms", UiFormatters.formatBtSyncDelayBadge(160))
        assertEquals("同步延迟: 0ms", UiFormatters.formatBtSyncDelayBadge(-40))

        val decreaseBanner = UiFormatters.formatBtSyncDelayBanner(140, -20)
        assertTrue(decreaseBanner.contains("蓝牙音画同步延迟: 140 ms"))
        assertTrue(decreaseBanner.contains("画面更靠前"))

        val increaseBanner = UiFormatters.formatBtSyncDelayBanner(180, +20)
        assertTrue(increaseBanner.contains("蓝牙音画同步延迟: 180 ms"))
        assertTrue(increaseBanner.contains("画面更滞后对齐蓝牙"))

        assertEquals("蓝牙音画同步延迟: 100 ms", UiFormatters.formatBtSyncDelayBanner(100, 0))

        val lanMirrorHud = UiFormatters.formatStreamStatsHud(
            stats = StreamStats(
                fps = 60.0f,
                bitrateKbps = 6500,
                codec = "h264",
                width = 1920,
                height = 1080,
                latencyMs = 28,
                isHardwareAccelerated = true,
            ),
            btSyncDelayMs = 180,
        )
        assertEquals("同步延迟: 180ms", lanMirrorHud.btSyncDelayText)
        assertTrue(lanMirrorHud.formattedBody.contains("同步延迟: 180ms"))
    }
}
