package com.hinnka.mycasting.ui

import android.app.Dialog
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.view.KeyEvent
import android.view.LayoutInflater
import android.view.View
import android.view.WindowManager
import android.view.inputmethod.EditorInfo
import android.widget.EditText
import android.widget.TextView
import androidx.core.content.ContextCompat
import com.hinnka.mycasting.R
import com.hinnka.mycasting.core.model.AppSettings
import com.hinnka.mycasting.core.model.ResolutionPreset
import com.hinnka.mycasting.core.network.NetworkHelper
import com.hinnka.mycasting.core.settings.SettingsRepository
import com.hinnka.mycasting.protocol.miracast.WifiP2pSinkController
import com.hinnka.mycasting.ui.util.MiracastUiPolicy
import com.hinnka.mycasting.ui.util.MiracastUiPolicy.SettingsFocusTarget
import com.hinnka.mycasting.ui.util.UiFormatters
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch

/**
 * 100% D-pad navigable Settings overlay dialog reading/writing [SettingsRepository]
 * and presenting low-end projector performance presets + system diagnostics.
 */
class SettingsDialogController(
    private val context: Context,
    private val settingsRepository: SettingsRepository,
    private val networkHelper: NetworkHelper,
    private val uiScope: CoroutineScope,
    private val onShowFeedback: (String) -> Unit,
    private val isMiracastSupported: () -> Boolean = { true },
) {
    private var settingsDialog: Dialog? = null
    private var nameDialog: Dialog? = null
    private var observeJob: Job? = null

    val isShowing: Boolean
        get() = settingsDialog?.isShowing == true || nameDialog?.isShowing == true

    fun show() {
        if (settingsDialog?.isShowing == true) return

        val view = LayoutInflater.from(context).inflate(R.layout.dialog_settings, null)
        val dialog = Dialog(context, R.style.Theme_MyCasting_Dialog).apply {
            setContentView(view)
            setCancelable(true)
            setCanceledOnTouchOutside(true)
            setOnKeyListener { _, keyCode, event ->
                if (event.action == KeyEvent.ACTION_DOWN && keyCode == KeyEvent.KEYCODE_MENU) {
                    dismiss()
                    true
                } else {
                    false
                }
            }
            setOnDismissListener {
                observeJob?.cancel()
                observeJob = null
                settingsDialog = null
            }
        }

        val rowDeviceName: View = view.findViewById(R.id.row_device_name)
        val tvDeviceNameVal: TextView = view.findViewById(R.id.tv_setting_device_name_value)

        val rowAirplay: View = view.findViewById(R.id.row_enable_airplay)
        val tvAirplayVal: TextView = view.findViewById(R.id.tv_setting_airplay_value)

        val rowDlna: View = view.findViewById(R.id.row_enable_dlna)
        val tvDlnaVal: TextView = view.findViewById(R.id.tv_setting_dlna_value)

        val rowLelink: View = view.findViewById(R.id.row_enable_lelink)
        val tvLelinkVal: TextView = view.findViewById(R.id.tv_setting_lelink_value)

        val rowLanMirror: View = view.findViewById(R.id.row_enable_lan_mirror)
        val tvLanMirrorVal: TextView = view.findViewById(R.id.tv_setting_lan_mirror_value)

        val rowMiracast: View = view.findViewById(R.id.row_enable_miracast)
        val tvMiracastVal: TextView = view.findViewById(R.id.tv_setting_miracast_value)

        val rowResolution: View = view.findViewById(R.id.row_max_resolution)
        val tvResolutionVal: TextView = view.findViewById(R.id.tv_setting_resolution_value)

        val rowFps: View = view.findViewById(R.id.row_max_fps)
        val tvFpsVal: TextView = view.findViewById(R.id.tv_setting_fps_value)

        val rowHwDecode: View = view.findViewById(R.id.row_hw_decode)
        val tvHwDecodeVal: TextView = view.findViewById(R.id.tv_setting_hw_decode_value)

        val rowLowLatency: View = view.findViewById(R.id.row_low_latency)
        val tvLowLatencyVal: TextView = view.findViewById(R.id.tv_setting_low_latency_value)

        val rowBtSyncDelay: View = view.findViewById(R.id.row_bt_sync_delay)
        val tvBtSyncDelayVal: TextView = view.findViewById(R.id.tv_setting_bt_sync_delay_value)

        val rowAutoStart: View = view.findViewById(R.id.row_auto_start)
        val tvAutoStartVal: TextView = view.findViewById(R.id.tv_setting_auto_start_value)

        val rowReset: View = view.findViewById(R.id.row_reset_defaults)
        val tvDiagnostics: TextView = view.findViewById(R.id.tv_diagnostics_info)
        val btnClose: View = view.findViewById(R.id.btn_settings_close)

        val miracastSupported = isMiracastSupported()
        val layoutSpec = MiracastUiPolicy.computeSettingsLayoutSpec(miracastSupported)

        // Hide Miracast row and re-wire D-pad focus cleanly on unsupported devices
        rowLanMirror.visibility = if (layoutSpec.showLanMirrorRow) View.VISIBLE else View.GONE
        rowMiracast.visibility = if (layoutSpec.showMiracastRow) View.VISIBLE else View.GONE
        rowDlna.nextFocusDownId = resolveFocusTargetId(layoutSpec.dlnaRowNextFocusDown)
        rowLelink.nextFocusUpId = resolveFocusTargetId(layoutSpec.lelinkRowNextFocusUp)
        rowLelink.nextFocusDownId = resolveFocusTargetId(layoutSpec.lelinkRowNextFocusDown)
        rowLanMirror.nextFocusUpId = resolveFocusTargetId(layoutSpec.lanMirrorRowNextFocusUp)
        rowLanMirror.nextFocusDownId = resolveFocusTargetId(layoutSpec.lanMirrorRowNextFocusDown)
        rowResolution.nextFocusUpId = resolveFocusTargetId(layoutSpec.resolutionRowNextFocusUp)
        if (layoutSpec.showMiracastRow) {
            rowMiracast.nextFocusUpId = resolveFocusTargetId(layoutSpec.miracastRowNextFocusUp)
            rowMiracast.nextFocusDownId = resolveFocusTargetId(layoutSpec.miracastRowNextFocusDown)
        }

        // Click / OK actions
        rowDeviceName.setOnClickListener { showDeviceNameDialog() }
        rowAirplay.setOnClickListener {
            settingsRepository.update { it.copy(enableAirplay = !it.enableAirplay) }
        }
        rowDlna.setOnClickListener {
            settingsRepository.update { it.copy(enableDlna = !it.enableDlna) }
        }
        rowLelink.setOnClickListener {
            settingsRepository.update { it.copy(enableLelink = !it.enableLelink) }
        }
        rowLanMirror.setOnClickListener {
            settingsRepository.update { it.copy(enableLanMirror = !it.enableLanMirror) }
        }
        if (layoutSpec.showMiracastRow) {
            rowMiracast.setOnClickListener {
                settingsRepository.update { it.copy(enableMiracast = !it.enableMiracast) }
            }
        }

        rowResolution.setOnClickListener { cycleResolution(+1) }
        rowResolution.setOnKeyListener { _, keyCode, event ->
            if (event.action == KeyEvent.ACTION_DOWN) {
                when (keyCode) {
                    KeyEvent.KEYCODE_DPAD_LEFT -> {
                        cycleResolution(-1)
                        true
                    }
                    KeyEvent.KEYCODE_DPAD_RIGHT -> {
                        cycleResolution(+1)
                        true
                    }
                    else -> false
                }
            } else {
                false
            }
        }

        rowFps.setOnClickListener { toggleFps() }
        rowFps.setOnKeyListener { _, keyCode, event ->
            if (event.action == KeyEvent.ACTION_DOWN &&
                (keyCode == KeyEvent.KEYCODE_DPAD_LEFT || keyCode == KeyEvent.KEYCODE_DPAD_RIGHT)
            ) {
                toggleFps()
                true
            } else {
                false
            }
        }

        rowHwDecode.setOnClickListener {
            settingsRepository.update { it.copy(preferHardwareDecode = !it.preferHardwareDecode) }
        }
        rowLowLatency.setOnClickListener {
            settingsRepository.update { it.copy(lowLatencyMode = !it.lowLatencyMode) }
        }
        rowBtSyncDelay.setOnClickListener { cycleBtSyncDelayPreset() }
        rowBtSyncDelay.setOnKeyListener { _, keyCode, event ->
            if (event.action == KeyEvent.ACTION_DOWN) {
                when (keyCode) {
                    KeyEvent.KEYCODE_DPAD_LEFT -> {
                        stepBtSyncDelay(-AppSettings.BT_SYNC_DELAY_STEP_MS)
                        true
                    }
                    KeyEvent.KEYCODE_DPAD_RIGHT -> {
                        stepBtSyncDelay(AppSettings.BT_SYNC_DELAY_STEP_MS)
                        true
                    }
                    else -> false
                }
            } else {
                false
            }
        }
        rowAutoStart.setOnClickListener {
            settingsRepository.update { it.copy(autoStartOnBoot = !it.autoStartOnBoot) }
        }
        rowReset.setOnClickListener {
            settingsRepository.resetToDefaults()
            onShowFeedback(context.getString(R.string.settings_reset_toast))
        }
        btnClose.setOnClickListener { dialog.dismiss() }

        tvDiagnostics.text = buildDiagnosticsSummary(miracastSupported)

        observeJob = uiScope.launch {
            settingsRepository.settings.collectLatest { s ->
                bindSettings(
                    settings = s,
                    tvDeviceNameVal = tvDeviceNameVal,
                    tvAirplayVal = tvAirplayVal,
                    tvDlnaVal = tvDlnaVal,
                    tvLelinkVal = tvLelinkVal,
                    tvLanMirrorVal = tvLanMirrorVal,
                    tvMiracastVal = tvMiracastVal,
                    tvResolutionVal = tvResolutionVal,
                    tvFpsVal = tvFpsVal,
                    tvHwDecodeVal = tvHwDecodeVal,
                    tvLowLatencyVal = tvLowLatencyVal,
                    tvBtSyncDelayVal = tvBtSyncDelayVal,
                    tvAutoStartVal = tvAutoStartVal,
                )
            }
        }

        settingsDialog = dialog
        dialog.show()

        // Size overlay safely inside TV overscan margins (82% W x 86% H)
        dialog.window?.let { window ->
            val metrics = context.resources.displayMetrics
            window.setLayout(
                (metrics.widthPixels * 0.82f).toInt(),
                (metrics.heightPixels * 0.86f).toInt(),
            )
            window.clearFlags(WindowManager.LayoutParams.FLAG_ALT_FOCUSABLE_IM)
        }
        rowDeviceName.requestFocus()
    }

    fun dismiss() {
        nameDialog?.dismiss()
        nameDialog = null
        settingsDialog?.dismiss()
        settingsDialog = null
    }

    private fun bindSettings(
        settings: AppSettings,
        tvDeviceNameVal: TextView,
        tvAirplayVal: TextView,
        tvDlnaVal: TextView,
        tvLelinkVal: TextView,
        tvLanMirrorVal: TextView,
        tvMiracastVal: TextView,
        tvResolutionVal: TextView,
        tvFpsVal: TextView,
        tvHwDecodeVal: TextView,
        tvLowLatencyVal: TextView,
        tvBtSyncDelayVal: TextView,
        tvAutoStartVal: TextView,
    ) {
        tvDeviceNameVal.text = settings.deviceName
        bindToggle(tvAirplayVal, settings.enableAirplay)
        bindToggle(tvDlnaVal, settings.enableDlna)
        bindToggle(tvLelinkVal, settings.enableLelink)
        bindToggle(tvLanMirrorVal, settings.enableLanMirror)
        bindToggle(tvMiracastVal, settings.enableMiracast)

        val resLabel = when (settings.maxResolution) {
            ResolutionPreset.HD_720P -> context.getString(R.string.settings_resolution_720p)
            ResolutionPreset.FHD_1080P -> context.getString(R.string.settings_resolution_1080p)
            ResolutionPreset.UHD_4K -> context.getString(R.string.settings_resolution_4k)
        }
        tvResolutionVal.text = "◀ $resLabel ▶"

        val fpsLabel = if (settings.maxFps >= 60) {
            context.getString(R.string.settings_fps_60)
        } else {
            context.getString(R.string.settings_fps_30)
        }
        tvFpsVal.text = "◀ $fpsLabel ▶"

        bindToggle(tvHwDecodeVal, settings.preferHardwareDecode)
        bindToggle(tvLowLatencyVal, settings.lowLatencyMode)
        tvBtSyncDelayVal.text = "◀ ${UiFormatters.formatBtSyncDelayValue(settings.btAudioSyncDelayMs)} ▶"
        bindToggle(tvAutoStartVal, settings.autoStartOnBoot)
    }

    private fun bindToggle(textView: TextView, enabled: Boolean) {
        textView.setText(if (enabled) R.string.toggle_on else R.string.toggle_off)
        textView.setTextColor(
            ContextCompat.getColor(
                context,
                if (enabled) R.color.status_ready else R.color.status_disabled,
            ),
        )
    }

    private fun cycleResolution(delta: Int) {
        val presets = ResolutionPreset.entries
        settingsRepository.update { current ->
            val index = presets.indexOf(current.maxResolution).coerceAtLeast(0)
            val nextIndex = (index + delta + presets.size) % presets.size
            current.copy(maxResolution = presets[nextIndex])
        }
    }

    private fun toggleFps() {
        settingsRepository.update { current ->
            val nextFps = if (current.maxFps >= 60) 30 else 60
            current.copy(maxFps = nextFps)
        }
    }

    private fun stepBtSyncDelay(deltaMs: Int) {
        settingsRepository.update { current ->
            current.copy(
                btAudioSyncDelayMs = UiFormatters.stepBtSyncDelay(current.btAudioSyncDelayMs, deltaMs),
            )
        }
    }

    private fun cycleBtSyncDelayPreset() {
        settingsRepository.update { current ->
            current.copy(
                btAudioSyncDelayMs = UiFormatters.cycleBtSyncDelayPreset(current.btAudioSyncDelayMs),
            )
        }
    }

    private fun showDeviceNameDialog() {
        nameDialog?.dismiss()
        val view = LayoutInflater.from(context).inflate(R.layout.dialog_device_name, null)
        val etName: EditText = view.findViewById(R.id.et_device_name)
        val preset1: TextView = view.findViewById(R.id.btn_preset_1)
        val preset2: TextView = view.findViewById(R.id.btn_preset_2)
        val preset3: TextView = view.findViewById(R.id.btn_preset_3)
        val preset4: TextView = view.findViewById(R.id.btn_preset_4)
        val btnCancel: View = view.findViewById(R.id.btn_name_cancel)
        val btnSave: View = view.findViewById(R.id.btn_name_save)

        val currentName = settingsRepository.settings.value.deviceName
        etName.setText(currentName)
        etName.setSelection(currentName.length)

        val dialog = Dialog(context, R.style.Theme_MyCasting_Dialog).apply {
            setContentView(view)
            setCancelable(true)
            setOnDismissListener { nameDialog = null }
        }

        val commitName: () -> Unit = {
            val cleaned = etName.text?.toString()?.trim().orEmpty()
            if (cleaned.isNotEmpty()) {
                settingsRepository.update { it.copy(deviceName = cleaned) }
            }
            dialog.dismiss()
        }

        val bindPreset: (TextView) -> Unit = { btn ->
            btn.setOnClickListener {
                val chosen = btn.text.toString()
                etName.setText(chosen)
                etName.setSelection(chosen.length)
                btnSave.requestFocus()
            }
        }
        bindPreset(preset1)
        bindPreset(preset2)
        bindPreset(preset3)
        bindPreset(preset4)

        etName.setOnEditorActionListener { _, actionId, _ ->
            if (actionId == EditorInfo.IME_ACTION_DONE) {
                commitName()
                true
            } else {
                false
            }
        }
        btnCancel.setOnClickListener { dialog.dismiss() }
        btnSave.setOnClickListener { commitName() }

        nameDialog = dialog
        dialog.show()
        etName.requestFocus()
    }

    private fun resolveFocusTargetId(target: SettingsFocusTarget): Int = when (target) {
        SettingsFocusTarget.ROW_DLNA -> R.id.row_enable_dlna
        SettingsFocusTarget.ROW_LELINK -> R.id.row_enable_lelink
        SettingsFocusTarget.ROW_LAN_MIRROR -> R.id.row_enable_lan_mirror
        SettingsFocusTarget.ROW_MIRACAST -> R.id.row_enable_miracast
        SettingsFocusTarget.ROW_RESOLUTION -> R.id.row_max_resolution
    }

    private fun buildDiagnosticsSummary(miracastSupported: Boolean): String {
        val netInfo = networkHelper.getCurrentNetworkInfo()
        val ip = netInfo.ipAddress ?: "未分配"
        val iface = netInfo.interfaceName?.let { " ($it)" }.orEmpty()
        val mac = networkHelper.getDeviceMacAddress()
        val uuid = networkHelper.getDeviceUuid()
        val abi = Build.SUPPORTED_ABIS.firstOrNull() ?: "unknown"
        val hasWifiDirectFeature = runCatching {
            context.packageManager.hasSystemFeature(PackageManager.FEATURE_WIFI_DIRECT)
        }.getOrDefault(false)
        val hasPrivilegedAccess = WifiP2pSinkController.hasConfigureWifiDisplayPermission(context) ||
            WifiP2pSinkController.isSystemOrPrivilegedApp(context)
        return MiracastUiPolicy.formatDiagnosticsSummary(
            ip = ip,
            interfaceSuffix = iface,
            mac = mac,
            uuid = uuid,
            androidRelease = Build.VERSION.RELEASE ?: "",
            sdkInt = Build.VERSION.SDK_INT,
            manufacturer = Build.MANUFACTURER ?: "",
            model = Build.MODEL ?: "",
            abi = abi,
            isMiracastSupported = miracastSupported,
            hasWifiDirectFeature = hasWifiDirectFeature,
            hasPrivilegedMiracastAccess = hasPrivilegedAccess,
        )
    }
}
