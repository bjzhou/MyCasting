package com.hinnka.mycasting.protocol.lelink

import android.util.Log
import com.hinnka.mycasting.protocol.airplay.PlistCodec
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.IOException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketException
import java.net.SocketTimeoutException
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

interface LelinkHttpCallbacks {
    fun onPlay(request: LelinkProtocol.MediaRequest)
    fun onStop()
    fun onPause()
    fun onResume()
    fun onSeek(positionMs: Long)
    fun onSetVolume(percent: Int)
    fun onChangeVolume(delta: Int)
    fun snapshot(): LelinkProtocol.PlaybackSnapshot
    fun advertisement(): LelinkProtocol.Advertisement
}

/**
 * Lelink v1 control server. One listener serves both the JSON/text HTTP control surface
 * (`/send_videoInfo`, `/play`, `/scrub`, `/reverse`, ...) and the unencrypted AirPlay-style RTSP
 * control surface on `lelinkport`/`raop`/`airplay` (`GET /stream`, `SETUP`, `RECORD`, ...).
 * Raw H.264 frames go to [LelinkMirrorManager]'s separate data listener.
 */
internal class LelinkHttpServer(
    private val callbacks: LelinkHttpCallbacks,
    private val mirrorManager: LelinkMirrorManager,
    private val bindAddress: InetAddress? = null,
    private val requestObserver: (LelinkHttpRequest, String) -> Unit = { _, _ -> },
) {
    private val running = AtomicBoolean(false)

    @Volatile
    private var serverSocket: ServerSocket? = null

    @Volatile
    private var acceptThread: Thread? = null

    @Volatile
    private var workerPool: ExecutorService? = null

    private val activeSockets = ConcurrentHashMap.newKeySet<Socket>()
    private val reverseClients = ConcurrentHashMap.newKeySet<ReverseClient>()

    @Volatile
    var localPort: Int = -1
        private set

    val isRunning: Boolean
        get() = running.get()

    @Synchronized
    fun start(preferredPort: Int = LelinkProtocol.DEFAULT_CONTROL_PORT): Int {
        if (running.get()) return localPort
        val server = bindServer(bindAddress, preferredPort)
        serverSocket = server
        localPort = server.localPort
        workerPool = Executors.newCachedThreadPool { runnable ->
            Thread(runnable, "Lelink-HttpWorker").apply { isDaemon = true }
        }
        running.set(true)
        acceptThread = Thread({ acceptLoop(server) }, "Lelink-HttpAccept-$localPort").apply {
            isDaemon = true
            start()
        }
        Log.i(TAG, "Lelink control server started on TCP port $localPort")
        return localPort
    }

    @Synchronized
    fun stop() {
        if (!running.getAndSet(false)) return
        val server = serverSocket
        serverSocket = null
        runCatching { server?.close() }
        // Weakly-consistent concurrent sets must be snapshotted with toTypedArray(), not toList().
        reverseClients.toTypedArray().forEach { it.close() }
        reverseClients.clear()
        activeSockets.toTypedArray().forEach { runCatching { it.close() } }
        activeSockets.clear()
        workerPool?.shutdownNow()
        workerPool = null
        val accept = acceptThread
        acceptThread = null
        if (accept != null && accept !== Thread.currentThread()) {
            accept.interrupt()
            runCatching { accept.join(500L) }
        }
        localPort = -1
    }

    /** Pushes one XML plist event to every upgraded `POST /reverse` channel. */
    fun pushEvent(event: Map<String, Any?>) {
        val clients = reverseClients.toTypedArray()
        if (clients.isEmpty()) return
        val payload = try {
            PlistCodec.encodeXml(event)
        } catch (_: Exception) {
            return
        }
        for (client in clients) client.send(payload)
    }

    private fun bindServer(bindAddress: InetAddress?, preferredPort: Int): ServerSocket {
        if (preferredPort > 0) {
            try {
                return ServerSocket().apply {
                    reuseAddress = true
                    bind(InetSocketAddress(bindAddress, preferredPort))
                }
            } catch (e: IOException) {
                Log.w(TAG, "Preferred Lelink control port $preferredPort busy; using ephemeral port", e)
            }
        }
        return ServerSocket().apply {
            reuseAddress = true
            bind(InetSocketAddress(bindAddress, 0))
        }
    }

    private fun acceptLoop(server: ServerSocket) {
        while (running.get() && !server.isClosed) {
            val socket = try {
                server.accept()
            } catch (_: SocketException) {
                break
            } catch (_: IOException) {
                if (!running.get()) break
                continue
            }
            activeSockets += socket
            val pool = workerPool
            if (pool == null) {
                activeSockets -= socket
                runCatching { socket.close() }
                continue
            }
            runCatching { pool.execute { handleConnection(socket) } }
                .onFailure {
                    activeSockets -= socket
                    runCatching { socket.close() }
                }
        }
    }

    private fun handleConnection(socket: Socket) {
        val remoteIp = socket.inetAddress?.hostAddress.orEmpty()
        var hijacked = false
        try {
            socket.tcpNoDelay = true
            socket.keepAlive = true
            socket.soTimeout = CLIENT_IDLE_TIMEOUT_MS
            val reader = LelinkHttpReader(BufferedInputStream(socket.getInputStream(), 16 * 1024))
            val output = BufferedOutputStream(socket.getOutputStream(), 16 * 1024)
            var requests = 0
            while (running.get() && requests < MAX_REQUESTS_PER_CONNECTION) {
                val request = try {
                    reader.readRequest(output)
                } catch (_: SocketTimeoutException) {
                    break
                } catch (_: Exception) {
                    break
                } ?: break
                requests++
                runCatching { requestObserver(request, remoteIp) }
                val outcome = try {
                    dispatch(request, reader, output, socket, remoteIp)
                } catch (e: Exception) {
                    if (running.get()) Log.w(TAG, "Lelink request error ${request.method} ${request.path}", e)
                    runCatching {
                        writeLelinkHttpResponse(
                            output,
                            request,
                            LelinkHttpResponse(500, body = "Internal Server Error".toByteArray()),
                            keepAlive = false,
                        )
                    }
                    break
                }
                if (outcome.hijacked) {
                    hijacked = true
                    break
                }
                if (outcome.close || !request.isKeepAlive()) break
            }
        } catch (_: SocketTimeoutException) {
            // Idle keep-alive connection.
        } catch (_: SocketException) {
            // Normal disconnect or server stop.
        } catch (_: IOException) {
            // Drop malformed/aborted connection.
        } finally {
            activeSockets -= socket
            if (!hijacked) runCatching { socket.close() }
        }
    }

    private data class DispatchOutcome(val hijacked: Boolean = false, val close: Boolean = false)

    private fun dispatch(
        request: LelinkHttpRequest,
        reader: LelinkHttpReader,
        output: BufferedOutputStream,
        socket: Socket,
        remoteIp: String,
    ): DispatchOutcome {
        val method = request.method.uppercase(Locale.US)
        if (request.isRtsp) return handleMirrorRequest(request, reader, output, socket, remoteIp)
        return when (method) {
            "GET", "HEAD" -> handleGet(request, reader, output, socket, remoteIp)
            "POST" -> handlePost(request, reader, output, socket, remoteIp)
            "PUT" -> {
                writeLelinkHttpResponse(output, request, emptyLelinkResponse(), keepAlive = true)
                DispatchOutcome()
            }
            "OPTIONS" -> {
                writeLelinkHttpResponse(output, request, emptyLelinkResponse("text/plain"), keepAlive = true)
                DispatchOutcome()
            }
            else -> {
                writeLelinkHttpResponse(output, request, emptyLelinkResponse(), keepAlive = true)
                DispatchOutcome()
            }
        }
    }

    private fun handleGet(
        request: LelinkHttpRequest,
        reader: LelinkHttpReader,
        output: BufferedOutputStream,
        socket: Socket,
        remoteIp: String,
    ): DispatchOutcome {
        val method = request.method.uppercase(Locale.US)
        val headOnly = method == "HEAD"
        val path = request.path
        val query = LelinkProtocol.parseQuery(request.target)

        // V2 capability probe. The legacy discovery record omits vv, but answering this lets
        // newer senders choose the unencrypted AirPlay-style path instead of proprietary v2 crypto.
        if (hasV2Headers(request) && path.startsWith("/lelink-")) {
            return handleV2Probe(request, output, headOnly)
        }
        when {
            path == "/ping" || path == "/info" -> {
                writeLelinkHttpResponse(output, request, emptyLelinkResponse(), true, headOnly)
            }
            path == "/server-info" -> {
                val body = LelinkProtocol.buildServerInfoPlist(callbacks.advertisement())
                writeLelinkHttpResponse(
                    output,
                    request,
                    LelinkHttpResponse(contentType = PLIST_XML, body = body),
                    true,
                    headOnly,
                )
            }
            path == "/scrub" -> {
                applyScrubQuery(query)
                val body = LelinkProtocol.buildScrubResponse(callbacks.snapshot())
                writeLelinkHttpResponse(
                    output,
                    request,
                    LelinkHttpResponse(contentType = "text/parameters", body = body),
                    true,
                    headOnly,
                )
            }
            path == "/lelink-playinfo" || path == "/playback-info" || path == "/lelink-player-info" -> {
                val body = LelinkProtocol.buildPlaybackInfoPlist(callbacks.snapshot())
                writeLelinkHttpResponse(
                    output,
                    request,
                    LelinkHttpResponse(contentType = PLIST_XML, body = body),
                    true,
                    headOnly,
                )
            }
            path == "/reverse" -> return beginReverse(request, output, socket, remoteIp)
            path == "/stream" || path == "/stream.xml" -> {
                return handleMirrorRequest(request, reader, output, socket, remoteIp)
            }
            else -> {
                writeLelinkHttpResponse(output, request, emptyLelinkResponse(), true, headOnly)
            }
        }
        return DispatchOutcome()
    }

    private fun handlePost(
        request: LelinkHttpRequest,
        reader: LelinkHttpReader,
        output: BufferedOutputStream,
        socket: Socket,
        remoteIp: String,
    ): DispatchOutcome {
        val path = request.path
        val query = LelinkProtocol.parseQuery(request.target)

        if (hasV2Headers(request)) {
            if (path.startsWith("/lelink-")) return handleV2Probe(request, output, headOnly = false)
        }

        when {
            path == "/play" -> {
                LelinkProtocol.parsePlayRequestBody(request.body)?.let(callbacks::onPlay)
                writeLelinkHttpResponse(output, request, emptyLelinkResponse(), true)
            }
            path.equals("/send_videoInfo", ignoreCase = true) ||
                path.equals("/send_videoinfo", ignoreCase = true) -> {
                LelinkProtocol.parseSendVideoInfoBody(request.body)?.let(callbacks::onPlay)
                writeLelinkHttpResponse(output, request, emptyLelinkResponse(), true)
            }
            path == "/stop" || path == "/app_stop_url" || path == "/close_cast" -> {
                callbacks.onStop()
                writeLelinkHttpResponse(output, request, emptyLelinkResponse(), true)
            }
            path == "/rate" -> {
                val rate = query["value"]?.toFloatOrNull() ?: 1f
                if (rate <= 0f) callbacks.onPause() else callbacks.onResume()
                writeLelinkHttpResponse(output, request, emptyLelinkResponse(), true)
            }
            path == "/scrub" -> {
                applyScrubQuery(query)
                writeLelinkHttpResponse(output, request, emptyLelinkResponse(), true)
            }
            path == "/add_volume" || path == "/volume_up" -> {
                callbacks.onChangeVolume(5)
                writeLelinkHttpResponse(output, request, emptyLelinkResponse(), true)
            }
            path == "/sub_volume" || path == "/volume_down" -> {
                callbacks.onChangeVolume(-5)
                writeLelinkHttpResponse(output, request, emptyLelinkResponse(), true)
            }
            path == "/reverse" -> return beginReverse(request, output, socket, remoteIp)
            path == "/heartbat" || path == "/feedback" || path == "/lelink-feedback" -> {
                writeLelinkHttpResponse(output, request, emptyLelinkResponse(), true)
            }
            path == "/server-info" -> {
                val body = LelinkProtocol.buildServerInfoPlist(callbacks.advertisement())
                writeLelinkHttpResponse(
                    output,
                    request,
                    LelinkHttpResponse(contentType = PLIST_XML, body = body),
                    true,
                )
            }
            path == "/stream" || path == "/stream.xml" -> {
                return handleMirrorRequest(request, reader, output, socket, remoteIp)
            }
            else -> {
                writeLelinkHttpResponse(output, request, emptyLelinkResponse(), true)
            }
        }
        return DispatchOutcome()
    }

    private fun handleV2Probe(
        request: LelinkHttpRequest,
        output: BufferedOutputStream,
        headOnly: Boolean,
    ): DispatchOutcome {
        val path = request.path
        val sessionId = request.header("lelink-session-id") ?: request.header("x-lelink-session-id")
        val extra = if (!sessionId.isNullOrBlank()) mapOf("Lelink-Session-ID" to sessionId) else emptyMap()
        val response = if (path in V2_CAPABILITY_PATHS) {
            LelinkHttpResponse(
                contentType = "application/plist+xml",
                body = LelinkProtocol.buildV2CompatibilityInfoPlist(
                    callbacks.advertisement(),
                    fps = 60,
                ),
                headers = extra,
            )
        } else if (path == "/lelink-feedback" || path == "/lelink-feedback/") {
            LelinkHttpResponse(contentType = "application/octet-stream", headers = extra)
        } else {
            // v2 SRP/Ed25519/ChaCha20 is intentionally not claimed: the record omits vv.
            LelinkHttpResponse(
                statusCode = 501,
                contentType = "application/octet-stream",
                body = ByteArray(0),
                headers = extra,
            )
        }
        writeLelinkHttpResponse(output, request, response, keepAlive = true, headOnly = headOnly)
        return DispatchOutcome()
    }

    private fun applyScrubQuery(query: Map<String, String>) {
        query["volume"]?.toDoubleOrNull()?.let {
            callbacks.onSetVolume(it.coerceIn(0.0, 100.0).toInt())
        }
        query["position"]?.let { value ->
            val seconds = LelinkProtocol.parseClockSeconds(value)
            if (seconds.isFinite() && seconds >= 0.0) {
                callbacks.onSeek((seconds * 1000.0).toLong())
            }
        }
    }

    // ---------------------------------------------------------------------
    // Mirror RTSP / AirPlay-compatible control surface
    // ---------------------------------------------------------------------

    private fun handleMirrorRequest(
        request: LelinkHttpRequest,
        reader: LelinkHttpReader,
        output: BufferedOutputStream,
        socket: Socket,
        remoteIp: String,
    ): DispatchOutcome {
        val method = request.method.uppercase(Locale.US)
        val path = request.path
        val sessionHeader = mapOf("Session" to mirrorManager.sessionToken)

        if (method == "POST" && (path == "/stop" || path == "/app_stop_url")) {
            if (request.isRtsp) request.header("stream-time")?.let(mirrorManager::setStreamTime)
            mirrorManager.endSession()
            writeLelinkHttpResponse(output, request, emptyLelinkResponse(), keepAlive = true)
            return DispatchOutcome(close = true)
        }
        if (path == "/heartbat" || path == "/feedback" || path == "/lelink-feedback") {
            writeLelinkHttpResponse(output, request, emptyLelinkResponse(), keepAlive = true)
            return DispatchOutcome()
        }

        if (method == "GET" || method == "HEAD" || method == "POST") {
            if (path == "/stream" || path == "/stream.xml" || path == "/") {
                if (!mirrorManager.ensureStarted(remoteIp)) {
                    writeLelinkHttpResponse(
                        output,
                        request,
                        LelinkHttpResponse(503, "Service Unavailable"),
                        keepAlive = false,
                    )
                    return DispatchOutcome(close = true)
                }
                request.header("stream-time")?.let(mirrorManager::setStreamTime)
                val response = LelinkHttpResponse(
                    contentType = PLIST_XML,
                    body = mirrorManager.streamInfoPlist(),
                    headers = sessionHeader,
                )
                writeLelinkHttpResponse(output, request, response, keepAlive = true, headOnly = method == "HEAD")
                if (method == "POST" && path == "/stream") {
                    // Legacy senders can POST /stream on the control listener and switch this same
                    // socket to raw mirror frames after receiving the plist.
                    mirrorManager.consumeHijackedRawStream(reader, socket, remoteIp)
                    return DispatchOutcome(hijacked = true, close = true)
                }
                return DispatchOutcome()
            }
        }

        when (method) {
            "OPTIONS" -> {
                val headers = if (request.isRtsp) {
                    mapOf("Public" to "ANNOUNCE, SETUP, RECORD, SET_PARAMETER, GET_PARAMETER, TEARDOWN, OPTIONS")
                } else {
                    emptyMap()
                }
                writeLelinkHttpResponse(
                    output,
                    request,
                    LelinkHttpResponse(contentType = if (request.isRtsp) null else "text/plain", headers = headers),
                    keepAlive = true,
                )
            }
            "ANNOUNCE" -> {
                if (!mirrorManager.ensureStarted(remoteIp)) {
                    writeLelinkHttpResponse(output, request, LelinkHttpResponse(503, "Service Unavailable"), false)
                    return DispatchOutcome(close = true)
                }
                request.header("stream-time")?.let(mirrorManager::setStreamTime)
                writeLelinkHttpResponse(
                    output,
                    request,
                    LelinkHttpResponse(headers = sessionHeader),
                    keepAlive = true,
                )
            }
            "SETUP" -> {
                if (!mirrorManager.ensureStarted(remoteIp)) {
                    writeLelinkHttpResponse(output, request, LelinkHttpResponse(503, "Service Unavailable"), false)
                    return DispatchOutcome(close = true)
                }
                val requestedTransport = request.header("transport").orEmpty()
                val wantsAudio = path.contains("/audio", ignoreCase = true) ||
                    requestedTransport.contains("UDP", ignoreCase = true)
                val transport = if (wantsAudio) {
                    val port = mirrorManager.ensureAudioPort()
                    val base = requestedTransport.split(';')
                        .map { it.trim() }
                        .filter { it.isNotEmpty() }
                        .filterNot {
                            val lower = it.lowercase(Locale.US)
                            lower.startsWith("server_port=") ||
                                lower.startsWith("control_port=") ||
                                lower.startsWith("timing_port=") ||
                                lower.startsWith("ssrc=")
                        }
                        .toMutableList()
                    if (base.size >= 2 && base[0].equals("RTP/AVP", true) &&
                        (base[1].equals("UDP", true) || base[1].equals("TCP", true))
                    ) {
                        base[0] = base[0] + "/" + base[1]
                        base.removeAt(1)
                    }
                    if (base.isEmpty()) base += "RTP/AVP/UDP"
                    if (base.none { it.equals("unicast", true) }) base += "unicast"
                    base.removeAll { it.startsWith("mode=", ignoreCase = true) }
                    base += "mode=record"
                    (base + listOf("server_port=$port", "control_port=$port", "timing_port=$port")).joinToString(";")
                } else {
                    "RTP/AVP/TCP;unicast;mode=record;server_port=${mirrorManager.dataPort}"
                }
                writeLelinkHttpResponse(
                    output,
                    request,
                    LelinkHttpResponse(headers = sessionHeader + ("Transport" to transport)),
                    keepAlive = true,
                )
            }
            "RECORD" -> {
                mirrorManager.ensureStarted(remoteIp)
                writeLelinkHttpResponse(
                    output,
                    request,
                    LelinkHttpResponse(headers = sessionHeader),
                    keepAlive = true,
                )
            }
            "GET_PARAMETER", "SET_PARAMETER" -> {
                writeLelinkHttpResponse(
                    output,
                    request,
                    LelinkHttpResponse(contentType = "text/parameters", headers = sessionHeader),
                    keepAlive = true,
                )
            }
            "TEARDOWN" -> {
                writeLelinkHttpResponse(
                    output,
                    request,
                    LelinkHttpResponse(headers = sessionHeader),
                    keepAlive = false,
                )
                mirrorManager.endSession()
                return DispatchOutcome(close = true)
            }
            else -> {
                writeLelinkHttpResponse(
                    output,
                    request,
                    LelinkHttpResponse(headers = if (request.isRtsp) sessionHeader else emptyMap()),
                    keepAlive = true,
                )
            }
        }
        return DispatchOutcome()
    }

    // ---------------------------------------------------------------------
    // PTTH/1.0 reverse event channel
    // ---------------------------------------------------------------------

    private fun beginReverse(
        request: LelinkHttpRequest,
        output: BufferedOutputStream,
        socket: Socket,
        remoteIp: String,
    ): DispatchOutcome {
        try {
            output.write(
                ("HTTP/1.1 101 Switching Protocols\r\n" +
                    "Upgrade: PTTH/1.0\r\n" +
                    "Connection: Upgrade\r\n\r\n").toByteArray(Charsets.US_ASCII),
            )
            output.flush()
        } catch (_: IOException) {
            runCatching { socket.close() }
            return DispatchOutcome(close = true)
        }
        val client = ReverseClient(socket, output)
        reverseClients += client
        Thread({ runReverseChannel(client, remoteIp) }, "Lelink-Reverse-$remoteIp").apply {
            isDaemon = true
            start()
        }
        return DispatchOutcome(hijacked = true)
    }

    private fun runReverseChannel(client: ReverseClient, remoteIp: String) {
        try {
            // Give the sender time to finish reading the 101 response before the first plist.
            Thread.sleep(250L)
            val snapshot = callbacks.snapshot()
            if (snapshot.state in INITIAL_REVERSE_STATES && snapshot.mediaId.isNotEmpty()) {
                client.send(
                    PlistCodec.encodeXml(
                        linkedMapOf(
                            "state" to snapshot.state,
                            "urlID" to snapshot.mediaId,
                        ),
                    ),
                )
            }
            runCatching { client.socket.soTimeout = 1000 }
            val input = client.socket.getInputStream()
            val scratch = ByteArray(512)
            while (running.get() && !client.isClosed) {
                try {
                    if (input.read(scratch) < 0) break
                } catch (_: SocketTimeoutException) {
                    continue
                } catch (_: IOException) {
                    break
                }
            }
        } catch (_: InterruptedException) {
            // Server stopped.
        } finally {
            client.close()
        }
    }

    private inner class ReverseClient(
        val socket: Socket,
        private val output: BufferedOutputStream,
    ) {
        private val closed = AtomicBoolean(false)
        private val writeLock = Any()

        val isClosed: Boolean
            get() = closed.get() || socket.isClosed

        fun send(payload: ByteArray) {
            if (isClosed) return
            synchronized(writeLock) {
                if (isClosed) return
                try {
                    output.write(payload)
                    output.flush()
                } catch (_: IOException) {
                    close()
                }
            }
        }

        fun close() {
            if (closed.compareAndSet(false, true)) {
                reverseClients -= this
                runCatching { socket.close() }
            }
        }
    }

    private fun hasV2Headers(request: LelinkHttpRequest): Boolean {
        return request.header("lelink-client-id") != null ||
            request.header("x-lelink-client-id") != null ||
            request.header("lelink-session-id") != null ||
            request.header("x-lelink-session-id") != null
    }

    companion object {
        private const val TAG = "LelinkHttpServer"
        private const val CLIENT_IDLE_TIMEOUT_MS = 30_000
        private const val MAX_REQUESTS_PER_CONNECTION = 256
        private const val PLIST_XML = "text/x-apple-plist+xml"
        private val INITIAL_REVERSE_STATES = setOf("loading", "playing", "paused")
        private val V2_CAPABILITY_PATHS = setOf("/lelink-player-info", "/lelink-playinfo", "/lelink-info")
    }
}
