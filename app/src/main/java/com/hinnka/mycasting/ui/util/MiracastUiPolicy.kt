package com.hinnka.mycasting.ui.util

import android.Manifest
import android.os.Build
import com.hinnka.mycasting.core.model.ProtocolState
import com.hinnka.mycasting.core.model.ProtocolStatus

/**
 * Pure UI gating & D-pad focus layout policy for hiding Miracast cleanly on devices
 * where third-party Miracast Sink is unsupported (e.g., non-system Android 10–14+ TVs
 * without `CONFIGURE_WIFI_DISPLAY` or devices without Wi-Fi Direct).
 */
object MiracastUiPolicy {

    const val PERMISSION_ACCESS_LOCAL_NETWORK = "android.permission.ACCESS_LOCAL_NETWORK"
    const val API_LOCAL_NETWORK_PERMISSION = 37

    enum class GuideTab {
        AIRPLAY,
        DLNA,
        LAN_MIRROR,
        MIRACAST,
    }

    enum class StandbyFocusTarget {
        TAB_AIRPLAY,
        TAB_DLNA,
        TAB_LAN_MIRROR,
        TAB_MIRACAST,
        BTN_REPAIR,
        BTN_SETTINGS,
        BTN_PERMISSIONS,
    }

    enum class SettingsFocusTarget {
        ROW_DLNA,
        ROW_LELINK,
        ROW_LAN_MIRROR,
        ROW_MIRACAST,
        ROW_RESOLUTION,
    }

    data class StandbyLayoutSpec(
        val showLanMirrorCard: Boolean,
        val showLanMirrorGuideTab: Boolean,
        val showMiracastCard: Boolean,
        val showMiracastGuideTab: Boolean,
        val activeGuideTab: GuideTab,
        val airplayTabNextFocusRight: StandbyFocusTarget,
        val dlnaTabNextFocusLeft: StandbyFocusTarget,
        val dlnaTabNextFocusRight: StandbyFocusTarget,
        val dlnaTabNextFocusDown: StandbyFocusTarget,
        val lanMirrorTabNextFocusLeft: StandbyFocusTarget,
        val lanMirrorTabNextFocusRight: StandbyFocusTarget,
        val lanMirrorTabNextFocusDown: StandbyFocusTarget,
        val miracastTabNextFocusLeft: StandbyFocusTarget,
        val miracastTabNextFocusDown: StandbyFocusTarget,
        val settingsBtnNextFocusUp: StandbyFocusTarget,
        val settingsBtnNextFocusRight: StandbyFocusTarget,
        val permissionsBtnNextFocusUp: StandbyFocusTarget,
    )

    data class SettingsLayoutSpec(
        val showLanMirrorRow: Boolean,
        val showMiracastRow: Boolean,
        val dlnaRowNextFocusDown: SettingsFocusTarget,
        val lelinkRowNextFocusUp: SettingsFocusTarget,
        val lelinkRowNextFocusDown: SettingsFocusTarget,
        val lanMirrorRowNextFocusUp: SettingsFocusTarget,
        val lanMirrorRowNextFocusDown: SettingsFocusTarget,
        val miracastRowNextFocusUp: SettingsFocusTarget,
        val miracastRowNextFocusDown: SettingsFocusTarget,
        val resolutionRowNextFocusUp: SettingsFocusTarget,
    )

    /**
     * Combines initial device capability check (for zero startup flicker) with reactive
     * runtime protocol status from [com.hinnka.mycasting.core.bus.CastSessionManager].
     */
    fun isMiracastAvailable(
        initialCapabilitySupported: Boolean,
        miracastStatus: ProtocolStatus?,
    ): Boolean {
        if (!initialCapabilitySupported) return false
        if (miracastStatus?.state == ProtocolState.UNSUPPORTED) return false
        return true
    }

    /**
     * Ensures [GuideTab.MIRACAST] is never selected when Miracast is unsupported,
     * falling back cleanly to [GuideTab.LAN_MIRROR].
     */
    fun resolveGuideTab(
        requestedTab: GuideTab,
        isMiracastSupported: Boolean,
    ): GuideTab {
        return if (!isMiracastSupported && requestedTab == GuideTab.MIRACAST) {
            GuideTab.LAN_MIRROR
        } else {
            requestedTab
        }
    }

    /**
     * Computes Standby Dashboard visibility and D-pad focus edges so focus never
     * lands on or gets trapped by a hidden Miracast tab or hidden Permissions button.
     */
    fun computeStandbyLayoutSpec(
        isMiracastSupported: Boolean,
        hasMissingPermissions: Boolean,
        currentTab: GuideTab,
    ): StandbyLayoutSpec {
        val activeTab = resolveGuideTab(currentTab, isMiracastSupported)
        return StandbyLayoutSpec(
            showLanMirrorCard = true,
            showLanMirrorGuideTab = true,
            showMiracastCard = isMiracastSupported,
            showMiracastGuideTab = isMiracastSupported,
            activeGuideTab = activeTab,
            airplayTabNextFocusRight = StandbyFocusTarget.TAB_DLNA,
            dlnaTabNextFocusLeft = StandbyFocusTarget.TAB_AIRPLAY,
            dlnaTabNextFocusRight = StandbyFocusTarget.TAB_LAN_MIRROR,
            dlnaTabNextFocusDown = StandbyFocusTarget.BTN_SETTINGS,
            lanMirrorTabNextFocusLeft = StandbyFocusTarget.TAB_DLNA,
            lanMirrorTabNextFocusRight = if (isMiracastSupported) {
                StandbyFocusTarget.TAB_MIRACAST
            } else {
                StandbyFocusTarget.TAB_LAN_MIRROR
            },
            lanMirrorTabNextFocusDown = if (!isMiracastSupported && hasMissingPermissions) {
                StandbyFocusTarget.BTN_PERMISSIONS
            } else {
                StandbyFocusTarget.BTN_SETTINGS
            },
            miracastTabNextFocusLeft = StandbyFocusTarget.TAB_LAN_MIRROR,
            miracastTabNextFocusDown = if (hasMissingPermissions) {
                StandbyFocusTarget.BTN_PERMISSIONS
            } else {
                StandbyFocusTarget.BTN_SETTINGS
            },
            settingsBtnNextFocusUp = StandbyFocusTarget.TAB_DLNA,
            settingsBtnNextFocusRight = if (hasMissingPermissions) {
                StandbyFocusTarget.BTN_PERMISSIONS
            } else {
                StandbyFocusTarget.BTN_SETTINGS
            },
            permissionsBtnNextFocusUp = if (isMiracastSupported) {
                StandbyFocusTarget.TAB_MIRACAST
            } else {
                StandbyFocusTarget.TAB_LAN_MIRROR
            },
        )
    }

    /**
     * Computes Settings dialog Miracast row visibility and vertical D-pad focus links
     * between DLNA, Android Mirror (LAN_MIRROR), optional Miracast, and Max Resolution rows.
     */
    fun computeSettingsLayoutSpec(isMiracastSupported: Boolean): SettingsLayoutSpec {
        return SettingsLayoutSpec(
            showLanMirrorRow = true,
            showMiracastRow = isMiracastSupported,
            dlnaRowNextFocusDown = SettingsFocusTarget.ROW_LELINK,
            lelinkRowNextFocusUp = SettingsFocusTarget.ROW_DLNA,
            lelinkRowNextFocusDown = SettingsFocusTarget.ROW_LAN_MIRROR,
            lanMirrorRowNextFocusUp = SettingsFocusTarget.ROW_LELINK,
            lanMirrorRowNextFocusDown = if (isMiracastSupported) {
                SettingsFocusTarget.ROW_MIRACAST
            } else {
                SettingsFocusTarget.ROW_RESOLUTION
            },
            miracastRowNextFocusUp = SettingsFocusTarget.ROW_LAN_MIRROR,
            miracastRowNextFocusDown = SettingsFocusTarget.ROW_RESOLUTION,
            resolutionRowNextFocusUp = if (isMiracastSupported) {
                SettingsFocusTarget.ROW_MIRACAST
            } else {
                SettingsFocusTarget.ROW_LAN_MIRROR
            },
        )
    }

    /**
     * Computes runtime permissions needed by the app.
     *
     * When [isMiracastSupported] is `false`, Wi-Fi Direct permissions (`NEARBY_WIFI_DEVICES` and
     * `ACCESS_FINE_LOCATION`) are NEVER requested.
     */
    fun computeMissingPermissions(
        sdkInt: Int,
        isMiracastSupported: Boolean,
        hasWifiDirectFeature: Boolean,
        hasNearbyWifiPermission: Boolean,
        hasFineLocationPermission: Boolean,
        hasPostNotificationsPermission: Boolean,
        hasLocalNetworkPermission: Boolean = true,
    ): List<String> {
        val missing = mutableListOf<String>()
        if (sdkInt >= API_LOCAL_NETWORK_PERMISSION && !hasLocalNetworkPermission) {
            missing.add(PERMISSION_ACCESS_LOCAL_NETWORK)
        }
        if (sdkInt >= Build.VERSION_CODES.TIRAMISU) {
            if (isMiracastSupported && hasWifiDirectFeature && !hasNearbyWifiPermission) {
                missing.add(Manifest.permission.NEARBY_WIFI_DEVICES)
            }
            if (!hasPostNotificationsPermission) {
                missing.add(Manifest.permission.POST_NOTIFICATIONS)
            }
        } else if (sdkInt >= Build.VERSION_CODES.Q) {
            if (isMiracastSupported && hasWifiDirectFeature && !hasFineLocationPermission) {
                missing.add(Manifest.permission.ACCESS_FINE_LOCATION)
            }
        }
        return missing
    }

    /**
     * Formats the Settings diagnostics panel text without referencing Wi-Fi Direct or Miracast
     * on devices where Miracast is unsupported.
     */
    fun formatDiagnosticsSummary(
        ip: String,
        interfaceSuffix: String,
        mac: String,
        uuid: String,
        androidRelease: String,
        sdkInt: Int,
        manufacturer: String,
        model: String,
        abi: String,
        isMiracastSupported: Boolean,
    ): String {
        return buildString {
            append("局域网 IP : ").append(ip).append(interfaceSuffix).append('\n')
            append("MAC 地址  : ").append(mac).append('\n')
            append("设备 UUID : ").append(uuid).append('\n')
            append("系统版本  : Android ").append(androidRelease)
                .append(" (API ").append(sdkInt).append(")\n")
            append("设备型号  : ").append(manufacturer).append(' ').append(model)
                .append(" · ").append(abi).append('\n')
            if (isMiracastSupported) {
                append("支持协议  : AirPlay · DLNA · Android 镜像 · Miracast · 乐播 Lelink\n")
                append("Wi-Fi直连 : 支持")
            } else {
                append("支持协议  : AirPlay · DLNA · Android 镜像 · 乐播 Lelink")
            }
        }
    }
}
