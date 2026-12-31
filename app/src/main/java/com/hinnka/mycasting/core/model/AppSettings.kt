package com.hinnka.mycasting.core.model

enum class ResolutionPreset(
    val width: Int,
    val height: Int,
    val label: String,
) {
    HD_720P(1280, 720, "720p (Smooth / Low-End)"),
    FHD_1080P(1920, 1080, "1080p (Recommended)"),
    UHD_4K(3840, 2160, "4K (High-End)"),
}

data class AppSettings(
    val deviceName: String = DEFAULT_DEVICE_NAME,
    val maxResolution: ResolutionPreset = ResolutionPreset.FHD_1080P,
    val maxFps: Int = 30,
    val preferHardwareDecode: Boolean = true,
    val lowLatencyMode: Boolean = true,
    val enableMiracast: Boolean = true,
    val enableDlna: Boolean = true,
    val enableAirplay: Boolean = true,
    val enableLanMirror: Boolean = true,
    val enableLelink: Boolean = true,
    val btAudioSyncDelayMs: Int = 0,
    val autoStartOnBoot: Boolean = true,
) {
    companion object {
        const val DEFAULT_DEVICE_NAME = "PrismCast TV"
        const val MIN_BT_SYNC_DELAY_MS = 0
        const val MAX_BT_SYNC_DELAY_MS = 500
        const val BT_SYNC_DELAY_STEP_MS = 20

        fun clampBtAudioSyncDelayMs(delayMs: Int): Int =
            delayMs.coerceIn(MIN_BT_SYNC_DELAY_MS, MAX_BT_SYNC_DELAY_MS)
    }
}
