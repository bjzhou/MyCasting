package com.hinnka.mycasting.protocol.airplay

import android.util.Log
import com.hinnka.mycasting.core.bus.CastSessionManager
import com.hinnka.mycasting.core.model.CastProtocol
import com.hinnka.mycasting.core.model.CastSession
import com.hinnka.mycasting.core.model.MediaSource
import com.hinnka.mycasting.core.model.PlaybackCommand
import com.hinnka.mycasting.core.model.PlaybackState
import com.hinnka.mycasting.core.model.PlaybackStatus
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.EOFException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketTimeoutException
import java.util.Locale
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Shared AirPlay `/info` and `/server-info` plist payload builder honoring [AirPlayDeviceInfo]
 * (including user-selected `AppSettings.maxResolution` and `AppSettings.maxFps`).
 */
object AirPlayInfoBuilder {

    fun buildServerInfoMap(info: AirPlayDeviceInfo): Map<String, Any?> {
        return linkedMapOf(
            "deviceid" to info.macAddress.uppercase(Locale.US),
            "features" to AirPlayMdnsAdvertiser.featuresLongFor(info),
            "macAddress" to info.macAddress.uppercase(Locale.US),
            "model" to AirPlayMdnsAdvertiser.MODEL,
            "osBuildVersion" to "12B435",
            "pk" to info.publicKey,
            "protovers" to "1.0",
            "srcvers" to AirPlayMdnsAdvertiser.SOURCE_VERSION,
            "vv" to AirPlayMdnsAdvertiser.VV.toInt(),
        )
    }

    fun buildInfoMap(info: AirPlayDeviceInfo): Map<String, Any?> {
        val safeFps = info.maxFps.coerceAtLeast(1)
        val display = linkedMapOf<String, Any?>(
            "features" to 14,
            "height" to info.maxHeight,
            "heightPhysical" to 0,
            "heightPixels" to info.maxHeight,
            "maxFPS" to safeFps,
            "overscanned" to false,
            "refreshRate" to (1.0 / safeFps.toDouble()),
            "rotation" to false,
            "uuid" to "e5f7a68d-7b0f-4305-984b-974f677a150b",
            "width" to info.maxWidth,
            "widthPhysical" to 0,
            "widthPixels" to info.maxWidth,
        )

        val audioFormats = listOf(
            linkedMapOf<String, Any?>(
                "audioInputFormats" to 0x03FFFFFC,
                "audioOutputFormats" to 0x03FFFFFC,
                "type" to 100,
            ),
            linkedMapOf<String, Any?>(
                "audioInputFormats" to 0x03FFFFFC,
                "audioOutputFormats" to 0x03FFFFFC,
                "type" to 101,
            ),
        )

        val audioLatencies = listOf(
            linkedMapOf<String, Any?>(
                "audioType" to "default",
                "inputLatencyMicros" to 0,
                "outputLatencyMicros" to 0,
                "type" to 100,
            ),
            linkedMapOf<String, Any?>(
                "audioType" to "default",
                "inputLatencyMicros" to 0,
                "outputLatencyMicros" to 0,
                "type" to 101,
            ),
        )

        return linkedMapOf(
            "audioFormats" to audioFormats,
            "audioLatencies" to audioLatencies,
            "deviceid" to info.macAddress.uppercase(Locale.US),
            "displays" to listOf(display),
            "features" to AirPlayMdnsAdvertiser.featuresLongFor(info),
            "keepAliveLowPower" to true,
            "keepAliveSendStatsAsBody" to true,
            "macAddress" to info.macAddress.uppercase(Locale.US),
            "model" to AirPlayMdnsAdvertiser.MODEL,
            "name" to info.deviceName,
            "pi" to info.deviceUuid,
            "pk" to info.publicKey,
            "sourceVersion" to AirPlayMdnsAdvertiser.SOURCE_VERSION,
            "statusFlags" to AirPlayMdnsAdvertiser.STATUS_FLAGS_INT,
            "vv" to AirPlayMdnsAdvertiser.VV.toInt(),
        )
    }

    fun buildStreamXmlMap(info: AirPlayDeviceInfo): Map<String, Any?> {
        val safeFps = info.maxFps.coerceAtLeast(1)
        return linkedMapOf(
            "height" to info.maxHeight,
            "overscanned" to false,
            "refreshRate" to (1.0 / safeFps.toDouble()),
            "version" to "150.33",
            "width" to info.maxWidth,
        )
    }
}

/**
 * AirPlay HTTP Media, Photo & Pairing Server (default TCP port 7000).
 *
 * Implements the AirPlay 1 HTTP endpoint surface:
 * - `GET /server-info`, `GET /info`
 * - `POST /reverse` (PTTH/1.0 `101 Switching Protocols` reverse event socket)
 * - `POST /play` (accepts BOTH `text/parameters` and `bplist00` / XML plist)
 * - `POST /rate?value=...`
 * - `GET /scrub` & `POST /scrub?position=...`
 * - `POST /stop`
 * - `GET /playback-info`
 * - `PUT /photo`
 * - `POST /volume?volume=...`
 * - `POST /pair-setup` & `POST /pair-verify`
 * - `POST /fp-setup` (via pluggable [FairPlayDecryptor])
 * - `POST /feedback`
 */
class AirPlayHttpServer(
    private val sessionManager: CastSessionManager,
    private val deviceInfoProvider: () -> AirPlayDeviceInfo,
    private val identityKeyPair: AirPlayCrypto.Ed25519KeyPair,
    private val fairPlayDecryptor: FairPlayDecryptor = NoOpFairPlayDecryptor(),
    private val preferredPort: Int = AirPlayMdnsAdvertiser.DEFAULT_AIRPLAY_PORT,
    private val bindAddress: InetAddress? = null,
    private val rtspHandlerFactory: ((Socket, AirPlayPairingSession, FairPlayDecryptor) -> AirPlayRtspMirrorServer.RtspSessionHandler)? = null,
    private val fairPlayDecryptorFactory: (() -> FairPlayDecryptor)? = null,
) {

    private val running = AtomicBoolean(false)
    private var serverSocket: ServerSocket? = null
    private var acceptThread: Thread? = null
    private var workerPool: ExecutorService? = null

    private val activeSockets = ConcurrentHashMap.newKeySet<Socket>()
    private val reverseEventSockets = ConcurrentHashMap<String, Socket>()
    private val photoCacheLock = Any()
    private val photoCache = object : LinkedHashMap<String, ByteArray>(MAX_CACHED_PHOTOS + 1, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, ByteArray>?): Boolean {
            return size > MAX_CACHED_PHOTOS
        }
    }

    @Volatile
    var activeHttpSessionId: String? = null
        private set

    @Volatile
    var pendingFractionalStartPosition: Double? = null
        private set

    val localPort: Int
        get() = serverSocket?.localPort ?: -1

    fun start(): Int {
        if (running.getAndSet(true)) return localPort

        val srv = bindServerSocket(preferredPort, bindAddress)
        serverSocket = srv
        workerPool = Executors.newCachedThreadPool { r ->
            Thread(r, "AirPlay-HttpWorker").apply { isDaemon = true }
        }

        acceptThread = Thread({ acceptLoop(srv) }, "AirPlay-HttpAccept-${srv.localPort}").apply {
            isDaemon = true
            start()
        }

        Log.i(TAG, "AirPlay HTTP server started on TCP port ${srv.localPort}")
        return srv.localPort
    }

    fun stop() {
        if (!running.getAndSet(false)) return
        disconnectActiveClients()
        runCatching { serverSocket?.close() }
        serverSocket = null
        acceptThread?.interrupt()
        acceptThread = null
        workerPool?.shutdownNow()
        workerPool = null
    }

    fun disconnectActiveClients() {
        val sid = activeHttpSessionId
        activeHttpSessionId = null
        pendingFractionalStartPosition = null
        if (sid != null) {
            pushReverseEvent(category = "video", state = "stopped", appleSessionId = null)
            sessionManager.endSession(sid)
        }
        reverseEventSockets.values.forEach { runCatching { it.close() } }
        reverseEventSockets.clear()
        synchronized(photoCacheLock) { photoCache.clear() }
        activeSockets.forEach { runCatching { it.close() } }
        activeSockets.clear()
    }

    /**
     * Pushes a PTTH reverse HTTP event (`POST /event HTTP/1.1` with XML plist body) to all
     * clients holding an upgraded `/reverse` event channel.
     */
    fun pushReverseEvent(category: String, state: String, appleSessionId: String? = null) {
        if (reverseEventSockets.isEmpty()) return
        val plistBody = PlistCodec.encodeXml(
            linkedMapOf(
                "category" to category,
                "state" to state,
            ),
        )
        val targets = if (appleSessionId != null) {
            reverseEventSockets[appleSessionId]?.let { listOf(appleSessionId to it) } ?: emptyList()
        } else {
            reverseEventSockets.entries.map { it.key to it.value }
        }

        for ((key, sock) in targets) {
            if (sock.isClosed) {
                reverseEventSockets.remove(key)
                continue
            }
            val headers = linkedMapOf(
                "Content-Type" to "text/x-apple-plist+xml",
                "X-Apple-Session-ID" to key,
            )
            runCatching {
                synchronized(sock) {
                    HttpRtspParser.writeReverseRequest(
                        output = sock.getOutputStream(),
                        method = "POST",
                        path = "/event",
                        headers = headers,
                        body = plistBody,
                    )
                }
            }.onFailure {
                reverseEventSockets.remove(key)
                activeSockets.remove(sock)
                runCatching { sock.close() }
            }
        }
    }

    private fun bindServerSocket(port: Int, address: InetAddress?): ServerSocket {
        if (port > 0) {
            val bound = runCatching {
                ServerSocket().apply {
                    reuseAddress = true
                    bind(InetSocketAddress(address, port), 16)
                }
            }.getOrNull()
            if (bound != null) return bound
        }
        return ServerSocket().apply {
            reuseAddress = true
            bind(InetSocketAddress(address, 0), 16)
        }
    }

    private fun acceptLoop(srv: ServerSocket) {
        while (running.get()) {
            try {
                val client = srv.accept()
                client.tcpNoDelay = true
                client.keepAlive = true
                client.soTimeout = CLIENT_IDLE_TIMEOUT_MS
                activeSockets.add(client)
                workerPool?.execute { handleClientConnection(client) }
            } catch (e: Exception) {
                if (running.get()) {
                    Log.w(TAG, "HTTP accept error", e)
                }
            }
        }
    }

    private fun handleClientConnection(socket: Socket) {
        val pairingSession = AirPlayPairingSession(identityKeyPair)
        val connectionFairPlay = fairPlayDecryptorFactory?.invoke() ?: fairPlayDecryptor
        val ownsFairPlayInstance = fairPlayDecryptorFactory != null
        var rtspHandler: AirPlayRtspMirrorServer.RtspSessionHandler? = null
        var upgradedToReverse = false
        try {
            val input = BufferedInputStream(socket.getInputStream(), 16 * 1024)
            val output = BufferedOutputStream(socket.getOutputStream(), 16 * 1024)

            while (running.get() && !socket.isClosed) {
                val req = try {
                    HttpRtspParser.readRequest(input, output) ?: break
                } catch (_: SocketTimeoutException) {
                    // Keep persistent AirPlay HTTP/RTSP control connections alive while paused/idle
                    continue
                } catch (_: EOFException) {
                    break
                }

                val isReverse = req.method.equals("POST", ignoreCase = true) && req.path == "/reverse"
                val isRtsp = req.version.startsWith("RTSP", ignoreCase = true)
                val responseVersion = if (isRtsp) "RTSP/1.0" else "HTTP/1.1"

                val rawResponse = dispatchRequest(
                    req = req,
                    socket = socket,
                    pairingSession = pairingSession,
                    connectionFairPlay = connectionFairPlay,
                    rtspHandlerProvider = {
                        rtspHandler ?: rtspHandlerFactory?.invoke(socket, pairingSession, connectionFairPlay)?.also {
                            rtspHandler = it
                        }
                    },
                )
                val response = if (rawResponse.version == responseVersion) {
                    rawResponse
                } else {
                    rawResponse.copy(version = responseVersion)
                }

                req.cseq?.let { response.headers.putIfAbsent("CSeq", it) }
                if (isRtsp) {
                    response.headers.putIfAbsent("Server", "AirTunes/${AirPlayMdnsAdvertiser.SOURCE_VERSION}")
                }

                HttpRtspParser.writeResponse(output, response)

                if (isReverse && response.statusCode == 101) {
                    upgradedToReverse = true
                    val appleSid = req.header("X-Apple-Session-ID") ?: UUID.randomUUID().toString()
                    socket.soTimeout = 0 // Hold open indefinitely for reverse event pushes
                    reverseEventSockets.put(appleSid, socket)?.let { old ->
                        if (old !== socket) {
                            activeSockets.remove(old)
                            runCatching { old.close() }
                        }
                    }
                    // Keep socket alive; exit request-reading loop without closing socket
                    return
                }

                val connHeader = req.header("Connection")?.lowercase(Locale.US)
                if (connHeader == "close") break
            }
        } catch (e: Exception) {
            if (running.get()) {
                Log.d(TAG, "HTTP client connection closed: ${e.message}")
            }
        } finally {
            if (!upgradedToReverse) {
                rtspHandler?.teardownAll()
                if (ownsFairPlayInstance) {
                    runCatching { connectionFairPlay.reset() }
                }
                activeSockets.remove(socket)
                runCatching { socket.close() }
            }
        }
    }

    private fun dispatchRequest(
        req: HttpRtspParser.MessageRequest,
        socket: Socket,
        pairingSession: AirPlayPairingSession,
        connectionFairPlay: FairPlayDecryptor,
        rtspHandlerProvider: () -> AirPlayRtspMirrorServer.RtspSessionHandler?,
    ): HttpRtspParser.MessageResponse {
        val method = req.method.uppercase(Locale.US)
        val path = req.path

        return when {
            method == "GET" && path == "/server-info" -> handleServerInfo()
            method == "GET" && path == "/info" -> handleInfo(req)
            method == "GET" && path == "/stream.xml" -> handleStreamXml()
            method == "POST" && path == "/reverse" -> handleReverse()
            method == "POST" && path == "/play" -> handlePlay(req, socket)
            method == "POST" && path == "/rate" -> handleRate(req)
            method == "GET" && path == "/scrub" -> handleGetScrub()
            method == "POST" && path == "/scrub" -> handlePostScrub(req)
            method == "POST" && path == "/stop" -> handleStop()
            method == "GET" && path == "/playback-info" -> handlePlaybackInfo()
            method == "PUT" && path == "/photo" -> handlePhoto(req, socket)
            method == "POST" && path == "/volume" -> handleVolume(req)
            method == "POST" && path == "/pair-setup" -> handlePairSetup(req, pairingSession)
            method == "POST" && path == "/pair-verify" -> handlePairVerify(req, pairingSession)
            method == "POST" && (path == "/fp-setup" || path == "/fp-setup2") -> handleFpSetup(req, connectionFairPlay)
            method == "POST" && path == "/feedback" -> handleFeedback(req)
            method == "POST" && path == "/action" -> handleAction(req)
            method == "POST" && path == "/authorize" -> HttpRtspParser.MessageResponse(statusCode = 200)
            method == "GET" && path == "/slideshow-features" -> handleSlideshowFeatures()
            (method == "PUT" && path == "/setProperty") || (method == "POST" && path == "/getProperty") -> {
                okBinaryPlist(linkedMapOf("errorCode" to 0))
            }
            method in RTSP_METHODS -> {
                val delegated = rtspHandlerProvider()
                if (delegated != null) {
                    delegated.handleRequest(req)
                } else {
                    handleFallbackRtsp(method)
                }
            }
            else -> HttpRtspParser.MessageResponse(
                statusCode = 404,
                headers = linkedMapOf("Content-Type" to "text/plain"),
                body = "Not Found: $method $path".toByteArray(Charsets.UTF_8),
            )
        }
    }

    private fun handleFallbackRtsp(method: String): HttpRtspParser.MessageResponse {
        return when (method) {
            "OPTIONS" -> HttpRtspParser.MessageResponse(
                version = "RTSP/1.0",
                statusCode = 200,
                headers = linkedMapOf("Public" to AirPlayRtspMirrorServer.PUBLIC_METHODS),
            )
            "GET_PARAMETER" -> HttpRtspParser.MessageResponse(
                version = "RTSP/1.0",
                statusCode = 200,
                headers = linkedMapOf("Content-Type" to "text/parameters"),
                body = "volume: 0.000000\r\n".toByteArray(Charsets.UTF_8),
            )
            "RECORD" -> HttpRtspParser.MessageResponse(
                version = "RTSP/1.0",
                statusCode = 200,
                headers = linkedMapOf("Audio-Latency" to "11025"),
            )
            else -> HttpRtspParser.MessageResponse(version = "RTSP/1.0", statusCode = 200)
        }
    }

    private fun handleStreamXml(): HttpRtspParser.MessageResponse {
        val body = PlistCodec.encodeXml(AirPlayInfoBuilder.buildStreamXmlMap(deviceInfoProvider()))
        return HttpRtspParser.MessageResponse(
            statusCode = 200,
            headers = linkedMapOf("Content-Type" to "text/x-apple-plist+xml"),
            body = body,
        )
    }

    private fun handleAction(req: HttpRtspParser.MessageRequest): HttpRtspParser.MessageResponse {
        return if (req.contentType?.contains("binary-plist", ignoreCase = true) == true ||
            PlistCodec.isBinaryPlist(req.body)
        ) {
            okBinaryPlist(emptyMap())
        } else {
            HttpRtspParser.MessageResponse(statusCode = 200)
        }
    }

    private fun handleServerInfo(): HttpRtspParser.MessageResponse {
        val body = PlistCodec.encodeXml(AirPlayInfoBuilder.buildServerInfoMap(deviceInfoProvider()))
        return HttpRtspParser.MessageResponse(
            statusCode = 200,
            headers = linkedMapOf("Content-Type" to "text/x-apple-plist+xml"),
            body = body,
        )
    }

    private fun handleInfo(req: HttpRtspParser.MessageRequest): HttpRtspParser.MessageResponse {
        val infoMap = AirPlayInfoBuilder.buildInfoMap(deviceInfoProvider())
        val accept = req.header("Accept")?.lowercase(Locale.US).orEmpty()
        return if (accept.contains("xml")) {
            HttpRtspParser.MessageResponse(
                statusCode = 200,
                headers = linkedMapOf("Content-Type" to "text/x-apple-plist+xml"),
                body = PlistCodec.encodeXml(infoMap),
            )
        } else {
            okBinaryPlist(infoMap)
        }
    }

    private fun handleReverse(): HttpRtspParser.MessageResponse {
        return HttpRtspParser.MessageResponse(
            statusCode = 101,
            reasonPhrase = "Switching Protocols",
            headers = linkedMapOf(
                "Upgrade" to "PTTH/1.0",
                "Connection" to "Upgrade",
            ),
        )
    }

    private fun handlePlay(
        req: HttpRtspParser.MessageRequest,
        socket: Socket,
    ): HttpRtspParser.MessageResponse {
        val params = PlistCodec.parseMapAuto(req.body, req.contentType)
        val contentLocation = findCaseInsensitive(params, "Content-Location", "url", "location")
            ?.toString()?.trim()

        if (contentLocation.isNullOrEmpty()) {
            return HttpRtspParser.MessageResponse(
                statusCode = 400,
                headers = linkedMapOf("Content-Type" to "text/plain"),
                body = "Missing Content-Location".toByteArray(Charsets.UTF_8),
            )
        }

        val startPosSecRaw = findCaseInsensitive(params, "Start-Position-Seconds")?.toDoubleOrNullSafe()
        val startPosRaw = findCaseInsensitive(params, "Start-Position")?.toDoubleOrNullSafe()
        val startPositionMs: Long
        if (startPosSecRaw != null && startPosSecRaw >= 0.0) {
            startPositionMs = (startPosSecRaw * 1000.0).toLong()
            pendingFractionalStartPosition = null
        } else if (startPosRaw != null && startPosRaw > 1.0) {
            startPositionMs = (startPosRaw * 1000.0).toLong()
            pendingFractionalStartPosition = null
        } else if (startPosRaw != null && startPosRaw > 0.0) {
            // Fractional AirPlay 1 Start-Position in (0.0, 1.0]; resolved once media duration is known
            startPositionMs = 0L
            pendingFractionalStartPosition = startPosRaw.coerceIn(0.0, 1.0)
        } else {
            startPositionMs = 0L
            pendingFractionalStartPosition = null
        }

        val customHeaders = LinkedHashMap<String, String>()
        req.header("User-Agent")?.let { ua ->
            if (!ua.startsWith("MediaControl", ignoreCase = true) && !ua.startsWith("AirPlay", ignoreCase = true)) {
                customHeaders["User-Agent"] = ua
            }
        }
        val extraHeaders = findCaseInsensitive(params, "httpHeaders", "headers") as? Map<*, *>
        extraHeaders?.forEach { (k, v) ->
            val key = k?.toString()?.trim()
            val value = v?.toString()?.trim()
            if (!key.isNullOrEmpty() && value != null) {
                customHeaders[key] = value
            }
        }

        val clientIp = socket.inetAddress?.hostAddress.orEmpty()
        val clientName = req.header("X-Apple-Client-Name")
            ?: req.header("X-Apple-Device-Name")
            ?: req.header("X-Apple-Device-ID")?.let { "AirPlay ($it)" }
            ?: if (clientIp.isNotEmpty()) "AirPlay ($clientIp)" else "AirPlay Client"
        val title = findCaseInsensitive(params, "title", "Title")?.toString().orEmpty()
        val sessionId = req.header("X-Apple-Session-ID") ?: "airplay-http-${UUID.randomUUID()}"

        val session = CastSession(
            sessionId = sessionId,
            protocol = CastProtocol.AIRPLAY,
            clientName = clientName,
            clientAddress = clientIp,
            mediaSource = MediaSource.UrlMedia(
                url = contentLocation,
                title = title,
                headers = customHeaders,
                startPositionMs = startPositionMs,
            ),
            playbackState = PlaybackState(status = PlaybackStatus.BUFFERING),
        )

        activeHttpSessionId = sessionId
        sessionManager.startSession(session)
        pushReverseEvent(category = "video", state = "loading", appleSessionId = req.header("X-Apple-Session-ID"))

        return HttpRtspParser.MessageResponse(statusCode = 200)
    }

    private fun handleRate(req: HttpRtspParser.MessageRequest): HttpRtspParser.MessageResponse {
        val valueStr = req.queryParams["value"]
            ?: PlistCodec.parseTextParameters(String(req.body, Charsets.UTF_8))["value"]
        val rate = valueStr?.toFloatOrNull()
            ?: return HttpRtspParser.MessageResponse(statusCode = 400)

        if (rate <= 0f) {
            sessionManager.dispatchCommand(PlaybackCommand.Pause)
            pushReverseEvent(category = "video", state = "paused")
        } else {
            sessionManager.dispatchCommand(PlaybackCommand.Play)
            if (rate != 1.0f) {
                sessionManager.dispatchCommand(PlaybackCommand.SetPlaybackSpeed(rate))
            }
            pushReverseEvent(category = "video", state = "playing")
        }
        return HttpRtspParser.MessageResponse(statusCode = 200)
    }

    private fun handleGetScrub(): HttpRtspParser.MessageResponse {
        val playback = sessionManager.state.value.activeSession?.playbackState ?: PlaybackState()
        val durationSec = playback.durationMs / 1000.0
        val positionSec = playback.positionMs / 1000.0
        val body = String.format(
            Locale.US,
            "duration: %.6f\nposition: %.6f\n",
            durationSec,
            positionSec,
        ).toByteArray(Charsets.UTF_8)
        return HttpRtspParser.MessageResponse(
            statusCode = 200,
            headers = linkedMapOf("Content-Type" to "text/parameters"),
            body = body,
        )
    }

    private fun handlePostScrub(req: HttpRtspParser.MessageRequest): HttpRtspParser.MessageResponse {
        val posStr = req.queryParams["position"]
            ?: PlistCodec.parseTextParameters(String(req.body, Charsets.UTF_8))["position"]
        val posSec = posStr?.toDoubleOrNull()
            ?: return HttpRtspParser.MessageResponse(statusCode = 400)

        val posMs = (posSec * 1000.0).toLong().coerceAtLeast(0L)
        pendingFractionalStartPosition = null
        sessionManager.dispatchCommand(PlaybackCommand.SeekTo(posMs))
        return HttpRtspParser.MessageResponse(statusCode = 200)
    }

    private fun handleStop(): HttpRtspParser.MessageResponse {
        val sid = activeHttpSessionId
        activeHttpSessionId = null
        pendingFractionalStartPosition = null
        pushReverseEvent(category = "video", state = "stopped")
        if (sid != null) {
            // End session directly (MediaPipelineHost stops playback cleanly via lifecycle callback)
            // without closing the current HTTP socket before the 200 OK response is flushed.
            sessionManager.endSession(sid)
        } else {
            val active = sessionManager.state.value.activeSession
            if (active != null && active.protocol == CastProtocol.AIRPLAY) {
                sessionManager.endSession(active.sessionId)
            }
        }
        return HttpRtspParser.MessageResponse(statusCode = 200)
    }

    private fun handlePlaybackInfo(): HttpRtspParser.MessageResponse {
        val activeSession = sessionManager.state.value.activeSession
        val playback = activeSession?.playbackState ?: PlaybackState()

        // Resolve deferred fractional start position once player reports total duration
        val pendingFrac = pendingFractionalStartPosition
        if (pendingFrac != null && playback.durationMs > 0L && activeSession?.sessionId == activeHttpSessionId) {
            pendingFractionalStartPosition = null
            val targetMs = (playback.durationMs * pendingFrac).toLong().coerceIn(0L, playback.durationMs)
            sessionManager.dispatchCommand(PlaybackCommand.SeekTo(targetMs))
        }

        val durationSec = playback.durationMs / 1000.0
        val positionSec = playback.positionMs / 1000.0
        val bufferedSec = playback.bufferedPositionMs.coerceAtLeast(playback.positionMs) / 1000.0
        val isPlaying = playback.status == PlaybackStatus.PLAYING
        val isPaused = playback.status == PlaybackStatus.PAUSED
        val isBuffering = playback.status == PlaybackStatus.BUFFERING
        val ready = playback.status != PlaybackStatus.IDLE && playback.status != PlaybackStatus.ERROR
        val bufferFull = playback.durationMs > 0L && playback.bufferedPositionMs >= playback.durationMs
        val rate = if (isPlaying) playback.playbackSpeed.toDouble() else 0.0

        val loadedRanges = if (bufferedSec > 0.0) {
            listOf(linkedMapOf("duration" to bufferedSec, "start" to 0.0))
        } else {
            emptyList<Map<String, Any?>>()
        }
        val seekableRanges = if (durationSec > 0.0) {
            listOf(linkedMapOf("duration" to durationSec, "start" to 0.0))
        } else {
            emptyList<Map<String, Any?>>()
        }

        val info = linkedMapOf<String, Any?>(
            "duration" to durationSec,
            "loadedTimeRanges" to loadedRanges,
            "playbackBufferEmpty" to isBuffering,
            "playbackBufferFull" to bufferFull,
            "playbackLikelyToKeepUp" to (isPlaying || isPaused),
            "position" to positionSec,
            "rate" to rate,
            "readyToPlay" to ready,
            "seekableTimeRanges" to seekableRanges,
        )

        return HttpRtspParser.MessageResponse(
            statusCode = 200,
            headers = linkedMapOf("Content-Type" to "text/x-apple-plist+xml"),
            body = PlistCodec.encodeXml(info),
        )
    }

    private fun handlePhoto(
        req: HttpRtspParser.MessageRequest,
        socket: Socket,
    ): HttpRtspParser.MessageResponse {
        val assetKey = req.header("X-Apple-AssetKey")
        val assetAction = req.header("X-Apple-AssetAction")?.trim()?.lowercase(Locale.US)

        if (assetAction == "cacheonly") {
            if (!assetKey.isNullOrEmpty() && req.body.isNotEmpty()) {
                synchronized(photoCacheLock) {
                    photoCache[assetKey] = req.body
                }
            }
            return HttpRtspParser.MessageResponse(statusCode = 200)
        }

        val imageBytes = if (assetAction == "displaycached") {
            val cached = if (!assetKey.isNullOrEmpty()) {
                synchronized(photoCacheLock) { photoCache[assetKey] }
            } else {
                null
            }
            if (cached == null) {
                return HttpRtspParser.MessageResponse(statusCode = 412)
            }
            cached
        } else {
            if (req.body.isEmpty()) {
                return HttpRtspParser.MessageResponse(statusCode = 200)
            }
            if (!assetKey.isNullOrEmpty()) {
                synchronized(photoCacheLock) {
                    photoCache[assetKey] = req.body
                }
            }
            req.body
        }

        val mimeType = detectImageMimeType(imageBytes)
        val photoSource = MediaSource.PhotoMedia(
            imageBytes = imageBytes,
            mimeType = mimeType,
            title = assetKey ?: "AirPlay Photo",
            assetKey = assetKey,
        )

        val currentActive = sessionManager.state.value.activeSession
        val existingSid = activeHttpSessionId
        if (existingSid != null &&
            currentActive != null &&
            currentActive.sessionId == existingSid &&
            currentActive.mediaSource is MediaSource.PhotoMedia
        ) {
            sessionManager.updateMediaSource(existingSid, photoSource)
        } else {
            val clientIp = socket.inetAddress?.hostAddress.orEmpty()
            val clientName = req.header("X-Apple-Client-Name")
                ?: req.header("X-Apple-Device-Name")
                ?: if (clientIp.isNotEmpty()) "AirPlay ($clientIp)" else "AirPlay Photo"
            val sid = req.header("X-Apple-Session-ID") ?: "airplay-photo-${UUID.randomUUID()}"
            activeHttpSessionId = sid
            sessionManager.startSession(
                CastSession(
                    sessionId = sid,
                    protocol = CastProtocol.AIRPLAY,
                    clientName = clientName,
                    clientAddress = clientIp,
                    mediaSource = photoSource,
                    playbackState = PlaybackState(status = PlaybackStatus.PLAYING),
                ),
            )
        }
        pushReverseEvent(category = "photo", state = "playing")
        return HttpRtspParser.MessageResponse(statusCode = 200)
    }

    private fun handleVolume(req: HttpRtspParser.MessageRequest): HttpRtspParser.MessageResponse {
        val volStr = req.queryParams["volume"]
            ?: PlistCodec.parseTextParameters(String(req.body, Charsets.UTF_8))["volume"]
        val raw = volStr?.toFloatOrNull()
            ?: return HttpRtspParser.MessageResponse(statusCode = 400)

        val normalized = if (raw < 0f) {
            // Handle RAOP dB scale (-144 = mute, -30..0 dB)
            if (raw <= -144f) 0f else ((raw + 30f) / 30f).coerceIn(0f, 1f)
        } else {
            raw.coerceIn(0f, 1f)
        }

        sessionManager.dispatchCommand(PlaybackCommand.SetVolume(normalized))
        return HttpRtspParser.MessageResponse(statusCode = 200)
    }

    private fun handlePairSetup(
        req: HttpRtspParser.MessageRequest,
        pairingSession: AirPlayPairingSession,
    ): HttpRtspParser.MessageResponse {
        val responseKey = pairingSession.handlePairSetup(req.body)
        return HttpRtspParser.MessageResponse(
            statusCode = 200,
            headers = linkedMapOf("Content-Type" to "application/octet-stream"),
            body = responseKey,
        )
    }

    private fun handlePairVerify(
        req: HttpRtspParser.MessageRequest,
        pairingSession: AirPlayPairingSession,
    ): HttpRtspParser.MessageResponse {
        return when (val result = pairingSession.handlePairVerify(req.body)) {
            is AirPlayPairingSession.VerifyResult.Success -> HttpRtspParser.MessageResponse(
                statusCode = 200,
                headers = linkedMapOf("Content-Type" to "application/octet-stream"),
                body = result.responseBody,
            )
            is AirPlayPairingSession.VerifyResult.Error -> HttpRtspParser.MessageResponse(
                statusCode = result.statusCode,
                headers = linkedMapOf("Content-Type" to "text/plain"),
                body = result.message.toByteArray(Charsets.UTF_8),
            )
        }
    }

    private fun handleFpSetup(
        req: HttpRtspParser.MessageRequest,
        decryptor: FairPlayDecryptor,
    ): HttpRtspParser.MessageResponse {
        val reply = decryptor.handleFpSetup(req.body)
        return if (reply != null) {
            HttpRtspParser.MessageResponse(
                statusCode = 200,
                headers = linkedMapOf("Content-Type" to "application/octet-stream"),
                body = reply,
            )
        } else {
            HttpRtspParser.MessageResponse(
                statusCode = 501,
                headers = linkedMapOf("X-AirPlay-FairPlay" to "unsupported"),
            )
        }
    }

    private fun handleFeedback(req: HttpRtspParser.MessageRequest): HttpRtspParser.MessageResponse {
        return if (req.contentType?.contains("binary-plist", ignoreCase = true) == true) {
            okBinaryPlist(emptyMap())
        } else {
            HttpRtspParser.MessageResponse(statusCode = 200)
        }
    }

    private fun handleSlideshowFeatures(): HttpRtspParser.MessageResponse {
        val features = linkedMapOf(
            "themes" to listOf(
                linkedMapOf("key" to "Classic", "name" to "Classic"),
            ),
        )
        return HttpRtspParser.MessageResponse(
            statusCode = 200,
            headers = linkedMapOf("Content-Type" to "text/x-apple-plist+xml"),
            body = PlistCodec.encodeXml(features),
        )
    }

    private fun okBinaryPlist(map: Map<String, Any?>): HttpRtspParser.MessageResponse {
        return HttpRtspParser.MessageResponse(
            statusCode = 200,
            headers = linkedMapOf("Content-Type" to "application/x-apple-binary-plist"),
            body = PlistCodec.encodeBinary(map),
        )
    }

    companion object {
        private const val TAG = "AirPlayHttpServer"
        private const val CLIENT_IDLE_TIMEOUT_MS = 60_000
        private const val MAX_CACHED_PHOTOS = 8

        private val RTSP_METHODS = setOf(
            "OPTIONS",
            "ANNOUNCE",
            "SETUP",
            "RECORD",
            "PAUSE",
            "SET_PARAMETER",
            "GET_PARAMETER",
            "FLUSH",
            "TEARDOWN",
        )

        fun detectImageMimeType(bytes: ByteArray): String {
            if (bytes.size >= 8 &&
                bytes[0] == 0x89.toByte() &&
                bytes[1] == 0x50.toByte() &&
                bytes[2] == 0x4E.toByte() &&
                bytes[3] == 0x47.toByte()
            ) {
                return "image/png"
            }
            if (bytes.size >= 12 &&
                bytes[4] == 'f'.code.toByte() &&
                bytes[5] == 't'.code.toByte() &&
                bytes[6] == 'y'.code.toByte() &&
                bytes[7] == 'p'.code.toByte()
            ) {
                return "image/heic"
            }
            if (bytes.size >= 4 &&
                bytes[0] == 'R'.code.toByte() &&
                bytes[1] == 'I'.code.toByte() &&
                bytes[2] == 'F'.code.toByte() &&
                bytes[3] == 'F'.code.toByte()
            ) {
                return "image/webp"
            }
            return "image/jpeg"
        }

        private fun findCaseInsensitive(map: Map<String, Any?>, vararg keys: String): Any? {
            for (target in keys) {
                map[target]?.let { return it }
                for ((k, v) in map) {
                    if (k.equals(target, ignoreCase = true)) return v
                }
            }
            return null
        }

        private fun Any.toDoubleOrNullSafe(): Double? = when (this) {
            is Number -> this.toDouble()
            is String -> this.trim().toDoubleOrNull()
            else -> null
        }
    }
}
