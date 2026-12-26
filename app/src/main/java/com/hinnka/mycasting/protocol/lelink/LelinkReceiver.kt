package com.hinnka.mycasting.protocol.lelink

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
import com.hinnka.mycasting.core.model.PlaybackState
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
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.net.Inet4Address
import java.net.InetAddress
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.roundToInt

class MediaPipelineLelinkVideoSink(
    private val mediaPipeline: MediaPipelineHost,
) : LelinkMirrorVideoSink {
    override fun submitVideoAccessUnit(
        data: ByteArray,
        offset: Int,
        length: Int,
        ptsUs: Long,
        isAvcc: Boolean,
    ) {
        mediaPipeline.submitVideoAccessUnit(data, offset, length, ptsUs, isAvcc)
    }
}

class MediaPipelineLelinkAudioSink(
    private val mediaPipeline: MediaPipelineHost,
) : LelinkMirrorAudioSink {
    override fun submitCompressedAudio(data: ByteArray, offset: Int, length: Int, ptsUs: Long) {
        mediaPipeline.submitAudioCompressed(data, offset, length, ptsUs)
    }
}

/**
 * Lebo Lelink v1 receiver (`CastProtocol.LELINK`).
 *
 * Supported:
 *  - UDP 25353 `magic-number:PTBL` discovery and `_leboremote._tcp.local.` mDNS
 *  - HTTP control on a dynamic/52245 control port: video/music/photo URL push, play/pause/seek/
 *    volume, progress polling, and `POST /reverse` PTTH XML-plist events
 *  - Lelink v1 screen mirroring: RTSP `/stream`, H.264 Annex-B conversion, AES-CBC I-frame
 *    decryption, SPS/PPS replay, and RTP AAC-ELD audio
 *
 * Not implemented: the proprietary encrypted Lelink v2 SRP/Ed25519/ChaCha20 key exchange and
 * mouse/keyboard reverse control. Omitting `vv` from the discovery record selects the legacy v1
 * path; `vv=="2"` is the sole v2 selector.
 */
class LelinkReceiver internal constructor(
    private val sessionManager: CastSessionManager,
    private val localIpv4Provider: () -> Inet4Address?,
    private val deviceMacProvider: () -> String,
    private val deviceUuidProvider: () -> String,
    private val videoSink: LelinkMirrorVideoSink,
    private val audioSink: LelinkMirrorAudioSink?,
    private val multicastLockAcquirer: (() -> Unit)? = null,
    private val preferredControlPort: Int = LelinkProtocol.DEFAULT_CONTROL_PORT,
    private val discoveryUdpPort: Int = LelinkProtocol.DISCOVERY_UDP_PORT,
    private val bindAddress: InetAddress? = null,
    private val enableDiscovery: Boolean = true,
    private val enableMdns: Boolean = true,
    private val enableUdpAnnouncements: Boolean = true,
    private val clockMs: () -> Long = { System.currentTimeMillis() },
    private val requestObserver: (LelinkHttpRequest, String) -> Unit = { _, _ -> },
    private val frameHeaderObserver: (LelinkMirrorHeader, ByteArray) -> Unit = { _, _ -> },
) : ProtocolReceiver {

    constructor(
        @Suppress("UNUSED_PARAMETER") context: Context,
        sessionManager: CastSessionManager,
        networkHelper: NetworkHelper,
        mediaPipeline: MediaPipelineHost,
    ) : this(
        sessionManager = sessionManager,
        localIpv4Provider = { networkHelper.getLocalIpv4Address() },
        deviceMacProvider = { networkHelper.getDeviceMacAddress() },
        deviceUuidProvider = { networkHelper.getDeviceUuid() },
        videoSink = MediaPipelineLelinkVideoSink(mediaPipeline),
        audioSink = MediaPipelineLelinkAudioSink(mediaPipeline),
        multicastLockAcquirer = { networkHelper.acquireMulticastLock("MyCasting:LelinkMdns") },
    )

    override val protocol: CastProtocol = CastProtocol.LELINK

    private val running = AtomicBoolean(false)
    override val isRunning: Boolean
        get() = running.get()

    private val lifecycleMutex = Mutex()
    private val stateLock = Any()
    private val eventLock = Any()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    @Volatile
    private var currentSettings: AppSettings = AppSettings()

    @Volatile
    private var activeSessionId: String? = null

    @Volatile
    private var activeMediaId: String = ""

    @Volatile
    private var activeKind: ActiveKind = ActiveKind.NONE

    @Volatile
    private var desiredVolumePercent: Int = 100

    @Volatile
    private var observedSessionId: String? = null

    @Volatile
    private var observedProtocol: CastProtocol? = null

    @Volatile
    private var observedMediaId: String = ""

    @Volatile
    private var observedLastStatus: PlaybackStatus? = null

    @Volatile
    private var lastEmittedState: String = ""

    @Volatile
    private var lastEmittedMediaId: String = ""

    @Volatile
    private var suppressStoppedFor: String? = null

    private var observeJob: Job? = null
    private var progressJob: Job? = null
    private var udpDiscovery: LelinkUdpDiscovery? = null
    private var mdnsAdvertiser: LelinkMdnsAdvertiser? = null

    private val mirrorCallbacks = object : LelinkMirrorManager.Callbacks {
        override fun onMirrorStarted(remoteIp: String, width: Int, height: Int) {
            handleMirrorStarted(remoteIp, width, height)
        }

        override fun onMirrorStopped() {
            handleMirrorStopped()
        }

        override fun onMirrorDimensionsChanged(width: Int, height: Int) {
            handleMirrorDimensionsChanged(width, height)
        }
    }

    private val mirrorManager = LelinkMirrorManager(
        videoSink = videoSink,
        audioSink = audioSink,
        callbacks = mirrorCallbacks,
        defaultWidthProvider = { currentSettings.maxResolution.width },
        defaultHeightProvider = { currentSettings.maxResolution.height },
        clockMs = clockMs,
        frameHeaderObserver = frameHeaderObserver,
        requestObserver = requestObserver,
    )

    private val httpCallbacks = object : LelinkHttpCallbacks {
        override fun onPlay(request: LelinkProtocol.MediaRequest) = playMedia(request)
        override fun onStop() = stopPlayback()
        override fun onPause() = pauseOrResume(pause = true)
        override fun onResume() = pauseOrResume(pause = false)
        override fun onSeek(positionMs: Long) = seekTo(positionMs)
        override fun onSetVolume(percent: Int) = setVolumePercent(percent)
        override fun onChangeVolume(delta: Int) = changeVolume(delta)
        override fun snapshot(): LelinkProtocol.PlaybackSnapshot = playbackSnapshot()
        override fun advertisement(): LelinkProtocol.Advertisement = buildAdvertisement()
    }

    private val httpServer = LelinkHttpServer(
        callbacks = httpCallbacks,
        mirrorManager = mirrorManager,
        bindAddress = bindAddress,
        requestObserver = requestObserver,
    )

    val localControlPort: Int
        get() = httpServer.localPort

    val localMirrorPort: Int
        get() = mirrorManager.dataPort

    val isUdpDiscoveryRunning: Boolean
        get() = udpDiscovery?.isRunning == true

    val isMdnsAdvertising: Boolean
        get() = mdnsAdvertiser?.isAdvertising == true

    override suspend fun start(settings: AppSettings) {
        lifecycleMutex.withLock {
            currentSettings = settings
            if (running.get()) return

            withContext(Dispatchers.IO) {
                try {
                    mirrorManager.start(bindAddress, LelinkProtocol.DEFAULT_MIRROR_PORT)
                    httpServer.start(preferredControlPort)
                    running.set(true)
                    resetObservedState()

                    if (enableDiscovery) {
                        if (enableMdns) {
                            runCatching { multicastLockAcquirer?.invoke() }
                        }
                        val udp = LelinkUdpDiscovery(
                            responseProvider = { LelinkProtocol.buildDiscoveryEnvelope(buildAdvertisement()) },
                            preferredPort = discoveryUdpPort,
                            bindAddress = bindAddress,
                            enableAnnouncements = enableUdpAnnouncements,
                            clockMs = clockMs,
                            localAddressesProvider = {
                                setOfNotNull(localIpv4Provider()?.hostAddress)
                            },
                        )
                        udpDiscovery = udp
                        if (!udp.start()) {
                            Log.w(TAG, "Lelink UDP discovery unavailable on :$discoveryUdpPort; mDNS/HTTP stay active")
                        }
                        if (enableMdns) {
                            val advertiser = LelinkMdnsAdvertiser(::buildAdvertisement)
                            mdnsAdvertiser = advertiser
                            val ipv4 = localIpv4Provider()
                            runCatching { advertiser.start(ipv4) }
                                .onFailure { Log.w(TAG, "Lelink mDNS registration failed", it) }
                        }
                    }

                    startObservers()
                    publishReadyStatus()
                    Log.i(TAG, "Lelink receiver started on control :${httpServer.localPort}, mirror :${mirrorManager.dataPort}")
                } catch (e: Exception) {
                    Log.e(TAG, "Failed to start LelinkReceiver", e)
                    cleanupLocked()
                    sessionManager.updateProtocolStatus(
                        ProtocolStatus(
                            protocol = CastProtocol.LELINK,
                            state = ProtocolState.ERROR,
                            errorMessage = e.localizedMessage ?: e.javaClass.simpleName,
                        ),
                    )
                }
            }
        }
    }

    override suspend fun stop() {
        lifecycleMutex.withLock {
            if (!running.get() && httpServer.localPort < 0 && mirrorManager.dataPort < 0) return
            withContext(Dispatchers.IO) { cleanupLocked() }
            sessionManager.updateProtocolStatus(
                ProtocolStatus(
                    protocol = CastProtocol.LELINK,
                    state = ProtocolState.DISABLED,
                    detail = "Stopped",
                ),
            )
        }
    }

    override suspend fun onSettingsChanged(settings: AppSettings) {
        lifecycleMutex.withLock {
            val previous = currentSettings
            currentSettings = settings
            if (!running.get()) return
            val changed = previous.deviceName != settings.deviceName ||
                previous.maxResolution != settings.maxResolution ||
                previous.maxFps != settings.maxFps
            if (changed && enableDiscovery) {
                withContext(Dispatchers.IO) { refreshMdns(localIpv4Provider()?.hostAddress) }
            }
        }
    }

    override suspend fun onNetworkChanged(ipAddress: String?) {
        lifecycleMutex.withLock {
            if (!running.get()) return
            withContext(Dispatchers.IO) {
                refreshMdns(ipAddress)
                if (activeKind == ActiveKind.NONE) publishReadyStatus()
            }
        }
    }

    override suspend fun handleCommand(command: PlaybackCommand): Boolean {
        return when (command) {
            PlaybackCommand.Stop -> {
                stopPlayback()
                true
            }
            else -> false // URL/audio commands are executed by MediaPipelineHost; v1 has no keyframe request.
        }
    }

    override suspend fun disconnectActiveClient() {
        withContext(Dispatchers.IO) { mirrorManager.cancelActive() }
        val sessionId = synchronized(stateLock) {
            val current = activeSessionId
            activeKind = ActiveKind.NONE
            activeSessionId = null
            activeMediaId = ""
            current
        }
        if (sessionId != null) sessionManager.endSession(sessionId)
    }

    // ---------------------------------------------------------------------
    // Playback actions
    // ---------------------------------------------------------------------

    private fun playMedia(request: LelinkProtocol.MediaRequest) {
        if (!running.get()) return
        val url = request.url.trim()
        if (url.isEmpty()) return

        // A URL push always ends a private mirror stream first.
        mirrorManager.endSession()
        val previousId = synchronized(stateLock) {
            val old = activeSessionId
            activeKind = ActiveKind.NONE
            activeSessionId = null
            activeMediaId = ""
            old
        }
        if (previousId != null) sessionManager.endSession(previousId)

        val sessionId = "lelink-url-${UUID.randomUUID()}"
        val mediaId = request.mediaId.trim().ifEmpty { sessionId }
        synchronized(stateLock) {
            activeSessionId = sessionId
            activeKind = ActiveKind.URL
            activeMediaId = mediaId
        }
        val source = MediaSource.UrlMedia(
            url = url,
            headers = request.headers,
            startPositionMs = request.startPositionMs.coerceAtLeast(0L),
        )
        sessionManager.startSession(
            CastSession(
                sessionId = sessionId,
                protocol = CastProtocol.LELINK,
                clientName = "乐播投屏",
                mediaSource = source,
            ),
        )
        applyDesiredVolume()
        publishConnectedStatus("媒体推送")
        Log.i(TAG, "Lelink media push: $url (start=${source.startPositionMs}ms)")
    }

    private fun handleMirrorStarted(remoteIp: String, width: Int, height: Int) {
        if (!running.get()) return
        val settings = currentSettings
        val sessionId = "lelink-mirror-${UUID.randomUUID()}"
        synchronized(stateLock) {
            activeSessionId = sessionId
            activeKind = ActiveKind.MIRROR
            activeMediaId = sessionId
        }
        val source = MediaSource.RawStreamMedia(
            videoCodec = VideoCodec.H264,
            width = width.coerceIn(160, 3840),
            height = height.coerceIn(160, 2160),
            fps = settings.maxFps.coerceIn(15, 60),
            audioCodec = AudioCodec.AAC_ELD,
            audioSampleRate = MIRROR_AUDIO_SAMPLE_RATE,
            audioChannels = MIRROR_AUDIO_CHANNELS,
            lowLatency = settings.lowLatencyMode,
        )
        sessionManager.startSession(
            CastSession(
                sessionId = sessionId,
                protocol = CastProtocol.LELINK,
                clientName = "乐播投屏 · 屏幕镜像",
                clientAddress = remoteIp,
                mediaSource = source,
            ),
        )
        applyDesiredVolume()
        publishConnectedStatus("屏幕镜像")
        Log.i(TAG, "Lelink mirror session started from $remoteIp (${source.width}x${source.height})")
    }

    private fun handleMirrorStopped() {
        val sessionId = synchronized(stateLock) {
            if (activeKind != ActiveKind.MIRROR) {
                null
            } else {
                val old = activeSessionId
                activeKind = ActiveKind.NONE
                activeSessionId = null
                activeMediaId = ""
                old
            }
        }
        if (sessionId != null) sessionManager.endSession(sessionId)
    }

    private fun handleMirrorDimensionsChanged(width: Int, height: Int) {
        val sessionId = activeSessionId ?: return
        if (activeKind != ActiveKind.MIRROR) return
        val session = sessionManager.state.value.activeSession ?: return
        if (session.sessionId != sessionId) return
        val source = session.mediaSource as? MediaSource.RawStreamMedia ?: return
        val resized = source.copy(
            width = width.coerceIn(160, 3840),
            height = height.coerceIn(160, 2160),
        )
        if (resized != source) sessionManager.updateMediaSource(sessionId, resized)
    }

    private fun pauseOrResume(pause: Boolean) {
        if (activeKind != ActiveKind.URL) return
        sessionManager.dispatchCommand(if (pause) PlaybackCommand.Pause else PlaybackCommand.Play)
    }

    private fun seekTo(positionMs: Long) {
        if (activeKind != ActiveKind.URL) return
        sessionManager.dispatchCommand(PlaybackCommand.SeekTo(positionMs.coerceAtLeast(0L)))
    }

    private fun setVolumePercent(percent: Int) {
        desiredVolumePercent = percent.coerceIn(0, 100)
        applyDesiredVolume()
    }

    private fun changeVolume(delta: Int) {
        setVolumePercent(desiredVolumePercent + delta)
    }

    private fun applyDesiredVolume() {
        if (activeSessionId == null) return
        sessionManager.dispatchCommand(PlaybackCommand.SetVolume(desiredVolumePercent / 100f))
    }

    private fun stopPlayback() {
        val (sessionId, mediaId) = synchronized(stateLock) {
            val pair = activeSessionId to activeMediaId
            activeKind = ActiveKind.NONE
            activeSessionId = null
            activeMediaId = ""
            pair
        }
        if (mediaId.isNotEmpty()) emitState("stopped", mediaId)
        mirrorManager.endSession()
        if (sessionId != null) sessionManager.endSession(sessionId)
        httpServer.pushEvent(
            linkedMapOf(
                "stoptype" to "phonevideohide",
                "urlID" to "",
            ),
        )
    }

    private fun playbackSnapshot(): LelinkProtocol.PlaybackSnapshot {
        val session = sessionManager.state.value.activeSession
        if (session == null || session.protocol != CastProtocol.LELINK) {
            return LelinkProtocol.PlaybackSnapshot(
                state = "stopped",
                mediaId = "",
                volumePercent = desiredVolumePercent,
            )
        }
        val playback = session.playbackState
        val state = mapState(playback.status)
        val mediaId = activeMediaId.ifEmpty { session.sessionId }
        return LelinkProtocol.PlaybackSnapshot(
            state = state,
            mediaId = mediaId,
            positionMs = playback.positionMs,
            durationMs = playback.durationMs,
            volumePercent = (playback.volume.coerceIn(0f, 1f) * 100f).roundToInt(),
        )
    }

    private fun mapState(status: PlaybackStatus): String = when (status) {
        PlaybackStatus.PLAYING -> "playing"
        PlaybackStatus.PAUSED -> "paused"
        PlaybackStatus.BUFFERING -> "loading"
        PlaybackStatus.ERROR -> "error"
        PlaybackStatus.STOPPED -> "stopped"
        PlaybackStatus.IDLE -> "loading"
    }

    // ---------------------------------------------------------------------
    // Session observation + reverse channel events
    // ---------------------------------------------------------------------

    private fun startObservers() {
        observeJob?.cancel()
        progressJob?.cancel()
        observeJob = scope.launch {
            sessionManager.state.collect { state ->
                handleObservedSession(state.activeSession)
            }
        }
        progressJob = scope.launch {
            while (isActive) {
                delay(PROGRESS_INTERVAL_MS)
                val snapshot = playbackSnapshot()
                if (activeKind == ActiveKind.URL &&
                    snapshot.mediaId.isNotEmpty() &&
                    snapshot.durationMs > 0L &&
                    (snapshot.state == "playing" || snapshot.state == "paused")
                ) {
                    httpServer.pushEvent(
                        linkedMapOf(
                            "Duration" to (snapshot.durationMs / 1000L),
                            "Position" to (snapshot.positionMs / 1000L),
                            "urlID" to snapshot.mediaId,
                        ),
                    )
                }
            }
        }
    }

    private fun handleObservedSession(session: CastSession?) {
        val previousObservedId = observedSessionId
        val previousObservedWasLelink = previousObservedId != null && observedProtocol == CastProtocol.LELINK

        if (session == null) {
            if (previousObservedWasLelink && previousObservedId != suppressStoppedFor) {
                emitState("stopped", observedMediaId)
            }
            if (suppressStoppedFor == previousObservedId) suppressStoppedFor = null
            if (activeKind == ActiveKind.MIRROR) mirrorManager.cancelActive()
            observedSessionId = null
            observedProtocol = null
            observedMediaId = ""
            observedLastStatus = null
            observedLastStatus = null
            if (previousObservedWasLelink && running.get()) publishReadyStatus()
            return
        }

        if (session.protocol != CastProtocol.LELINK) {
            if (previousObservedWasLelink) emitState("stopped", observedMediaId)
            if (activeKind == ActiveKind.MIRROR) mirrorManager.cancelActive()
            synchronized(stateLock) {
                activeKind = ActiveKind.NONE
                activeSessionId = null
                activeMediaId = ""
            }
            observedSessionId = null
            observedProtocol = session.protocol
            observedMediaId = ""
            observedLastStatus = null
            if (previousObservedWasLelink && running.get()) publishReadyStatus()
            return
        }

        if (session.sessionId != previousObservedId) {
            if (previousObservedWasLelink && previousObservedId != suppressStoppedFor) {
                emitState("stopped", observedMediaId)
            }
            suppressStoppedFor = null
            observedSessionId = session.sessionId
            observedProtocol = CastProtocol.LELINK
            observedMediaId = activeMediaId.ifEmpty { session.sessionId }
            observedLastStatus = null
            synchronized(eventLock) {
                lastEmittedState = ""
                lastEmittedMediaId = ""
            }
            updateConnectedStatus(session)
        }

        val playback = session.playbackState
        val status = playback.status
        val previousStatus = observedLastStatus
        observedLastStatus = status
        val stateName = mapState(status)
        val isUrl = session.mediaSource is MediaSource.UrlMedia
        val endedNaturally = status == PlaybackStatus.STOPPED &&
            isUrl &&
            previousStatus != null &&
            previousStatus != PlaybackStatus.STOPPED &&
            playback.durationMs > 0L &&
            playback.positionMs >= playback.durationMs - COMPLETION_TOLERANCE_MS

        if (endedNaturally) {
            suppressStoppedFor = session.sessionId
            synchronized(eventLock) {
                lastEmittedState = "stopped"
                lastEmittedMediaId = observedMediaId
            }
            httpServer.pushEvent(
                linkedMapOf(
                    "stoptype" to "media_completion",
                    "urlID" to observedMediaId,
                ),
            )
            sessionManager.endSession(session.sessionId)
        } else {
            emitState(stateName, observedMediaId)
        }
    }

    private fun emitState(state: String, mediaId: String) {
        if (mediaId.isEmpty()) return
        val shouldSend = synchronized(eventLock) {
            if (lastEmittedState == state && lastEmittedMediaId == mediaId) {
                false
            } else {
                lastEmittedState = state
                lastEmittedMediaId = mediaId
                true
            }
        }
        if (!shouldSend) return
        httpServer.pushEvent(
            linkedMapOf(
                "state" to state,
                "urlID" to mediaId,
            ),
        )
    }

    private fun resetObservedState() {
        synchronized(stateLock) {
            activeSessionId = null
            activeMediaId = ""
            activeKind = ActiveKind.NONE
            desiredVolumePercent = 100
            observedSessionId = null
            observedProtocol = null
            observedMediaId = ""
            observedLastStatus = null
            suppressStoppedFor = null
            synchronized(eventLock) {
                lastEmittedState = ""
                lastEmittedMediaId = ""
            }
        }
    }

    // ---------------------------------------------------------------------
    // Discovery / status helpers
    // ---------------------------------------------------------------------

    private fun buildAdvertisement(): LelinkProtocol.Advertisement {
        val settings = currentSettings
        val ipv4 = localIpv4Provider()
        return LelinkProtocol.Advertisement(
            deviceName = settings.deviceName,
            ip = ipv4?.hostAddress ?: "127.0.0.1",
            controlPort = httpServer.localPort.takeIf { it > 0 } ?: preferredControlPort,
            mirrorPort = mirrorManager.dataPort,
            macAddress = deviceMacProvider(),
            uuid = deviceUuidProvider(),
            width = settings.maxResolution.width,
            height = settings.maxResolution.height,
        )
    }

    private fun refreshMdns(ipAddress: String?) {
        if (!enableDiscovery || !enableMdns) return
        val advertiser = mdnsAdvertiser ?: return
        val explicit = ipAddress?.let { runCatching { InetAddress.getByName(it) }.getOrNull() }
        val ipv4 = explicit as? Inet4Address ?: localIpv4Provider()
        if (ipv4 != null && LelinkMdnsAdvertiser.isValidLanIpv4(ipv4)) {
            runCatching { multicastLockAcquirer?.invoke() }
        }
        runCatching { advertiser.update(ipv4) }
            .onFailure { Log.w(TAG, "Failed to refresh Lelink mDNS advertisement", it) }
    }

    private fun publishReadyStatus() {
        if (!running.get()) return
        val controlPort = httpServer.localPort.takeIf { it > 0 }
        sessionManager.updateProtocolStatus(
            ProtocolStatus(
                protocol = CastProtocol.LELINK,
                state = ProtocolState.READY,
                detail = "Lelink v1 · 视频推送 / 屏幕镜像",
                port = controlPort,
            ),
        )
    }

    private fun publishConnectedStatus(kind: String) {
        val controlPort = httpServer.localPort.takeIf { it > 0 }
        sessionManager.updateProtocolStatus(
            ProtocolStatus(
                protocol = CastProtocol.LELINK,
                state = ProtocolState.CONNECTED,
                detail = kind,
                port = controlPort,
            ),
        )
    }

    private fun updateConnectedStatus(session: CastSession) {
        val kind = if (session.mediaSource is MediaSource.RawStreamMedia) "屏幕镜像" else "媒体推送"
        publishConnectedStatus(kind)
    }

    private fun cleanupLocked() {
        running.set(false)
        observeJob?.cancel()
        observeJob = null
        progressJob?.cancel()
        progressJob = null
        val mdns = mdnsAdvertiser
        mdnsAdvertiser = null
        runCatching { mdns?.stop() }
        val udp = udpDiscovery
        udpDiscovery = null
        runCatching { udp?.stop() }
        runCatching { httpServer.stop() }
        mirrorManager.stop()
        val oldSessionId = synchronized(stateLock) {
            val old = activeSessionId
            activeSessionId = null
            activeMediaId = ""
            activeKind = ActiveKind.NONE
            old
        }
        if (oldSessionId != null) sessionManager.endSession(oldSessionId)
        observedSessionId = null
        observedProtocol = null
        observedMediaId = ""
        observedLastStatus = null
        suppressStoppedFor = null
    }

    private enum class ActiveKind {
        NONE,
        URL,
        MIRROR,
    }

    companion object {
        private const val TAG = "LelinkReceiver"
        private const val MIRROR_AUDIO_SAMPLE_RATE = 44100
        private const val MIRROR_AUDIO_CHANNELS = 2
        private const val PROGRESS_INTERVAL_MS = 1500L
        private const val COMPLETION_TOLERANCE_MS = 1500L
    }
}
