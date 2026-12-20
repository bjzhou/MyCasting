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
    fun `standby layout hides Miracast card and tab, fixes D-pad focus, and switches off Miracast tab when unsupported`() {
        val spec = MiracastUiPolicy.computeStandbyLayoutSpec(
            isMiracastSupported = false,
            hasMissingPermissions = false,
            currentTab = GuideTab.MIRACAST,
        )

        assertFalse(spec.showMiracastCard)
        assertFalse(spec.showMiracastGuideTab)
        assertEquals(GuideTab.AIRPLAY, spec.activeGuideTab)
        assertEquals(StandbyFocusTarget.TAB_DLNA, spec.airplayTabNextFocusRight)
        assertEquals(StandbyFocusTarget.TAB_AIRPLAY, spec.dlnaTabNextFocusLeft)
        assertEquals(StandbyFocusTarget.BTN_SETTINGS, spec.dlnaTabNextFocusDown)
        assertEquals(StandbyFocusTarget.TAB_DLNA, spec.settingsBtnNextFocusUp)
        assertEquals(StandbyFocusTarget.BTN_SETTINGS, spec.settingsBtnNextFocusRight)

        // Preserves DLNA tab when already on DLNA
        val dlnaSpec = MiracastUiPolicy.computeStandbyLayoutSpec(
            isMiracastSupported = false,
            hasMissingPermissions = true,
            currentTab = GuideTab.DLNA,
        )
        assertEquals(GuideTab.DLNA, dlnaSpec.activeGuideTab)
        assertEquals(StandbyFocusTarget.BTN_PERMISSIONS, dlnaSpec.dlnaTabNextFocusDown)
        assertEquals(StandbyFocusTarget.BTN_PERMISSIONS, dlnaSpec.settingsBtnNextFocusRight)
    }

    @Test
    fun `standby layout preserves Miracast card, tab, and focus links when supported`() {
        val spec = MiracastUiPolicy.computeStandbyLayoutSpec(
            isMiracastSupported = true,
            hasMissingPermissions = false,
            currentTab = GuideTab.MIRACAST,
        )

        assertTrue(spec.showMiracastCard)
        assertTrue(spec.showMiracastGuideTab)
        assertEquals(GuideTab.MIRACAST, spec.activeGuideTab)
        assertEquals(StandbyFocusTarget.TAB_MIRACAST, spec.airplayTabNextFocusRight)
        assertEquals(StandbyFocusTarget.TAB_MIRACAST, spec.dlnaTabNextFocusLeft)
        assertEquals(StandbyFocusTarget.TAB_MIRACAST, spec.settingsBtnNextFocusUp)
    }

    @Test
    fun `settings layout hides Miracast row and bridges DLNA directly to Resolution when unsupported`() {
        val unsupportedSpec = MiracastUiPolicy.computeSettingsLayoutSpec(isMiracastSupported = false)
        assertFalse(unsupportedSpec.showMiracastRow)
        assertEquals(SettingsFocusTarget.ROW_RESOLUTION, unsupportedSpec.dlnaRowNextFocusDown)
        assertEquals(SettingsFocusTarget.ROW_DLNA, unsupportedSpec.resolutionRowNextFocusUp)

        val supportedSpec = MiracastUiPolicy.computeSettingsLayoutSpec(isMiracastSupported = true)
        assertTrue(supportedSpec.showMiracastRow)
        assertEquals(SettingsFocusTarget.ROW_MIRACAST, supportedSpec.dlnaRowNextFocusDown)
        assertEquals(SettingsFocusTarget.ROW_MIRACAST, supportedSpec.resolutionRowNextFocusUp)
    }

    @Test
    fun `computeMissingPermissions omits Wi-Fi Direct permissions when Miracast is unsupported`() {
        // Android 14 (API 34) unsupported: never asks for NEARBY_WIFI_DEVICES or ACCESS_FINE_LOCATION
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

        // Android 11 (API 30) unsupported: no ACCESS_FINE_LOCATION requested
        val api30Unsupported = MiracastUiPolicy.computeMissingPermissions(
            sdkInt = 30,
            isMiracastSupported = false,
            hasWifiDirectFeature = true,
            hasNearbyWifiPermission = false,
            hasFineLocationPermission = false,
            hasPostNotificationsPermission = true,
        )
        assertTrue(api30Unsupported.isEmpty())

        // Supported Android 14 (privileged TV): requests NEARBY_WIFI_DEVICES + POST_NOTIFICATIONS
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

        // Supported Android 11 (privileged TV): requests ACCESS_FINE_LOCATION
        val api30Supported = MiracastUiPolicy.computeMissingPermissions(
            sdkInt = 30,
            isMiracastSupported = true,
            hasWifiDirectFeature = true,
            hasNearbyWifiPermission = false,
            hasFineLocationPermission = false,
            hasPostNotificationsPermission = true,
        )
        assertEquals(listOf(Manifest.permission.ACCESS_FINE_LOCATION), api30Supported)

        // Supported Android 9 (API 28): no runtime P2P permission required
        val api28Supported = MiracastUiPolicy.computeMissingPermissions(
            sdkInt = 28,
            isMiracastSupported = true,
            hasWifiDirectFeature = true,
            hasNearbyWifiPermission = false,
            hasFineLocationPermission = false,
            hasPostNotificationsPermission = true,
        )
        assertTrue(api28Supported.isEmpty())
    }

    @Test
    fun `formatDiagnosticsSummary omits Wi-Fi Direct and Miracast when unsupported`() {
        val unsupported = MiracastUiPolicy.formatDiagnosticsSummary(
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
        )
        assertTrue(unsupported.contains("支持协议  : AirPlay · DLNA"))
        assertFalse(unsupported.contains("Miracast"))
        assertFalse(unsupported.contains("Wi-Fi直连"))

        val supported = MiracastUiPolicy.formatDiagnosticsSummary(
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
        )
        assertTrue(supported.contains("支持协议  : AirPlay · DLNA · Miracast"))
        assertTrue(supported.contains("Wi-Fi直连 : 支持"))
    }
}
