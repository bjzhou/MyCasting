package com.hinnka.mycasting.protocol.dlna

import android.util.Log
import com.hinnka.mycasting.core.bus.CastSessionManager
import com.hinnka.mycasting.core.model.CastProtocol
import com.hinnka.mycasting.core.model.CastSession
import com.hinnka.mycasting.core.model.MediaSource
import com.hinnka.mycasting.core.model.PlaybackCommand
import com.hinnka.mycasting.core.model.PlaybackState
import com.hinnka.mycasting.core.model.PlaybackStatus
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.util.Locale
import java.util.UUID

/**
 * HTTP-level response returned by [DlnaSoapHandler] for a SOAP control action.
 */
data class SoapResponse(
    val statusCode: Int,
    val statusMessage: String,
    val bodyXml: String,
) {
    companion object {
        fun ok(serviceType: String, actionName: String, params: List<Pair<String, String>> = emptyList()): SoapResponse =
            SoapResponse(
                statusCode = 200,
                statusMessage = "OK",
                bodyXml = DlnaXmlUtils.buildSoapResponse(serviceType, actionName, params),
            )

        fun fault(errorCode: Int, description: String): SoapResponse =
            SoapResponse(
                statusCode = 500,
                statusMessage = "Internal Server Error",
                bodyXml = DlnaXmlUtils.buildSoapFault(errorCode, description),
            )
    }
}

/**
 * Contract between [DlnaHttpServer] and the UPnP service action implementation.
 */
interface DlnaSoapHandler {
    fun handleSoapAction(
        controlPath: String,
        soapActionHeader: String?,
        requestBody: String,
        clientAddress: String,
        userAgent: String?,
    ): SoapResponse
}

/**
 * Implements UPnP AVTransport:1, RenderingControl:1, and ConnectionManager:1 SOAP actions
 * backed by [CastSessionManager], [DlnaVolumeController], and [GenaEventManager].
 */
class DlnaControlHandler(
    private val sessionManager: CastSessionManager,
    private val volumeController: DlnaVolumeController,
    private val genaEventManager: GenaEventManager,
    private val scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.IO),
) : DlnaSoapHandler {

    private val stateLock = Any()
    private val sessionMutationMutex = Mutex()

    @Volatile
    private var activeDlnaSessionId: String? = null

    @Volatile
    private var currentUri: String = ""

    @Volatile
    private var currentUriMetaData: String = ""

    @Volatile
    private var currentDidl: DidlMetadata = DidlMetadata()

    @Volatile
    private var nextUri: String = ""

    @Volatile
    private var nextUriMetaData: String = ""

    @Volatile
    private var lastClientName: String = "DLNA Client"

    @Volatile
    private var lastClientAddress: String = ""

    @Volatile
    private var logicalTransportState: String = DlnaConstants.STATE_NO_MEDIA_PRESENT

    @Volatile
    private var lastNotifiedTransportState: String = ""

    @Volatile
    private var lastNotifiedUri: String = ""

    @Volatile
    private var lastNotifiedVolume: Int = -1

    @Volatile
    private var lastNotifiedMuted: Boolean? = null

    @Volatile
    private var lastKnownPlaybackStatus: PlaybackStatus? = null

    @Volatile
    private var currentSpeed: Float = 1.0f

    override fun handleSoapAction(
        controlPath: String,
        soapActionHeader: String?,
        requestBody: String,
        clientAddress: String,
        userAgent: String?,
    ): SoapResponse {
        val request = DlnaXmlUtils.parseSoapRequest(soapActionHeader, requestBody)
            ?: return SoapResponse.fault(DlnaConstants.ERROR_INVALID_ACTION, "Unable to parse SOAP action")

        return when (controlPath) {
            DlnaConstants.PATH_CONTROL_AV_TRANSPORT ->
                handleAvTransport(request, clientAddress, userAgent)

            DlnaConstants.PATH_CONTROL_RENDERING_CONTROL ->
                handleRenderingControl(request)

            DlnaConstants.PATH_CONTROL_CONNECTION_MANAGER ->
                handleConnectionManager(request)

            else -> SoapResponse.fault(DlnaConstants.ERROR_INVALID_ACTION, "Unknown control endpoint")
        }
    }

    /**
     * Builds the current initial GENA `propertyset` XML for a newly subscribed client.
     */
    fun buildInitialEventPropertySet(servicePath: String): String? {
        return when (servicePath) {
            DlnaConstants.PATH_EVENT_AV_TRANSPORT -> buildCurrentAvTransportPropertySet()
            DlnaConstants.PATH_EVENT_RENDERING_CONTROL -> buildCurrentRenderingControlPropertySet()
            DlnaConstants.PATH_EVENT_CONNECTION_MANAGER -> buildConnectionManagerPropertySet()
            else -> null
        }
    }

    /**
     * Called when [CastSessionManager.state] changes so GENA subscribers stay synchronized
     * with real ExoPlayer state transitions (BUFFERING -> PLAYING -> PAUSED -> STOPPED) and auto-next.
     */
    fun onSessionStateUpdated(activeSession: CastSession?) {
        val mySid = activeDlnaSessionId ?: return

        if (activeSession == null || activeSession.sessionId != mySid) {
            // Our session ended or was preempted externally
            val shouldNotify = synchronized(stateLock) {
                if (activeDlnaSessionId == mySid) {
                    activeDlnaSessionId = null
                    logicalTransportState = if (currentUri.isNotBlank()) {
                        DlnaConstants.STATE_STOPPED
                    } else {
                        DlnaConstants.STATE_NO_MEDIA_PRESENT
                    }
                    true
                } else {
                    false
                }
            }
            if (shouldNotify) {
                publishAvTransportLastChangeIfChanged(force = false)
            }
            return
        }

        val playback = activeSession.playbackState
        val previousStatus = lastKnownPlaybackStatus
        lastKnownPlaybackStatus = playback.status

        // Auto-advance to NextAVTransportURI when track completes naturally
        if (playback.status == PlaybackStatus.STOPPED &&
            (previousStatus == PlaybackStatus.PLAYING || previousStatus == PlaybackStatus.BUFFERING)
        ) {
            val queuedNextUri: String
            val queuedNextMeta: String
            synchronized(stateLock) {
                queuedNextUri = nextUri
                queuedNextMeta = nextUriMetaData
                if (queuedNextUri.isNotBlank()) {
                    nextUri = ""
                    nextUriMetaData = ""
                }
            }
            if (queuedNextUri.isNotBlank()) {
                startOrSwitchMediaAsync(
                    uri = queuedNextUri,
                    metaData = queuedNextMeta,
                    clientAddress = lastClientAddress,
                    userAgent = null,
                )
                return
            }
        }

        val mappedState = mapPlaybackStatusToTransportState(playback.status, currentUri.isNotBlank())
        logicalTransportState = mappedState
        publishAvTransportLastChangeIfChanged(force = false)
    }

    /**
     * Called when DLNA is preempted by another protocol or stopped via TV remote.
     */
    fun onDisconnectedExternally() {
        synchronized(stateLock) {
            activeDlnaSessionId = null
            nextUri = ""
            nextUriMetaData = ""
            lastKnownPlaybackStatus = null
            logicalTransportState = if (currentUri.isNotBlank()) {
                DlnaConstants.STATE_STOPPED
            } else {
                DlnaConstants.STATE_NO_MEDIA_PRESENT
            }
        }
        publishAvTransportLastChangeIfChanged(force = true)
    }

    /**
     * Returns whether this handler currently owns the active session in [CastSessionManager].
     */
    fun hasActiveSession(): Boolean {
        val sid = activeDlnaSessionId ?: return false
        return sessionManager.state.value.activeSession?.sessionId == sid
    }

    fun getCurrentSessionId(): String? = activeDlnaSessionId

    private fun handleAvTransport(
        request: SoapRequest,
        clientAddress: String,
        userAgent: String?,
    ): SoapResponse {
        val serviceType = DlnaConstants.SERVICE_TYPE_AV_TRANSPORT
        return when (request.actionName) {
            "SetAVTransportURI" -> {
                // CurrentURI is already XML-unescaped once by DlnaXmlUtils.parseSoapRequest
                val uri = request.arguments["CurrentURI"]?.trim().orEmpty()
                val metaData = request.arguments["CurrentURIMetaData"]?.trim().orEmpty()

                if (uri.isEmpty()) {
                    stopPlaybackInternal(clearUri = true)
                    return SoapResponse.ok(serviceType, request.actionName)
                }

                startOrSwitchMediaAsync(
                    uri = uri,
                    metaData = metaData,
                    clientAddress = clientAddress,
                    userAgent = userAgent,
                )
                // Return SOAP 200 OK IMMEDIATELY so senders never time out or downgrade HTTPS
                SoapResponse.ok(serviceType, request.actionName)
            }

            "SetNextAVTransportURI" -> {
                val uri = request.arguments["NextURI"]?.trim().orEmpty()
                val metaData = request.arguments["NextURIMetaData"]?.trim().orEmpty()
                synchronized(stateLock) {
                    nextUri = uri
                    nextUriMetaData = metaData
                }
                publishAvTransportLastChangeIfChanged(force = true)
                SoapResponse.ok(serviceType, request.actionName)
            }

            "Play" -> {
                val speed = parseSpeed(request.arguments["Speed"])
                currentSpeed = speed

                val uriSnapshot = currentUri
                val metaSnapshot = currentUriMetaData
                if (activeDlnaSessionId == null && uriSnapshot.isNotBlank()) {
                    startOrSwitchMediaAsync(
                        uri = uriSnapshot,
                        metaData = metaSnapshot,
                        clientAddress = clientAddress,
                        userAgent = userAgent,
                    )
                }

                logicalTransportState = DlnaConstants.STATE_PLAYING
                enqueueSessionMutation {
                    val sid = activeDlnaSessionId
                    if (sid != null) {
                        sessionManager.dispatchCommand(PlaybackCommand.Play)
                        if (speed != 1.0f) {
                            sessionManager.dispatchCommand(PlaybackCommand.SetPlaybackSpeed(speed))
                        }
                        sessionManager.updatePlaybackState(sid) { state ->
                            val nextStatus = when (state.status) {
                                PlaybackStatus.IDLE, PlaybackStatus.PAUSED, PlaybackStatus.STOPPED -> PlaybackStatus.PLAYING
                                else -> state.status
                            }
                            state.copy(status = nextStatus, playbackSpeed = speed)
                        }
                    }
                }
                publishAvTransportLastChangeIfChanged(force = false)
                SoapResponse.ok(serviceType, request.actionName)
            }

            "Pause" -> {
                logicalTransportState = DlnaConstants.STATE_PAUSED_PLAYBACK
                enqueueSessionMutation {
                    val sid = activeDlnaSessionId
                    if (sid != null) {
                        sessionManager.dispatchCommand(PlaybackCommand.Pause)
                        sessionManager.updatePlaybackState(sid) { it.copy(status = PlaybackStatus.PAUSED) }
                    }
                }
                publishAvTransportLastChangeIfChanged(force = false)
                SoapResponse.ok(serviceType, request.actionName)
            }

            "Stop" -> {
                stopPlaybackInternal(clearUri = false)
                SoapResponse.ok(serviceType, request.actionName)
            }

            "Seek" -> {
                val unit = request.arguments["Unit"]?.trim().orEmpty()
                val target = request.arguments["Target"]?.trim().orEmpty()

                when {
                    unit.equals("REL_TIME", ignoreCase = true) || unit.equals("ABS_TIME", ignoreCase = true) -> {
                        val targetMs = DlnaXmlUtils.parseTimeToMs(target)
                            ?: return SoapResponse.fault(
                                DlnaConstants.ERROR_ILLEGAL_SEEK_TARGET,
                                "Illegal seek target: $target",
                            )
                        enqueueSessionMutation {
                            val sid = activeDlnaSessionId
                            if (sid != null) {
                                sessionManager.dispatchCommand(PlaybackCommand.SeekTo(targetMs))
                                sessionManager.updatePlaybackState(sid) { it.copy(positionMs = targetMs) }
                            }
                        }
                        SoapResponse.ok(serviceType, request.actionName)
                    }

                    unit.equals("TRACK_NR", ignoreCase = true) -> {
                        val trackNr = target.toIntOrNull()
                        if (trackNr == null || trackNr < 1) {
                            return SoapResponse.fault(DlnaConstants.ERROR_ILLEGAL_SEEK_TARGET, "Invalid track number")
                        }
                        SoapResponse.ok(serviceType, request.actionName)
                    }

                    else -> SoapResponse.fault(
                        DlnaConstants.ERROR_SEEK_MODE_NOT_SUPPORTED,
                        "Seek mode not supported: $unit",
                    )
                }
            }

            "Next" -> {
                val queuedNext: String
                val queuedMeta: String
                synchronized(stateLock) {
                    queuedNext = nextUri
                    queuedMeta = nextUriMetaData
                    nextUri = ""
                    nextUriMetaData = ""
                }
                if (queuedNext.isNotBlank()) {
                    startOrSwitchMediaAsync(queuedNext, queuedMeta, clientAddress, userAgent)
                }
                SoapResponse.ok(serviceType, request.actionName)
            }

            "Previous" -> {
                enqueueSessionMutation {
                    val sid = activeDlnaSessionId
                    if (sid != null) {
                        sessionManager.dispatchCommand(PlaybackCommand.SeekTo(0L))
                        sessionManager.updatePlaybackState(sid) { it.copy(positionMs = 0L) }
                    }
                }
                SoapResponse.ok(serviceType, request.actionName)
            }

            "GetTransportInfo" -> {
                val playback = currentActivePlaybackState()
                val transportState = resolveTransportState(playback)
                val transportStatus = if (playback?.status == PlaybackStatus.ERROR) {
                    DlnaConstants.STATUS_ERROR_OCCURRED
                } else {
                    DlnaConstants.STATUS_OK
                }
                val speedStr = formatSpeed(playback?.playbackSpeed ?: currentSpeed)
                SoapResponse.ok(
                    serviceType,
                    request.actionName,
                    listOf(
                        "CurrentTransportState" to transportState,
                        "CurrentTransportStatus" to transportStatus,
                        "CurrentSpeed" to speedStr,
                    ),
                )
            }

            "GetPositionInfo" -> {
                val playback = currentActivePlaybackState()
                val uriSnapshot = currentUri
                val metaSnapshot = currentUriMetaData
                val durationMs = playback?.durationMs?.takeIf { it > 0L } ?: currentDidl.durationMs
                val positionMs = playback?.positionMs ?: 0L
                val formattedPos = DlnaXmlUtils.formatDuration(positionMs)
                val formattedDur = DlnaXmlUtils.formatDuration(durationMs)
                val trackNum = if (uriSnapshot.isNotBlank()) "1" else "0"

                SoapResponse.ok(
                    serviceType,
                    request.actionName,
                    listOf(
                        "Track" to trackNum,
                        "TrackDuration" to formattedDur,
                        "TrackMetaData" to metaSnapshot,
                        "TrackURI" to uriSnapshot,
                        "RelTime" to formattedPos,
                        "AbsTime" to formattedPos,
                        "RelCount" to "2147483647",
                        "AbsCount" to "2147483647",
                    ),
                )
            }

            "GetMediaInfo" -> {
                val playback = currentActivePlaybackState()
                val uriSnapshot = currentUri
                val metaSnapshot = currentUriMetaData
                val nextUriSnapshot = nextUri
                val nextMetaSnapshot = nextUriMetaData
                val durationMs = playback?.durationMs?.takeIf { it > 0L } ?: currentDidl.durationMs
                val nrTracks = if (uriSnapshot.isNotBlank()) "1" else "0"
                val playMedium = if (uriSnapshot.isNotBlank()) "NETWORK" else "NONE"

                SoapResponse.ok(
                    serviceType,
                    request.actionName,
                    listOf(
                        "NrTracks" to nrTracks,
                        "MediaDuration" to DlnaXmlUtils.formatDuration(durationMs),
                        "CurrentURI" to uriSnapshot,
                        "CurrentURIMetaData" to metaSnapshot,
                        "NextURI" to nextUriSnapshot,
                        "NextURIMetaData" to nextMetaSnapshot,
                        "PlayMedium" to playMedium,
                        "RecordMedium" to "NOT_IMPLEMENTED",
                        "WriteStatus" to "NOT_IMPLEMENTED",
                    ),
                )
            }

            "GetDeviceCapabilities" -> {
                SoapResponse.ok(
                    serviceType,
                    request.actionName,
                    listOf(
                        "PlayMedia" to "NETWORK",
                        "RecMedia" to "NOT_IMPLEMENTED",
                        "RecQualityModes" to "NOT_IMPLEMENTED",
                    ),
                )
            }

            "GetTransportSettings" -> {
                SoapResponse.ok(
                    serviceType,
                    request.actionName,
                    listOf(
                        "PlayMode" to "NORMAL",
                        "RecQualityMode" to "NOT_IMPLEMENTED",
                    ),
                )
            }

            "GetCurrentTransportActions" -> {
                val actions = computeTransportActions(resolveTransportState(currentActivePlaybackState()))
                SoapResponse.ok(
                    serviceType,
                    request.actionName,
                    listOf("Actions" to actions),
                )
            }

            "SetPlayMode" -> {
                SoapResponse.ok(serviceType, request.actionName)
            }

            else -> SoapResponse.fault(
                DlnaConstants.ERROR_INVALID_ACTION,
                "Unsupported AVTransport action: ${request.actionName}",
            )
        }
    }

    private fun handleRenderingControl(request: SoapRequest): SoapResponse {
        val serviceType = DlnaConstants.SERVICE_TYPE_RENDERING_CONTROL
        return when (request.actionName) {
            "GetVolume" -> {
                val vol = volumeController.getVolume()
                SoapResponse.ok(
                    serviceType,
                    request.actionName,
                    listOf("CurrentVolume" to vol.toString()),
                )
            }

            "SetVolume" -> {
                val desiredRaw = request.arguments["DesiredVolume"]?.trim()
                val desired = desiredRaw?.toIntOrNull()
                    ?: return SoapResponse.fault(DlnaConstants.ERROR_INVALID_ARGS, "Invalid DesiredVolume: $desiredRaw")
                val applied = volumeController.setVolume(desired)
                val normalized = applied / 100f
                enqueueSessionMutation {
                    val sid = activeDlnaSessionId
                    if (sid != null) {
                        sessionManager.updatePlaybackState(sid) { it.copy(volume = normalized) }
                    }
                }
                publishRenderingControlLastChange(volume = applied, muted = volumeController.isMuted(), force = true)
                SoapResponse.ok(serviceType, request.actionName)
            }

            "GetMute" -> {
                val muted = if (volumeController.isMuted()) "1" else "0"
                SoapResponse.ok(
                    serviceType,
                    request.actionName,
                    listOf("CurrentMute" to muted),
                )
            }

            "SetMute" -> {
                val desiredRaw = request.arguments["DesiredMute"]?.trim()
                val desired = parseBooleanArg(desiredRaw)
                    ?: return SoapResponse.fault(DlnaConstants.ERROR_INVALID_ARGS, "Invalid DesiredMute: $desiredRaw")
                val applied = volumeController.setMuted(desired)
                enqueueSessionMutation {
                    val sid = activeDlnaSessionId
                    if (sid != null) {
                        sessionManager.updatePlaybackState(sid) { it.copy(muted = applied) }
                    }
                }
                publishRenderingControlLastChange(volume = volumeController.getVolume(), muted = applied, force = true)
                SoapResponse.ok(serviceType, request.actionName)
            }

            "GetVolumeDB" -> {
                val vol = volumeController.getVolume()
                SoapResponse.ok(
                    serviceType,
                    request.actionName,
                    listOf("CurrentVolume" to vol.toString()),
                )
            }

            "GetVolumeDBRange" -> {
                SoapResponse.ok(
                    serviceType,
                    request.actionName,
                    listOf(
                        "MinValue" to "0",
                        "MaxValue" to "100",
                    ),
                )
            }

            "ListPresets" -> {
                SoapResponse.ok(
                    serviceType,
                    request.actionName,
                    listOf("CurrentPresetNameList" to "FactoryDefaults"),
                )
            }

            "SelectPreset" -> {
                SoapResponse.ok(serviceType, request.actionName)
            }

            else -> SoapResponse.fault(
                DlnaConstants.ERROR_INVALID_ACTION,
                "Unsupported RenderingControl action: ${request.actionName}",
            )
        }
    }

    private fun handleConnectionManager(request: SoapRequest): SoapResponse {
        val serviceType = DlnaConstants.SERVICE_TYPE_CONNECTION_MANAGER
        return when (request.actionName) {
            "GetProtocolInfo" -> {
                SoapResponse.ok(
                    serviceType,
                    request.actionName,
                    listOf(
                        "Source" to "",
                        "Sink" to DlnaConstants.SINK_PROTOCOL_INFO,
                    ),
                )
            }

            "GetCurrentConnectionIDs" -> {
                SoapResponse.ok(
                    serviceType,
                    request.actionName,
                    listOf("ConnectionIDs" to "0"),
                )
            }

            "GetCurrentConnectionInfo" -> {
                SoapResponse.ok(
                    serviceType,
                    request.actionName,
                    listOf(
                        "RcsID" to "0",
                        "AVTransportID" to "0",
                        "ProtocolInfo" to "",
                        "PeerConnectionManager" to "",
                        "PeerConnectionID" to "-1",
                        "Direction" to "Input",
                        "Status" to "OK",
                    ),
                )
            }

            else -> SoapResponse.fault(
                DlnaConstants.ERROR_INVALID_ACTION,
                "Unsupported ConnectionManager action: ${request.actionName}",
            )
        }
    }

    private fun startOrSwitchMediaAsync(
        uri: String,
        metaData: String,
        clientAddress: String,
        userAgent: String?,
    ) {
        val didl = DlnaXmlUtils.parseDidlLiteMetadata(metaData)
        val newSessionId = "dlna-${UUID.randomUUID()}"
        val resolvedClientName = resolveClientName(clientAddress, userAgent)

        synchronized(stateLock) {
            currentUri = uri
            currentUriMetaData = metaData
            currentDidl = didl
            nextUri = ""
            nextUriMetaData = ""
            activeDlnaSessionId = newSessionId
            lastClientName = resolvedClientName
            lastClientAddress = clientAddress
            lastKnownPlaybackStatus = null
            logicalTransportState = DlnaConstants.STATE_TRANSITIONING
        }

        val mediaSource: MediaSource = if (didl.isImage) {
            MediaSource.PhotoMedia(
                imageUrl = uri,
                mimeType = didl.mimeType ?: "image/jpeg",
                title = didl.title,
            )
        } else {
            MediaSource.UrlMedia(
                url = uri,
                title = didl.title,
                artist = didl.artist,
                mimeType = didl.mimeType,
                metadataXml = metaData.takeIf { it.isNotBlank() },
            )
        }

        val initialPlayback = PlaybackState(
            status = PlaybackStatus.IDLE,
            positionMs = 0L,
            durationMs = didl.durationMs,
            volume = volumeController.getVolume() / 100f,
            muted = volumeController.isMuted(),
            playbackSpeed = 1.0f,
        )

        val session = CastSession(
            sessionId = newSessionId,
            protocol = CastProtocol.DLNA,
            clientName = resolvedClientName,
            clientAddress = clientAddress,
            mediaSource = mediaSource,
            playbackState = initialPlayback,
        )

        enqueueSessionMutation {
            // Only start if this session hasn't already been superseded by a newer SetAVTransportURI or Stop
            if (activeDlnaSessionId == newSessionId) {
                sessionManager.startSession(session)
            }
        }

        publishAvTransportLastChangeIfChanged(force = true)
    }

    private fun stopPlaybackInternal(clearUri: Boolean) {
        val sidToEnd: String?
        synchronized(stateLock) {
            sidToEnd = activeDlnaSessionId
            activeDlnaSessionId = null
            nextUri = ""
            nextUriMetaData = ""
            lastKnownPlaybackStatus = null
            if (clearUri) {
                currentUri = ""
                currentUriMetaData = ""
                currentDidl = DidlMetadata()
                logicalTransportState = DlnaConstants.STATE_NO_MEDIA_PRESENT
            } else {
                logicalTransportState = if (currentUri.isNotBlank()) {
                    DlnaConstants.STATE_STOPPED
                } else {
                    DlnaConstants.STATE_NO_MEDIA_PRESENT
                }
            }
        }

        if (sidToEnd != null) {
            enqueueSessionMutation {
                sessionManager.endSession(sidToEnd)
            }
        }
        publishAvTransportLastChangeIfChanged(force = true)
    }

    private fun enqueueSessionMutation(block: suspend () -> Unit) {
        scope.launch {
            sessionMutationMutex.withLock {
                runCatching { block() }
                    .onFailure { Log.w(TAG, "DLNA session mutation failed", it) }
            }
        }
    }

    private fun currentActivePlaybackState(): PlaybackState? {
        val sid = activeDlnaSessionId ?: return null
        val active = sessionManager.state.value.activeSession ?: return null
        return if (active.sessionId == sid) active.playbackState else null
    }

    private fun resolveTransportState(playback: PlaybackState?): String {
        if (currentUri.isBlank()) return DlnaConstants.STATE_NO_MEDIA_PRESENT
        if (activeDlnaSessionId == null) return DlnaConstants.STATE_STOPPED
        if (playback == null) return logicalTransportState
        return when (playback.status) {
            PlaybackStatus.IDLE -> logicalTransportState.ifEmpty { DlnaConstants.STATE_TRANSITIONING }
            PlaybackStatus.BUFFERING -> DlnaConstants.STATE_TRANSITIONING
            PlaybackStatus.PLAYING -> DlnaConstants.STATE_PLAYING
            PlaybackStatus.PAUSED -> DlnaConstants.STATE_PAUSED_PLAYBACK
            PlaybackStatus.STOPPED -> DlnaConstants.STATE_STOPPED
            PlaybackStatus.ERROR -> DlnaConstants.STATE_STOPPED
        }
    }

    private fun publishAvTransportLastChangeIfChanged(force: Boolean) {
        val shouldPublish = synchronized(stateLock) {
            val transportState = resolveTransportState(currentActivePlaybackState())
            val uriSnapshot = currentUri
            if (!force && transportState == lastNotifiedTransportState && uriSnapshot == lastNotifiedUri) {
                false
            } else {
                lastNotifiedTransportState = transportState
                lastNotifiedUri = uriSnapshot
                true
            }
        }
        if (!shouldPublish) return
        val propertySet = buildCurrentAvTransportPropertySet()
        genaEventManager.notifyService(DlnaConstants.PATH_EVENT_AV_TRANSPORT, propertySet)
    }

    private fun publishRenderingControlLastChange(
        volume: Int = volumeController.getVolume(),
        muted: Boolean = volumeController.isMuted(),
        force: Boolean = true,
    ) {
        val clamped = volume.coerceIn(0, 100)
        val shouldPublish = synchronized(stateLock) {
            if (!force && clamped == lastNotifiedVolume && muted == lastNotifiedMuted) {
                false
            } else {
                lastNotifiedVolume = clamped
                lastNotifiedMuted = muted
                true
            }
        }
        if (!shouldPublish) return
        val lastChange = DlnaXmlUtils.buildRenderingControlLastChangeXml(volume = clamped, mute = muted)
        genaEventManager.notifyService(
            DlnaConstants.PATH_EVENT_RENDERING_CONTROL,
            DlnaXmlUtils.buildGenaPropertySetXml(lastChange),
        )
    }

    /**
     * Notifies RenderingControl GENA subscribers of an externally applied volume/mute change
     * without re-applying [DlnaVolumeController] (preventing double attenuation).
     */
    fun notifyExternalRenderingControlChange(volume: Int, muted: Boolean) {
        publishRenderingControlLastChange(volume = volume, muted = muted, force = false)
    }

    private fun buildCurrentAvTransportPropertySet(): String {
        val playback = currentActivePlaybackState()
        val transportState = resolveTransportState(playback)
        val transportStatus = if (playback?.status == PlaybackStatus.ERROR) {
            DlnaConstants.STATUS_ERROR_OCCURRED
        } else {
            DlnaConstants.STATUS_OK
        }
        val uriSnapshot = currentUri
        val metaSnapshot = currentUriMetaData
        val durationMs = playback?.durationMs?.takeIf { it > 0L } ?: currentDidl.durationMs
        val lastChange = DlnaXmlUtils.buildAvTransportLastChangeXml(
            transportState = transportState,
            transportStatus = transportStatus,
            avTransportUri = uriSnapshot,
            avTransportUriMetaData = metaSnapshot,
            currentTrackUri = uriSnapshot,
            currentTrackDuration = DlnaXmlUtils.formatDuration(durationMs),
            numberOfTracks = if (uriSnapshot.isNotBlank()) 1 else 0,
            currentTransportActions = computeTransportActions(transportState),
            nextAvTransportUri = nextUri,
        )
        return DlnaXmlUtils.buildGenaPropertySetXml(lastChange)
    }

    private fun buildCurrentRenderingControlPropertySet(): String {
        val lastChange = DlnaXmlUtils.buildRenderingControlLastChangeXml(
            volume = volumeController.getVolume(),
            mute = volumeController.isMuted(),
        )
        return DlnaXmlUtils.buildGenaPropertySetXml(lastChange)
    }

    private fun buildConnectionManagerPropertySet(): String {
        return "<?xml version=\"1.0\" encoding=\"utf-8\"?>\r\n" +
            "<e:propertyset xmlns:e=\"urn:schemas-upnp-org:event-1-0\">" +
            "<e:property><SourceProtocolInfo></SourceProtocolInfo></e:property>" +
            "<e:property><SinkProtocolInfo>${DlnaXmlUtils.xmlEscape(DlnaConstants.SINK_PROTOCOL_INFO)}</SinkProtocolInfo></e:property>" +
            "<e:property><CurrentConnectionIDs>0</CurrentConnectionIDs></e:property>" +
            "</e:propertyset>"
    }

    companion object {
        private const val TAG = "DlnaControlHandler"

        fun mapPlaybackStatusToTransportState(status: PlaybackStatus, hasMedia: Boolean): String {
            if (!hasMedia) return DlnaConstants.STATE_NO_MEDIA_PRESENT
            return when (status) {
                PlaybackStatus.IDLE -> DlnaConstants.STATE_TRANSITIONING
                PlaybackStatus.BUFFERING -> DlnaConstants.STATE_TRANSITIONING
                PlaybackStatus.PLAYING -> DlnaConstants.STATE_PLAYING
                PlaybackStatus.PAUSED -> DlnaConstants.STATE_PAUSED_PLAYBACK
                PlaybackStatus.STOPPED -> DlnaConstants.STATE_STOPPED
                PlaybackStatus.ERROR -> DlnaConstants.STATE_STOPPED
            }
        }

        fun computeTransportActions(transportState: String): String = when (transportState) {
            DlnaConstants.STATE_PLAYING -> "Pause,Stop,Seek,Next,Previous"
            DlnaConstants.STATE_PAUSED_PLAYBACK -> "Play,Stop,Seek,Next,Previous"
            DlnaConstants.STATE_TRANSITIONING -> "Play,Pause,Stop,Seek"
            DlnaConstants.STATE_STOPPED -> "Play,Stop,Seek"
            else -> ""
        }

        fun parseBooleanArg(raw: String?): Boolean? {
            if (raw.isNullOrBlank()) return null
            return when (raw.trim().lowercase(Locale.US)) {
                "1", "true", "yes" -> true
                "0", "false", "no" -> false
                else -> null
            }
        }

        fun parseSpeed(raw: String?): Float {
            if (raw.isNullOrBlank()) return 1.0f
            val trimmed = raw.trim()
            val slashIdx = trimmed.indexOf('/')
            val parsed = if (slashIdx > 0 && slashIdx < trimmed.length - 1) {
                val num = trimmed.substring(0, slashIdx).toFloatOrNull()
                val den = trimmed.substring(slashIdx + 1).toFloatOrNull()
                if (num != null && den != null && den != 0f) num / den else 1.0f
            } else {
                trimmed.toFloatOrNull() ?: 1.0f
            }
            return parsed.coerceIn(0.25f, 4.0f)
        }

        private fun formatSpeed(speed: Float): String {
            return if (speed == 1.0f) "1" else String.format(Locale.US, "%.2f", speed).trimEnd('0').trimEnd('.')
        }

        private fun resolveClientName(clientAddress: String, userAgent: String?): String {
            if (!userAgent.isNullOrBlank()) {
                val lower = userAgent.lowercase(Locale.US)
                when {
                    lower.contains("bilibili") -> return "Bilibili"
                    lower.contains("iqiyi") || lower.contains("qiyi") -> return "iQIYI"
                    lower.contains("tencent") || lower.contains("qq") -> return "Tencent Video"
                    lower.contains("youku") -> return "Youku"
                    lower.contains("bubbleupnp") -> return "BubbleUPnP"
                    lower.contains("vlc") -> return "VLC"
                    lower.contains("darwin") || lower.contains("iphone") || lower.contains("ipad") -> return "iOS DLNA"
                }
            }
            return if (clientAddress.isNotBlank()) "DLNA ($clientAddress)" else "DLNA Client"
        }
    }
}
