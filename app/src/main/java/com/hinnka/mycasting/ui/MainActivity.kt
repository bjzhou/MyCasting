package com.hinnka.mycasting.ui

import android.Manifest
import android.app.Dialog
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.view.KeyEvent
import android.view.LayoutInflater
import android.view.View
import android.view.WindowManager
import android.widget.TextView
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.hinnka.mycasting.R
import com.hinnka.mycasting.core.CastAppContainer
import com.hinnka.mycasting.core.model.CastProtocol
import com.hinnka.mycasting.core.model.ProtocolState
import com.hinnka.mycasting.core.model.ReceiverState
import com.hinnka.mycasting.protocol.miracast.WifiP2pSinkController
import com.hinnka.mycasting.service.CastReceiverService
import com.hinnka.mycasting.ui.util.DoubleBackExitGuard
import com.hinnka.mycasting.ui.util.MiracastUiPolicy
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch

/**
 * Android TV & Projector single-activity receiver host.
 * Seamlessly transitions between the D-pad Standby Dashboard and fullscreen zero-copy
 * Video/Mirroring/Photo Playback stage while keeping CastReceiverService alive.
 */
class MainActivity : AppCompatActivity() {

    private lateinit var container: CastAppContainer
    private lateinit var standbyController: StandbyViewController
    private lateinit var playbackController: PlaybackViewController
    private lateinit var settingsController: SettingsDialogController
    private lateinit var tvFloatingBanner: TextView

    private val standbyBackGuard = DoubleBackExitGuard(DoubleBackExitGuard.DEFAULT_WINDOW_MS)
    private var bannerHideJob: Job? = null
    private var permissionDialog: Dialog? = null
    private var hasPromptedPermissionsOnLaunch = false
    private var isInPlaybackMode = false

    private val permissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions(),
    ) { results ->
        val miracastSupported = isMiracastSupported()
        val localNetworkMissing = !hasLocalNetworkPermission()
        if (results.values.any { it }) {
            showFloatingBanner(getString(R.string.permission_granted_toast), 2_500L)
            CastReceiverService.restartProtocols(this)
        } else if (localNetworkMissing) {
            showFloatingBanner(getString(R.string.permission_local_network_denied_toast), 3_500L)
        } else if (miracastSupported) {
            showFloatingBanner(getString(R.string.permission_partial_toast), 3_000L)
        } else {
            showFloatingBanner(getString(R.string.permission_partial_toast_notifications_only), 3_000L)
        }
        refreshStandbyUi()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)
        enableImmersiveFullscreen()

        container = CastAppContainer.get(this)
        CastReceiverService.start(this)

        tvFloatingBanner = findViewById(R.id.tv_floating_banner)

        settingsController = SettingsDialogController(
            context = this,
            settingsRepository = container.settingsRepository,
            networkHelper = container.networkHelper,
            uiScope = lifecycleScope,
            onShowFeedback = { msg -> showFloatingBanner(msg, 2_200L) },
            isMiracastSupported = { isMiracastSupported() },
        )

        standbyController = StandbyViewController(
            rootView = findViewById(R.id.standby_root),
            onRepairClicked = {
                CastReceiverService.restartProtocols(this)
                showFloatingBanner(getString(R.string.repair_triggered_toast), 2_500L)
            },
            onSettingsClicked = {
                settingsController.show()
            },
            onPermissionsClicked = {
                showPermissionDialog()
            },
            initialMiracastSupported = WifiP2pSinkController.isMiracastSinkSupported(this),
        )

        playbackController = PlaybackViewController(
            rootView = findViewById(R.id.playback_root),
            sessionManager = container.sessionManager,
            mediaPipeline = container.mediaPipeline,
            settingsRepository = container.settingsRepository,
            uiScope = lifecycleScope,
            onShowFloatingBanner = { message, durationMs -> showFloatingBanner(message, durationMs) },
            onHideFloatingBanner = { hideFloatingBanner() },
        )

        observeState()

        onBackPressedDispatcher.addCallback(
            this,
            object : OnBackPressedCallback(true) {
                override fun handleOnBackPressed() {
                    if (isInPlaybackMode) {
                        playbackController.handleBackPressed()
                    } else if (standbyBackGuard.onBackPressed()) {
                        hideFloatingBanner()
                        finish()
                    } else {
                        showFloatingBanner(
                            getString(R.string.standby_double_back_exit),
                            DoubleBackExitGuard.DEFAULT_WINDOW_MS,
                        )
                    }
                }
            },
        )

        if (!hasPromptedPermissionsOnLaunch && computeMissingPermissions().isNotEmpty()) {
            hasPromptedPermissionsOnLaunch = true
            // Non-blocking D-pad prompt so user can grant Wi-Fi Direct or skip without impacting DLNA/AirPlay
            window.decorView.post {
                if (!isFinishing && !isInPlaybackMode && computeMissingPermissions().isNotEmpty()) {
                    showPermissionDialog()
                }
            }
        }
    }

    override fun onStart() {
        super.onStart()
        CastReceiverService.setActivityForeground(true)
    }

    override fun onStop() {
        CastReceiverService.setActivityForeground(false)
        super.onStop()
    }

    override fun onResume() {
        super.onResume()
        enableImmersiveFullscreen()
        maybeRecoverMiracastAfterElevation()
        refreshStandbyUi()
    }

    /**
     * If the user granted privileged permissions (e.g. CONFIGURE_WIFI_DISPLAY via ADB/root)
     * or runtime Wi-Fi Direct permission while the app was backgrounded, automatically
     * restart protocols so Miracast becomes live without requiring a force-stop.
     */
    private fun maybeRecoverMiracastAfterElevation() {
        val settings = container.settingsRepository.settings.value
        if (!settings.enableMiracast) return
        val status = container.sessionManager.state.value.protocolStatuses[CastProtocol.MIRACAST]
        val capabilitySupported = WifiP2pSinkController.isMiracastSinkSupported(this)
        val shouldRetryFromUnsupported =
            capabilitySupported && status?.state == ProtocolState.UNSUPPORTED
        val shouldRetryFromMissingPerm =
            capabilitySupported &&
                status?.state == ProtocolState.ERROR &&
                status.errorMessage?.contains("Missing", ignoreCase = true) == true &&
                hasWifiDirectPermission()
        if (shouldRetryFromUnsupported || shouldRetryFromMissingPerm) {
            CastReceiverService.restartProtocols(this)
        }
    }

    override fun onDestroy() {
        bannerHideJob?.cancel()
        permissionDialog?.dismiss()
        permissionDialog = null
        settingsController.dismiss()
        super.onDestroy()
    }

    override fun onKeyDown(keyCode: Int, event: KeyEvent): Boolean {
        if (isInPlaybackMode) {
            if (playbackController.handleKeyDown(keyCode)) {
                return true
            }
            return super.onKeyDown(keyCode, event)
        }

        // Standby remote shortcuts
        if (keyCode == KeyEvent.KEYCODE_MENU) {
            settingsController.show()
            return true
        }

        return super.onKeyDown(keyCode, event)
    }

    private fun observeState() {
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                launch {
                    container.sessionManager.state.collectLatest { state ->
                        val activeSession = state.activeSession
                        if (activeSession != null) {
                            enterPlaybackMode()
                            playbackController.render(activeSession)
                        } else {
                            enterStandbyMode()
                            val miracastSupported = isMiracastSupported(state)
                            standbyController.render(
                                state = state,
                                networkInfo = container.networkHelper.getCurrentNetworkInfo(),
                                hasMissingPermissions = computeMissingPermissions(miracastSupported).isNotEmpty(),
                                isMiracastSupported = miracastSupported,
                            )
                        }
                    }
                }
                launch {
                    container.mediaPipeline.videoSize.collectLatest { (width, height) ->
                        playbackController.updateVideoSize(width, height)
                    }
                }
                launch {
                    container.settingsRepository.settings.collectLatest { settings ->
                        playbackController.updateBtSyncDelay(settings.btAudioSyncDelayMs)
                    }
                }
            }
        }
    }

    private fun enterPlaybackMode() {
        if (!isInPlaybackMode) {
            isInPlaybackMode = true
            standbyBackGuard.reset()
            permissionDialog?.dismiss()
            settingsController.dismiss()
            standbyController.hide()
            playbackController.show()
            window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        }
    }

    private fun enterStandbyMode() {
        if (isInPlaybackMode) {
            isInPlaybackMode = false
            window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            playbackController.hideAndReset()
            standbyController.show()
        } else {
            standbyController.ensureFocus()
        }
    }

    private fun refreshStandbyUi() {
        if (isInPlaybackMode) return
        val state = container.sessionManager.state.value
        val miracastSupported = isMiracastSupported(state)
        standbyController.render(
            state = state,
            networkInfo = container.networkHelper.getCurrentNetworkInfo(),
            hasMissingPermissions = computeMissingPermissions(miracastSupported).isNotEmpty(),
            isMiracastSupported = miracastSupported,
        )
    }

    private fun showPermissionDialog() {
        val miracastSupported = isMiracastSupported()
        val missing = computeMissingPermissions(miracastSupported)
        if (missing.isEmpty() || permissionDialog?.isShowing == true) return

        val view = LayoutInflater.from(this).inflate(R.layout.dialog_permissions, null)
        val tvDesc: TextView = view.findViewById(R.id.tv_permission_dialog_desc)
        val btnSkip: View = view.findViewById(R.id.btn_permission_skip)
        val btnGrant: View = view.findViewById(R.id.btn_permission_grant)

        val needsLocalNetwork = !hasLocalNetworkPermission()
        tvDesc.setText(
            when {
                needsLocalNetwork -> R.string.permission_dialog_desc_local_network
                miracastSupported -> R.string.permission_dialog_desc
                else -> R.string.permission_dialog_desc_notifications_only
            },
        )

        val dialog = Dialog(this, R.style.Theme_MyCasting_Dialog).apply {
            setContentView(view)
            setCancelable(true)
            setOnDismissListener { permissionDialog = null }
        }

        btnSkip.setOnClickListener {
            dialog.dismiss()
            showFloatingBanner(
                getString(
                    when {
                        needsLocalNetwork -> R.string.permission_local_network_denied_toast
                        miracastSupported -> R.string.permission_partial_toast
                        else -> R.string.permission_partial_toast_notifications_only
                    },
                ),
                2_800L,
            )
        }
        btnGrant.setOnClickListener {
            dialog.dismiss()
            permissionLauncher.launch(missing.toTypedArray())
        }

        permissionDialog = dialog
        dialog.show()
        btnGrant.requestFocus()
    }

    private fun isMiracastSupported(
        state: ReceiverState = container.sessionManager.state.value,
    ): Boolean {
        return MiracastUiPolicy.isMiracastAvailable(
            initialCapabilitySupported = WifiP2pSinkController.isMiracastSinkSupported(this),
            miracastStatus = state.protocolStatuses[CastProtocol.MIRACAST],
        )
    }

    private fun computeMissingPermissions(
        miracastSupported: Boolean = isMiracastSupported(),
    ): List<String> {
        val hasWifiDirectFeature = packageManager.hasSystemFeature(PackageManager.FEATURE_WIFI_DIRECT)
        return MiracastUiPolicy.computeMissingPermissions(
            sdkInt = Build.VERSION.SDK_INT,
            isMiracastSupported = miracastSupported,
            hasWifiDirectFeature = hasWifiDirectFeature,
            hasNearbyWifiPermission = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                isGranted(Manifest.permission.NEARBY_WIFI_DEVICES)
            } else {
                true
            },
            hasFineLocationPermission = isGranted(Manifest.permission.ACCESS_FINE_LOCATION),
            hasPostNotificationsPermission = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                isGranted(Manifest.permission.POST_NOTIFICATIONS)
            } else {
                true
            },
            hasLocalNetworkPermission = hasLocalNetworkPermission(),
        )
    }

    private fun hasLocalNetworkPermission(): Boolean {
        return if (Build.VERSION.SDK_INT >= MiracastUiPolicy.API_LOCAL_NETWORK_PERMISSION) {
            isGranted(MiracastUiPolicy.PERMISSION_ACCESS_LOCAL_NETWORK)
        } else {
            true
        }
    }

    private fun hasWifiDirectPermission(): Boolean {
        if (!isMiracastSupported()) return true
        if (!packageManager.hasSystemFeature(PackageManager.FEATURE_WIFI_DIRECT)) return true
        return when {
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU ->
                isGranted(Manifest.permission.NEARBY_WIFI_DEVICES)
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q ->
                isGranted(Manifest.permission.ACCESS_FINE_LOCATION)
            else -> true
        }
    }

    private fun isGranted(permission: String): Boolean {
        return ContextCompat.checkSelfPermission(this, permission) == PackageManager.PERMISSION_GRANTED
    }

    private fun showFloatingBanner(message: String, durationMs: Long) {
        tvFloatingBanner.text = message
        tvFloatingBanner.visibility = View.VISIBLE
        bannerHideJob?.cancel()
        bannerHideJob = lifecycleScope.launch {
            delay(durationMs)
            tvFloatingBanner.visibility = View.GONE
        }
    }

    private fun hideFloatingBanner() {
        bannerHideJob?.cancel()
        tvFloatingBanner.visibility = View.GONE
    }

    private fun enableImmersiveFullscreen() {
        WindowCompat.setDecorFitsSystemWindows(window, false)
        val controller = WindowInsetsControllerCompat(window, window.decorView)
        controller.hide(WindowInsetsCompat.Type.systemBars())
        controller.systemBarsBehavior =
            WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
    }
}
