package com.hinnka.mycasting.ui.util

import android.Manifest
import android.os.Build
import com.hinnka.mycasting.core.model.ProtocolState
import com.hinnka.mycasting.core.model.ProtocolStatus

/**
 * Pure UI priority, Miracast gating, and D-pad focus layout policy.
 *
 * Priority hierarchy:
 * 1. Primary zero-sender-app protocols: AirPlay, DLNA, Lebo Lelink, Miracast (when privileged/supported).
 * 2. Fallback self-developed protocol: PrismCast LAN Mirror (only when primary protocols are unavailable).
 */
object MiracastUiPolicy {

    const val PERMISSION_ACCESS_LOCAL_NETWORK = "android.permission.ACCESS_LOCAL_NETWORK"
    const val API_LOCAL_NETWORK_PERMISSION = 37

    enum class GuideTab {
        AIRPLAY,
        DLNA,
        LELINK,
        MIRACAST,
        LAN_MIRROR,
    }

    enum class StandbyFocusTarget {
        TAB_AIRPLAY,
        TAB_DLNA,
        TAB_LELINK,
        TAB_MIRACAST,
        TAB_LAN_MIRROR,
        BTN_REPAIR,
        BTN_SETTINGS,
        BTN_PERMISSIONS,
    }

    enum class SettingsFocusTarget {
        ROW_DLNA,
        ROW_LELINK,
        ROW_MIRACAST,
        ROW_LAN_MIRROR,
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
        val lelinkTabNextFocusLeft: StandbyFocusTarget,
        val lelinkTabNextFocusRight: StandbyFocusTarget,
        val lelinkTabNextFocusDown: StandbyFocusTarget,
        val miracastTabNextFocusLeft: StandbyFocusTarget,
        val miracastTabNextFocusRight: StandbyFocusTarget,
        val miracastTabNextFocusDown: StandbyFocusTarget,
        val lanMirrorTabNextFocusLeft: StandbyFocusTarget,
        val lanMirrorTabNextFocusRight: StandbyFocusTarget,
        val lanMirrorTabNextFocusDown: StandbyFocusTarget,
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
        val miracastRowNextFocusUp: SettingsFocusTarget,
        val miracastRowNextFocusDown: SettingsFocusTarget,
        val lanMirrorRowNextFocusUp: SettingsFocusTarget,
        val lanMirrorRowNextFocusDown: SettingsFocusTarget,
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
     * falling back cleanly to primary tab [GuideTab.LELINK].
     */
    fun resolveGuideTab(
        requestedTab: GuideTab,
        isMiracastSupported: Boolean,
    ): GuideTab {
        return if (!isMiracastSupported && requestedTab == GuideTab.MIRACAST) {
            GuideTab.LELINK
        } else {
            requestedTab
        }
    }

    /**
     * Computes Standby Dashboard visibility and D-pad focus edges in priority order:
     * AirPlay -> DLNA -> Lebo Lelink -> [Miracast if supported] -> LAN Mirror (backup).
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
            dlnaTabNextFocusRight = StandbyFocusTarget.TAB_LELINK,
            dlnaTabNextFocusDown = StandbyFocusTarget.BTN_SETTINGS,
            lelinkTabNextFocusLeft = StandbyFocusTarget.TAB_DLNA,
            lelinkTabNextFocusRight = if (isMiracastSupported) {
                StandbyFocusTarget.TAB_MIRACAST
            } else {
                StandbyFocusTarget.TAB_LAN_MIRROR
            },
            lelinkTabNextFocusDown = StandbyFocusTarget.BTN_SETTINGS,
            miracastTabNextFocusLeft = StandbyFocusTarget.TAB_LELINK,
            miracastTabNextFocusRight = StandbyFocusTarget.TAB_LAN_MIRROR,
            miracastTabNextFocusDown = StandbyFocusTarget.BTN_SETTINGS,
            lanMirrorTabNextFocusLeft = if (isMiracastSupported) {
                StandbyFocusTarget.TAB_MIRACAST
            } else {
                StandbyFocusTarget.TAB_LELINK
            },
            lanMirrorTabNextFocusRight = StandbyFocusTarget.TAB_LAN_MIRROR,
            lanMirrorTabNextFocusDown = if (hasMissingPermissions) {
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
            permissionsBtnNextFocusUp = StandbyFocusTarget.TAB_LAN_MIRROR,
        )
    }

    /**
     * Computes Settings dialog protocol row order and vertical D-pad focus links:
     * AirPlay -> DLNA -> Lebo Lelink -> [Miracast if supported] -> LAN Mirror (backup) -> Resolution.
     */
    fun computeSettingsLayoutSpec(isMiracastSupported: Boolean): SettingsLayoutSpec {
        return SettingsLayoutSpec(
            showLanMirrorRow = true,
            showMiracastRow = isMiracastSupported,
            dlnaRowNextFocusDown = SettingsFocusTarget.ROW_LELINK,
            lelinkRowNextFocusUp = SettingsFocusTarget.ROW_DLNA,
            lelinkRowNextFocusDown = if (isMiracastSupported) {
                SettingsFocusTarget.ROW_MIRACAST
            } else {
                SettingsFocusTarget.ROW_LAN_MIRROR
            },
            miracastRowNextFocusUp = SettingsFocusTarget.ROW_LELINK,
            miracastRowNextFocusDown = SettingsFocusTarget.ROW_LAN_MIRROR,
            lanMirrorRowNextFocusUp = if (isMiracastSupported) {
                SettingsFocusTarget.ROW_MIRACAST
            } else {
                SettingsFocusTarget.ROW_LELINK
            },
            lanMirrorRowNextFocusDown = SettingsFocusTarget.ROW_RESOLUTION,
            resolutionRowNextFocusUp = SettingsFocusTarget.ROW_LAN_MIRROR,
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
     * Formats the Settings diagnostics panel text highlighting primary protocols first,
     * backup LAN mirror second, and clear Miracast privilege status for power users.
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
        hasWifiDirectFeature: Boolean = isMiracastSupported,
        hasPrivilegedMiracastAccess: Boolean = false,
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
                append("主流协议  : AirPlay · DLNA · 乐播 Lelink · Miracast\n")
                append("备用协议  : PrismCast 镜像（配合 PrismCast Sender）\n")
                if (hasPrivilegedMiracastAccess) {
                    append("Miracast  : 可用（已具备系统/提权权限）")
                } else {
                    append("Miracast  : 可用（Wi-Fi Direct）")
                }
            } else {
                append("主流协议  : AirPlay · DLNA · 乐播 Lelink\n")
                append("备用协议  : PrismCast 镜像（配合 PrismCast Sender）\n")
                if (hasWifiDirectFeature && sdkInt >= Build.VERSION_CODES.Q) {
                    append("Miracast  : 需提权或设为系统应用（CONFIGURE_WIFI_DISPLAY）")
                } else {
                    append("Miracast  : 设备不支持 Wi-Fi Direct")
                }
            }
        }
    }
}
