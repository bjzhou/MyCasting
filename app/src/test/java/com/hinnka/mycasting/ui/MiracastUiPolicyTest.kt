package com.hinnka.mycasting.ui

import android.Manifest
import com.hinnka.mycasting.core.model.CastProtocol
import com.hinnka.mycasting.core.model.ProtocolState
import com.hinnka.mycasting.core.model.ProtocolStatus
import com.hinnka.mycasting.ui.util.MiracastUiPolicy
import com.hinnka.mycasting.ui.util.MiracastUiPolicy.GuideTab
import com.hinnka.mycasting.ui.util.MiracastUiPolicy.SettingsFocusTarget
import com.hinnka.mycasting.ui.util.MiracastUiPolicy.StandbyFocusTarget
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class MiracastUiPolicyTest {

    @Test
    fun `isMiracastAvailable combines initial capability check and reactive UNSUPPORTED status`() {
        assertFalse(
            MiracastUiPolicy.isMiracastAvailable(
                initialCapabilitySupported = false,
                miracastStatus = null,
            ),
        )
        assertFalse(
            MiracastUiPolicy.isMiracastAvailable(
                initialCapabilitySupported = false,
                miracastStatus = ProtocolStatus(CastProtocol.MIRACAST, ProtocolState.STARTING),
            ),
        )
        assertFalse(
            MiracastUiPolicy.isMiracastAvailable(
                initialCapabilitySupported = true,
                miracastStatus = ProtocolStatus(CastProtocol.MIRACAST, ProtocolState.UNSUPPORTED),
            ),
        )
        assertTrue(
            MiracastUiPolicy.isMiracastAvailable(
                initialCapabilitySupported = true,
                miracastStatus = ProtocolStatus(CastProtocol.MIRACAST, ProtocolState.READY),
            ),
        )
        assertTrue(
            MiracastUiPolicy.isMiracastAvailable(
                initialCapabilitySupported = true,
                miracastStatus = ProtocolStatus(CastProtocol.MIRACAST, ProtocolState.DISABLED),
            ),
        )
    }

    @Test
    fun `standby layout hides Miracast, puts LAN_MIRROR backup last, and falls back to LELINK when unsupported`() {
        val spec = MiracastUiPolicy.computeStandbyLayoutSpec(
            isMiracastSupported = false,
            hasMissingPermissions = false,
            currentTab = GuideTab.MIRACAST,
        )

        assertTrue(spec.showLanMirrorCard)
        assertTrue(spec.showLanMirrorGuideTab)
        assertFalse(spec.showMiracastCard)
        assertFalse(spec.showMiracastGuideTab)
        assertEquals(GuideTab.LELINK, spec.activeGuideTab)
        assertEquals(StandbyFocusTarget.TAB_DLNA, spec.airplayTabNextFocusRight)
        assertEquals(StandbyFocusTarget.TAB_AIRPLAY, spec.dlnaTabNextFocusLeft)
        assertEquals(StandbyFocusTarget.TAB_LELINK, spec.dlnaTabNextFocusRight)
        assertEquals(StandbyFocusTarget.BTN_SETTINGS, spec.dlnaTabNextFocusDown)
        assertEquals(StandbyFocusTarget.TAB_DLNA, spec.lelinkTabNextFocusLeft)
        assertEquals(StandbyFocusTarget.TAB_LAN_MIRROR, spec.lelinkTabNextFocusRight)
        assertEquals(StandbyFocusTarget.BTN_SETTINGS, spec.lelinkTabNextFocusDown)
        assertEquals(StandbyFocusTarget.TAB_LELINK, spec.lanMirrorTabNextFocusLeft)
        assertEquals(StandbyFocusTarget.TAB_LAN_MIRROR, spec.lanMirrorTabNextFocusRight)
        assertEquals(StandbyFocusTarget.BTN_SETTINGS, spec.lanMirrorTabNextFocusDown)
        assertEquals(StandbyFocusTarget.TAB_DLNA, spec.settingsBtnNextFocusUp)
        assertEquals(StandbyFocusTarget.BTN_SETTINGS, spec.settingsBtnNextFocusRight)
        assertEquals(StandbyFocusTarget.TAB_LAN_MIRROR, spec.permissionsBtnNextFocusUp)

        val withPermsSpec = MiracastUiPolicy.computeStandbyLayoutSpec(
            isMiracastSupported = false,
            hasMissingPermissions = true,
            currentTab = GuideTab.DLNA,
        )
        assertEquals(GuideTab.DLNA, withPermsSpec.activeGuideTab)
        assertEquals(StandbyFocusTarget.BTN_PERMISSIONS, withPermsSpec.lanMirrorTabNextFocusDown)
        assertEquals(StandbyFocusTarget.BTN_PERMISSIONS, withPermsSpec.settingsBtnNextFocusRight)
        assertEquals(StandbyFocusTarget.TAB_LAN_MIRROR, withPermsSpec.permissionsBtnNextFocusUp)
    }

    @Test
    fun `standby layout prioritizes Miracast ahead of backup LAN_MIRROR with 5-tab focus links when supported`() {
        val spec = MiracastUiPolicy.computeStandbyLayoutSpec(
            isMiracastSupported = true,
            hasMissingPermissions = false,
            currentTab = GuideTab.MIRACAST,
        )

        assertTrue(spec.showLanMirrorCard)
        assertTrue(spec.showLanMirrorGuideTab)
        assertTrue(spec.showMiracastCard)
        assertTrue(spec.showMiracastGuideTab)
        assertEquals(GuideTab.MIRACAST, spec.activeGuideTab)
        assertEquals(StandbyFocusTarget.TAB_DLNA, spec.airplayTabNextFocusRight)
        assertEquals(StandbyFocusTarget.TAB_AIRPLAY, spec.dlnaTabNextFocusLeft)
        assertEquals(StandbyFocusTarget.TAB_LELINK, spec.dlnaTabNextFocusRight)
        assertEquals(StandbyFocusTarget.TAB_DLNA, spec.lelinkTabNextFocusLeft)
        assertEquals(StandbyFocusTarget.TAB_MIRACAST, spec.lelinkTabNextFocusRight)
        assertEquals(StandbyFocusTarget.TAB_LELINK, spec.miracastTabNextFocusLeft)
        assertEquals(StandbyFocusTarget.TAB_LAN_MIRROR, spec.miracastTabNextFocusRight)
        assertEquals(StandbyFocusTarget.BTN_SETTINGS, spec.miracastTabNextFocusDown)
        assertEquals(StandbyFocusTarget.TAB_MIRACAST, spec.lanMirrorTabNextFocusLeft)
        assertEquals(StandbyFocusTarget.TAB_LAN_MIRROR, spec.lanMirrorTabNextFocusRight)
        assertEquals(StandbyFocusTarget.BTN_SETTINGS, spec.lanMirrorTabNextFocusDown)
        assertEquals(StandbyFocusTarget.TAB_DLNA, spec.settingsBtnNextFocusUp)
        assertEquals(StandbyFocusTarget.TAB_LAN_MIRROR, spec.permissionsBtnNextFocusUp)

        val withPermsSpec = MiracastUiPolicy.computeStandbyLayoutSpec(
            isMiracastSupported = true,
            hasMissingPermissions = true,
            currentTab = GuideTab.LAN_MIRROR,
        )
        assertEquals(GuideTab.LAN_MIRROR, withPermsSpec.activeGuideTab)
        assertEquals(StandbyFocusTarget.BTN_SETTINGS, withPermsSpec.miracastTabNextFocusDown)
        assertEquals(StandbyFocusTarget.BTN_PERMISSIONS, withPermsSpec.lanMirrorTabNextFocusDown)
        assertEquals(StandbyFocusTarget.TAB_LAN_MIRROR, withPermsSpec.permissionsBtnNextFocusUp)
    }

    @Test
    fun `settings layout places Miracast ahead of backup LAN_MIRROR and bridges cleanly when unsupported`() {
        val unsupportedSpec = MiracastUiPolicy.computeSettingsLayoutSpec(isMiracastSupported = false)
        assertTrue(unsupportedSpec.showLanMirrorRow)
        assertFalse(unsupportedSpec.showMiracastRow)
        assertEquals(SettingsFocusTarget.ROW_LELINK, unsupportedSpec.dlnaRowNextFocusDown)
        assertEquals(SettingsFocusTarget.ROW_DLNA, unsupportedSpec.lelinkRowNextFocusUp)
        assertEquals(SettingsFocusTarget.ROW_LAN_MIRROR, unsupportedSpec.lelinkRowNextFocusDown)
        assertEquals(SettingsFocusTarget.ROW_LELINK, unsupportedSpec.lanMirrorRowNextFocusUp)
        assertEquals(SettingsFocusTarget.ROW_RESOLUTION, unsupportedSpec.lanMirrorRowNextFocusDown)
        assertEquals(SettingsFocusTarget.ROW_LAN_MIRROR, unsupportedSpec.resolutionRowNextFocusUp)

        val supportedSpec = MiracastUiPolicy.computeSettingsLayoutSpec(isMiracastSupported = true)
        assertTrue(supportedSpec.showLanMirrorRow)
        assertTrue(supportedSpec.showMiracastRow)
        assertEquals(SettingsFocusTarget.ROW_LELINK, supportedSpec.dlnaRowNextFocusDown)
        assertEquals(SettingsFocusTarget.ROW_DLNA, supportedSpec.lelinkRowNextFocusUp)
        assertEquals(SettingsFocusTarget.ROW_MIRACAST, supportedSpec.lelinkRowNextFocusDown)
        assertEquals(SettingsFocusTarget.ROW_LELINK, supportedSpec.miracastRowNextFocusUp)
        assertEquals(SettingsFocusTarget.ROW_LAN_MIRROR, supportedSpec.miracastRowNextFocusDown)
        assertEquals(SettingsFocusTarget.ROW_MIRACAST, supportedSpec.lanMirrorRowNextFocusUp)
        assertEquals(SettingsFocusTarget.ROW_RESOLUTION, supportedSpec.lanMirrorRowNextFocusDown)
        assertEquals(SettingsFocusTarget.ROW_LAN_MIRROR, supportedSpec.resolutionRowNextFocusUp)
    }

    @Test
    fun `computeMissingPermissions omits Wi-Fi Direct permissions when Miracast is unsupported`() {
        val api34UnsupportedNotifMissing = MiracastUiPolicy.computeMissingPermissions(
            sdkInt = 34,
            isMiracastSupported = false,
            hasWifiDirectFeature = true,
            hasNearbyWifiPermission = false,
            hasFineLocationPermission = false,
            hasPostNotificationsPermission = false,
        )
        assertEquals(listOf(Manifest.permission.POST_NOTIFICATIONS), api34UnsupportedNotifMissing)

        val api34UnsupportedNotifGranted = MiracastUiPolicy.computeMissingPermissions(
            sdkInt = 34,
            isMiracastSupported = false,
            hasWifiDirectFeature = true,
            hasNearbyWifiPermission = false,
            hasFineLocationPermission = false,
            hasPostNotificationsPermission = true,
        )
        assertTrue(api34UnsupportedNotifGranted.isEmpty())

        val api30Unsupported = MiracastUiPolicy.computeMissingPermissions(
            sdkInt = 30,
            isMiracastSupported = false,
            hasWifiDirectFeature = true,
            hasNearbyWifiPermission = false,
            hasFineLocationPermission = false,
            hasPostNotificationsPermission = true,
        )
        assertTrue(api30Unsupported.isEmpty())

        // Privileged/system Android 14 TV: requests NEARBY_WIFI_DEVICES + POST_NOTIFICATIONS
        val api34Supported = MiracastUiPolicy.computeMissingPermissions(
            sdkInt = 34,
            isMiracastSupported = true,
            hasWifiDirectFeature = true,
            hasNearbyWifiPermission = false,
            hasFineLocationPermission = false,
            hasPostNotificationsPermission = false,
        )
        assertEquals(
            listOf(Manifest.permission.NEARBY_WIFI_DEVICES, Manifest.permission.POST_NOTIFICATIONS),
            api34Supported,
        )

        val api30Supported = MiracastUiPolicy.computeMissingPermissions(
            sdkInt = 30,
            isMiracastSupported = true,
            hasWifiDirectFeature = true,
            hasNearbyWifiPermission = false,
            hasFineLocationPermission = false,
            hasPostNotificationsPermission = true,
        )
        assertEquals(listOf(Manifest.permission.ACCESS_FINE_LOCATION), api30Supported)

        val api28Supported = MiracastUiPolicy.computeMissingPermissions(
            sdkInt = 28,
            isMiracastSupported = true,
            hasWifiDirectFeature = true,
            hasNearbyWifiPermission = false,
            hasFineLocationPermission = false,
            hasPostNotificationsPermission = true,
        )
        assertTrue(api28Supported.isEmpty())

        val api37MissingLocalNet = MiracastUiPolicy.computeMissingPermissions(
            sdkInt = 37,
            isMiracastSupported = false,
            hasWifiDirectFeature = true,
            hasNearbyWifiPermission = false,
            hasFineLocationPermission = false,
            hasPostNotificationsPermission = true,
            hasLocalNetworkPermission = false,
        )
        assertEquals(listOf(MiracastUiPolicy.PERMISSION_ACCESS_LOCAL_NETWORK), api37MissingLocalNet)

        val api36NoLocalNetPrompt = MiracastUiPolicy.computeMissingPermissions(
            sdkInt = 36,
            isMiracastSupported = false,
            hasWifiDirectFeature = true,
            hasNearbyWifiPermission = false,
            hasFineLocationPermission = false,
            hasPostNotificationsPermission = true,
            hasLocalNetworkPermission = false,
        )
        assertTrue(api36NoLocalNetPrompt.isEmpty())
    }

    @Test
    fun `formatDiagnosticsSummary highlights primary protocols, backup LAN mirror, and Miracast privilege status`() {
        val unsupportedApi34 = MiracastUiPolicy.formatDiagnosticsSummary(
            ip = "192.168.1.50",
            interfaceSuffix = " (wlan0)",
            mac = "02:AA:BB:CC:DD:EE",
            uuid = "test-uuid",
            androidRelease = "14",
            sdkInt = 34,
            manufacturer = "Sony",
            model = "BRAVIA",
            abi = "arm64-v8a",
            isMiracastSupported = false,
            hasWifiDirectFeature = true,
            hasPrivilegedMiracastAccess = false,
        )
        assertTrue(unsupportedApi34.contains("主流协议  : AirPlay · DLNA · 乐播 Lelink"))
        assertTrue(unsupportedApi34.contains("备用协议  : PrismCast 镜像（配合 PrismCast Sender）"))
        assertTrue(unsupportedApi34.contains("CONFIGURE_WIFI_DISPLAY"))

        val supportedPrivileged = MiracastUiPolicy.formatDiagnosticsSummary(
            ip = "192.168.1.50",
            interfaceSuffix = " (wlan0)",
            mac = "02:AA:BB:CC:DD:EE",
            uuid = "test-uuid",
            androidRelease = "14",
            sdkInt = 34,
            manufacturer = "Xiaomi",
            model = "MiBox",
            abi = "arm64-v8a",
            isMiracastSupported = true,
            hasWifiDirectFeature = true,
            hasPrivilegedMiracastAccess = true,
        )
        assertTrue(supportedPrivileged.contains("主流协议  : AirPlay · DLNA · 乐播 Lelink · Miracast"))
        assertTrue(supportedPrivileged.contains("备用协议  : PrismCast 镜像（配合 PrismCast Sender）"))
        assertTrue(supportedPrivileged.contains("已具备系统/提权权限"))

        val supportedLegacy = MiracastUiPolicy.formatDiagnosticsSummary(
            ip = "192.168.1.50",
            interfaceSuffix = " (wlan0)",
            mac = "02:AA:BB:CC:DD:EE",
            uuid = "test-uuid",
            androidRelease = "9",
            sdkInt = 28,
            manufacturer = "Xiaomi",
            model = "MiBox",
            abi = "armeabi-v7a",
            isMiracastSupported = true,
            hasWifiDirectFeature = true,
            hasPrivilegedMiracastAccess = false,
        )
        assertTrue(supportedLegacy.contains("主流协议  : AirPlay · DLNA · 乐播 Lelink · Miracast"))
        assertTrue(supportedLegacy.contains("可用（Wi-Fi Direct）"))
    }
}
