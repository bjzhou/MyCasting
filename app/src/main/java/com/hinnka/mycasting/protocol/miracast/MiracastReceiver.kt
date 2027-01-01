package com.hinnka.mycasting.protocol.miracast

import android.content.Context
import android.util.Log
import com.hinnka.mycasting.core.bus.CastSessionManager
import com.hinnka.mycasting.core.bus.ProtocolReceiver
import com.hinnka.mycasting.core.media.MediaPipelineHost
import com.hinnka.mycasting.core.model.AppSettings
import com.hinnka.mycasting.core.model.AudioCodec
import com.hinnka.mycasting.core.model.CastProtocol
import com.hinnka.mycasting.core.model.CastSession
import com.hinnka.mycasting.core.model.MediaSource
import com.hinnka.mycasting.core.model.PlaybackCommand
import com.hinnka.mycasting.core.model.PlaybackStatus
import com.hinnka.mycasting.core.model.ProtocolState
import com.hinnka.mycasting.core.model.ProtocolStatus
import com.hinnka.mycasting.core.model.VideoCodec
import com.hinnka.mycasting.core.network.NetworkHelper
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Complete Miracast (Wi-Fi Direct / WFD 1.0) Sink [ProtocolReceiver].
 *
 * Coordinates:
 * - [WifiP2pSinkController] for WFD Primary Sink advertising & Wi-Fi Direct peer link-up
 * - [WfdRtspClient] for TCP port 7236 WFD M1–M7 + M16 keepalive + M13 IDR + TEARDOWN
 * - [RtpTsDemuxer] for zero-GC UDP RTP/MPEG-TS demuxing into [MediaPipelineHost]
 *
 * Also exposes [connectToSource] for direct RTSP sink test or non-P2P fallback sessions.
 */
class MiracastReceiver internal constructor(
    context: Context?,
    private val sessionManager: CastSessionManager,
    @Suppress("unused") private val networkHelper: NetworkHelper?,
    private val mediaPipeline: MediaPipelineHost?,
    private val supportChecker: () -> Boolean,
    private val unsupportedReasonProvider: () -> String,
    p2pControllerFactory: (Context, WifiP2pSinkListener) -> WifiP2pSinkController =
        { ctx, listener -> WifiP2pSinkController(ctx, listener) },
) : ProtocolReceiver {

    constructor(
        context: Context,
        sessionManager: CastSessionManager,
        networkHelper: NetworkHelper,
        mediaPipeline: MediaPipelineHost,
    ) : this(
        context = context,
        sessionManager = sessionManager,
        networkHelper = networkHelper,
        mediaPipeline = mediaPipeline,
        supportChecker = { WifiP2pSinkController.isMiracastSinkSupported(context) },
        unsupportedReasonProvider = { WifiP2pSinkController.getUnsupportedReason(context) },
    )

    private val appContext: Context? = context?.applicationContext ?: context

    override val protocol: CastProtocol = CastProtocol.MIRACAST

    private val running = AtomicBoolean(false)
    private val lifecycleMutex = Mutex()
    private val sessionMutex = Mutex()

    @Volatile
    private var currentSettings: AppSettings = AppSettings()

    @Volatile
    private var p2pReady: Boolean = false

    @Volatile
    private var lastP2pStatus: ProtocolStatus = ProtocolStatus(
        protocol = CastProtocol.MIRACAST,
        state = ProtocolState.DISABLED,
        detail = "Disabled",
    )

    @Volatile
    private var scope: CoroutineScope? = null

    // Active mirroring session state
    @Volatile
    private var activeSessionId: String? = null

    @Volatile
    private var activeRtspClient: WfdRtspClient? = null

    @Volatile
    private var activeDemuxer: RtpTsDemuxer? = null

    @Volatile
    private var activeSessionJob: Job? = null

    @Volatile
    private var activeRawMedia: MediaSource.RawStreamMedia? = null

    @Volatile
    private var configuredAacSampleRate: Int = -1

    @Volatile
    private var configuredAacChannels: Int = -1

    private val p2pListener = object : WifiP2pSinkListener {
        override fun onStatusChanged(status: ProtocolStatus) {
            lastP2pStatus = status
            p2pReady = status.state == ProtocolState.READY || status.state == ProtocolState.CONNECTED
            if (activeSessionId == null) {
                sessionManager.updateProtocolStatus(status)
            }
        }

        override fun onPeerConnected(sourceIp: String, controlPort: Int, peerName: String) {
            scope?.launch {
                connectToSource(sourceIp, controlPort, peerName)
            }
        }

        override fun onPeerDisconnected() {
            scope?.launch {
                teardownActiveRtspSession(disconnectP2p = false)
            }
        }
    }

    private val p2pControllerLazy = lazy {
        val ctx = requireNotNull(appContext) { "Context is required to initialize WifiP2pSinkController" }
        p2pControllerFactory(ctx, p2pListener)
    }
    private val p2pController: WifiP2pSinkController
        get() = p2pControllerLazy.value

    override val isRunning: Boolean
        get() = running.get()

    override suspend fun start(settings: AppSettings) = lifecycleMutex.withLock {
        currentSettings = settings
        if (!supportChecker()) {
            val unsupported = ProtocolStatus(
                protocol = CastProtocol.MIRACAST,
                state = ProtocolState.UNSUPPORTED,
                detail = unsupportedReasonProvider(),
            )
            lastP2pStatus = unsupported
            p2pReady = false
            sessionManager.updateProtocolStatus(unsupported)
            Log.i(TAG, "Miracast sink unsupported on this device; skipping startup (${unsupported.detail})")
            return@withLock
        }

        if (running.get()) {
            p2pController.updateDeviceName(formatMiracastName(settings.deviceName))
            return@withLock
        }

        running.set(true)
        scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

        sessionManager.updateProtocolStatus(
            ProtocolStatus(
                protocol = CastProtocol.MIRACAST,
                state = ProtocolState.STARTING,
                detail = "Initializing Wi-Fi Direct sink...",
            ),
        )

        p2pReady = p2pController.start(formatMiracastName(settings.deviceName))
        if (!p2pReady && lastP2pStatus.state == ProtocolState.UNSUPPORTED) {
            running.set(false)
            scope?.cancel()
            scope = null
            Log.i(TAG, "Miracast sink detected unsupported at runtime; receiver kept stopped")
            return@withLock
        }
        Log.i(TAG, "MiracastReceiver started (p2pReady=$p2pReady)")
    }

    override suspend fun stop() = lifecycleMutex.withLock {
        if (!running.getAndSet(false)) return@withLock

        teardownActiveRtspSession(disconnectP2p = false)
        if (p2pControllerLazy.isInitialized()) {
            p2pController.stop()
        }
        p2pReady = false

        scope?.cancel()
        scope = null

        val disabled = ProtocolStatus(
            protocol = CastProtocol.MIRACAST,
            state = ProtocolState.DISABLED,
            detail = "Disabled",
        )
        lastP2pStatus = disabled
        sessionManager.updateProtocolStatus(disabled)
        Log.i(TAG, "MiracastReceiver stopped")
    }

    override suspend fun onSettingsChanged(settings: AppSettings) = lifecycleMutex.withLock {
        val previousName = currentSettings.deviceName
        currentSettings = settings
        if (!running.get()) return@withLock

        if (previousName != settings.deviceName) {
            p2pController.updateDeviceName(formatMiracastName(settings.deviceName))
        }
    }

    override suspend fun onNetworkChanged(ipAddress: String?) {
        // Miracast operates over Wi-Fi Direct P2P independently of LAN DHCP changes.
    }

    override suspend fun handleCommand(command: PlaybackCommand): Boolean {
        return when (command) {
            PlaybackCommand.RequestKeyFrame -> {
                val sent = activeRtspClient?.requestIdr() ?: false
                if (sent) {
                    Log.d(TAG, "Sent Miracast M13 wfd_idr_request to Source")
                }
                sent
            }
            PlaybackCommand.Stop -> {
                disconnectActiveClient()
                true
            }
            else -> false
        }
    }

    override suspend fun disconnectActiveClient() {
        teardownActiveRtspSession(disconnectP2p = true)
    }

    /**
     * Initiates a WFD RTSP + RTP/MPEG-TS sink session directly against [sourceHost]:[sourcePort].
     * Used automatically when Wi-Fi P2P forms a group, and also callable for direct RTSP test/fallback mode.
     */
    suspend fun connectToSource(
        sourceHost: String,
        sourcePort: Int = WfdCapabilities.DEFAULT_CONTROL_PORT,
        clientName: String = "Miracast Source",
    ) {
        if (!running.get()) {
            Log.w(TAG, "Ignoring connectToSource($sourceHost:$sourcePort): MiracastReceiver not running")
            return
        }

        val currentScope = scope ?: return
        val pipeline = mediaPipeline ?: return
        teardownActiveRtspSession(disconnectP2p = false)

        sessionMutex.withLock {
            if (!running.get()) return

            val sessionId = "miracast-${UUID.randomUUID()}"
            val settingsSnapshot = currentSettings

            val demuxerSink = object : RtpTsMediaSink {
                override fun onVideoAccessUnit(
                    data: ByteArray,
                    offset: Int,
                    length: Int,
                    ptsUs: Long,
                    isAvcc: Boolean,
                ) {
                    if (activeSessionId != sessionId) return
                    pipeline.submitVideoAccessUnit(
                        data = data,
                        offset = offset,
                        length = length,
                        ptsUs = ptsUs,
                        isAvcc = false,
                    )
                }

                override fun onAudioPcm(data: ByteArray, offset: Int, length: Int) {
                    if (activeSessionId != sessionId) return
                    pipeline.submitAudioPcm(data, offset, length)
                }

                override fun onAudioCompressed(
                    data: ByteArray,
                    offset: Int,
                    length: Int,
                    ptsUs: Long,
                    sampleRate: Int,
                    channels: Int,
                ) {
                    if (activeSessionId != sessionId) return
                    if (configuredAacSampleRate != sampleRate || configuredAacChannels != channels) {
                        configuredAacSampleRate = sampleRate
                        configuredAacChannels = channels
                        val current = activeRawMedia
                        if (current != null &&
                            (current.audioCodec != AudioCodec.AAC_LC ||
                                current.audioSampleRate != sampleRate ||
                                current.audioChannels != channels)
                        ) {
                            pipeline.configureAudioOnly(
                                codec = AudioCodec.AAC_LC,
                                sampleRate = sampleRate,
                                channels = channels,
                            )
                        }
                    }
                    pipeline.submitAudioCompressed(data, offset, length, ptsUs)
                }

                override fun onStreamInfoChanged(videoCodec: VideoCodec?, audioCodec: AudioCodec?) {
                    if (activeSessionId != sessionId) return
                    val current = activeRawMedia ?: return
                    val nextVideo = videoCodec ?: current.videoCodec
                    val nextAudio = audioCodec ?: current.audioCodec
                    if (nextVideo != current.videoCodec || nextAudio != current.audioCodec) {
                        val updated = current.copy(
                            videoCodec = nextVideo,
                            audioCodec = nextAudio,
                        )
                        activeRawMedia = updated
                        if (nextAudio == AudioCodec.AAC_LC) {
                            configuredAacSampleRate = updated.audioSampleRate
                            configuredAacChannels = updated.audioChannels
                        }
                        sessionManager.updateMediaSource(sessionId, updated)
                    }
                }

                override fun onPacketLoss(lostPackets: Int) {
                    if (activeSessionId != sessionId) return
                    Log.d(TAG, "RTP packet loss ($lostPackets pkts); requesting IDR keyframe")
                    activeRtspClient?.requestIdr()
                }
            }

            val demuxer = RtpTsDemuxer(
                sink = demuxerSink,
                bufferPool = pipeline.bufferPool,
            )
            val boundRtpPort = try {
                demuxer.bind(RtpTsDemuxer.DEFAULT_RTP_PORT)
            } catch (e: Exception) {
                Log.e(TAG, "Failed to bind Miracast RTP UDP port", e)
                demuxer.stop()
                return
            }

            val rtspListener = object : WfdRtspListener {
                override fun onConnected(sourceHost: String, sourcePort: Int) {
                    if (activeSessionId != sessionId) return
                    sessionManager.updateProtocolStatus(
                        ProtocolStatus(
                            protocol = CastProtocol.MIRACAST,
                            state = ProtocolState.CONNECTED,
                            detail = "Negotiating with $clientName",
                            port = sourcePort,
                        ),
                    )
                }

                override fun onStreamingStarted(session: WfdNegotiatedSession) {
                    if (activeSessionId != sessionId) return
                    val rawMedia = MediaSource.RawStreamMedia(
                        videoCodec = session.videoFormat.codec,
                        width = session.videoFormat.width,
                        height = session.videoFormat.height,
                        fps = session.videoFormat.fps,
                        audioCodec = session.audioFormat.codec,
                        audioSampleRate = session.audioFormat.sampleRate,
                        audioChannels = session.audioFormat.channels,
                        lowLatency = settingsSnapshot.lowLatencyMode,
                    )
                    activeRawMedia = rawMedia
                    configuredAacSampleRate = if (rawMedia.audioCodec == AudioCodec.AAC_LC) {
                        rawMedia.audioSampleRate
                    } else {
                        -1
                    }
                    configuredAacChannels = if (rawMedia.audioCodec == AudioCodec.AAC_LC) {
                        rawMedia.audioChannels
                    } else {
                        -1
                    }

                    sessionManager.startSession(
                        CastSession(
                            sessionId = sessionId,
                            protocol = CastProtocol.MIRACAST,
                            clientName = clientName,
                            clientAddress = session.sourceHost,
                            mediaSource = rawMedia,
                        ),
                    )
                    demuxer.start(boundRtpPort)
                    sessionManager.updateProtocolStatus(
                        ProtocolStatus(
                            protocol = CastProtocol.MIRACAST,
                            state = ProtocolState.CONNECTED,
                            detail = "Mirroring from $clientName",
                            port = boundRtpPort,
                        ),
                    )
                    Log.i(
                        TAG,
                        "Miracast stream started: ${rawMedia.width}x${rawMedia.height}@${rawMedia.fps} " +
                            "audio=${rawMedia.audioCodec}/${rawMedia.audioSampleRate}Hz RTP=$boundRtpPort",
                    )
                }

                override fun onPaused() {
                    if (activeSessionId != sessionId) return
                    sessionManager.updatePlaybackState(sessionId) {
                        it.copy(status = PlaybackStatus.PAUSED)
                    }
                }

                override fun onResumed() {
                    if (activeSessionId != sessionId) return
                    sessionManager.updatePlaybackState(sessionId) {
                        it.copy(status = PlaybackStatus.PLAYING)
                    }
                }

                override fun onSessionEnded(reason: String, error: Throwable?) {
                    Log.i(TAG, "Miracast RTSP session $sessionId ended: $reason")
                    demuxer.stop()
                    sessionManager.endSession(sessionId)

                    if (activeSessionId == sessionId) {
                        activeSessionId = null
                        activeRtspClient = null
                        activeDemuxer = null
                        activeRawMedia = null
                        configuredAacSampleRate = -1
                        configuredAacChannels = -1
                        restoreIdleStatusIfRunning()
                    }
                }
            }

            val rtspClient = WfdRtspClient(
                sourceHost = sourceHost,
                sourcePort = sourcePort,
                localRtpPort = boundRtpPort,
                settings = settingsSnapshot,
                listener = rtspListener,
            )

            activeSessionId = sessionId
            activeDemuxer = demuxer
            activeRtspClient = rtspClient
            activeSessionJob = currentScope.launch {
                rtspClient.runSession()
            }
        }
    }

    private suspend fun teardownActiveRtspSession(disconnectP2p: Boolean) {
        val sid: String?
        val rtsp: WfdRtspClient?
        val demuxer: RtpTsDemuxer?
        val job: Job?

        sessionMutex.withLock {
            sid = activeSessionId
            rtsp = activeRtspClient
            demuxer = activeDemuxer
            job = activeSessionJob

            activeSessionId = null
            activeRtspClient = null
            activeDemuxer = null
            activeSessionJob = null
            activeRawMedia = null
            configuredAacSampleRate = -1
            configuredAacChannels = -1
        }

        rtsp?.sendTeardownAndClose()
        demuxer?.stop()
        job?.cancel()
        if (sid != null) {
            sessionManager.endSession(sid)
        }
        if (disconnectP2p && p2pControllerLazy.isInitialized()) {
            p2pController.disconnectPeer()
        }
        restoreIdleStatusIfRunning()
    }

    private fun restoreIdleStatusIfRunning() {
        if (!running.get()) return
        if (p2pReady) {
            sessionManager.updateProtocolStatus(
                ProtocolStatus(
                    protocol = CastProtocol.MIRACAST,
                    state = ProtocolState.READY,
                    detail = "Ready for Miracast (Wi-Fi Direct)",
                    port = WfdCapabilities.DEFAULT_CONTROL_PORT,
                ),
            )
        } else {
            sessionManager.updateProtocolStatus(lastP2pStatus)
        }
    }

    companion object {
        private const val TAG = "MiracastReceiver"
    }

    private fun formatMiracastName(baseName: String): String {
        val suffix = "-Miracast"
        val maxBaseBytes = 32 - suffix.toByteArray(Charsets.UTF_8).size
        val sb = StringBuilder()
        var used = 0
        for (ch in baseName.trim()) {
            val b = ch.toString().toByteArray(Charsets.UTF_8).size
            if (used + b > maxBaseBytes) break
            sb.append(ch)
            used += b
        }
        return sb.toString().trim() + suffix
    }
}
