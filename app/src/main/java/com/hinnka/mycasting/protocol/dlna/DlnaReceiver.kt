package com.hinnka.mycasting.protocol.dlna

import android.content.Context
import android.util.Log
import com.hinnka.mycasting.core.bus.CastSessionManager
import com.hinnka.mycasting.core.bus.ProtocolReceiver
import com.hinnka.mycasting.core.media.MediaPipelineHost
import com.hinnka.mycasting.core.model.AppSettings
import com.hinnka.mycasting.core.model.CastProtocol
import com.hinnka.mycasting.core.model.PlaybackCommand
import com.hinnka.mycasting.core.model.ProtocolState
import com.hinnka.mycasting.core.model.ProtocolStatus
import com.hinnka.mycasting.core.network.NetworkHelper
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.roundToInt

/**
 * Production UPnP AV MediaRenderer:1 / DLNA DMR [ProtocolReceiver].
 *
 * Coordinates:
 * - [SsdpServer] (`239.255.255.250:1900` multicast discovery + M-SEARCH + NOTIFY alive/byebye)
 * - [DlnaHttpServer] (port `49152` preferred, `/description.xml`, SCPDs, SOAP, GENA)
 * - [DlnaControlHandler] (AVTransport:1, RenderingControl:1, ConnectionManager:1)
 * - [GenaEventManager] (`SUBSCRIBE`/`UNSUBSCRIBE` + async `NOTIFY` LastChange delivery)
 */
class DlnaReceiver(
    private val context: Context,
    private val sessionManager: CastSessionManager,
    private val networkHelper: NetworkHelper,
    @Suppress("unused")
    private val mediaPipeline: MediaPipelineHost,
    private val volumeController: DlnaVolumeController = AndroidDlnaVolumeController(context),
    private val preferredPort: Int = DlnaConstants.DEFAULT_HTTP_PORT,
) : ProtocolReceiver {

    override val protocol: CastProtocol = CastProtocol.DLNA

    private val running = AtomicBoolean(false)
    override val isRunning: Boolean
        get() = running.get()

    private val lifecycleMutex = Mutex()

    @Volatile
    private var currentSettings: AppSettings = AppSettings()

    @Volatile
    private var currentIpAddress: String? = null

    @Volatile
    private var receiverScope: CoroutineScope? = null

    @Volatile
    private var stateObserverJob: Job? = null

    @Volatile
    private var genaEventManager: GenaEventManager? = null

    @Volatile
    private var controlHandler: DlnaControlHandler? = null

    @Volatile
    private var httpServer: DlnaHttpServer? = null

    @Volatile
    private var ssdpServer: SsdpServer? = null

    @Volatile
    private var lastReportedState: ProtocolState? = null

    override suspend fun start(settings: AppSettings) {
        lifecycleMutex.withLock {
            if (running.get()) return
            currentSettings = settings
            currentIpAddress = networkHelper.getLocalIpv4Address()?.hostAddress

            val udn = networkHelper.getDeviceUuid()
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
            receiverScope = scope

            lateinit var handlerRef: DlnaControlHandler
            val gena = GenaEventManager(
                initialEventProvider = { servicePath ->
                    handlerRef.buildInitialEventPropertySet(servicePath)
                },
                scope = scope,
            )
            handlerRef = DlnaControlHandler(
                sessionManager = sessionManager,
                volumeController = volumeController,
                genaEventManager = gena,
                scope = scope,
            )

            val http = DlnaHttpServer(
                udn = udn,
                friendlyNameProvider = { currentSettings.deviceName },
                soapHandler = handlerRef,
                genaEventManager = gena,
                preferredPort = preferredPort,
            )

            val boundPort = try {
                http.start()
            } catch (e: Exception) {
                Log.e(TAG, "Failed to start DLNA HTTP server", e)
                gena.shutdown()
                scope.cancel()
                receiverScope = null
                sessionManager.updateProtocolStatus(
                    ProtocolStatus(
                        protocol = CastProtocol.DLNA,
                        state = ProtocolState.ERROR,
                        errorMessage = e.localizedMessage ?: "HTTP bind failed",
                    ),
                )
                return
            }

            val ssdp = SsdpServer(
                udn = udn,
                locationProvider = { buildLocationUrl(boundPort) },
                networkInterfaceProvider = { networkHelper.getActiveNetworkInterface() },
            )

            networkHelper.acquireMulticastLock()
            val ssdpStarted = runCatching {
                ssdp.start()
                true
            }.onFailure { err ->
                Log.w(TAG, "SSDP multicast failed to start; HTTP fallback on port $boundPort remains active", err)
            }.getOrDefault(false)

            genaEventManager = gena
            controlHandler = handlerRef
            httpServer = http
            ssdpServer = ssdp
            running.set(true)

            startStateObserver(scope, handlerRef, boundPort, ssdpStarted)
            publishStatus(
                state = ProtocolState.READY,
                port = boundPort,
                detail = buildStatusDetail(boundPort, ssdpStarted, connectedClient = null),
            )
            Log.i(TAG, "DLNA receiver started (port=$boundPort, ssdp=$ssdpStarted, udn=$udn)")
        }
    }

    override suspend fun stop() {
        lifecycleMutex.withLock {
            if (!running.compareAndSet(true, false)) return

            stateObserverJob?.cancel()
            stateObserverJob = null

            val activeSid = controlHandler?.getCurrentSessionId()
            if (activeSid != null) {
                sessionManager.endSession(activeSid)
            }

            runCatching { ssdpServer?.stop() }
            ssdpServer = null

            runCatching { httpServer?.stop() }
            httpServer = null

            runCatching { genaEventManager?.shutdown() }
            genaEventManager = null
            controlHandler = null

            receiverScope?.cancel()
            receiverScope = null

            publishStatus(
                state = ProtocolState.DISABLED,
                port = null,
                detail = "Stopped",
            )
            Log.i(TAG, "DLNA receiver stopped")
        }
    }

    override suspend fun onSettingsChanged(settings: AppSettings) {
        lifecycleMutex.withLock {
            val previousName = currentSettings.deviceName
            currentSettings = settings
            if (running.get() && previousName != settings.deviceName) {
                Log.i(TAG, "DLNA device name changed to '${settings.deviceName}', refreshing SSDP")
                ssdpServer?.refresh(rebindInterface = false)
            }
        }
    }

    override suspend fun onNetworkChanged(ipAddress: String?) {
        lifecycleMutex.withLock {
            currentIpAddress = ipAddress ?: networkHelper.getLocalIpv4Address()?.hostAddress
            if (!running.get()) return

            Log.i(TAG, "DLNA network changed (ip=$currentIpAddress), refreshing SSDP")
            val ssdp = ssdpServer
            if (ssdp != null) {
                if (ssdp.isRunning) {
                    ssdp.refresh(rebindInterface = true)
                } else if (currentIpAddress != null) {
                    runCatching { ssdp.start() }
                        .onFailure { Log.w(TAG, "Retry starting SSDP after network change failed", it) }
                }
            }

            val port = httpServer?.boundPort?.takeIf { it > 0 }
            val connected = controlHandler?.hasActiveSession() == true
            publishStatus(
                state = if (connected) ProtocolState.CONNECTED else ProtocolState.READY,
                port = port,
                detail = buildStatusDetail(port, ssdp?.isRunning == true, connectedClient = null),
            )
        }
    }

    override suspend fun handleCommand(command: PlaybackCommand): Boolean {
        val handler = controlHandler ?: return false
        if (!handler.hasActiveSession()) return false

        return when (command) {
            is PlaybackCommand.SetVolume -> {
                // External fallback volume command (player gain already handled locally by MediaPipelineHost);
                // only notify GENA subscribers without re-scaling STREAM_MUSIC to avoid double attenuation.
                val percent = (command.volume.coerceIn(0f, 1f) * 100f).roundToInt()
                handler.notifyExternalRenderingControlChange(percent, volumeController.isMuted())
                true
            }

            is PlaybackCommand.SetMute -> {
                handler.notifyExternalRenderingControlChange(volumeController.getVolume(), command.muted)
                true
            }

            PlaybackCommand.Play,
            PlaybackCommand.Pause,
            PlaybackCommand.Stop,
            is PlaybackCommand.SeekTo,
            is PlaybackCommand.SetPlaybackSpeed,
            -> true

            PlaybackCommand.RequestKeyFrame -> false
        }
    }

    override suspend fun disconnectActiveClient() {
        controlHandler?.onDisconnectedExternally()
        if (running.get()) {
            val port = httpServer?.boundPort?.takeIf { it > 0 }
            publishStatus(
                state = ProtocolState.READY,
                port = port,
                detail = buildStatusDetail(port, ssdpServer?.isRunning == true, connectedClient = null),
            )
        }
    }

    private fun startStateObserver(
        scope: CoroutineScope,
        handler: DlnaControlHandler,
        boundPort: Int,
        ssdpStarted: Boolean,
    ) {
        stateObserverJob?.cancel()
        stateObserverJob = scope.launch {
            sessionManager.state.collectLatest { receiverState ->
                val active = receiverState.activeSession
                handler.onSessionStateUpdated(active)

                if (!running.get()) return@collectLatest
                val isOurSession = active != null && active.sessionId == handler.getCurrentSessionId()
                val desiredState = if (isOurSession) ProtocolState.CONNECTED else ProtocolState.READY
                if (desiredState != lastReportedState) {
                    publishStatus(
                        state = desiredState,
                        port = boundPort,
                        detail = buildStatusDetail(
                            port = boundPort,
                            ssdpRunning = ssdpServer?.isRunning ?: ssdpStarted,
                            connectedClient = if (isOurSession) active?.clientName else null,
                        ),
                    )
                }
            }
        }
    }

    private fun buildLocationUrl(port: Int): String? {
        val ip = currentIpAddress ?: networkHelper.getLocalIpv4Address()?.hostAddress ?: return null
        return "http://$ip:$port${DlnaConstants.PATH_DESCRIPTION}"
    }

    private fun buildStatusDetail(port: Int?, ssdpRunning: Boolean, connectedClient: String?): String {
        if (!connectedClient.isNullOrBlank()) return "Casting from $connectedClient"
        if (currentIpAddress == null && networkHelper.getLocalIpv4Address() == null) {
            return "Waiting for network"
        }
        val portLabel = port?.let { "Port $it" } ?: "Ready"
        return if (ssdpRunning) portLabel else "$portLabel (HTTP only)"
    }

    private fun publishStatus(state: ProtocolState, port: Int?, detail: String) {
        lastReportedState = state
        sessionManager.updateProtocolStatus(
            ProtocolStatus(
                protocol = CastProtocol.DLNA,
                state = state,
                detail = detail,
                port = port,
            ),
        )
    }

    companion object {
        private const val TAG = "DlnaReceiver"
    }
}
