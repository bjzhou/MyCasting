package com.hinnka.mycasting.core.bus

import com.hinnka.mycasting.core.model.AppSettings
import com.hinnka.mycasting.core.model.CastProtocol
import com.hinnka.mycasting.core.model.PlaybackCommand

/**
 * Contract implemented by each casting protocol stack (DLNA, AirPlay, Miracast).
 * Implementations are owned and managed by [com.hinnka.mycasting.service.CastReceiverService].
 */
interface ProtocolReceiver {
    val protocol: CastProtocol
    val isRunning: Boolean

    /**
     * Start discovery/listeners for this protocol using the provided [settings].
     * Must be idempotent if already running.
     */
    suspend fun start(settings: AppSettings)

    /**
     * Stop all sockets, advertisements, and active client connections for this protocol.
     * Must be idempotent if already stopped.
     */
    suspend fun stop()

    /**
     * Called when user settings change (e.g., deviceName, maxResolution, maxFps).
     * Default implementation restarts the receiver if it is currently running.
     */
    suspend fun onSettingsChanged(settings: AppSettings) {
        if (isRunning) {
            stop()
            start(settings)
        }
    }

    /**
     * Called when network connectivity or local IP address changes.
     * Default implementation restarts the receiver if it is currently running.
     */
    suspend fun onNetworkChanged(ipAddress: String?) {
        // Subclasses may override to re-bind multicast/mDNS sockets or refresh SSDP advertisements.
    }

    /**
     * Handle a playback or control command routed to this protocol's active session.
     * @return true if the receiver handled the command.
     */
    suspend fun handleCommand(command: PlaybackCommand): Boolean = false

    /**
     * Forcefully disconnect any active client session (e.g. when preempted by another protocol
     * or stopped by the TV remote).
     */
    suspend fun disconnectActiveClient() = Unit
}
