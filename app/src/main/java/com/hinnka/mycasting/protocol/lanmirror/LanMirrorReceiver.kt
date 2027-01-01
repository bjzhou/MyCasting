package com.hinnka.mycasting.protocol.lanmirror

import android.content.Context
import android.util.Log
import com.hinnka.mycasting.core.bus.CastSessionManager
import com.hinnka.mycasting.core.bus.ProtocolReceiver
import com.hinnka.mycasting.core.media.ByteBufferPool
import com.hinnka.mycasting.core.media.MediaPipelineHost
import com.hinnka.mycasting.core.model.AppSettings
import com.hinnka.mycasting.core.model.AudioCodec
import com.hinnka.mycasting.core.model.CastProtocol
import com.hinnka.mycasting.core.model.CastSession
import com.hinnka.mycasting.core.model.MediaSource
import com.hinnka.mycasting.core.model.PlaybackCommand
import com.hinnka.mycasting.core.model.ProtocolState
import com.hinnka.mycasting.core.model.ProtocolStatus
import com.hinnka.mycasting.core.model.VideoCodec
import com.hinnka.mycasting.core.network.NetworkHelper
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.EOFException
import java.io.IOException
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketException
import java.net.SocketTimeoutException
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/**
 * Decoupled Annex-B video sink allowing [LanMirrorReceiver] to stream directly into
 * [MediaPipelineHost] in production and into an in-memory recording sink in JVM loopback tests.
 */
fun interface LanMirrorVideoSink {
    fun submitVideoAccessUnit(
        data: ByteArray,
        offset: Int,
        length: Int,
        ptsUs: Long,
        isAvcc: Boolean,
    )
}

/**
 * Production [LanMirrorVideoSink] bridging LAN Mirror frames to [MediaPipelineHost].
 */
class MediaPipelineLanMirrorSink(
    private val mediaPipeline: MediaPipelineHost,
) : LanMirrorVideoSink {
    override fun submitVideoAccessUnit(
        data: ByteArray,
        offset: Int,
        length: Int,
        ptsUs: Long,
        isAvcc: Boolean,
    ) {
        mediaPipeline.submitVideoAccessUnit(
            data = data,
            offset = offset,
            length = length,
            ptsUs = ptsUs,
            isAvcc = isAvcc,
        )
    }
}

/**
 * Optional PCM audio sink for LAN Mirror sessions when the sender streams system audio.
 */
interface LanMirrorAudioSink {
    fun ensureAudioStarted(sampleRate: Int, channels: Int)
    fun submitAudioPcm(data: ByteArray, offset: Int, length: Int)
    fun stopAudio()
}

class MediaPipelineLanMirrorAudioSink(
    private val mediaPipeline: MediaPipelineHost,
) : LanMirrorAudioSink {
    private val started = AtomicBoolean(false)

    override fun ensureAudioStarted(sampleRate: Int, channels: Int) {
        if (started.compareAndSet(false, true)) {
            mediaPipeline.configureAudioOnly(
                codec = AudioCodec.PCM,
                sampleRate = sampleRate,
                channels = channels,
            )
        }
    }

    override fun submitAudioPcm(data: ByteArray, offset: Int, length: Int) {
        mediaPipeline.submitAudioPcm(data, offset, length)
    }

    override fun stopAudio() {
        if (started.compareAndSet(true, false)) {
            mediaPipeline.audioPlayer.stop()
        }
    }
}

/**
 * TV-side **LAN Direct Video Mirroring Receiver (`CastProtocol.LAN_MIRROR`)** per
 * `docs/lan-mirror-protocol.md` (方案 2: Wi-Fi video-only TCP stream + phone Bluetooth A2DP audio
 * + TV compressed-frame [VideoSyncPacer]).
 */
class LanMirrorReceiver internal constructor(
    private val sessionManager: CastSessionManager,
    private val videoSink: LanMirrorVideoSink,
    private val bufferPool: ByteBufferPool,
    private val localIpv4Provider: () -> Inet4Address?,
    private val deviceIdProvider: () -> String,
    private val multicastLockAcquirer: (() -> Unit)? = null,
    private val preferredTcpPort: Int = LanMirrorDiscoveryServer.DEFAULT_TCP_PORT,
    private val udpDiscoveryPort: Int = LanMirrorDiscoveryServer.DEFAULT_UDP_DISCOVERY_PORT,
    private val tcpBindAddress: InetAddress? = null,
    private val enableDiscovery: Boolean = true,
    private val enableMdns: Boolean = true,
    private val pacerMaxFrames: Int = VideoSyncPacer.DEFAULT_MAX_FRAMES,
    private val pacerMaxBytes: Long = VideoSyncPacer.DEFAULT_MAX_BYTES,
    private val audioSink: LanMirrorAudioSink? = null,
) : ProtocolReceiver {

    constructor(
        @Suppress("unused") context: Context,
        sessionManager: CastSessionManager,
        networkHelper: NetworkHelper,
        mediaPipeline: MediaPipelineHost,
    ) : this(
        sessionManager = sessionManager,
        videoSink = MediaPipelineLanMirrorSink(mediaPipeline),
        bufferPool = mediaPipeline.bufferPool,
        localIpv4Provider = { networkHelper.getLocalIpv4Address() },
        deviceIdProvider = { deriveShortDeviceId(networkHelper.getDeviceUuid()) },
        multicastLockAcquirer = { networkHelper.acquireMulticastLock("MyCasting:LanMirrorMdns") },
        audioSink = MediaPipelineLanMirrorAudioSink(mediaPipeline),
    )

    override val protocol: CastProtocol = CastProtocol.LAN_MIRROR

    private val running = AtomicBoolean(false)
    override val isRunning: Boolean
        get() = running.get()

    private val lifecycleMutex = Mutex()
    private val clientLock = Any()

    @Volatile
    private var currentSettings: AppSettings = AppSettings()

    @Volatile
    private var serverSocket: ServerSocket? = null

    @Volatile
    private var acceptThread: Thread? = null

    @Volatile
    private var discoveryServer: LanMirrorDiscoveryServer? = null

    @Volatile
    private var syncPacer: VideoSyncPacer? = null

    @Volatile
    private var activeClient: ClientConnection? = null

    private val lastAutoIdrRequestNs = AtomicLong(Long.MIN_VALUE)

    val localTcpPort: Int
        get() = serverSocket?.localPort ?: -1

    val udpDiscoveryLocalPort: Int
        get() = discoveryServer?.udpLocalPort ?: -1

    val activeSyncDelayMs: Int
        get() = syncPacer?.delayMs ?: AppSettings.clampBtAudioSyncDelayMs(currentSettings.btAudioSyncDelayMs)

    override suspend fun start(settings: AppSettings) {
        lifecycleMutex.withLock {
            currentSettings = settings
            if (running.get()) return

            withContext(Dispatchers.IO) {
                try {
                    val srv = bindServerSocket(preferredTcpPort, tcpBindAddress)
                    serverSocket = srv

                    val pacer = VideoSyncPacer(
                        initialDelayMs = settings.btAudioSyncDelayMs,
                        maxFrames = pacerMaxFrames,
                        maxBytes = pacerMaxBytes,
                        bufferPool = bufferPool,
                        onKeyFrameNeeded = {
                            requestKeyFrameFromActiveClient()
                        },
                        onEmit = { data, offset, length, ptsUs ->
                            videoSink.submitVideoAccessUnit(
                                data = data,
                                offset = offset,
                                length = length,
                                ptsUs = ptsUs,
                                isAvcc = false,
                            )
                        },
                    )
                    syncPacer = pacer
                    running.set(true)

                    val thread = Thread({ acceptLoop(srv) }, "LanMirror-Accept-${srv.localPort}").apply {
                        isDaemon = true
                        start()
                    }
                    acceptThread = thread

                    val ipv4 = localIpv4Provider()
                    if (enableDiscovery) {
                        val discovery = LanMirrorDiscoveryServer(
                            deviceInfoProvider = ::buildCurrentDeviceInfo,
                            tcpPortProvider = { localTcpPort },
                            ipAddressProvider = { localIpv4Provider()?.hostAddress },
                            udpPort = udpDiscoveryPort,
                            udpBindAddress = tcpBindAddress,
                            enableMdns = enableMdns,
                        )
                        discoveryServer = discovery
                        if (enableMdns && ipv4 != null) {
                            runCatching { multicastLockAcquirer?.invoke() }
                        }
                        runCatching { discovery.start(ipv4) }
                            .onFailure { Log.w(TAG, "Discovery startup warning", it) }
                    }

                    publishReadyStatus(ipv4, srv.localPort)
                    Log.i(TAG, "LAN Mirror receiver listening on TCP :${srv.localPort}")
                } catch (e: Exception) {
                    Log.e(TAG, "Failed to start LanMirrorReceiver", e)
                    cleanupLocked()
                    sessionManager.updateProtocolStatus(
                        ProtocolStatus(
                            protocol = CastProtocol.LAN_MIRROR,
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
            if (!running.get() && serverSocket == null && discoveryServer == null) return
            withContext(Dispatchers.IO) {
                cleanupLocked()
            }
            sessionManager.updateProtocolStatus(
                ProtocolStatus(
                    protocol = CastProtocol.LAN_MIRROR,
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

            // Immediately update live Bluetooth A/V sync delay (even mid-cast!).
            syncPacer?.delayMs = settings.btAudioSyncDelayMs

            if (!running.get()) return

            val discoveryChanged = previous.deviceName != settings.deviceName ||
                previous.maxResolution != settings.maxResolution ||
                previous.maxFps != settings.maxFps

            if (discoveryChanged && enableDiscovery && enableMdns) {
                withContext(Dispatchers.IO) {
                    val ipv4 = localIpv4Provider()
                    if (ipv4 != null) {
                        runCatching { multicastLockAcquirer?.invoke() }
                    }
                    runCatching { discoveryServer?.updateMdnsAdvertisement(ipv4) }
                        .onFailure { Log.w(TAG, "Failed to re-advertise mDNS on settings change", it) }
                }
            }
        }
    }

    override suspend fun onNetworkChanged(ipAddress: String?) {
        lifecycleMutex.withLock {
            if (!running.get()) return
            withContext(Dispatchers.IO) {
                val resolvedIp = parseIpv4(ipAddress) ?: localIpv4Provider()
                if (enableDiscovery && enableMdns) {
                    if (resolvedIp != null) {
                        runCatching { multicastLockAcquirer?.invoke() }
                    }
                    runCatching { discoveryServer?.updateMdnsAdvertisement(resolvedIp) }
                        .onFailure { Log.w(TAG, "Failed to re-advertise mDNS on network change", it) }
                }
                val port = localTcpPort
                val active = activeClient
                if (active == null && port > 0) {
                    publishReadyStatus(resolvedIp, port)
                }
            }
        }
    }

    override suspend fun handleCommand(command: PlaybackCommand): Boolean {
        return when (command) {
            PlaybackCommand.RequestKeyFrame -> {
                val client = activeClient ?: return false
                lastAutoIdrRequestNs.set(System.nanoTime())
                withContext(Dispatchers.IO) {
                    client.sendRequestIdr()
                }
            }
            PlaybackCommand.Stop -> {
                disconnectActiveClient()
                true
            }
            else -> false
        }
    }

    override suspend fun disconnectActiveClient() {
        withContext(Dispatchers.IO) {
            val clientToClose: ClientConnection?
            synchronized(clientLock) {
                clientToClose = activeClient
                activeClient = null
            }
            syncPacer?.clear()
            audioSink?.stopAudio()
            if (clientToClose != null) {
                clientToClose.sendStopAndClose()
                sessionManager.endSession(clientToClose.sessionId)
            }
            if (running.get() && localTcpPort > 0) {
                publishReadyStatus(localIpv4Provider(), localTcpPort)
            }
        }
    }

    private fun bindServerSocket(preferredPort: Int, bindAddr: InetAddress?): ServerSocket {
        if (preferredPort > 0) {
            try {
                return ServerSocket().apply {
                    reuseAddress = true
                    bind(InetSocketAddress(bindAddr, preferredPort))
                }
            } catch (e: IOException) {
                Log.w(TAG, "Preferred TCP port $preferredPort busy; falling back to ephemeral port", e)
            }
        }
        return ServerSocket().apply {
            reuseAddress = true
            bind(InetSocketAddress(bindAddr, 0))
        }
    }

    private fun acceptLoop(srv: ServerSocket) {
        while (running.get() && !srv.isClosed) {
            val socket = try {
                srv.accept()
            } catch (_: SocketException) {
                break
            } catch (e: IOException) {
                if (running.get()) {
                    Log.w(TAG, "Accept error on LAN Mirror TCP server", e)
                }
                continue
            }

            val remoteAddr = socket.inetAddress?.hostAddress ?: "unknown"
            Thread(
                { handleIncomingSocket(socket) },
                "LanMirror-Client-$remoteAddr",
            ).apply {
                isDaemon = true
                start()
            }
        }
    }

    private fun handleIncomingSocket(socket: Socket) {
        try {
            socket.tcpNoDelay = true
            socket.keepAlive = true
            runCatching { socket.receiveBufferSize = CLIENT_RECEIVE_BUFFER_BYTES }
            socket.soTimeout = HELLO_TIMEOUT_MS
        } catch (e: Exception) {
            Log.w(TAG, "Failed configuring client socket options", e)
            runCatching { socket.close() }
            return
        }

        val input = BufferedInputStream(socket.getInputStream(), SOCKET_STREAM_BUFFER_BYTES)
        val output = BufferedOutputStream(socket.getOutputStream(), CONTROL_STREAM_BUFFER_BYTES)
        val readHeaderScratch = ByteArray(LanMirrorFrameCodec.HEADER_SIZE)
        val remoteIp = socket.inetAddress?.hostAddress.orEmpty()

        var connection: ClientConnection? = null
        try {
            // 1. Read and validate initial HELLO handshake packet.
            val firstFrame = LanMirrorFrameCodec.readFrame(input, readHeaderScratch)
            if (firstFrame == null || firstFrame.type != LanMirrorFrameCodec.TYPE_HELLO) {
                Log.w(TAG, "Closing connection from $remoteIp: expected initial HELLO")
                return
            }

            val hello = LanMirrorFrameCodec.parseHelloJson(firstFrame.payload)
            val validationError = validateHello(hello)
            val settingsSnapshot = currentSettings
            if (validationError != null) {
                Log.w(TAG, "Rejecting HELLO from $remoteIp: $validationError")
                val rejectPayload = LanMirrorFrameCodec.encodeHelloAckJson(
                    LanMirrorHelloAck(
                        ver = LanMirrorFrameCodec.PROTOCOL_VERSION,
                        accepted = false,
                        maxW = settingsSnapshot.maxResolution.width,
                        maxH = settingsSnapshot.maxResolution.height,
                        maxFps = settingsSnapshot.maxFps,
                        syncDelayMs = AppSettings.clampBtAudioSyncDelayMs(settingsSnapshot.btAudioSyncDelayMs),
                        reason = validationError,
                    ),
                )
                LanMirrorFrameCodec.writeFrame(
                    output = output,
                    type = LanMirrorFrameCodec.TYPE_HELLO_ACK,
                    ptsUs = 0L,
                    payload = rejectPayload,
                )
                return
            }

            // 2. Preempt any prior LAN Mirror client, activate CastSession, and reply HELLO_ACK.
            val sessionId = "lanmirror-${UUID.randomUUID()}"
            val clientName = hello.clientName.trim().ifEmpty { remoteIp.ifEmpty { "Android Phone" } }
            val mediaSource = buildRawStreamMedia(hello, settingsSnapshot)
            val conn = ClientConnection(
                sessionId = sessionId,
                clientName = clientName,
                socket = socket,
                output = output,
            )
            connection = conn

            val previousClient: ClientConnection?
            synchronized(clientLock) {
                if (!running.get()) return
                previousClient = activeClient
                activeClient = conn
            }
            lastAutoIdrRequestNs.set(Long.MIN_VALUE)
            sessionManager.startSession(
                CastSession(
                    sessionId = sessionId,
                    protocol = CastProtocol.LAN_MIRROR,
                    clientName = clientName,
                    clientAddress = remoteIp,
                    mediaSource = mediaSource,
                ),
            )
            sessionManager.updateProtocolStatus(
                ProtocolStatus(
                    protocol = CastProtocol.LAN_MIRROR,
                    state = ProtocolState.CONNECTED,
                    detail = "$clientName :$localTcpPort",
                    port = localTcpPort,
                ),
            )

            if (previousClient != null) {
                syncPacer?.clear()
                previousClient.sendStopAndClose()
            }

            conn.sendHelloAck(settingsSnapshot, accepted = true)
            socket.soTimeout = STREAM_READ_TIMEOUT_MS
            Log.i(
                TAG,
                "LAN Mirror session started: client='$clientName' ($remoteIp) " +
                    "${mediaSource.videoCodec} ${mediaSource.width}x${mediaSource.height}@${mediaSource.fps}fps",
            )

            // 3. Active streaming read loop.
            var audioStarted = false
            while (running.get() && !conn.isClosed && activeClient === conn) {
                val frame = try {
                    LanMirrorFrameCodec.readPooledFrame(input, bufferPool, readHeaderScratch)
                } catch (_: SocketTimeoutException) {
                    Log.w(TAG, "LAN Mirror client '$clientName' timed out (no PING/video)")
                    break
                } ?: break

                var ownershipTransferred = false
                try {
                    when (frame.type) {
                        LanMirrorFrameCodec.TYPE_VIDEO_CONFIG -> {
                            val pb = frame.pooledBuffer
                            val pacer = syncPacer
                            if (pb != null && frame.payloadLength > 0 && pacer != null && activeClient === conn) {
                                ownershipTransferred = true
                                pacer.submitPooled(
                                    pooledBuffer = pb,
                                    length = frame.payloadLength,
                                    ptsUs = frame.ptsUs,
                                    frameType = VideoSyncPacer.FrameType.CONFIG,
                                )
                            }
                        }

                        LanMirrorFrameCodec.TYPE_VIDEO_IDR -> {
                            val pb = frame.pooledBuffer
                            val pacer = syncPacer
                            if (pb != null && frame.payloadLength > 0 && pacer != null && activeClient === conn) {
                                ownershipTransferred = true
                                pacer.submitPooled(
                                    pooledBuffer = pb,
                                    length = frame.payloadLength,
                                    ptsUs = frame.ptsUs,
                                    frameType = VideoSyncPacer.FrameType.IDR,
                                )
                            }
                        }

                        LanMirrorFrameCodec.TYPE_VIDEO_FRAME -> {
                            val pb = frame.pooledBuffer
                            val pacer = syncPacer
                            if (pb != null && frame.payloadLength > 0 && pacer != null && activeClient === conn) {
                                ownershipTransferred = true
                                pacer.submitPooled(
                                    pooledBuffer = pb,
                                    length = frame.payloadLength,
                                    ptsUs = frame.ptsUs,
                                    frameType = VideoSyncPacer.FrameType.FRAME,
                                )
                            }
                        }

                        LanMirrorFrameCodec.TYPE_PING -> {
                            conn.sendPong(frame.ptsUs)
                        }

                        LanMirrorFrameCodec.TYPE_AUDIO_PCM -> {
                            val pb = frame.pooledBuffer
                            val sink = audioSink
                            if (pb != null && frame.payloadLength > 0 && sink != null && activeClient === conn) {
                                if (!audioStarted) {
                                    sink.ensureAudioStarted(AUDIO_SAMPLE_RATE, AUDIO_CHANNELS)
                                    audioStarted = true
                                }
                                val buf = pb.buffer
                                if (buf.hasArray()) {
                                    sink.submitAudioPcm(buf.array(), buf.arrayOffset(), frame.payloadLength)
                                } else {
                                    val copy = frame.payloadByteArrayCopy()
                                    sink.submitAudioPcm(copy, 0, copy.size)
                                }
                            }
                        }

                        LanMirrorFrameCodec.TYPE_HELLO -> {
                            // Dynamic mid-stream HELLO (e.g. phone rotated portrait <-> landscape).
                            val updatedHello = LanMirrorFrameCodec.parseHelloJson(frame.payloadByteArrayCopy())
                            val midError = validateHello(updatedHello)
                            val latestSettings = currentSettings
                            if (midError != null) {
                                Log.w(TAG, "Invalid mid-stream HELLO from '$clientName': $midError")
                                conn.sendHelloAck(latestSettings, accepted = false, reason = midError)
                                break
                            }
                            val updatedSource = buildRawStreamMedia(updatedHello, latestSettings)
                            syncPacer?.clear()
                            sessionManager.updateMediaSource(conn.sessionId, updatedSource)
                            audioSink?.stopAudio()
                            audioStarted = false
                            conn.sendHelloAck(latestSettings, accepted = true)
                            Log.i(
                                TAG,
                                "Mid-stream HELLO reconfigured '$clientName' to " +
                                    "${updatedSource.videoCodec} ${updatedSource.width}x${updatedSource.height}@${updatedSource.fps}fps",
                            )
                        }

                        LanMirrorFrameCodec.TYPE_STOP -> {
                            Log.i(TAG, "Received graceful STOP from '$clientName'")
                            break
                        }

                        else -> {
                            // Forward-compatible: unknown message types with valid header are skipped cleanly.
                            Log.d(TAG, "Ignoring unknown LAN Mirror message type=0x${frame.type.toString(16)}")
                        }
                    }
                } finally {
                    if (!ownershipTransferred) {
                        frame.release()
                    }
                }
            }
        } catch (_: EOFException) {
            Log.i(TAG, "LAN Mirror client $remoteIp disconnected (EOF)")
        } catch (e: LanMirrorProtocolException) {
            Log.w(TAG, "LAN Mirror protocol error from $remoteIp: ${e.message}")
        } catch (e: SocketException) {
            if (running.get() && connection?.isClosed != true) {
                Log.i(TAG, "LAN Mirror socket closed for $remoteIp: ${e.message}")
            }
        } catch (e: Exception) {
            if (running.get()) {
                Log.w(TAG, "Unexpected error in LAN Mirror client loop for $remoteIp", e)
            }
        } finally {
            val conn = connection
            if (conn != null) {
                var wasActive = false
                synchronized(clientLock) {
                    if (activeClient === conn) {
                        activeClient = null
                        wasActive = true
                    }
                }
                if (wasActive) {
                    syncPacer?.clear()
                    audioSink?.stopAudio()
                }
                conn.closeSilently()
                sessionManager.endSession(conn.sessionId)
                if (wasActive && running.get() && localTcpPort > 0) {
                    publishReadyStatus(localIpv4Provider(), localTcpPort)
                }
            } else {
                runCatching { socket.close() }
            }
        }
    }

    private fun validateHello(hello: LanMirrorHello): String? {
        if (hello.ver != LanMirrorFrameCodec.PROTOCOL_VERSION) {
            return "Unsupported protocol version: ${hello.ver}"
        }
        if (parseVideoCodec(hello.codec) == null) {
            return "Unsupported video codec: ${hello.codec}"
        }
        if (hello.width <= 0 || hello.height <= 0) {
            return "Invalid video dimensions: ${hello.width}x${hello.height}"
        }
        return null
    }

    private fun buildRawStreamMedia(hello: LanMirrorHello, settings: AppSettings): MediaSource.RawStreamMedia {
        val codec = parseVideoCodec(hello.codec) ?: VideoCodec.H264
        val width = hello.width.coerceIn(MIN_VIDEO_DIMENSION, MAX_VIDEO_DIMENSION)
        val height = hello.height.coerceIn(MIN_VIDEO_DIMENSION, MAX_VIDEO_DIMENSION)
        val fps = hello.fps.coerceIn(MIN_VIDEO_FPS, MAX_VIDEO_FPS)
        return MediaSource.RawStreamMedia(
            videoCodec = codec,
            width = width,
            height = height,
            fps = fps,
            audioCodec = null, // Video-only Wi-Fi stream; audio plays via phone Bluetooth A2DP
            lowLatency = settings.lowLatencyMode,
        )
    }

    private fun parseVideoCodec(codecName: String): VideoCodec? {
        return when (codecName.trim().lowercase()) {
            "h264", "avc" -> VideoCodec.H264
            "hevc", "h265" -> VideoCodec.HEVC
            else -> null
        }
    }

    private fun cleanupLocked() {
        running.set(false)

        val discovery = discoveryServer
        discoveryServer = null
        runCatching { discovery?.stop() }

        val active: ClientConnection?
        synchronized(clientLock) {
            active = activeClient
            activeClient = null
        }
        if (active != null) {
            active.sendStopAndClose()
            sessionManager.endSession(active.sessionId)
        }

        val pacer = syncPacer
        syncPacer = null
        runCatching { pacer?.stop() }

        val srv = serverSocket
        serverSocket = null
        runCatching { srv?.close() }

        val thread = acceptThread
        acceptThread = null
        if (thread != null && thread !== Thread.currentThread()) {
            thread.interrupt()
            runCatching { thread.join(STOP_JOIN_TIMEOUT_MS) }
        }
    }

    private fun buildCurrentDeviceInfo(): LanMirrorDeviceInfo {
        val settings = currentSettings
        return LanMirrorDeviceInfo(
            deviceId = deviceIdProvider(),
            deviceName = settings.deviceName,
            maxWidth = settings.maxResolution.width,
            maxHeight = settings.maxResolution.height,
            maxFps = settings.maxFps,
            codecs = LanMirrorDeviceInfo.DEFAULT_CODECS,
            audio = LanMirrorDiscoveryServer.AUDIO_MODE_BT,
        )
    }

    private fun publishReadyStatus(ipv4: Inet4Address?, port: Int) {
        val detail = if (ipv4 != null) {
            "LAN Mirror :$port"
        } else {
            "Listening :$port (waiting for network)"
        }
        sessionManager.updateProtocolStatus(
            ProtocolStatus(
                protocol = CastProtocol.LAN_MIRROR,
                state = ProtocolState.READY,
                detail = detail,
                port = port,
            ),
        )
    }

    private fun requestKeyFrameFromActiveClient() {
        val client = activeClient ?: return
        val nowNs = System.nanoTime()
        while (true) {
            val last = lastAutoIdrRequestNs.get()
            if (last != Long.MIN_VALUE && nowNs - last < MIN_AUTO_IDR_INTERVAL_NS) {
                return
            }
            if (lastAutoIdrRequestNs.compareAndSet(last, nowNs)) {
                break
            }
        }
        client.sendRequestIdr()
    }

    private fun parseIpv4(ipAddress: String?): Inet4Address? {
        if (ipAddress.isNullOrBlank()) return null
        return runCatching { InetAddress.getByName(ipAddress) as? Inet4Address }.getOrNull()
    }

    /**
     * Thread-safe serialized writer wrapper for an active TCP client connection.
     */
    private class ClientConnection(
        val sessionId: String,
        val clientName: String,
        private val socket: Socket,
        private val output: BufferedOutputStream,
    ) {
        private val writeLock = Any()
        private val writeHeaderScratch = ByteArray(LanMirrorFrameCodec.HEADER_SIZE)
        private val closed = AtomicBoolean(false)

        val isClosed: Boolean
            get() = closed.get() || socket.isClosed

        fun sendHelloAck(settings: AppSettings, accepted: Boolean, reason: String? = null) {
            val payload = LanMirrorFrameCodec.encodeHelloAckJson(
                LanMirrorHelloAck(
                    ver = LanMirrorFrameCodec.PROTOCOL_VERSION,
                    accepted = accepted,
                    maxW = settings.maxResolution.width,
                    maxH = settings.maxResolution.height,
                    maxFps = settings.maxFps,
                    syncDelayMs = AppSettings.clampBtAudioSyncDelayMs(settings.btAudioSyncDelayMs),
                    reason = reason,
                ),
            )
            synchronized(writeLock) {
                if (closed.get()) return
                LanMirrorFrameCodec.writeFrame(
                    output = output,
                    type = LanMirrorFrameCodec.TYPE_HELLO_ACK,
                    ptsUs = 0L,
                    payload = payload,
                    headerScratch = writeHeaderScratch,
                )
            }
        }

        fun sendPong(echoedPtsUs: Long) {
            synchronized(writeLock) {
                if (closed.get()) return
                LanMirrorFrameCodec.writeControlFrame(
                    output = output,
                    type = LanMirrorFrameCodec.TYPE_PONG,
                    ptsUs = echoedPtsUs,
                    headerScratch = writeHeaderScratch,
                )
            }
        }

        fun sendRequestIdr(): Boolean {
            synchronized(writeLock) {
                if (closed.get()) return false
                return runCatching {
                    LanMirrorFrameCodec.writeControlFrame(
                        output = output,
                        type = LanMirrorFrameCodec.TYPE_REQUEST_IDR,
                        ptsUs = 0L,
                        headerScratch = writeHeaderScratch,
                    )
                    true
                }.onFailure { err ->
                    Log.w(TAG, "Failed sending REQUEST_IDR to '$clientName'", err)
                }.getOrDefault(false)
            }
        }

        fun sendStopAndClose() {
            if (!closed.compareAndSet(false, true)) return
            synchronized(writeLock) {
                runCatching {
                    LanMirrorFrameCodec.writeControlFrame(
                        output = output,
                        type = LanMirrorFrameCodec.TYPE_STOP,
                        ptsUs = 0L,
                        headerScratch = writeHeaderScratch,
                    )
                }
            }
            runCatching { socket.close() }
        }

        fun closeSilently() {
            closed.set(true)
            runCatching { socket.close() }
        }
    }

    companion object {
        private const val TAG = "LanMirrorReceiver"

        const val CLIENT_RECEIVE_BUFFER_BYTES: Int = 1024 * 1024 // 1 MiB
        private const val SOCKET_STREAM_BUFFER_BYTES = 64 * 1024
        private const val CONTROL_STREAM_BUFFER_BYTES = 4 * 1024
        private const val HELLO_TIMEOUT_MS = 5_000
        private const val STREAM_READ_TIMEOUT_MS = 15_000
        private const val STOP_JOIN_TIMEOUT_MS = 500L

        private const val MIN_VIDEO_DIMENSION = 160
        private const val MAX_VIDEO_DIMENSION = 3840
        private const val MIN_VIDEO_FPS = 15
        private const val MAX_VIDEO_FPS = 60
        private const val MIN_AUTO_IDR_INTERVAL_NS = 500_000_000L // 500 ms
        private const val AUDIO_SAMPLE_RATE = 48_000
        private const val AUDIO_CHANNELS = 2

        internal fun deriveShortDeviceId(deviceUuid: String): String {
            val hex = deviceUuid.replace("-", "").lowercase()
            return hex.take(12).ifEmpty { "mycastingtv1" }
        }
    }
}
