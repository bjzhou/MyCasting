package com.hinnka.mycasting.core.settings

import android.content.Context
import android.content.SharedPreferences
import android.os.Build
import com.hinnka.mycasting.core.model.AppSettings
import com.hinnka.mycasting.core.model.ResolutionPreset
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Persistent settings store backed by SharedPreferences and exposed as a reactive StateFlow.
 */
class SettingsRepository(context: Context) {

    private val prefs: SharedPreferences =
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    private val _settings = MutableStateFlow(loadFromPrefs())
    val settings: StateFlow<AppSettings> = _settings.asStateFlow()

    fun update(transform: (AppSettings) -> AppSettings) {
        val raw = transform(_settings.value)
        val updated = raw.copy(
            btAudioSyncDelayMs = AppSettings.clampBtAudioSyncDelayMs(raw.btAudioSyncDelayMs),
        )
        saveToPrefs(updated)
        _settings.value = updated
    }

    fun resetToDefaults() {
        val defaults = defaultSettings()
        saveToPrefs(defaults)
        _settings.value = defaults
    }

    private fun loadFromPrefs(): AppSettings {
        val default = defaultSettings()
        val resolutionName = prefs.getString(KEY_MAX_RESOLUTION, default.maxResolution.name)
        val resolution = ResolutionPreset.entries.firstOrNull { it.name == resolutionName }
            ?: default.maxResolution
        val deviceName = prefs.getString(KEY_DEVICE_NAME, default.deviceName)
            ?.trim()
            ?.takeIf { it.isNotEmpty() }
            ?: default.deviceName

        return AppSettings(
            deviceName = deviceName,
            maxResolution = resolution,
            maxFps = prefs.getInt(KEY_MAX_FPS, default.maxFps).coerceIn(15, 60),
            preferHardwareDecode = prefs.getBoolean(KEY_PREFER_HW_DECODE, default.preferHardwareDecode),
            lowLatencyMode = prefs.getBoolean(KEY_LOW_LATENCY_MODE, default.lowLatencyMode),
            enableMiracast = prefs.getBoolean(KEY_ENABLE_MIRACAST, default.enableMiracast),
            enableDlna = prefs.getBoolean(KEY_ENABLE_DLNA, default.enableDlna),
            enableAirplay = prefs.getBoolean(KEY_ENABLE_AIRPLAY, default.enableAirplay),
            enableLanMirror = prefs.getBoolean(KEY_ENABLE_LAN_MIRROR, default.enableLanMirror),
            enableLelink = prefs.getBoolean(KEY_ENABLE_LELINK, default.enableLelink),
            btAudioSyncDelayMs = AppSettings.clampBtAudioSyncDelayMs(
                prefs.getInt(KEY_BT_AUDIO_SYNC_DELAY_MS, default.btAudioSyncDelayMs),
            ),
            autoStartOnBoot = prefs.getBoolean(KEY_AUTO_START_BOOT, default.autoStartOnBoot),
        )
    }

    private fun saveToPrefs(settings: AppSettings) {
        prefs.edit()
            .putString(KEY_DEVICE_NAME, settings.deviceName.trim().ifEmpty { defaultDeviceName() })
            .putString(KEY_MAX_RESOLUTION, settings.maxResolution.name)
            .putInt(KEY_MAX_FPS, settings.maxFps.coerceIn(15, 60))
            .putBoolean(KEY_PREFER_HW_DECODE, settings.preferHardwareDecode)
            .putBoolean(KEY_LOW_LATENCY_MODE, settings.lowLatencyMode)
            .putBoolean(KEY_ENABLE_MIRACAST, settings.enableMiracast)
            .putBoolean(KEY_ENABLE_DLNA, settings.enableDlna)
            .putBoolean(KEY_ENABLE_AIRPLAY, settings.enableAirplay)
            .putBoolean(KEY_ENABLE_LAN_MIRROR, settings.enableLanMirror)
            .putBoolean(KEY_ENABLE_LELINK, settings.enableLelink)
            .putInt(
                KEY_BT_AUDIO_SYNC_DELAY_MS,
                AppSettings.clampBtAudioSyncDelayMs(settings.btAudioSyncDelayMs),
            )
            .putBoolean(KEY_AUTO_START_BOOT, settings.autoStartOnBoot)
            .apply()
    }

    private fun defaultSettings(): AppSettings = AppSettings(
        deviceName = defaultDeviceName(),
    )

    private fun defaultDeviceName(): String {
        val model = Build.MODEL?.trim().orEmpty()
        return if (model.isNotEmpty() && !model.equals("unknown", ignoreCase = true)) {
            "PrismCast ($model)"
        } else {
            AppSettings.DEFAULT_DEVICE_NAME
        }
    }

    companion object {
        private const val PREFS_NAME = "mycasting_settings"
        private const val KEY_DEVICE_NAME = "device_name"
        private const val KEY_MAX_RESOLUTION = "max_resolution"
        private const val KEY_MAX_FPS = "max_fps"
        private const val KEY_PREFER_HW_DECODE = "prefer_hardware_decode"
        private const val KEY_LOW_LATENCY_MODE = "low_latency_mode"
        private const val KEY_ENABLE_MIRACAST = "enable_miracast"
        private const val KEY_ENABLE_DLNA = "enable_dlna"
        private const val KEY_ENABLE_AIRPLAY = "enable_airplay"
        private const val KEY_ENABLE_LAN_MIRROR = "enable_lan_mirror"
        private const val KEY_ENABLE_LELINK = "enable_lelink"
        private const val KEY_BT_AUDIO_SYNC_DELAY_MS = "bt_audio_sync_delay_ms"
        private const val KEY_AUTO_START_BOOT = "auto_start_on_boot"
    }
}
