package com.hinnka.mycasting.sender.ui

import android.Manifest
import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Bundle
import android.view.View
import android.widget.EditText
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.content.edit
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.hinnka.mycasting.sender.R
import com.hinnka.mycasting.sender.audio.AudioRouteState
import com.hinnka.mycasting.sender.audio.BluetoothAudioHelper
import com.hinnka.mycasting.sender.discovery.DiscoveredReceiver
import com.hinnka.mycasting.sender.discovery.LanDiscoveryClient
import com.hinnka.mycasting.sender.discovery.LanDiscoveryParser
import com.hinnka.mycasting.sender.stream.MirrorConfig
import com.hinnka.mycasting.sender.stream.MirrorState
import com.hinnka.mycasting.sender.stream.QualityPreset
import com.hinnka.mycasting.sender.stream.ScreenMirrorService
import kotlinx.coroutines.launch

class SenderMainActivity : AppCompatActivity() {

    private lateinit var bluetoothAudioHelper: BluetoothAudioHelper
    private lateinit var discoveryClient: LanDiscoveryClient
    private lateinit var receiverAdapter: ReceiverAdapter

    private val prefs by lazy {
        getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    }

    private var selectedQuality: QualityPreset = QualityPreset.P1080
    private var selectedFps: Int = 60
    private var selectedBitrateMbps: Int = 8
    private var pendingTarget: DiscoveredReceiver? = null
    private var currentAudioState: AudioRouteState = AudioRouteState.PhoneSpeaker
    private var isActivityStarted: Boolean = false
    private var hasPromptedLocalNetworkOnLaunch: Boolean = false
    private var manualIpDialog: AlertDialog? = null

    // Views
    private lateinit var rootContainer: LinearLayout
    private lateinit var errorBanner: LinearLayout
    private lateinit var tvErrorMessage: TextView
    private lateinit var btnDismissError: TextView

    private lateinit var btStatusBadge: LinearLayout
    private lateinit var ivBluetoothIcon: ImageView
    private lateinit var tvBluetoothStatus: TextView
    private lateinit var tvBluetoothHint: TextView
    private lateinit var btnBluetoothAction: TextView

    private lateinit var cardActiveMirroring: LinearLayout
    private lateinit var tvMirrorBadge: TextView
    private lateinit var tvMirrorTargetName: TextView
    private lateinit var tvMirrorTargetEndpoint: TextView
    private lateinit var tvStatFps: TextView
    private lateinit var tvStatBitrate: TextView
    private lateinit var tvStatRtt: TextView
    private lateinit var tvStatResolution: TextView
    private lateinit var tvMirrorBtSummary: TextView
    private lateinit var tvRemoteSyncHint: TextView
    private lateinit var btnStopCasting: TextView

    private lateinit var cardQuality: LinearLayout
    private lateinit var cardReceivers: LinearLayout

    private lateinit var chipRes720: TextView
    private lateinit var chipRes1080: TextView
    private lateinit var chipRes1440: TextView
    private lateinit var chipFps30: TextView
    private lateinit var chipFps60: TextView
    private lateinit var chipBitrate4: TextView
    private lateinit var chipBitrate8: TextView
    private lateinit var chipBitrate16: TextView
    private lateinit var chipBitrate25: TextView

    private lateinit var tvDiscoveryStatus: TextView
    private lateinit var btnRefreshReceivers: TextView
    private lateinit var btnManualIp: TextView
    private lateinit var rvReceivers: RecyclerView
    private lateinit var emptyReceiversState: LinearLayout

    private val localNetworkPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        if (granted) {
            if (isActivityStarted && SenderUiPolicy.evaluate(ScreenMirrorService.mirrorState.value).shouldScanReceivers) {
                discoveryClient.stop()
                discoveryClient.start()
                discoveryClient.refreshNow()
            }
            val target = pendingTarget
            if (target != null && SenderUiPolicy.evaluate(ScreenMirrorService.mirrorState.value).allowStartNewSession) {
                continueMirroringAfterLocalNetwork(target)
            }
        } else {
            pendingTarget = null
            renderReceiversList(discoveryClient.receivers.value)
        }
    }

    private val notificationPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) {
        if (!SenderUiPolicy.evaluate(ScreenMirrorService.mirrorState.value).allowStartNewSession) {
            pendingTarget = null
            return@registerForActivityResult
        }
        val target = pendingTarget ?: return@registerForActivityResult
        continueMirroringAfterNotification(target)
    }

    private val recordAudioPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) {
        if (!SenderUiPolicy.evaluate(ScreenMirrorService.mirrorState.value).allowStartNewSession) {
            pendingTarget = null
            return@registerForActivityResult
        }
        // Proceed with MediaProjection consent regardless of RECORD_AUDIO decision (falls back to video-only/BT if denied)
        val target = pendingTarget ?: return@registerForActivityResult
        launchScreenCaptureConsent(target)
    }

    private val screenCaptureLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        val target = pendingTarget
        pendingTarget = null
        if (!SenderUiPolicy.evaluate(ScreenMirrorService.mirrorState.value).allowStartNewSession) {
            return@registerForActivityResult
        }
        val data = result.data
        if (result.resultCode == Activity.RESULT_OK && data != null && target != null) {
            val config = MirrorConfig(
                receiverName = target.name,
                ip = target.ip,
                port = target.port,
                quality = selectedQuality,
                fps = selectedFps,
                bitrateMbps = selectedBitrateMbps
            )
            ScreenMirrorService.startSession(
                context = this,
                resultCode = result.resultCode,
                projectionData = data,
                config = config
            )
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_sender_main)

        bluetoothAudioHelper = BluetoothAudioHelper(this)
        discoveryClient = LanDiscoveryClient(this)

        loadSavedQualityPrefs()
        bindViews()
        applyEdgeToEdgeInsets()
        setupQualityChips()
        setupClickListeners()
        setupRecyclerView()
        // Synchronously apply authoritative session state before first frame so reopening
        // while connected NEVER flashes the device picker or quality selector.
        renderMirrorState(ScreenMirrorService.mirrorState.value)
        observeStateFlows()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        renderMirrorState(ScreenMirrorService.mirrorState.value)
    }

    override fun onStart() {
        super.onStart()
        isActivityStarted = true
        bluetoothAudioHelper.start()
        renderMirrorState(ScreenMirrorService.mirrorState.value)
        if (!hasPromptedLocalNetworkOnLaunch && needsLocalNetworkPermission()) {
            hasPromptedLocalNetworkOnLaunch = true
            localNetworkPermissionLauncher.launch(SenderUiPolicy.PERMISSION_ACCESS_LOCAL_NETWORK)
        }
    }

    override fun onResume() {
        super.onResume()
        bluetoothAudioHelper.refresh()
        renderMirrorState(ScreenMirrorService.mirrorState.value)
    }

    override fun onStop() {
        isActivityStarted = false
        super.onStop()
        bluetoothAudioHelper.stop()
        discoveryClient.stop()
    }

    override fun onDestroy() {
        manualIpDialog?.dismiss()
        manualIpDialog = null
        discoveryClient.destroy()
        super.onDestroy()
    }

    private fun loadSavedQualityPrefs() {
        selectedQuality = QualityPreset.fromId(prefs.getString(KEY_QUALITY, QualityPreset.P1080.id))
        selectedFps = prefs.getInt(KEY_FPS, 60).let { if (it == 30) 30 else 60 }
        selectedBitrateMbps = MirrorConfig.normalizeSavedBitrate(
            prefs.getInt(KEY_BITRATE, MirrorConfig.DEFAULT_BITRATE_MBPS)
        )
    }

    private fun saveQualityPrefs() {
        prefs.edit {
            putString(KEY_QUALITY, selectedQuality.id)
            putInt(KEY_FPS, selectedFps)
            putInt(KEY_BITRATE, selectedBitrateMbps)
        }
    }

    private fun bindViews() {
        rootContainer = findViewById(R.id.rootContainer)
        errorBanner = findViewById(R.id.errorBanner)
        tvErrorMessage = findViewById(R.id.tvErrorMessage)
        btnDismissError = findViewById(R.id.btnDismissError)

        btStatusBadge = findViewById(R.id.btStatusBadge)
        ivBluetoothIcon = findViewById(R.id.ivBluetoothIcon)
        tvBluetoothStatus = findViewById(R.id.tvBluetoothStatus)
        tvBluetoothHint = findViewById(R.id.tvBluetoothHint)
        btnBluetoothAction = findViewById(R.id.btnBluetoothAction)

        cardActiveMirroring = findViewById(R.id.cardActiveMirroring)
        tvMirrorBadge = findViewById(R.id.tvMirrorBadge)
        tvMirrorTargetName = findViewById(R.id.tvMirrorTargetName)
        tvMirrorTargetEndpoint = findViewById(R.id.tvMirrorTargetEndpoint)
        tvStatFps = findViewById(R.id.tvStatFps)
        tvStatBitrate = findViewById(R.id.tvStatBitrate)
        tvStatRtt = findViewById(R.id.tvStatRtt)
        tvStatResolution = findViewById(R.id.tvStatResolution)
        tvMirrorBtSummary = findViewById(R.id.tvMirrorBtSummary)
        tvRemoteSyncHint = findViewById(R.id.tvRemoteSyncHint)
        btnStopCasting = findViewById(R.id.btnStopCasting)

        cardQuality = findViewById(R.id.cardQuality)
        cardReceivers = findViewById(R.id.cardReceivers)

        chipRes720 = findViewById(R.id.chipRes720)
        chipRes1080 = findViewById(R.id.chipRes1080)
        chipRes1440 = findViewById(R.id.chipRes1440)
        chipFps30 = findViewById(R.id.chipFps30)
        chipFps60 = findViewById(R.id.chipFps60)
        chipBitrate4 = findViewById(R.id.chipBitrate4)
        chipBitrate8 = findViewById(R.id.chipBitrate8)
        chipBitrate16 = findViewById(R.id.chipBitrate16)
        chipBitrate25 = findViewById(R.id.chipBitrate25)

        tvDiscoveryStatus = findViewById(R.id.tvDiscoveryStatus)
        btnRefreshReceivers = findViewById(R.id.btnRefreshReceivers)
        btnManualIp = findViewById(R.id.btnManualIp)
        rvReceivers = findViewById(R.id.rvReceivers)
        emptyReceiversState = findViewById(R.id.emptyReceiversState)
    }

    private fun applyEdgeToEdgeInsets() {
        val baseLeft = rootContainer.paddingLeft
        val baseTop = rootContainer.paddingTop
        val baseRight = rootContainer.paddingRight
        val baseBottom = rootContainer.paddingBottom

        ViewCompat.setOnApplyWindowInsetsListener(rootContainer) { view, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            view.setPadding(
                baseLeft + bars.left,
                baseTop + bars.top,
                baseRight + bars.right,
                baseBottom + bars.bottom
            )
            insets
        }
    }

    private fun setupQualityChips() {
        chipRes720.setOnClickListener {
            selectedQuality = QualityPreset.P720
            saveQualityPrefs()
            updateQualityChipSelection()
        }
        chipRes1080.setOnClickListener {
            selectedQuality = QualityPreset.P1080
            saveQualityPrefs()
            updateQualityChipSelection()
        }
        chipRes1440.setOnClickListener {
            selectedQuality = QualityPreset.P1440
            saveQualityPrefs()
            updateQualityChipSelection()
        }
        chipFps30.setOnClickListener {
            selectedFps = 30
            saveQualityPrefs()
            updateQualityChipSelection()
        }
        chipFps60.setOnClickListener {
            selectedFps = 60
            saveQualityPrefs()
            updateQualityChipSelection()
        }
        chipBitrate4.setOnClickListener {
            selectedBitrateMbps = 4
            saveQualityPrefs()
            updateQualityChipSelection()
        }
        chipBitrate8.setOnClickListener {
            selectedBitrateMbps = 8
            saveQualityPrefs()
            updateQualityChipSelection()
        }
        chipBitrate16.setOnClickListener {
            selectedBitrateMbps = 16
            saveQualityPrefs()
            updateQualityChipSelection()
        }
        chipBitrate25.setOnClickListener {
            selectedBitrateMbps = 25
            saveQualityPrefs()
            updateQualityChipSelection()
        }
        updateQualityChipSelection()
    }

    private fun updateQualityChipSelection() {
        chipRes720.isSelected = selectedQuality == QualityPreset.P720
        chipRes1080.isSelected = selectedQuality == QualityPreset.P1080
        chipRes1440.isSelected = selectedQuality == QualityPreset.P1440
        chipFps30.isSelected = selectedFps == 30
        chipFps60.isSelected = selectedFps == 60
        chipBitrate4.isSelected = selectedBitrateMbps == 4
        chipBitrate8.isSelected = selectedBitrateMbps == 8
        chipBitrate16.isSelected = selectedBitrateMbps == 16
        chipBitrate25.isSelected = selectedBitrateMbps == 25
    }

    private fun setupClickListeners() {
        btnBluetoothAction.setOnClickListener {
            BluetoothAudioHelper.openBluetoothSettings(this)
        }
        btnStopCasting.setOnClickListener {
            ScreenMirrorService.requestStop(this)
        }
        btnDismissError.setOnClickListener {
            ScreenMirrorService.clearError()
        }
        btnRefreshReceivers.setOnClickListener {
            if (needsLocalNetworkPermission()) {
                localNetworkPermissionLauncher.launch(SenderUiPolicy.PERMISSION_ACCESS_LOCAL_NETWORK)
                return@setOnClickListener
            }
            if (SenderUiPolicy.evaluate(ScreenMirrorService.mirrorState.value).shouldScanReceivers) {
                discoveryClient.refreshNow()
            }
        }
        btnManualIp.setOnClickListener {
            showManualIpDialog()
        }
    }

    private fun setupRecyclerView() {
        receiverAdapter = ReceiverAdapter { receiver ->
            beginMirroringTo(receiver)
        }
        rvReceivers.layoutManager = LinearLayoutManager(this)
        rvReceivers.adapter = receiverAdapter
    }

    private fun observeStateFlows() {
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                launch {
                    bluetoothAudioHelper.audioRouteState.collect { state ->
                        currentAudioState = state
                        renderBluetoothState(state)
                    }
                }
                launch {
                    discoveryClient.receivers.collect { list ->
                        renderReceiversList(list)
                    }
                }
                launch {
                    ScreenMirrorService.mirrorState.collect { state ->
                        renderMirrorState(state)
                    }
                }
            }
        }
    }

    private fun renderBluetoothState(state: AudioRouteState) {
        when (state) {
            is AudioRouteState.BluetoothConnected -> {
                btStatusBadge.setBackgroundResource(R.drawable.bg_badge_green)
                ivBluetoothIcon.setImageResource(R.drawable.ic_bluetooth)
                ivBluetoothIcon.setColorFilter(ContextCompat.getColor(this, R.color.status_green))
                tvBluetoothStatus.text = getString(R.string.bt_status_connected, state.deviceName)
                tvBluetoothHint.setText(R.string.bt_hint_connected)
                btnBluetoothAction.setBackgroundResource(R.drawable.bg_button_secondary)
                btnBluetoothAction.setTextColor(ContextCompat.getColor(this, R.color.text_primary))
                btnBluetoothAction.setText(R.string.action_bluetooth_settings)
                tvMirrorBtSummary.text = getString(R.string.mirror_bt_summary_connected, state.deviceName)
            }
            is AudioRouteState.WiredConnected -> {
                btStatusBadge.setBackgroundResource(R.drawable.bg_badge_cyan)
                ivBluetoothIcon.setImageResource(R.drawable.ic_headphones)
                ivBluetoothIcon.setColorFilter(ContextCompat.getColor(this, R.color.accent_cyan))
                tvBluetoothStatus.text = getString(R.string.bt_status_wired, state.deviceName)
                tvBluetoothHint.setText(R.string.bt_hint_connected)
                btnBluetoothAction.setBackgroundResource(R.drawable.bg_button_secondary)
                btnBluetoothAction.setTextColor(ContextCompat.getColor(this, R.color.text_primary))
                btnBluetoothAction.setText(R.string.action_bluetooth_settings)
                tvMirrorBtSummary.text = getString(R.string.mirror_bt_summary_wired, state.deviceName)
            }
            AudioRouteState.PhoneSpeaker -> {
                btStatusBadge.setBackgroundResource(R.drawable.bg_badge_amber)
                ivBluetoothIcon.setImageResource(R.drawable.ic_speaker_warn)
                ivBluetoothIcon.setColorFilter(ContextCompat.getColor(this, R.color.status_amber))
                tvBluetoothStatus.setText(R.string.bt_status_speaker)
                tvBluetoothHint.setText(R.string.bt_hint_speaker)
                btnBluetoothAction.setBackgroundResource(R.drawable.bg_button_amber)
                btnBluetoothAction.setTextColor(ContextCompat.getColor(this, R.color.status_amber_dark))
                btnBluetoothAction.setText(R.string.action_connect_projector_bt)
                tvMirrorBtSummary.setText(R.string.mirror_bt_summary_speaker)
            }
        }
    }

    private fun renderReceiversList(list: List<DiscoveredReceiver>) {
        receiverAdapter.submitList(list)
        if (list.isEmpty()) {
            rvReceivers.visibility = View.GONE
            emptyReceiversState.visibility = View.VISIBLE
            tvDiscoveryStatus.setText(
                if (needsLocalNetworkPermission()) {
                    R.string.receivers_need_local_network_permission
                } else {
                    R.string.receivers_scanning
                }
            )
        } else {
            rvReceivers.visibility = View.VISIBLE
            emptyReceiversState.visibility = View.GONE
            tvDiscoveryStatus.text = getString(R.string.receivers_count_format, list.size)
        }
    }

    private fun renderMirrorState(state: MirrorState) {
        val visibility = SenderUiPolicy.evaluate(state)
        cardActiveMirroring.visibility = if (visibility.showActiveMirrorCard) View.VISIBLE else View.GONE
        cardQuality.visibility = if (visibility.showQualityCard) View.VISIBLE else View.GONE
        cardReceivers.visibility = if (visibility.showReceiversCard) View.VISIBLE else View.GONE
        errorBanner.visibility = if (visibility.showErrorBanner) View.VISIBLE else View.GONE

        if (!visibility.allowStartNewSession) {
            pendingTarget = null
            manualIpDialog?.dismiss()
            manualIpDialog = null
        }

        if (isActivityStarted && visibility.shouldScanReceivers) {
            discoveryClient.start()
        } else {
            discoveryClient.stop()
        }

        when (state) {
            MirrorState.Idle -> Unit
            is MirrorState.Connecting -> {
                tvMirrorBadge.setText(R.string.mirror_badge_connecting)
                tvMirrorTargetName.text = state.targetName
                tvMirrorTargetEndpoint.text = getString(
                    R.string.endpoint_format,
                    state.targetIp,
                    state.targetPort
                )
                tvStatFps.setText(R.string.mirror_stat_placeholder)
                tvStatBitrate.setText(R.string.mirror_stat_placeholder)
                tvStatRtt.setText(R.string.mirror_stat_placeholder)
                tvStatResolution.setText(R.string.mirror_stat_placeholder)
                tvRemoteSyncHint.setText(R.string.mirror_remote_sync_hint)
                renderBluetoothState(currentAudioState)
            }
            is MirrorState.Streaming -> {
                tvMirrorBadge.setText(R.string.mirror_badge_active)
                tvMirrorTargetName.text = state.targetName
                tvMirrorTargetEndpoint.text = getString(
                    R.string.endpoint_format,
                    state.targetIp,
                    state.targetPort
                )
                val stats = state.stats
                tvStatFps.text = getString(R.string.mirror_stat_fps_value, stats.fps)
                tvStatBitrate.text = getString(R.string.mirror_stat_bitrate_value, stats.bitrateMbps)
                tvStatRtt.text = getString(R.string.mirror_stat_rtt_value, stats.rttMs)
                tvStatResolution.text = getString(
                    R.string.mirror_stat_resolution_value,
                    stats.width,
                    stats.height
                )
                tvRemoteSyncHint.text = if (stats.tvSyncDelayMs > 0) {
                    getString(R.string.mirror_remote_sync_hint_with_delay, stats.tvSyncDelayMs)
                } else {
                    getString(R.string.mirror_remote_sync_hint)
                }
                renderBluetoothState(currentAudioState)
            }
            is MirrorState.Error -> {
                tvErrorMessage.text = state.message
            }
        }
    }

    private fun beginMirroringTo(receiver: DiscoveredReceiver) {
        if (!SenderUiPolicy.evaluate(ScreenMirrorService.mirrorState.value).allowStartNewSession) {
            return
        }
        ScreenMirrorService.clearError()
        pendingTarget = receiver

        if (needsLocalNetworkPermission()) {
            localNetworkPermissionLauncher.launch(SenderUiPolicy.PERMISSION_ACCESS_LOCAL_NETWORK)
            return
        }

        continueMirroringAfterLocalNetwork(receiver)
    }

    private fun continueMirroringAfterLocalNetwork(receiver: DiscoveredReceiver) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            notificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
            return
        }

        continueMirroringAfterNotification(receiver)
    }

    private fun continueMirroringAfterNotification(receiver: DiscoveredReceiver) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED
        ) {
            recordAudioPermissionLauncher.launch(Manifest.permission.RECORD_AUDIO)
            return
        }

        launchScreenCaptureConsent(receiver)
    }

    private fun needsLocalNetworkPermission(): Boolean {
        val granted = ContextCompat.checkSelfPermission(
            this,
            SenderUiPolicy.PERMISSION_ACCESS_LOCAL_NETWORK
        ) == PackageManager.PERMISSION_GRANTED
        return SenderUiPolicy.requiresLocalNetworkPermission(Build.VERSION.SDK_INT, granted)
    }

    private fun launchScreenCaptureConsent(target: DiscoveredReceiver) {
        if (!SenderUiPolicy.evaluate(ScreenMirrorService.mirrorState.value).allowStartNewSession) {
            pendingTarget = null
            return
        }
        pendingTarget = target
        val manager = getSystemService(MediaProjectionManager::class.java) ?: return
        screenCaptureLauncher.launch(manager.createScreenCaptureIntent())
    }

    private fun showManualIpDialog() {
        if (!SenderUiPolicy.evaluate(ScreenMirrorService.mirrorState.value).allowStartNewSession) {
            return
        }
        manualIpDialog?.dismiss()
        val dialogView = layoutInflater.inflate(R.layout.dialog_manual_ip, null)
        val editText = dialogView.findViewById<EditText>(R.id.etManualEndpoint)
        val errorView = dialogView.findViewById<TextView>(R.id.tvManualError)

        val savedEndpoint = prefs.getString(KEY_LAST_MANUAL_IP, "")
        if (!savedEndpoint.isNullOrBlank()) {
            editText.setText(savedEndpoint)
            editText.setSelection(savedEndpoint.length)
        }

        val dialog = AlertDialog.Builder(this)
            .setTitle(R.string.dialog_manual_title)
            .setView(dialogView)
            .setPositiveButton(R.string.action_connect, null)
            .setNegativeButton(R.string.action_cancel, null)
            .create()

        dialog.setOnShowListener {
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                val raw = editText.text?.toString().orEmpty().trim()
                val parsed = LanDiscoveryParser.parseManualEndpoint(raw)
                if (parsed == null) {
                    errorView.visibility = View.VISIBLE
                } else {
                    errorView.visibility = View.GONE
                    prefs.edit { putString(KEY_LAST_MANUAL_IP, raw) }
                    dialog.dismiss()
                    beginMirroringTo(parsed)
                }
            }
        }
        dialog.setOnDismissListener {
            if (manualIpDialog === dialog) {
                manualIpDialog = null
            }
        }
        manualIpDialog = dialog
        dialog.show()
    }

    companion object {
        private const val PREFS_NAME = "mycasting_sender_prefs"
        private const val KEY_QUALITY = "quality_preset"
        private const val KEY_FPS = "target_fps"
        private const val KEY_BITRATE = "bitrate_mbps"
        private const val KEY_LAST_MANUAL_IP = "last_manual_ip"
    }
}
