package com.hinnka.mycasting.sender.ui

import com.hinnka.mycasting.sender.stream.ConnectionStatus
import com.hinnka.mycasting.sender.stream.MirrorState

/**
 * Pure UI visibility and discovery policy driven by the authoritative [MirrorState].
 *
 * When a session is [ConnectionStatus.CONNECTING] or [ConnectionStatus.CASTING],
 * the device picker, manual IP entry, quality selector, and LAN discovery scanning
 * are completely hidden/paused so reopening the Sender app shows only Bluetooth status
 * and the Active Mirroring dashboard.
 */
data class SenderUiVisibility(
    val connectionStatus: ConnectionStatus,
    val showActiveMirrorCard: Boolean,
    val showQualityCard: Boolean,
    val showReceiversCard: Boolean,
    val showErrorBanner: Boolean,
    val shouldScanReceivers: Boolean,
    val allowStartNewSession: Boolean
)

object SenderUiPolicy {
    const val PERMISSION_ACCESS_LOCAL_NETWORK = "android.permission.ACCESS_LOCAL_NETWORK"
    const val API_LOCAL_NETWORK_PERMISSION = 37

    fun requiresLocalNetworkPermission(sdkInt: Int, isGranted: Boolean): Boolean {
        return sdkInt >= API_LOCAL_NETWORK_PERMISSION && !isGranted
    }

    fun evaluate(state: MirrorState): SenderUiVisibility {
        return when (state) {
            MirrorState.Idle -> SenderUiVisibility(
                connectionStatus = ConnectionStatus.DISCONNECTED,
                showActiveMirrorCard = false,
                showQualityCard = true,
                showReceiversCard = true,
                showErrorBanner = false,
                shouldScanReceivers = true,
                allowStartNewSession = true
            )
            is MirrorState.Error -> SenderUiVisibility(
                connectionStatus = ConnectionStatus.DISCONNECTED,
                showActiveMirrorCard = false,
                showQualityCard = true,
                showReceiversCard = true,
                showErrorBanner = true,
                shouldScanReceivers = true,
                allowStartNewSession = true
            )
            is MirrorState.Connecting -> SenderUiVisibility(
                connectionStatus = ConnectionStatus.CONNECTING,
                showActiveMirrorCard = true,
                showQualityCard = false,
                showReceiversCard = false,
                showErrorBanner = false,
                shouldScanReceivers = false,
                allowStartNewSession = false
            )
            is MirrorState.Streaming -> SenderUiVisibility(
                connectionStatus = ConnectionStatus.CASTING,
                showActiveMirrorCard = true,
                showQualityCard = false,
                showReceiversCard = false,
                showErrorBanner = false,
                shouldScanReceivers = false,
                allowStartNewSession = false
            )
        }
    }
}
