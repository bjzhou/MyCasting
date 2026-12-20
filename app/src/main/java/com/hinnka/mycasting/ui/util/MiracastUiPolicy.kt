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

    enum class GuideTab {
        AIRPLAY,
        MIRACAST,
        DLNA,
    }

    enum class StandbyFocusTarget {
        TAB_AIRPLAY,
        TAB_MIRACAST,
        TAB_DLNA,
        BTN_REPAIR,
        BTN_SETTINGS,
        BTN_PERMISSIONS,
    }

    enum class SettingsFocusTarget {
        ROW_DLNA,
        ROW_MIRACAST,
        ROW_RESOLUTION,
    }

    data class StandbyLayoutSpec(
        val showMiracastCard: Boolean,
        val showMiracastGuideTab: Boolean,
        val activeGuideTab: GuideTab,
        val airplayTabNextFocusRight: StandbyFocusTarget,
        val dlnaTabNextFocusLeft: StandbyFocusTarget,
        val dlnaTabNextFocusDown: StandbyFocusTarget,
        val settingsBtnNextFocusUp: StandbyFocusTarget,
        val settingsBtnNextFocusRight: StandbyFocusTarget,
    )

    data class SettingsLayoutSpec(
        val showMiracastRow: Boolean,
        val dlnaRowNextFocusDown: SettingsFocusTarget,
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
     * Ensures [GuideTab.MIRACAST] is never selected when Miracast is unsupported.
     */
    fun resolveGuideTab(
        requestedTab: GuideTab,
        isMiracastSupported: Boolean,
    ): GuideTab {
        return if (!isMiracastSupported && requestedTab == GuideTab.MIRACAST) {
            GuideTab.AIRPLAY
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
            showMiracastCard = isMiracastSupported,
            showMiracastGuideTab = isMiracastSupported,
            activeGuideTab = activeTab,
            airplayTabNextFocusRight = if (isMiracastSupported) {
                StandbyFocusTarget.TAB_MIRACAST
            } else {
                StandbyFocusTarget.TAB_DLNA
            },
            dlnaTabNextFocusLeft = if (isMiracastSupported) {
                StandbyFocusTarget.TAB_MIRACAST
            } else {
                StandbyFocusTarget.TAB_AIRPLAY
            },
            dlnaTabNextFocusDown = if (hasMissingPermissions) {
                StandbyFocusTarget.BTN_PERMISSIONS
            } else {
                StandbyFocusTarget.BTN_SETTINGS
            },
            settingsBtnNextFocusUp = if (isMiracastSupported) {
                StandbyFocusTarget.TAB_MIRACAST
            } else {
                StandbyFocusTarget.TAB_DLNA
            },
            settingsBtnNextFocusRight = if (hasMissingPermissions) {
                StandbyFocusTarget.BTN_PERMISSIONS
            } else {
                StandbyFocusTarget.BTN_SETTINGS
            },
        )
    }

    /**
     * Computes Settings dialog Miracast row visibility and vertical D-pad focus links
     * between DLNA row and Max Resolution row.
     */
    fun computeSettingsLayoutSpec(isMiracastSupported: Boolean): SettingsLayoutSpec {
        return SettingsLayoutSpec(
            showMiracastRow = isMiracastSupported,
            dlnaRowNextFocusDown = if (isMiracastSupported) {
                SettingsFocusTarget.ROW_MIRACAST
            } else {
                SettingsFocusTarget.ROW_RESOLUTION
            },
            resolutionRowNextFocusUp = if (isMiracastSupported) {
                SettingsFocusTarget.ROW_MIRACAST
            } else {
                SettingsFocusTarget.ROW_DLNA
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
    ): List<String> {
        val missing = mutableListOf<String>()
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
                append("支持协议  : AirPlay · DLNA · Miracast\n")
                append("Wi-Fi直连 : 支持")
            } else {
                append("支持协议  : AirPlay · DLNA")
            }
        }
    }
}
