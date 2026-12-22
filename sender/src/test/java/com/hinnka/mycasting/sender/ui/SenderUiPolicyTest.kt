package com.hinnka.mycasting.sender.ui

import com.hinnka.mycasting.sender.stream.ConnectionStatus
import com.hinnka.mycasting.sender.stream.MirrorState
import com.hinnka.mycasting.sender.stream.SenderStats
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SenderUiPolicyTest {

    @Test
    fun idleStateShowsDiscoveryAndQualityAndEnablesScanning() {
        val visibility = SenderUiPolicy.evaluate(MirrorState.Idle)
        assertEquals(ConnectionStatus.DISCONNECTED, visibility.connectionStatus)
        assertFalse(visibility.showActiveMirrorCard)
        assertTrue(visibility.showQualityCard)
        assertTrue(visibility.showReceiversCard)
        assertFalse(visibility.showErrorBanner)
        assertTrue(visibility.shouldScanReceivers)
        assertTrue(visibility.allowStartNewSession)
    }

    @Test
    fun connectingStateHidesDevicePickerAndQualityAndPausesScanning() {
        val state = MirrorState.Connecting(
            targetName = "Living Room TV",
            targetIp = "192.168.1.50",
            targetPort = 7237
        )
        assertTrue(state.isSessionActive)
        val visibility = SenderUiPolicy.evaluate(state)
        assertEquals(ConnectionStatus.CONNECTING, visibility.connectionStatus)
        assertTrue(visibility.showActiveMirrorCard)
        assertFalse(visibility.showQualityCard)
        assertFalse(visibility.showReceiversCard)
        assertFalse(visibility.showErrorBanner)
        assertFalse(visibility.shouldScanReceivers)
        assertFalse(visibility.allowStartNewSession)
    }

    @Test
    fun streamingStateHidesDevicePickerAndQualityAndPausesScanning() {
        val state = MirrorState.Streaming(
            targetName = "Living Room TV",
            targetIp = "192.168.1.50",
            targetPort = 7237,
            stats = SenderStats(fps = 60, bitrateMbps = 8.0f, rttMs = 4L, width = 1080, height = 2336)
        )
        assertTrue(state.isSessionActive)
        val visibility = SenderUiPolicy.evaluate(state)
        assertEquals(ConnectionStatus.CASTING, visibility.connectionStatus)
        assertTrue(visibility.showActiveMirrorCard)
        assertFalse(visibility.showQualityCard)
        assertFalse(visibility.showReceiversCard)
        assertFalse(visibility.showErrorBanner)
        assertFalse(visibility.shouldScanReceivers)
        assertFalse(visibility.allowStartNewSession)
    }

    @Test
    fun errorStateRestoresDiscoveryAndShowsErrorBanner() {
        val state = MirrorState.Error("Unable to connect")
        assertFalse(state.isSessionActive)
        val visibility = SenderUiPolicy.evaluate(state)
        assertEquals(ConnectionStatus.DISCONNECTED, visibility.connectionStatus)
        assertFalse(visibility.showActiveMirrorCard)
        assertTrue(visibility.showQualityCard)
        assertTrue(visibility.showReceiversCard)
        assertTrue(visibility.showErrorBanner)
        assertTrue(visibility.shouldScanReceivers)
        assertTrue(visibility.allowStartNewSession)
    }

    @Test
    fun localNetworkPermissionRequiredOnlyOnApi37AndAboveWhenDenied() {
        assertTrue(SenderUiPolicy.requiresLocalNetworkPermission(sdkInt = 37, isGranted = false))
        assertFalse(SenderUiPolicy.requiresLocalNetworkPermission(sdkInt = 37, isGranted = true))
        assertFalse(SenderUiPolicy.requiresLocalNetworkPermission(sdkInt = 36, isGranted = false))
    }
}
