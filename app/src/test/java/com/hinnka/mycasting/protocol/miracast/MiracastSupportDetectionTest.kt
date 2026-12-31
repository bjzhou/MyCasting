package com.hinnka.mycasting.protocol.miracast

import android.net.wifi.p2p.WifiP2pManager
import com.hinnka.mycasting.core.bus.CastSessionManager
import com.hinnka.mycasting.core.model.AppSettings
import com.hinnka.mycasting.core.model.CastProtocol
import com.hinnka.mycasting.core.model.ProtocolState
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.lang.reflect.InvocationTargetException

class MiracastSupportDetectionTest {

    @After
    fun tearDown() {
        WifiP2pSinkController.resetRuntimeUnsupportedForTests()
    }

    @Test
    fun `evaluateMiracastSinkSupport returns false without Wi-Fi Direct feature or manager`() {
        assertFalse(
            WifiP2pSinkController.evaluateMiracastSinkSupport(
                sdkInt = 28,
                hasWifiDirectFeature = false,
                hasWifiP2pManager = true,
                hasConfigureWifiDisplayPermission = true,
            ),
        )
        assertFalse(
            WifiP2pSinkController.evaluateMiracastSinkSupport(
                sdkInt = 28,
                hasWifiDirectFeature = true,
                hasWifiP2pManager = false,
                hasConfigureWifiDisplayPermission = true,
            ),
        )
    }

    @Test
    fun `evaluateMiracastSinkSupport gates API 29+ and API 34+ on CONFIGURE_WIFI_DISPLAY`() {
        // Non-system Android 14+ TV (API 34) without CONFIGURE_WIFI_DISPLAY -> unsupported
        assertFalse(
            WifiP2pSinkController.evaluateMiracastSinkSupport(
                sdkInt = 34,
                hasWifiDirectFeature = true,
                hasWifiP2pManager = true,
                hasConfigureWifiDisplayPermission = false,
            ),
        )
        // Non-system Android 10 (API 29) and Android 13 (API 33) -> unsupported
        assertFalse(
            WifiP2pSinkController.evaluateMiracastSinkSupport(
                sdkInt = 29,
                hasWifiDirectFeature = true,
                hasWifiP2pManager = true,
                hasConfigureWifiDisplayPermission = false,
            ),
        )
        assertFalse(
            WifiP2pSinkController.evaluateMiracastSinkSupport(
                sdkInt = 33,
                hasWifiDirectFeature = true,
                hasWifiP2pManager = true,
                hasConfigureWifiDisplayPermission = false,
            ),
        )
        // System-privileged Android 14+ TV with CONFIGURE_WIFI_DISPLAY -> supported
        assertTrue(
            WifiP2pSinkController.evaluateMiracastSinkSupport(
                sdkInt = 34,
                hasWifiDirectFeature = true,
                hasWifiP2pManager = true,
                hasConfigureWifiDisplayPermission = true,
            ),
        )
        // Installed as a system/privileged app on Android 10-14+ -> allowed to attempt WFD Sink
        assertTrue(
            WifiP2pSinkController.evaluateMiracastSinkSupport(
                sdkInt = 34,
                hasWifiDirectFeature = true,
                hasWifiP2pManager = true,
                hasConfigureWifiDisplayPermission = false,
                isSystemOrPrivilegedApp = true,
            ),
        )
        assertTrue(
            WifiP2pSinkController.evaluateMiracastSinkSupport(
                sdkInt = 30,
                hasWifiDirectFeature = true,
                hasWifiP2pManager = true,
                hasConfigureWifiDisplayPermission = false,
                isSystemOrPrivilegedApp = true,
            ),
        )
    }

    @Test
    fun `evaluateMiracastSinkSupport allows legacy Android 7 to 9 TVs unless runtime blocked`() {
        assertTrue(
            WifiP2pSinkController.evaluateMiracastSinkSupport(
                sdkInt = 24,
                hasWifiDirectFeature = true,
                hasWifiP2pManager = true,
                hasConfigureWifiDisplayPermission = false,
            ),
        )
        assertTrue(
            WifiP2pSinkController.evaluateMiracastSinkSupport(
                sdkInt = 28,
                hasWifiDirectFeature = true,
                hasWifiP2pManager = true,
                hasConfigureWifiDisplayPermission = false,
            ),
        )
        assertFalse(
            WifiP2pSinkController.evaluateMiracastSinkSupport(
                sdkInt = 28,
                hasWifiDirectFeature = true,
                hasWifiP2pManager = true,
                hasConfigureWifiDisplayPermission = false,
                runtimeUnsupported = true,
            ),
        )
    }

    @Test
    fun `classifyWfdConfigThrowable marks CONFIGURE_WIFI_DISPLAY and hidden API reflection as UNSUPPORTED`() {
        val api34Sec = WifiP2pSinkController.classifyWfdConfigThrowable(
            SecurityException("Neither user 10123 nor current process has android.permission.CONFIGURE_WIFI_DISPLAY."),
            sdkInt = 34,
        )
        assertTrue(api34Sec is WifiP2pSinkController.WfdConfigResult.Unsupported)
        assertFalse((api34Sec as WifiP2pSinkController.WfdConfigResult.Unsupported).reason.contains("Nearby Wi-Fi Devices"))

        // Missing runtime NEARBY_WIFI_DEVICES on privileged API 34+ must remain recoverable Error, not UNSUPPORTED
        val api34NearbyOnly = WifiP2pSinkController.classifyWfdConfigThrowable(
            SecurityException("Need NEARBY_WIFI_DEVICES permission for discoverPeers"),
            sdkInt = 34,
        )
        assertTrue(api34NearbyOnly is WifiP2pSinkController.WfdConfigResult.Error)

        val api34BlankSec = WifiP2pSinkController.classifyWfdConfigThrowable(
            SecurityException(),
            sdkInt = 34,
        )
        assertTrue(api34BlankSec is WifiP2pSinkController.WfdConfigResult.Unsupported)

        val legacyWrappedSec = WifiP2pSinkController.classifyWfdConfigThrowable(
            InvocationTargetException(SecurityException("Wifi Display Permission denied")),
            sdkInt = 31,
        )
        assertTrue(legacyWrappedSec is WifiP2pSinkController.WfdConfigResult.Unsupported)

        val hiddenApiBlocked = WifiP2pSinkController.classifyWfdConfigThrowable(
            NoSuchMethodException("setWFDInfo"),
            sdkInt = 28,
        )
        assertTrue(hiddenApiBlocked is WifiP2pSinkController.WfdConfigResult.Unsupported)

        val classMissing = WifiP2pSinkController.classifyWfdConfigThrowable(
            ClassNotFoundException("android.net.wifi.p2p.WifiP2pWfdInfo"),
            sdkInt = 30,
        )
        assertTrue(classMissing is WifiP2pSinkController.WfdConfigResult.Unsupported)
    }

    @Test
    fun `classifyWfdActionResult distinguishes success, P2P_UNSUPPORTED, and transient BUSY`() {
        assertEquals(
            WifiP2pSinkController.WfdConfigResult.Success,
            WifiP2pSinkController.classifyWfdActionResult(WifiP2pSinkController.P2P_ACTION_SUCCESS, "test"),
        )
        assertTrue(
            WifiP2pSinkController.classifyWfdActionResult(WifiP2pManager.P2P_UNSUPPORTED, "test")
                is WifiP2pSinkController.WfdConfigResult.Unsupported,
        )
        assertTrue(
            WifiP2pSinkController.classifyWfdActionResult(WifiP2pManager.BUSY, "test")
                is WifiP2pSinkController.WfdConfigResult.Error,
        )
    }

    @Test
    fun `MiracastReceiver start publishes UNSUPPORTED cleanly without spinning up P2P controller`() = runTest {
        val sessionManager = CastSessionManager()
        var factoryInvoked = false
        val expectedReason = "Miracast sink requires system permission CONFIGURE_WIFI_DISPLAY on Android 10+ (API 34)"

        val receiver = MiracastReceiver(
            context = null,
            sessionManager = sessionManager,
            networkHelper = null,
            mediaPipeline = null,
            supportChecker = { false },
            unsupportedReasonProvider = { expectedReason },
            p2pControllerFactory = { _, _ ->
                factoryInvoked = true
                throw AssertionError("WifiP2pSinkController must not be instantiated on unsupported devices")
            },
        )

        receiver.start(AppSettings(deviceName = "Living Room TV"))

        assertFalse(receiver.isRunning)
        assertFalse(factoryInvoked)
        val status = sessionManager.state.value.protocolStatuses[CastProtocol.MIRACAST]
        assertNotNull(status)
        assertEquals(ProtocolState.UNSUPPORTED, status!!.state)
        assertEquals(expectedReason, status.detail)
        assertNull(status.errorMessage)
    }
}
