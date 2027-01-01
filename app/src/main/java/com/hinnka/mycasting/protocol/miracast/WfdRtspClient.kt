package com.hinnka.mycasting.protocol.miracast

import android.util.Log
import com.hinnka.mycasting.core.model.AppSettings
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.EOFException
import java.io.IOException
import java.io.OutputStream
import java.net.InetSocketAddress
import java.net.Socket
import java.net.SocketTimeoutException
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * Negotiated WFD RTSP session parameters established after M4–M7.
 */
data class WfdNegotiatedSession(
    val sourceHost: String,
    val sourceControlPort: Int,
    val localRtpPort: Int,
    val presentationUrl: String,
    val rtspSessionId: String,
    val videoFormat: NegotiatedVideoFormat,
    val audioFormat: NegotiatedAudioFormat,
)

/**
 * Lifecycle & control callbacks emitted by [WfdRtspClient].
 */
interface WfdRtspListener {
    fun onConnected(sourceHost: String, sourcePort: Int) = Unit
    fun onStreamingStarted(session: WfdNegotiatedSession)
    fun onPaused() = Unit
    fun onResumed() = Unit
    fun onKeepAlive() = Unit
    fun onSessionEnded(reason: String, error: Throwable? = null)
}

/**
 * Wi-Fi Display (Miracast WFD 1.0) RTSP Sink state machine.
 *
 * Connects as a TCP client to the Source's WFD control port (default `7236`) with retry backoff
 * up to 10 seconds, handles Source-driven M1/M3/M4/M5/M16 requests alongside Sink-driven
 * M2/M6/M7/M8/M9/M13 messages on the shared bidirectional RTSP socket.
 */
class WfdRtspClient(
    private val sourceHost: String,
    private val sourcePort: Int = WfdCapabilities.DEFAULT_CONTROL_PORT,
    private val localRtpPort: Int,
    private val settings: AppSettings,
    private val listener: WfdRtspListener,
    private val connectMaxDurationMs: Long = DEFAULT_CONNECT_MAX_DURATION_MS,
    private val socketReadTimeoutMs: Int = DEFAULT_SOCKET_READ_TIMEOUT_MS,
) {

    enum class State {
        IDLE,
        CONNECTING,
        NEGOTIATING,
        PLAYING,
        PAUSED,
        CLOSED,
    }

    private enum class PendingRequestType {
        M2_OPTIONS,
        M6_SETUP,
        M7_PLAY,
        M8_TEARDOWN,
        M9_PAUSE,
        M13_IDR,
    }

    private sealed interface RtspMessage {
        val headers: Map<String, String>
        val body: String

        fun header(name: String): String? = headers[name.lowercase(Locale.US)]
        fun cseq(): Int = header("cseq")?.trim()?.toIntOrNull() ?: 0

        data class Request(
            val method: String,
            val uri: String,
            override val headers: Map<String, String>,
            override val body: String,
        ) : RtspMessage

        data class Response(
            val statusCode: Int,
            val reason: String,
            override val headers: Map<String, String>,
            override val body: String,
        ) : RtspMessage
    }

    private val closed = AtomicBoolean(false)
    private val sinkCSeq = AtomicInteger(0)
    private val writeLock = Any()
    private val pendingRequests = ConcurrentHashMap<Int, PendingRequestType>()

    @Volatile
    var state: State = State.IDLE
        private set

    @Volatile
    private var socket: Socket? = null

    @Volatile
    private var outputStream: OutputStream? = null

    @Volatile
    private var presentationUrl: String = "rtsp://$sourceHost/wfd1.0/streamid=0"

    @Volatile
    private var rtspSessionId: String? = null

    @Volatile
    private var negotiatedVideo: NegotiatedVideoFormat = NegotiatedVideoFormat(
        width = if (settings.maxResolution.width >= 1920) 1920 else 1280,
        height = if (settings.maxResolution.height >= 1080) 1080 else 720,
        fps = if (settings.maxFps >= 60) 60 else 30,
    )

    @Volatile
    private var negotiatedAudio: NegotiatedAudioFormat = NegotiatedAudioFormat()

    @Volatile
    private var m2Sent: Boolean = false

    @Volatile
    private var streamingStartedNotified: Boolean = false

    /**
     * Connects to the Miracast Source and runs the bidirectional RTSP loop until teardown,
     * disconnection, or cancellation.
     */
    suspend fun runSession() = withContext(Dispatchers.IO) {
        if (closed.get()) return@withContext
        state = State.CONNECTING

        val connectedSocket = connectWithBackoff()
        if (connectedSocket == null) {
            state = State.CLOSED
            if (!closed.get()) {
                listener.onSessionEnded("Unable to connect to Miracast source $sourceHost:$sourcePort")
            }
            return@withContext
        }

        socket = connectedSocket
        outputStream = connectedSocket.getOutputStream()
        val input = BufferedInputStream(connectedSocket.getInputStream(), 8192)
        state = State.NEGOTIATING
        listener.onConnected(sourceHost, sourcePort)

        var endReason = "Session closed"
        var endError: Throwable? = null

        try {
            while (isActive && !closed.get()) {
                val msg = try {
                    readRtspMessage(input)
                } catch (_: SocketTimeoutException) {
                    // Keep waiting unless explicitly closed
                    continue
                } catch (_: EOFException) {
                    endReason = "Source closed RTSP connection"
                    break
                }

                when (msg) {
                    is RtspMessage.Request -> handleSourceRequest(msg)
                    is RtspMessage.Response -> handleSourceResponse(msg)
                }

                if (state == State.CLOSED) {
                    endReason = "Teardown completed"
                    break
                }
            }
        } catch (e: CancellationException) {
            endReason = "Cancelled"
            throw e
        } catch (e: Exception) {
            if (!closed.get()) {
                Log.w(TAG, "RTSP session loop ended with error", e)
                endReason = e.message ?: e.javaClass.simpleName
                endError = e
            } else {
                endReason = "Disconnected by sink"
            }
        } finally {
            closeInternal()
            listener.onSessionEnded(endReason, endError)
        }
    }

    /**
     * Sends M13 `SET_PARAMETER` with `wfd_idr_request` so the Source emits an immediate H.264/HEVC IDR keyframe.
     */
    fun requestIdr(): Boolean {
        if (closed.get() || (state != State.PLAYING && state != State.NEGOTIATING)) return false
        val body = "wfd_idr_request\r\n"
        val cseq = nextCSeq()
        pendingRequests[cseq] = PendingRequestType.M13_IDR
        val extraHeaders = buildList {
            rtspSessionId?.let { add("Session: $it") }
            add("Content-Type: text/parameters")
        }
        return sendRequest("SET_PARAMETER", "rtsp://localhost/wfd1.0", cseq, extraHeaders, body)
    }

    /**
     * Initiates a clean Sink-side M8 `TEARDOWN` and closes the RTSP socket.
     */
    fun sendTeardownAndClose() {
        if (!closed.compareAndSet(false, true)) return
        val sid = rtspSessionId
        if (sid != null && outputStream != null) {
            val cseq = nextCSeq()
            pendingRequests[cseq] = PendingRequestType.M8_TEARDOWN
            runCatching {
                sendRequest(
                    method = "TEARDOWN",
                    uri = presentationUrl,
                    cseq = cseq,
                    extraHeaders = listOf("Session: $sid"),
                )
            }
        }
        closeInternal()
    }

    private suspend fun connectWithBackoff(): Socket? {
        val deadlineMs = System.currentTimeMillis() + connectMaxDurationMs
        var attempt = 0
        var backoffMs = 250L

        while (!closed.get()) {
            attempt++
            val remainingMs = deadlineMs - System.currentTimeMillis()
            if (remainingMs <= 0L && attempt > 1) break

            val candidate = Socket()
            try {
                val perAttemptTimeout = minOf(2000, remainingMs.coerceAtLeast(300L).toInt())
                candidate.tcpNoDelay = true
                candidate.keepAlive = true
                candidate.soTimeout = socketReadTimeoutMs
                candidate.connect(InetSocketAddress(sourceHost, sourcePort), perAttemptTimeout)
                Log.i(TAG, "Connected to Miracast source $sourceHost:$sourcePort on attempt $attempt")
                return candidate
            } catch (e: IOException) {
                runCatching { candidate.close() }
                if (closed.get()) return null
                val left = deadlineMs - System.currentTimeMillis()
                if (left <= 0L) {
                    Log.w(TAG, "Failed connecting to $sourceHost:$sourcePort after $attempt attempts", e)
                    return null
                }
                delay(minOf(backoffMs, left))
                backoffMs = (backoffMs * 3 / 2).coerceAtMost(1000L)
            }
        }
        return null
    }

    private fun handleSourceRequest(req: RtspMessage.Request) {
        val method = req.method.uppercase(Locale.US)
        val cseq = req.cseq()
        Log.d(TAG, "RTSP <- $method ${req.uri} (CSeq=$cseq)")

        when (method) {
            "OPTIONS" -> {
                // M1: Reply 200 OK with WFD public methods, then immediately send M2 OPTIONS.
                sendResponse(
                    cseq = cseq,
                    extraHeaders = listOf("Public: org.wfa.wfd1.0, GET_PARAMETER, SET_PARAMETER"),
                )
                if (!m2Sent) {
                    m2Sent = true
                    val m2CSeq = nextCSeq()
                    pendingRequests[m2CSeq] = PendingRequestType.M2_OPTIONS
                    sendRequest(
                        method = "OPTIONS",
                        uri = "*",
                        cseq = m2CSeq,
                        extraHeaders = listOf("Require: org.wfa.wfd1.0"),
                    )
                }
            }

            "GET_PARAMETER" -> {
                val requestedKeys = parseParameterKeys(req.body)
                if (requestedKeys.isEmpty()) {
                    // M16 Keepalive: respond 200 OK promptly.
                    val headers = buildList {
                        rtspSessionId?.let { add("Session: $it") }
                    }
                    sendResponse(cseq = cseq, extraHeaders = headers)
                    listener.onKeepAlive()
                } else {
                    // M3 Capability discovery: reply with requested WFD capabilities.
                    val capabilities = WfdCapabilities.buildM3Parameters(settings, localRtpPort)
                    val responseBody = buildString {
                        for (key in requestedKeys) {
                            val value = capabilities[key] ?: capabilities.entries
                                .firstOrNull { it.key.equals(key, ignoreCase = true) }?.value
                                ?: "none"
                            append(key).append(": ").append(value).append("\r\n")
                        }
                    }
                    Log.d(TAG, "M3 req=$requestedKeys -> resp=${responseBody.replace("\r\n", " | ")}")
                    sendResponse(
                        cseq = cseq,
                        extraHeaders = listOf("Content-Type: text/parameters"),
                        body = responseBody,
                    )
                }
            }

            "SET_PARAMETER" -> {
                Log.d(TAG, "M4/SET_PARAM <- ${req.body.replace("\r\n", " | ")}")
                val params = parseParameterMap(req.body)
                applyNegotiatedParameters(params)

                val triggerMethod = params["wfd_trigger_method"]?.trim()?.uppercase(Locale.US)
                val isStandby = params.keys.any { it.equals("wfd_standby", ignoreCase = true) }

                val headers = buildList {
                    rtspSessionId?.let { add("Session: $it") }
                }
                sendResponse(cseq = cseq, extraHeaders = headers)

                if (isStandby) {
                    state = State.PAUSED
                    listener.onPaused()
                }

                when (triggerMethod) {
                    "SETUP" -> sendM6Setup()
                    "PLAY" -> sendM7Play()
                    "PAUSE" -> sendM9Pause()
                    "TEARDOWN" -> {
                        sendM8Teardown()
                        state = State.CLOSED
                    }
                }
            }

            else -> {
                sendResponse(
                    cseq = cseq,
                    statusCode = 501,
                    reason = "Not Implemented",
                )
            }
        }
    }

    private fun handleSourceResponse(resp: RtspMessage.Response) {
        val cseq = resp.cseq()
        val requestType = pendingRequests.remove(cseq)
        Log.d(TAG, "RTSP <- ${resp.statusCode} ${resp.reason} (CSeq=$cseq, type=$requestType)")

        if (resp.statusCode !in 200..299) {
            if (requestType == PendingRequestType.M6_SETUP || requestType == PendingRequestType.M7_PLAY) {
                Log.w(TAG, "RTSP $requestType rejected with ${resp.statusCode} ${resp.reason}")
                state = State.CLOSED
            }
            return
        }

        when (requestType) {
            PendingRequestType.M2_OPTIONS -> {
                // Ready for M3 GET_PARAMETER from Source
            }

            PendingRequestType.M6_SETUP -> {
                val rawSession = resp.header("session")
                if (!rawSession.isNullOrBlank()) {
                    rtspSessionId = rawSession.substringBefore(";").trim()
                }
                if (rtspSessionId.isNullOrBlank()) {
                    rtspSessionId = "1"
                }
                sendM7Play()
            }

            PendingRequestType.M7_PLAY -> {
                val wasPaused = state == State.PAUSED
                state = State.PLAYING
                if (!streamingStartedNotified) {
                    streamingStartedNotified = true
                    listener.onStreamingStarted(
                        WfdNegotiatedSession(
                            sourceHost = sourceHost,
                            sourceControlPort = sourcePort,
                            localRtpPort = localRtpPort,
                            presentationUrl = presentationUrl,
                            rtspSessionId = rtspSessionId.orEmpty(),
                            videoFormat = negotiatedVideo,
                            audioFormat = negotiatedAudio,
                        ),
                    )
                } else if (wasPaused) {
                    listener.onResumed()
                }
            }

            PendingRequestType.M9_PAUSE -> {
                state = State.PAUSED
                listener.onPaused()
            }

            PendingRequestType.M8_TEARDOWN -> {
                state = State.CLOSED
            }

            PendingRequestType.M13_IDR, null -> Unit
        }
    }

    private fun applyNegotiatedParameters(params: Map<String, String>) {
        params["wfd_presentation_url"]?.let { raw ->
            val candidate = raw.trim().split(Regex("\\s+"))
                .firstOrNull { it.isNotEmpty() && !it.equals("none", ignoreCase = true) }
            if (candidate != null) {
                presentationUrl = candidate
            }
        }
        params["wfd_video_formats"]?.let { raw ->
            negotiatedVideo = WfdCapabilities.parseNegotiatedVideoFormat(raw, negotiatedVideo)
        }
        params["wfd_audio_codecs"]?.let { raw ->
            negotiatedAudio = WfdCapabilities.parseNegotiatedAudioCodec(raw, negotiatedAudio)
        }
    }

    private fun sendM6Setup() {
        val cseq = nextCSeq()
        pendingRequests[cseq] = PendingRequestType.M6_SETUP
        sendRequest(
            method = "SETUP",
            uri = presentationUrl,
            cseq = cseq,
            extraHeaders = listOf("Transport: RTP/AVP/UDP;unicast;client_port=$localRtpPort"),
        )
    }

    private fun sendM7Play() {
        val cseq = nextCSeq()
        pendingRequests[cseq] = PendingRequestType.M7_PLAY
        val headers = buildList {
            rtspSessionId?.let { add("Session: $it") }
        }
        sendRequest(
            method = "PLAY",
            uri = presentationUrl,
            cseq = cseq,
            extraHeaders = headers,
        )
    }

    private fun sendM9Pause() {
        val cseq = nextCSeq()
        pendingRequests[cseq] = PendingRequestType.M9_PAUSE
        val headers = buildList {
            rtspSessionId?.let { add("Session: $it") }
        }
        sendRequest(
            method = "PAUSE",
            uri = presentationUrl,
            cseq = cseq,
            extraHeaders = headers,
        )
    }

    private fun sendM8Teardown() {
        val cseq = nextCSeq()
        pendingRequests[cseq] = PendingRequestType.M8_TEARDOWN
        val headers = buildList {
            rtspSessionId?.let { add("Session: $it") }
        }
        sendRequest(
            method = "TEARDOWN",
            uri = presentationUrl,
            cseq = cseq,
            extraHeaders = headers,
        )
    }

    private fun sendRequest(
        method: String,
        uri: String,
        cseq: Int,
        extraHeaders: List<String> = emptyList(),
        body: String = "",
    ): Boolean {
        val bodyBytes = body.toByteArray(Charsets.UTF_8)
        val payload = buildString {
            append(method).append(' ').append(uri).append(" RTSP/1.0\r\n")
            append("CSeq: ").append(cseq).append("\r\n")
            for (header in extraHeaders) {
                append(header).append("\r\n")
            }
            if (bodyBytes.isNotEmpty()) {
                append("Content-Length: ").append(bodyBytes.size).append("\r\n")
            }
            append("\r\n")
        }
        return writeRaw(payload.toByteArray(Charsets.UTF_8), bodyBytes)
    }

    private fun sendResponse(
        cseq: Int,
        statusCode: Int = 200,
        reason: String = "OK",
        extraHeaders: List<String> = emptyList(),
        body: String = "",
    ): Boolean {
        val bodyBytes = body.toByteArray(Charsets.UTF_8)
        val payload = buildString {
            append("RTSP/1.0 ").append(statusCode).append(' ').append(reason).append("\r\n")
            append("CSeq: ").append(cseq).append("\r\n")
            for (header in extraHeaders) {
                append(header).append("\r\n")
            }
            if (bodyBytes.isNotEmpty()) {
                append("Content-Length: ").append(bodyBytes.size).append("\r\n")
            }
            append("\r\n")
        }
        return writeRaw(payload.toByteArray(Charsets.UTF_8), bodyBytes)
    }

    private fun writeRaw(headerBytes: ByteArray, bodyBytes: ByteArray): Boolean {
        synchronized(writeLock) {
            val out = outputStream ?: return false
            return try {
                // Combine header + body into a single write() so TCP_NODELAY sends the full
                // RTSP message in one TCP segment (Qualcomm WFD's single-recv parser drops the
                // M3 body if headers and body arrive in separate segments).
                if (bodyBytes.isEmpty()) {
                    out.write(headerBytes)
                } else {
                    val combined = ByteArray(headerBytes.size + bodyBytes.size)
                    System.arraycopy(headerBytes, 0, combined, 0, headerBytes.size)
                    System.arraycopy(bodyBytes, 0, combined, headerBytes.size, bodyBytes.size)
                    out.write(combined)
                }
                out.flush()
                true
            } catch (e: IOException) {
                Log.w(TAG, "Failed writing RTSP message", e)
                false
            }
        }
    }

    private fun readRtspMessage(input: BufferedInputStream): RtspMessage {
        // Skip any stray blank lines between RTSP frames
        var startLine: String
        while (true) {
            startLine = readLineCrLf(input) ?: throw EOFException("RTSP EOF")
            if (startLine.isNotEmpty()) break
        }

        val headers = LinkedHashMap<String, String>()
        while (true) {
            val line = readLineCrLf(input) ?: throw EOFException("RTSP EOF in headers")
            if (line.isEmpty()) break
            val colonIdx = line.indexOf(':')
            if (colonIdx > 0) {
                val key = line.substring(0, colonIdx).trim().lowercase(Locale.US)
                val value = line.substring(colonIdx + 1).trim()
                headers[key] = value
            }
        }

        val contentLength = headers["content-length"]?.toIntOrNull()?.coerceIn(0, MAX_BODY_BYTES) ?: 0
        val body = if (contentLength > 0) {
            val buf = ByteArray(contentLength)
            var readTotal = 0
            while (readTotal < contentLength) {
                val n = input.read(buf, readTotal, contentLength - readTotal)
                if (n < 0) throw EOFException("RTSP EOF in body")
                readTotal += n
            }
            String(buf, Charsets.UTF_8)
        } else {
            ""
        }

        return if (startLine.startsWith("RTSP/", ignoreCase = true)) {
            val parts = startLine.split(' ', limit = 3)
            val code = parts.getOrNull(1)?.toIntOrNull() ?: 500
            val reason = parts.getOrNull(2).orEmpty()
            RtspMessage.Response(code, reason, headers, body)
        } else {
            val parts = startLine.split(' ', limit = 3)
            val method = parts.getOrNull(0).orEmpty()
            val uri = parts.getOrNull(1).orEmpty()
            RtspMessage.Request(method, uri, headers, body)
        }
    }

    private fun readLineCrLf(input: BufferedInputStream): String? {
        val baos = ByteArrayOutputStream(128)
        var sawAny = false
        while (true) {
            val ch = input.read()
            if (ch == -1) {
                return if (sawAny) baos.toString(Charsets.UTF_8.name()) else null
            }
            sawAny = true
            if (ch == '\n'.code) {
                val bytes = baos.toByteArray()
                val len = if (bytes.isNotEmpty() && bytes[bytes.size - 1] == '\r'.code.toByte()) {
                    bytes.size - 1
                } else {
                    bytes.size
                }
                return String(bytes, 0, len, Charsets.UTF_8)
            }
            if (baos.size() < MAX_HEADER_LINE_BYTES) {
                baos.write(ch)
            }
        }
    }

    private fun parseParameterKeys(body: String): List<String> {
        if (body.isBlank()) return emptyList()
        return body.lineSequence()
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .map { line -> line.substringBefore(':').trim() }
            .filter { it.isNotEmpty() }
            .toList()
    }

    private fun parseParameterMap(body: String): Map<String, String> {
        if (body.isBlank()) return emptyMap()
        val result = LinkedHashMap<String, String>()
        for (rawLine in body.lineSequence()) {
            val line = rawLine.trim()
            if (line.isEmpty()) continue
            val colonIdx = line.indexOf(':')
            if (colonIdx > 0) {
                val key = line.substring(0, colonIdx).trim().lowercase(Locale.US)
                val value = line.substring(colonIdx + 1).trim()
                result[key] = value
            } else {
                result[line.lowercase(Locale.US)] = ""
            }
        }
        return result
    }

    private fun nextCSeq(): Int = sinkCSeq.incrementAndGet()

    private fun closeInternal() {
        closed.set(true)
        state = State.CLOSED
        synchronized(writeLock) {
            outputStream = null
        }
        runCatching { socket?.close() }
        socket = null
    }

    companion object {
        private const val TAG = "WfdRtspClient"
        private const val DEFAULT_CONNECT_MAX_DURATION_MS = 10_000L
        private const val DEFAULT_SOCKET_READ_TIMEOUT_MS = 15_000
        private const val MAX_HEADER_LINE_BYTES = 4096
        private const val MAX_BODY_BYTES = 64 * 1024
    }
}
