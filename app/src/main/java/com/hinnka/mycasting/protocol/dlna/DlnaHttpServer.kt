package com.hinnka.mycasting.protocol.dlna

import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.EOFException
import java.io.InputStream
import java.io.OutputStream
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketException
import java.net.SocketTimeoutException
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Lightweight, low-memory HTTP/1.1 + SOAP + GENA server for UPnP MediaRenderer:1.
 *
 * Binds [preferredPort] (default `49152`), falling back to an ephemeral port if occupied.
 * Supports `GET`/`HEAD` for `/description.xml` and SCPD XMLs, `POST` SOAP control actions
 * (including `Content-Length`, `Transfer-Encoding: chunked`, and `Expect: 100-continue`),
 * and GENA `SUBSCRIBE` / `UNSUBSCRIBE`.
 */
class DlnaHttpServer(
    private val udn: String,
    private val friendlyNameProvider: () -> String,
    private val soapHandler: DlnaSoapHandler,
    private val genaEventManager: GenaEventManager,
    private val preferredPort: Int = DlnaConstants.DEFAULT_HTTP_PORT,
) {
    private val running = AtomicBoolean(false)

    @Volatile
    private var serverSocket: ServerSocket? = null

    @Volatile
    private var scope: CoroutineScope? = null

    @Volatile
    private var acceptJob: Job? = null

    @Volatile
    var boundPort: Int = -1
        private set

    val isRunning: Boolean
        get() = running.get()

    @Synchronized
    fun start(): Int {
        if (running.get()) return boundPort

        val socket = bindServerSocket(preferredPort)
        serverSocket = socket
        boundPort = socket.localPort
        running.set(true)

        val serverScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        scope = serverScope
        val workerDispatcher = Dispatchers.IO.limitedParallelism(MAX_CONCURRENT_CONNECTIONS)

        acceptJob = serverScope.launch {
            while (isActive && running.get()) {
                try {
                    val client = socket.accept()
                    serverScope.launch(workerDispatcher) {
                        handleClientSocket(client)
                    }
                } catch (_: SocketException) {
                    if (!running.get()) break
                } catch (e: Exception) {
                    if (running.get()) {
                        Log.w(TAG, "Error accepting DLNA HTTP connection", e)
                    }
                }
            }
        }
        return boundPort
    }

    @Synchronized
    fun stop() {
        if (!running.compareAndSet(true, false)) return
        acceptJob?.cancel()
        acceptJob = null
        runCatching { serverSocket?.close() }
        serverSocket = null
        boundPort = -1
        scope?.cancel()
        scope = null
    }

    private fun bindServerSocket(preferred: Int): ServerSocket {
        if (preferred > 0) {
            try {
                return ServerSocket().apply {
                    reuseAddress = true
                    bind(InetSocketAddress(preferred), BACKLOG)
                }
            } catch (e: Exception) {
                Log.w(TAG, "Preferred DLNA HTTP port $preferred busy, falling back to ephemeral port: ${e.message}")
            }
        }
        return ServerSocket().apply {
            reuseAddress = true
            bind(InetSocketAddress(0), BACKLOG)
        }
    }

    private fun handleClientSocket(socket: Socket) {
        socket.use { client ->
            runCatching {
                client.soTimeout = CLIENT_READ_TIMEOUT_MS
                client.tcpNoDelay = true
            }
            val input = BufferedInputStream(client.getInputStream(), 8192)
            val output = client.getOutputStream()
            val remoteIp = client.inetAddress?.hostAddress.orEmpty()

            var requestsHandled = 0
            while (running.get() && requestsHandled < MAX_REQUESTS_PER_CONNECTION) {
                val request = try {
                    readHttpRequest(input, output) ?: break
                } catch (_: SocketTimeoutException) {
                    break
                } catch (_: EOFException) {
                    break
                } catch (_: SocketException) {
                    break
                } catch (e: Exception) {
                    Log.d(TAG, "Malformed HTTP request from $remoteIp: ${e.message}")
                    runCatching {
                        writeHttpResponse(
                            output = output,
                            statusCode = 400,
                            statusMessage = "Bad Request",
                            contentType = "text/plain; charset=\"utf-8\"",
                            body = "Bad Request".toByteArray(Charsets.UTF_8),
                            keepAlive = false,
                        )
                    }
                    break
                }

                requestsHandled++
                val connectionHeader = request.headers["connection"]?.lowercase(Locale.US)
                val keepAlive = when {
                    connectionHeader?.contains("close") == true -> false
                    request.version.equals("HTTP/1.0", ignoreCase = true) ->
                        connectionHeader?.contains("keep-alive") == true
                    else -> true
                }

                try {
                    dispatchRequest(request, remoteIp, output, keepAlive)
                } catch (e: Exception) {
                    Log.w(TAG, "Unhandled error processing ${request.method} ${request.path}", e)
                    runCatching {
                        writeHttpResponse(
                            output = output,
                            statusCode = 500,
                            statusMessage = "Internal Server Error",
                            contentType = "text/plain; charset=\"utf-8\"",
                            body = "Internal Server Error".toByteArray(Charsets.UTF_8),
                            keepAlive = false,
                        )
                    }
                    break
                }

                if (!keepAlive) break
            }
        }
    }

    private fun dispatchRequest(
        request: HttpRequest,
        remoteIp: String,
        output: OutputStream,
        keepAlive: Boolean,
    ) {
        val path = request.path.substringBefore('?')
        val method = request.method.uppercase(Locale.US)

        when (method) {
            "GET", "HEAD" -> handleGetOrHead(method == "HEAD", path, output, keepAlive)
            "POST" -> handlePost(path, request, remoteIp, output, keepAlive)
            "SUBSCRIBE" -> handleGenaSubscribe(path, request, output, keepAlive)
            "UNSUBSCRIBE" -> handleGenaUnsubscribe(path, request, output, keepAlive)
            else -> writeHttpResponse(
                output = output,
                statusCode = 405,
                statusMessage = "Method Not Allowed",
                contentType = "text/plain; charset=\"utf-8\"",
                body = "Method Not Allowed".toByteArray(Charsets.UTF_8),
                keepAlive = keepAlive,
            )
        }
    }

    private fun handleGetOrHead(
        headOnly: Boolean,
        path: String,
        output: OutputStream,
        keepAlive: Boolean,
    ) {
        val xml: String? = when (path) {
            DlnaConstants.PATH_DESCRIPTION, "/", "/dmr.xml" ->
                DlnaXmlUtils.buildDescriptionXml(
                    friendlyName = friendlyNameProvider(),
                    udn = udn,
                )

            DlnaConstants.PATH_SCPD_AV_TRANSPORT -> DlnaXmlUtils.buildAvTransportScpdXml()
            DlnaConstants.PATH_SCPD_RENDERING_CONTROL -> DlnaXmlUtils.buildRenderingControlScpdXml()
            DlnaConstants.PATH_SCPD_CONNECTION_MANAGER -> DlnaXmlUtils.buildConnectionManagerScpdXml()
            else -> null
        }

        if (xml == null) {
            writeHttpResponse(
                output = output,
                statusCode = 404,
                statusMessage = "Not Found",
                contentType = "text/plain; charset=\"utf-8\"",
                body = if (headOnly) ByteArray(0) else "Not Found".toByteArray(Charsets.UTF_8),
                keepAlive = keepAlive,
                headOnly = headOnly,
            )
            return
        }

        val bytes = xml.toByteArray(Charsets.UTF_8)
        writeHttpResponse(
            output = output,
            statusCode = 200,
            statusMessage = "OK",
            contentType = "text/xml; charset=\"utf-8\"",
            body = bytes,
            keepAlive = keepAlive,
            headOnly = headOnly,
        )
    }

    private fun handlePost(
        path: String,
        request: HttpRequest,
        remoteIp: String,
        output: OutputStream,
        keepAlive: Boolean,
    ) {
        if (path != DlnaConstants.PATH_CONTROL_AV_TRANSPORT &&
            path != DlnaConstants.PATH_CONTROL_RENDERING_CONTROL &&
            path != DlnaConstants.PATH_CONTROL_CONNECTION_MANAGER
        ) {
            writeHttpResponse(
                output = output,
                statusCode = 404,
                statusMessage = "Not Found",
                contentType = "text/plain; charset=\"utf-8\"",
                body = "Not Found".toByteArray(Charsets.UTF_8),
                keepAlive = keepAlive,
            )
            return
        }

        val soapResponse = soapHandler.handleSoapAction(
            controlPath = path,
            soapActionHeader = request.headers["soapaction"],
            requestBody = request.body,
            clientAddress = remoteIp,
            userAgent = request.headers["user-agent"],
        )

        writeHttpResponse(
            output = output,
            statusCode = soapResponse.statusCode,
            statusMessage = soapResponse.statusMessage,
            contentType = "text/xml; charset=\"utf-8\"",
            body = soapResponse.bodyXml.toByteArray(Charsets.UTF_8),
            extraHeaders = mapOf("EXT" to ""),
            keepAlive = keepAlive,
        )
    }

    private fun handleGenaSubscribe(
        path: String,
        request: HttpRequest,
        output: OutputStream,
        keepAlive: Boolean,
    ) {
        if (!isKnownEventPath(path)) {
            writeHttpResponse(output, 404, "Not Found", null, ByteArray(0), keepAlive = keepAlive)
            return
        }
        val response = genaEventManager.handleSubscribe(path, request.headers)
        writeHttpResponse(
            output = output,
            statusCode = response.statusCode,
            statusMessage = response.statusMessage,
            contentType = null,
            body = ByteArray(0),
            extraHeaders = response.headers,
            keepAlive = keepAlive,
        )
    }

    private fun handleGenaUnsubscribe(
        path: String,
        request: HttpRequest,
        output: OutputStream,
        keepAlive: Boolean,
    ) {
        if (!isKnownEventPath(path)) {
            writeHttpResponse(output, 404, "Not Found", null, ByteArray(0), keepAlive = keepAlive)
            return
        }
        val response = genaEventManager.handleUnsubscribe(path, request.headers)
        writeHttpResponse(
            output = output,
            statusCode = response.statusCode,
            statusMessage = response.statusMessage,
            contentType = null,
            body = ByteArray(0),
            extraHeaders = response.headers,
            keepAlive = keepAlive,
        )
    }

    private fun isKnownEventPath(path: String): Boolean =
        path == DlnaConstants.PATH_EVENT_AV_TRANSPORT ||
            path == DlnaConstants.PATH_EVENT_RENDERING_CONTROL ||
            path == DlnaConstants.PATH_EVENT_CONNECTION_MANAGER

    private fun readHttpRequest(input: InputStream, output: OutputStream): HttpRequest? {
        val requestLine = readLineCrlf(input) ?: return null
        if (requestLine.isEmpty()) return null

        val parts = requestLine.split(' ')
        if (parts.size < 2) throw IllegalArgumentException("Invalid request line: $requestLine")
        val method = parts[0]
        val path = parts[1]
        val version = if (parts.size >= 3) parts[2] else "HTTP/1.1"

        val headers = LinkedHashMap<String, String>()
        var headerCount = 0
        while (true) {
            val line = readLineCrlf(input) ?: break
            if (line.isEmpty()) break
            if (++headerCount > MAX_HEADERS) throw IllegalArgumentException("Too many headers")
            val colon = line.indexOf(':')
            if (colon > 0) {
                val key = line.substring(0, colon).trim().lowercase(Locale.US)
                val value = line.substring(colon + 1).trim()
                headers[key] = value
            }
        }

        // Honor Expect: 100-continue if sent by control point
        if (headers["expect"]?.equals("100-continue", ignoreCase = true) == true) {
            output.write("HTTP/1.1 100 Continue\r\n\r\n".toByteArray(Charsets.US_ASCII))
            output.flush()
        }

        val transferEncoding = headers["transfer-encoding"]?.lowercase(Locale.US)
        val bodyBytes = when {
            transferEncoding?.contains("chunked") == true -> readChunkedBody(input)
            else -> {
                val contentLength = headers["content-length"]?.toIntOrNull() ?: 0
                if (contentLength > MAX_BODY_BYTES) {
                    throw IllegalArgumentException("Request body too large: $contentLength")
                }
                if (contentLength > 0) readExactBytes(input, contentLength) else ByteArray(0)
            }
        }

        return HttpRequest(
            method = method,
            path = path,
            version = version,
            headers = headers,
            body = String(bodyBytes, Charsets.UTF_8),
        )
    }

    private fun readLineCrlf(input: InputStream): String? {
        val baos = ByteArrayOutputStream(128)
        var b = input.read()
        if (b == -1) return null
        while (b != -1) {
            if (b == '\n'.code) break
            if (b != '\r'.code) {
                baos.write(b)
                if (baos.size() > MAX_LINE_BYTES) {
                    throw IllegalArgumentException("Header line exceeds limit")
                }
            }
            b = input.read()
        }
        return baos.toString(Charsets.ISO_8859_1.name())
    }

    private fun readExactBytes(input: InputStream, length: Int): ByteArray {
        val result = ByteArray(length)
        var offset = 0
        while (offset < length) {
            val read = input.read(result, offset, length - offset)
            if (read == -1) throw EOFException("Unexpected EOF reading body ($offset/$length)")
            offset += read
        }
        return result
    }

    private fun readChunkedBody(input: InputStream): ByteArray {
        val out = ByteArrayOutputStream()
        while (true) {
            val sizeLine = readLineCrlf(input) ?: throw EOFException("Unexpected EOF in chunk size")
            val chunkSize = sizeLine.substringBefore(';').trim().toIntOrNull(16)
                ?: throw IllegalArgumentException("Invalid chunk size: $sizeLine")
            if (chunkSize == 0) {
                // Consume trailing headers/blank line
                while (true) {
                    val trailer = readLineCrlf(input)
                    if (trailer.isNullOrEmpty()) break
                }
                break
            }
            if (out.size() + chunkSize > MAX_BODY_BYTES) {
                throw IllegalArgumentException("Chunked body exceeds limit")
            }
            out.write(readExactBytes(input, chunkSize))
            readLineCrlf(input) // trailing CRLF after chunk payload
        }
        return out.toByteArray()
    }

    private fun writeHttpResponse(
        output: OutputStream,
        statusCode: Int,
        statusMessage: String,
        contentType: String?,
        body: ByteArray,
        extraHeaders: Map<String, String> = emptyMap(),
        keepAlive: Boolean = true,
        headOnly: Boolean = false,
    ) {
        val headerText = buildString(256) {
            append("HTTP/1.1 ").append(statusCode).append(' ').append(statusMessage).append("\r\n")
            if (!extraHeaders.containsKey("SERVER")) {
                append("SERVER: ").append(DlnaConstants.SERVER_HEADER).append("\r\n")
            }
            if (!extraHeaders.containsKey("DATE")) {
                append("DATE: ").append(SsdpServer.formatHttpDate()).append("\r\n")
            }
            if (!contentType.isNullOrEmpty()) {
                append("CONTENT-TYPE: ").append(contentType).append("\r\n")
            }
            append("CONTENT-LENGTH: ").append(body.size).append("\r\n")
            for ((k, v) in extraHeaders) {
                append(k).append(": ").append(v).append("\r\n")
            }
            append("CONNECTION: ").append(if (keepAlive) "keep-alive" else "close").append("\r\n")
            append("\r\n")
        }
        output.write(headerText.toByteArray(Charsets.UTF_8))
        if (!headOnly && body.isNotEmpty()) {
            output.write(body)
        }
        output.flush()
    }

    private data class HttpRequest(
        val method: String,
        val path: String,
        val version: String,
        val headers: Map<String, String>,
        val body: String,
    )

    companion object {
        private const val TAG = "DlnaHttpServer"
        private const val BACKLOG = 32
        private const val MAX_CONCURRENT_CONNECTIONS = 16
        private const val CLIENT_READ_TIMEOUT_MS = 10_000
        private const val MAX_REQUESTS_PER_CONNECTION = 64
        private const val MAX_HEADERS = 64
        private const val MAX_LINE_BYTES = 8 * 1024
        private const val MAX_BODY_BYTES = 512 * 1024 // 512 KB cap for SOAP/DIDL XML
    }
}
