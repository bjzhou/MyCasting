package com.hinnka.mycasting.protocol.airplay

import android.util.Log
import com.hinnka.mycasting.core.bus.CastSessionManager
import com.hinnka.mycasting.core.media.ByteBufferPool
import com.hinnka.mycasting.core.model.AudioCodec
import com.hinnka.mycasting.core.model.CastProtocol
import com.hinnka.mycasting.core.model.CastSession
import com.hinnka.mycasting.core.model.MediaSource
import com.hinnka.mycasting.core.model.PlaybackCommand
import com.hinnka.mycasting.core.model.PlaybackState
import com.hinnka.mycasting.core.model.PlaybackStatus
import com.hinnka.mycasting.core.model.VideoCodec
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.EOFException
import java.net.DatagramPacket
import java.net.DatagramSocket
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
 * AirPlay Screen Mirroring & RAOP Audio RTSP/1.0 Server (default TCP port 5000).
 *
 * Handles:
 * - `OPTIONS`
 * - `GET /info`
 * - `POST /pair-setup` & `POST /pair-verify`
 * - `POST /fp-setup` (via pluggable [FairPlayDecryptor])
 * - `ANNOUNCE` (classic RAOP SDP parsing)
 * - `SETUP` (both mirroring binary plist Phase 1 / video stream 110 / audio stream 96 and classic RAOP Transport header)
 * - `RECORD`
 * - `SET_PARAMETER` (volume dB, progress, metadata) & `GET_PARAMETER`
 * - `FLUSH`
 * - `POST /feedback` (keepalive)
 * - `TEARDOWN`
 */
class AirPlayRtspMirrorServer(
    private val sessionManager: CastSessionManager,
    private val deviceInfoProvider: () -> AirPlayDeviceInfo,
    private val identityKeyPair: AirPlayCrypto.Ed25519KeyPair,
    private val videoSinkFactory: () -> AirPlayVideoSink,
    private val audioSinkFactory: () -> AirPlayAudioSink,
    private val bufferPool: ByteBufferPool = ByteBufferPool(),
    private val fairPlayDecryptor: FairPlayDecryptor = NoOpFairPlayDecryptor(),
    private val preferredPort: Int = AirPlayMdnsAdvertiser.DEFAULT_RAOP_PORT,
    private val bindAddress: InetAddress? = null,
    private val fairPlayDecryptorFactory: (() -> FairPlayDecryptor)? = null,
) {

    private val running = AtomicBoolean(false)
    private var serverSocket: ServerSocket? = null
    private var acceptThread: Thread? = null
    private var workerPool: ExecutorService? = null

    private val activeConnections = ConcurrentHashMap.newKeySet<RtspClientSession>()

    val localPort: Int
        get() = serverSocket?.localPort ?: -1

    fun start(): Int {
        if (running.getAndSet(true)) return localPort

        val srv = bindRaopServerSocket(preferredPort, bindAddress)
        serverSocket = srv
        workerPool = Executors.newCachedThreadPool { r ->
            Thread(r, "AirPlay-RtspWorker").apply { isDaemon = true }
        }

        acceptThread = Thread({ acceptLoop(srv) }, "AirPlay-RtspAccept-${srv.localPort}").apply {
            isDaemon = true
            start()
        }

        Log.i(TAG, "AirPlay RTSP/RAOP server started on TCP port ${srv.localPort}")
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
        // ConcurrentHashMap's key iterator is weakly consistent; Kotlin's size-backed toList()
        // can throw NoSuchElementException while connection handlers remove themselves.
        val snapshot = activeConnections.toTypedArray()
        activeConnections.clear()
        snapshot.forEach { it.teardownAll() }
    }

    private fun bindRaopServerSocket(port: Int, address: InetAddress?): ServerSocket {
        if (port > 0 && AirPlayMdnsAdvertiser.isValidRaopPort(port)) {
            val bound = runCatching {
                ServerSocket().apply {
                    reuseAddress = true
                    bind(InetSocketAddress(address, port), 8)
                }
            }.getOrNull()
            if (bound != null) return bound
        }
        // Fallback: pick an ephemeral port avoiding 7000 and 52244..52266
        repeat(16) {
            val candidate = ServerSocket().apply {
                reuseAddress = true
                bind(InetSocketAddress(address, 0), 8)
            }
            if (AirPlayMdnsAdvertiser.isValidRaopPort(candidate.localPort)) {
                return candidate
            }
            candidate.close()
        }
        return ServerSocket().apply {
            reuseAddress = true
            bind(InetSocketAddress(address, 0), 8)
        }
    }

    interface RtspSessionHandler {
        fun handleRequest(req: HttpRtspParser.MessageRequest): HttpRtspParser.MessageResponse
        fun teardownAll()
    }

    /**
     * Creates an [RtspSessionHandler] bound to an externally accepted socket (e.g. from
     * [AirPlayHttpServer] on port 7000) sharing that connection's [AirPlayPairingSession].
     */
    fun createSessionHandler(
        socket: Socket,
        pairingSession: AirPlayPairingSession,
        sessionFairPlayDecryptor: FairPlayDecryptor = fairPlayDecryptorFactory?.invoke() ?: fairPlayDecryptor,
    ): RtspSessionHandler {
        val session = RtspClientSession(
            socket = socket,
            pairingSession = pairingSession,
            sessionFairPlayDecryptor = sessionFairPlayDecryptor,
            ownsFairPlayInstance = fairPlayDecryptorFactory != null,
        )
        activeConnections.add(session)
        return session
    }

    private fun acceptLoop(srv: ServerSocket) {
        while (running.get()) {
            try {
                val socket = srv.accept()
                socket.tcpNoDelay = true
                socket.keepAlive = true
                socket.soTimeout = RTSP_READ_TIMEOUT_MS
                val clientSession = RtspClientSession(
                    socket = socket,
                    sessionFairPlayDecryptor = fairPlayDecryptorFactory?.invoke() ?: fairPlayDecryptor,
                    ownsFairPlayInstance = fairPlayDecryptorFactory != null,
                )
                activeConnections.add(clientSession)
                workerPool?.execute { clientSession.runLoop() }
            } catch (e: Exception) {
                if (running.get()) {
                    Log.w(TAG, "RTSP accept error", e)
                }
            }
        }
    }

    private inner class RtspClientSession(
        private val socket: Socket,
        private val pairingSession: AirPlayPairingSession = AirPlayPairingSession(identityKeyPair),
        private val sessionFairPlayDecryptor: FairPlayDecryptor = fairPlayDecryptor,
        private val ownsFairPlayInstance: Boolean = false,
    ) : RtspSessionHandler {
        private val closed = AtomicBoolean(false)

        var castSessionId: String? = null
        var clientName: String = socket.inetAddress?.hostAddress?.let { "AirPlay ($it)" } ?: "AirPlay Mirror"
        var fairPlayKey16: ByteArray? = null
        var eiv16: ByteArray? = null
        var sdpAudioCodec: AudioCodec = AudioCodec.AAC_ELD
        var sdpSampleRate: Int = 44100
        var sdpChannels: Int = 2
        var sdpSamplesPerFrame: Int = 480
        var currentVolumeDb: Float = 0f

        var eventServerSocket: ServerSocket? = null
        @Volatile
        var eventClientSocket: Socket? = null
        var eventAcceptThread: Thread? = null
        var timingSocket: DatagramSocket? = null
        var timingThread: Thread? = null
        var videoReceiver: AirPlayMirrorStreamReceiver? = null
        var audioReceiver: AirPlayAudioReceiver? = null

        fun runLoop() {
            try {
                val input = BufferedInputStream(socket.getInputStream(), 16 * 1024)
                val output = BufferedOutputStream(socket.getOutputStream(), 16 * 1024)

                while (running.get() && !closed.get() && !socket.isClosed) {
                    val req = try {
                        HttpRtspParser.readRequest(input, output) ?: break
                    } catch (_: SocketTimeoutException) {
                        // Idle RTSP control socket during active audio/video streaming is normal; keep alive
                        continue
                    } catch (_: EOFException) {
                        break
                    }

                    val resp = handleRequest(req)
                    req.cseq?.let { resp.headers.putIfAbsent("CSeq", it) }
                    resp.headers.putIfAbsent("Server", "AirTunes/${AirPlayMdnsAdvertiser.SOURCE_VERSION}")
                    HttpRtspParser.writeResponse(output, resp)
                }
            } catch (e: Exception) {
                if (running.get() && !closed.get()) {
                    Log.d(TAG, "RTSP session closed: ${e.message}")
                }
            } finally {
                teardownAll()
                activeConnections.remove(this)
            }
        }

        override fun handleRequest(req: HttpRtspParser.MessageRequest): HttpRtspParser.MessageResponse {
            val method = req.method.uppercase(Locale.US)
            val path = req.path
            val version = if (req.version.startsWith("HTTP", ignoreCase = true)) "HTTP/1.1" else "RTSP/1.0"
            (req.header("X-Apple-Client-Name") ?: req.header("X-Apple-Device-Name"))
                ?.takeIf { it.isNotBlank() }
                ?.let { clientName = it }

            return when {
                method == "OPTIONS" -> HttpRtspParser.MessageResponse(
                    version = version,
                    statusCode = 200,
                    headers = linkedMapOf(
                        "Public" to PUBLIC_METHODS,
                    ),
                )

                method == "GET" && path == "/server-info" -> {
                    val body = PlistCodec.encodeXml(AirPlayInfoBuilder.buildServerInfoMap(deviceInfoProvider()))
                    HttpRtspParser.MessageResponse(
                        version = version,
                        statusCode = 200,
                        headers = linkedMapOf("Content-Type" to "text/x-apple-plist+xml"),
                        body = body,
                    )
                }

                method == "GET" && path == "/info" -> {
                    val infoMap = AirPlayInfoBuilder.buildInfoMap(deviceInfoProvider())
                    HttpRtspParser.MessageResponse(
                        version = version,
                        statusCode = 200,
                        headers = linkedMapOf("Content-Type" to "application/x-apple-binary-plist"),
                        body = PlistCodec.encodeBinary(infoMap),
                    )
                }

                method == "POST" && path == "/pair-setup" -> {
                    val pubKey = pairingSession.handlePairSetup(req.body)
                    HttpRtspParser.MessageResponse(
                        version = version,
                        statusCode = 200,
                        headers = linkedMapOf("Content-Type" to "application/octet-stream"),
                        body = pubKey,
                    )
                }

                method == "POST" && path == "/pair-verify" -> {
                    when (val res = pairingSession.handlePairVerify(req.body)) {
                        is AirPlayPairingSession.VerifyResult.Success -> HttpRtspParser.MessageResponse(
                            version = version,
                            statusCode = 200,
                            headers = linkedMapOf("Content-Type" to "application/octet-stream"),
                            body = res.responseBody,
                        )
                        is AirPlayPairingSession.VerifyResult.Error -> HttpRtspParser.MessageResponse(
                            version = version,
                            statusCode = res.statusCode,
                            headers = linkedMapOf("Content-Type" to "text/plain"),
                            body = res.message.toByteArray(Charsets.UTF_8),
                        )
                    }
                }

                method == "POST" && (path == "/fp-setup" || path == "/fp-setup2") -> {
                    val reply = sessionFairPlayDecryptor.handleFpSetup(req.body)
                    if (reply != null) {
                        HttpRtspParser.MessageResponse(
                            version = version,
                            statusCode = 200,
                            headers = linkedMapOf("Content-Type" to "application/octet-stream"),
                            body = reply,
                        )
                    } else {
                        HttpRtspParser.MessageResponse(
                            version = version,
                            statusCode = 501,
                            headers = linkedMapOf("X-AirPlay-FairPlay" to "unsupported"),
                        )
                    }
                }

                method == "ANNOUNCE" -> handleAnnounce(req, version)
                method == "SETUP" -> handleSetup(req, version)
                method == "RECORD" -> HttpRtspParser.MessageResponse(
                    version = version,
                    statusCode = 200,
                    headers = linkedMapOf("Audio-Latency" to "11025"),
                )
                method == "PAUSE" -> {
                    audioReceiver?.flush()
                    HttpRtspParser.MessageResponse(version = version, statusCode = 200)
                }
                method == "SET_PARAMETER" -> handleSetParameter(req, version)
                method == "GET_PARAMETER" -> handleGetParameter(version)
                method == "FLUSH" -> {
                    audioReceiver?.flush()
                    HttpRtspParser.MessageResponse(version = version, statusCode = 200)
                }
                method == "POST" && path == "/feedback" -> {
                    if (req.contentType?.contains("binary-plist", ignoreCase = true) == true ||
                        PlistCodec.isBinaryPlist(req.body)
                    ) {
                        HttpRtspParser.MessageResponse(
                            version = version,
                            statusCode = 200,
                            headers = linkedMapOf("Content-Type" to "application/x-apple-binary-plist"),
                            body = PlistCodec.encodeBinary(emptyMap<String, Any?>()),
                        )
                    } else {
                        HttpRtspParser.MessageResponse(
                            version = version,
                            statusCode = 200,
                        )
                    }
                }
                method == "TEARDOWN" -> handleTeardown(req, version)
                else -> HttpRtspParser.MessageResponse(version = version, statusCode = 200)
            }
        }

        private fun handleAnnounce(
            req: HttpRtspParser.MessageRequest,
            version: String,
        ): HttpRtspParser.MessageResponse {
            val sdp = String(req.body, Charsets.UTF_8)
            for (line in sdp.lineSequence()) {
                val trimmed = line.trim()
                when {
                    trimmed.startsWith("i=") -> {
                        val name = trimmed.substring(2).trim()
                        if (name.isNotEmpty()) clientName = name
                    }
                    trimmed.startsWith("a=rtpmap:") -> {
                        val lower = trimmed.lowercase(Locale.US)
                        sdpAudioCodec = when {
                            lower.contains("l16") -> AudioCodec.PCM
                            lower.contains("applelossless") -> AudioCodec.ALAC
                            lower.contains("mpeg4-generic") -> AudioCodec.AAC_LC
                            else -> sdpAudioCodec
                        }
                        val rateMatch = Regex("/(\\d+)(?:/(\\d+))?").find(trimmed)
                        if (rateMatch != null) {
                            sdpSampleRate = rateMatch.groupValues[1].toIntOrNull() ?: 44100
                            sdpChannels = rateMatch.groupValues[2].toIntOrNull() ?: 2
                        }
                    }
                    trimmed.startsWith("a=fmtp:") -> {
                        // ALAC fmtp format: a=fmtp:96 <frameLen> 0 <bitDepth> 40 10 14 <channels> 255 0 0 <sampleRate>
                        val tokens = trimmed.substringAfter("a=fmtp:").trim().split(Regex("\\s+"))
                        if (sdpAudioCodec == AudioCodec.ALAC && tokens.size >= 12) {
                            tokens[1].toIntOrNull()?.takeIf { it > 0 }?.let { sdpSamplesPerFrame = it }
                            tokens[7].toIntOrNull()?.takeIf { it in 1..2 }?.let { sdpChannels = it }
                            tokens[11].toIntOrNull()?.takeIf { it > 0 }?.let { sdpSampleRate = it }
                        }
                    }
                    trimmed.startsWith("a=rsaaeskey:") -> {
                        Log.w(TAG, "Client sent RSA-encrypted RAOP key; clean-room receiver operates unencrypted (et=0)")
                    }
                    trimmed.startsWith("a=aesiv:") -> {
                        val b64 = trimmed.substringAfter("a=aesiv:").trim()
                        runCatching {
                            val decoded = AirPlayCrypto.base64Decode(b64)
                            if (decoded.size >= 16) eiv16 = decoded.copyOfRange(0, 16)
                        }
                    }
                }
            }
            return HttpRtspParser.MessageResponse(version = version, statusCode = 200)
        }

        @Suppress("UNCHECKED_CAST")
        private fun handleSetup(
            req: HttpRtspParser.MessageRequest,
            version: String,
        ): HttpRtspParser.MessageResponse {
            if (req.body.isNotEmpty() &&
                (PlistCodec.isBinaryPlist(req.body) || PlistCodec.isXmlPlist(req.body))
            ) {
                val map = PlistCodec.parseMapAuto(req.body, req.contentType)
                (map["name"] as? String)?.takeIf { it.isNotBlank() }?.let { clientName = it }
                (map["eiv"] as? ByteArray)?.takeIf { it.size >= 16 }?.let { eiv16 = it.copyOfRange(0, 16) }
                (map["ekey"] as? ByteArray)?.let { ekey ->
                    fairPlayKey16 = sessionFairPlayDecryptor.decryptAudioVideoKey(ekey)
                }

                val streams = map["streams"] as? List<Map<String, Any?>>
                if (streams.isNullOrEmpty()) {
                    // Phase 1 SETUP: allocate event & timing ports (with active event acceptor & NTP responder)
                    val evtSock = eventServerSocket ?: ServerSocket(0, 4, bindAddress).also { sock ->
                        eventServerSocket = sock
                        eventAcceptThread = Thread(
                            { runPhase1EventLoop(sock) },
                            "AirPlay-MirrorEvent-${sock.localPort}",
                        ).apply {
                            isDaemon = true
                            start()
                        }
                    }
                    val tSock = timingSocket ?: DatagramSocket(0).also { sock ->
                        timingSocket = sock
                        timingThread = Thread({ runPhase1TimingLoop(sock) }, "AirPlay-MirrorTiming-${sock.localPort}").apply {
                            isDaemon = true
                            start()
                        }
                    }
                    val respMap = linkedMapOf<String, Any?>(
                        "eventPort" to evtSock.localPort,
                        "timingPort" to tSock.localPort,
                    )
                    return HttpRtspParser.MessageResponse(
                        version = version,
                        statusCode = 200,
                        headers = linkedMapOf("Content-Type" to "application/x-apple-binary-plist"),
                        body = PlistCodec.encodeBinary(respMap),
                    )
                }

                val responseStreams = mutableListOf<Map<String, Any?>>()
                for (stream in streams) {
                    val type = (stream["type"] as? Number)?.toInt() ?: continue
                    when (type) {
                        STREAM_TYPE_VIDEO -> {
                            val streamConnId = (stream["streamConnectionID"] as? Number)?.toLong() ?: 0L
                            val dataPort = startVideoMirrorStream(streamConnId)
                            responseStreams.add(
                                linkedMapOf(
                                    "type" to STREAM_TYPE_VIDEO,
                                    "dataPort" to dataPort,
                                ),
                            )
                        }

                        STREAM_TYPE_AUDIO -> {
                            val ct = (stream["ct"] as? Number)?.toInt() ?: 8
                            val sr = (stream["sr"] as? Number)?.toInt() ?: 44100
                            val spf = (stream["spf"] as? Number)?.toInt() ?: 480
                            val clientCtrlPort = (stream["controlPort"] as? Number)?.toInt() ?: 0
                            val audioCodec = mapCompressionType(ct)
                            val (dataPort, controlPort) = startAudioStream(
                                codec = audioCodec,
                                sampleRate = sr,
                                channels = 2,
                                samplesPerFrame = spf,
                                clientControlPort = clientCtrlPort,
                            )
                            responseStreams.add(
                                linkedMapOf(
                                    "type" to STREAM_TYPE_AUDIO,
                                    "dataPort" to dataPort,
                                    "controlPort" to controlPort,
                                ),
                            )
                        }
                    }
                }

                return HttpRtspParser.MessageResponse(
                    version = version,
                    statusCode = 200,
                    headers = linkedMapOf("Content-Type" to "application/x-apple-binary-plist"),
                    body = PlistCodec.encodeBinary(linkedMapOf("streams" to responseStreams)),
                )
            }

            // Classic RAOP header-based SETUP (Transport: RTP/AVP/UDP;unicast;...;control_port=X;timing_port=Y)
            val transport = req.header("Transport").orEmpty()
            val clientCtrlPort = Regex("control_port=(\\d+)").find(transport)?.groupValues?.get(1)?.toIntOrNull() ?: 0
            val (dataPort, controlPort) = startAudioStream(
                codec = sdpAudioCodec,
                sampleRate = sdpSampleRate,
                channels = sdpChannels,
                samplesPerFrame = sdpSamplesPerFrame,
                clientControlPort = clientCtrlPort,
            )
            val timingPort = audioReceiver?.timingPort ?: 0
            val replyTransport = "RTP/AVP/UDP;unicast;mode=record;server_port=$dataPort;" +
                "control_port=$controlPort;timing_port=$timingPort"

            return HttpRtspParser.MessageResponse(
                version = version,
                statusCode = 200,
                headers = linkedMapOf(
                    "Transport" to replyTransport,
                    "Session" to "1",
                ),
            )
        }

        private fun ensureMirrorCastSessionStarted(audioSampleRate: Int = sdpSampleRate, audioChannels: Int = sdpChannels) {
            val existingSid = castSessionId
            val currentActive = sessionManager.state.value.activeSession
            if (existingSid != null && currentActive?.sessionId == existingSid) {
                return
            }

            val deviceInfo = deviceInfoProvider()
            val sid = existingSid ?: "airplay-mirror-${UUID.randomUUID()}".also { castSessionId = it }
            sessionManager.startSession(
                CastSession(
                    sessionId = sid,
                    protocol = CastProtocol.AIRPLAY,
                    clientName = clientName,
                    clientAddress = socket.inetAddress?.hostAddress.orEmpty(),
                    mediaSource = MediaSource.RawStreamMedia(
                        videoCodec = VideoCodec.H264,
                        width = deviceInfo.maxWidth,
                        height = deviceInfo.maxHeight,
                        fps = deviceInfo.maxFps,
                        // Audio pipeline is configured explicitly by AirPlayAudioReceiver with exact
                        // codec + AudioSpecificConfig so video/audio SETUP ordering never clobbers audio.
                        audioCodec = null,
                        audioSampleRate = audioSampleRate,
                        audioChannels = audioChannels,
                        lowLatency = true,
                    ),
                    playbackState = PlaybackState(status = PlaybackStatus.PLAYING),
                ),
            )
        }

        private fun startVideoMirrorStream(streamConnectionId: Long): Int {
            videoReceiver?.stop()

            val eaesKey = if (fairPlayKey16 != null) {
                AirPlayCrypto.deriveEaesKey(fairPlayKey16, pairingSession.sharedSecret)
            } else {
                null
            }
            val keyIv = if (eaesKey != null) {
                AirPlayCrypto.deriveMirrorStreamKeyIv(eaesKey, streamConnectionId)
            } else {
                null
            }

            ensureMirrorCastSessionStarted()

            val receiver = AirPlayMirrorStreamReceiver(
                videoSink = videoSinkFactory(),
                bufferPool = bufferPool,
                aesKey16 = keyIv?.first,
                aesIv16 = keyIv?.second,
                preferredPort = AirPlayMirrorStreamReceiver.DEFAULT_MIRROR_PORT,
                bindAddress = bindAddress,
            )
            val port = receiver.start()
            videoReceiver = receiver
            return port
        }

        private fun startAudioStream(
            codec: AudioCodec,
            sampleRate: Int,
            channels: Int,
            samplesPerFrame: Int,
            clientControlPort: Int,
        ): Pair<Int, Int> {
            audioReceiver?.stop()

            sdpAudioCodec = codec
            sdpSampleRate = sampleRate
            sdpChannels = channels
            sdpSamplesPerFrame = samplesPerFrame

            ensureMirrorCastSessionStarted(audioSampleRate = sampleRate, audioChannels = channels)

            val audioAesKey = fairPlayKey16?.let { AirPlayCrypto.deriveEaesKey(it, pairingSession.sharedSecret) }
            val receiver = AirPlayAudioReceiver(
                audioSink = audioSinkFactory(),
                codec = codec,
                sampleRate = sampleRate,
                channels = channels,
                samplesPerFrame = samplesPerFrame,
                aesKey16 = audioAesKey,
                aesIv16 = if (audioAesKey != null) eiv16 else null,
                clientAddress = socket.inetAddress,
                clientControlPort = clientControlPort,
            )
            receiver.start()
            audioReceiver = receiver
            return receiver.dataPort to receiver.controlPort
        }

        private fun handleSetParameter(
            req: HttpRtspParser.MessageRequest,
            version: String,
        ): HttpRtspParser.MessageResponse {
            val ct = req.contentType?.lowercase(Locale.US).orEmpty()
            if (ct.isEmpty() || ct.contains("text/parameters")) {
                val params = PlistCodec.parseTextParameters(String(req.body, Charsets.UTF_8))
                params["volume"]?.toFloatOrNull()?.let { db ->
                    currentVolumeDb = db
                    if (db <= -144f) {
                        sessionManager.dispatchCommand(PlaybackCommand.SetMute(true))
                    } else {
                        sessionManager.dispatchCommand(PlaybackCommand.SetMute(false))
                        val linear = ((db + 30f) / 30f).coerceIn(0f, 1f)
                        sessionManager.dispatchCommand(PlaybackCommand.SetVolume(linear))
                    }
                }
                params["progress"]?.let { progress ->
                    // Format: start/curr/end in RTP samples (44100 Hz)
                    val parts = progress.split('/').mapNotNull { it.trim().toLongOrNull() }
                    if (parts.size == 3 && parts[2] >= parts[0]) {
                        val posMs = ((parts[1] - parts[0]).coerceAtLeast(0L) * 1000L) / sdpSampleRate
                        val durMs = ((parts[2] - parts[0]).coerceAtLeast(0L) * 1000L) / sdpSampleRate
                        castSessionId?.let { sid ->
                            sessionManager.updatePlaybackState(sid) {
                                it.copy(positionMs = posMs, durationMs = durMs)
                            }
                        }
                    }
                }
            }
            return HttpRtspParser.MessageResponse(version = version, statusCode = 200)
        }

        private fun handleGetParameter(version: String): HttpRtspParser.MessageResponse {
            val body = String.format(Locale.US, "volume: %.6f\r\n", currentVolumeDb)
                .toByteArray(Charsets.UTF_8)
            return HttpRtspParser.MessageResponse(
                version = version,
                statusCode = 200,
                headers = linkedMapOf("Content-Type" to "text/parameters"),
                body = body,
            )
        }

        @Suppress("UNCHECKED_CAST")
        private fun handleTeardown(
            req: HttpRtspParser.MessageRequest,
            version: String,
        ): HttpRtspParser.MessageResponse {
            if (req.body.isNotEmpty() && PlistCodec.isBinaryPlist(req.body)) {
                val map = PlistCodec.parseMapAuto(req.body, req.contentType)
                val streams = map["streams"] as? List<Map<String, Any?>>
                if (!streams.isNullOrEmpty()) {
                    for (stream in streams) {
                        when ((stream["type"] as? Number)?.toInt()) {
                            STREAM_TYPE_VIDEO -> {
                                videoReceiver?.stop()
                                videoReceiver = null
                            }
                            STREAM_TYPE_AUDIO -> {
                                audioReceiver?.stop()
                                audioReceiver = null
                            }
                        }
                    }
                    if (videoReceiver == null && audioReceiver == null) {
                        endCastSession()
                    }
                    return HttpRtspParser.MessageResponse(version = version, statusCode = 200)
                }
            }

            teardownStreamsOnly()
            endCastSession()
            return HttpRtspParser.MessageResponse(version = version, statusCode = 200)
        }

        private fun runPhase1EventLoop(srv: ServerSocket) {
            while (running.get() && !closed.get() && !srv.isClosed) {
                val client = try {
                    srv.accept()
                } catch (_: Exception) {
                    break
                }
                client.tcpNoDelay = true
                client.keepAlive = true
                client.soTimeout = RTSP_READ_TIMEOUT_MS
                val prev = eventClientSocket
                eventClientSocket = client
                if (prev != null && prev !== client) {
                    runCatching { prev.close() }
                }
                try {
                    val input = BufferedInputStream(client.getInputStream(), 4096)
                    val output = BufferedOutputStream(client.getOutputStream(), 4096)
                    while (running.get() && !closed.get() && !client.isClosed) {
                        val req = try {
                            HttpRtspParser.readRequest(input, output) ?: break
                        } catch (_: SocketTimeoutException) {
                            // Idle event socket while mirroring is normal; keep alive
                            continue
                        } catch (_: EOFException) {
                            break
                        }
                        val respVersion = if (req.version.startsWith("RTSP", ignoreCase = true)) "RTSP/1.0" else "HTTP/1.1"
                        val resp = HttpRtspParser.MessageResponse(version = respVersion, statusCode = 200)
                        req.cseq?.let { resp.headers.putIfAbsent("CSeq", it) }
                        HttpRtspParser.writeResponse(output, resp)
                    }
                } catch (_: Exception) {
                    // Client closed event socket or teardown interrupted it
                } finally {
                    if (eventClientSocket === client) {
                        eventClientSocket = null
                    }
                    runCatching { client.close() }
                }
            }
        }

        private fun runPhase1TimingLoop(sock: DatagramSocket) {
            val buf = ByteArray(64)
            val pkt = DatagramPacket(buf, buf.size)
            while (running.get() && !closed.get() && !sock.isClosed) {
                try {
                    sock.receive(pkt)
                    if (pkt.length >= 32) {
                        val pt = pkt.data[pkt.offset + 1].toInt() and 0x7F
                        if (pt == AirPlayAudioReceiver.RTCP_PT_TIMING_REQUEST) {
                            val reply = AirPlayAudioReceiver.buildTimingResponse(pkt.data, pkt.offset)
                            sock.send(DatagramPacket(reply, reply.size, pkt.address, pkt.port))
                        }
                    }
                } catch (_: Exception) {
                    break
                }
            }
        }

        private fun teardownStreamsOnly() {
            videoReceiver?.stop()
            videoReceiver = null
            audioReceiver?.stop()
            audioReceiver = null
            runCatching { eventClientSocket?.close() }
            eventClientSocket = null
            runCatching { eventServerSocket?.close() }
            eventServerSocket = null
            eventAcceptThread?.interrupt()
            eventAcceptThread = null
            runCatching { timingSocket?.close() }
            timingSocket = null
            timingThread?.interrupt()
            timingThread = null
        }

        private fun endCastSession() {
            val sid = castSessionId
            castSessionId = null
            if (sid != null) {
                sessionManager.endSession(sid)
            }
        }

        override fun teardownAll() {
            if (!closed.compareAndSet(false, true)) return
            activeConnections.remove(this)
            teardownStreamsOnly()
            endCastSession()
            if (ownsFairPlayInstance) {
                runCatching { sessionFairPlayDecryptor.reset() }
            }
            runCatching { socket.close() }
        }
    }

    companion object {
        private const val TAG = "AirPlayRtspMirrorServer"
        private const val RTSP_READ_TIMEOUT_MS = 30_000

        const val PUBLIC_METHODS =
            "ANNOUNCE, SETUP, RECORD, PAUSE, FLUSH, TEARDOWN, OPTIONS, GET_PARAMETER, SET_PARAMETER, POST, GET"

        const val STREAM_TYPE_AUDIO = 96
        const val STREAM_TYPE_VIDEO = 110

        fun mapCompressionType(ct: Int): AudioCodec = when (ct) {
            1 -> AudioCodec.PCM
            2 -> AudioCodec.ALAC
            4 -> AudioCodec.AAC_LC
            8 -> AudioCodec.AAC_ELD
            else -> AudioCodec.AAC_ELD
        }
    }
}
