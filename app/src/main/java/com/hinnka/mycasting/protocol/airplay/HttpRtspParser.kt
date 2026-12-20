package com.hinnka.mycasting.protocol.airplay

import java.io.ByteArrayOutputStream
import java.io.EOFException
import java.io.InputStream
import java.io.OutputStream
import java.net.URLDecoder
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone

/**
 * Lightweight streaming HTTP/1.1 & RTSP/1.0 message parser and serializer shared by
 * [AirPlayHttpServer] and [AirPlayRtspMirrorServer].
 */
object HttpRtspParser {

    const val MAX_HEADER_LINE_LENGTH = 8192
    const val MAX_BODY_BYTES = 16 * 1024 * 1024 // 16 MB cap (supports high-res /photo PUTs)

    data class MessageRequest(
        val method: String,
        val target: String,
        val path: String,
        val queryParams: Map<String, String>,
        val version: String,
        val headers: Map<String, String>,
        val body: ByteArray,
    ) {
        fun header(name: String): String? {
            headers[name]?.let { return it }
            for ((k, v) in headers) {
                if (k.equals(name, ignoreCase = true)) return v
            }
            return null
        }

        val cseq: String?
            get() = header("CSeq")

        val contentType: String?
            get() = header("Content-Type")

        override fun equals(other: Any?): Boolean {
            if (this === other) return true
            if (other !is MessageRequest) return false
            return method == other.method &&
                target == other.target &&
                version == other.version &&
                headers == other.headers &&
                body.contentEquals(other.body)
        }

        override fun hashCode(): Int {
            var r = method.hashCode()
            r = 31 * r + target.hashCode()
            r = 31 * r + version.hashCode()
            r = 31 * r + headers.hashCode()
            r = 31 * r + body.contentHashCode()
            return r
        }
    }

    data class MessageResponse(
        val version: String = "HTTP/1.1",
        val statusCode: Int = 200,
        val reasonPhrase: String = defaultReasonPhrase(statusCode),
        val headers: MutableMap<String, String> = LinkedHashMap(),
        val body: ByteArray = ByteArray(0),
    )

    /**
     * Reads one HTTP/1.1 or RTSP/1.0 request from [input].
     * When [output] is supplied and the client sends `Expect: 100-continue` (common on large
     * iOS `PUT /photo` uploads), immediately sends `100 Continue` before reading the request body.
     * @return Parsed [MessageRequest], or `null` if the peer cleanly closed the stream before a request.
     */
    fun readRequest(input: InputStream, output: OutputStream? = null): MessageRequest? {
        var requestLine: String?
        do {
            requestLine = readLineCrLf(input) ?: return null
        } while (requestLine.isEmpty())

        val parts = requestLine.split(' ', limit = 3)
        if (parts.size < 3) {
            throw IllegalArgumentException("Malformed request line: $requestLine")
        }
        val method = parts[0].trim()
        val target = parts[1].trim()
        val version = parts[2].trim()

        val headers = LinkedHashMap<String, String>()
        while (true) {
            val line = readLineCrLf(input) ?: throw EOFException("Unexpected EOF while reading headers")
            if (line.isEmpty()) break
            val colon = line.indexOf(':')
            if (colon > 0) {
                val key = line.substring(0, colon).trim()
                val value = line.substring(colon + 1).trim()
                headers[key] = value
            }
        }

        if (output != null) {
            val expect = headers.entries
                .firstOrNull { it.key.equals("Expect", ignoreCase = true) }
                ?.value
            if (expect != null && expect.contains("100-continue", ignoreCase = true)) {
                val respVersion = if (version.startsWith("RTSP", ignoreCase = true)) "RTSP/1.0" else "HTTP/1.1"
                output.write("$respVersion 100 Continue\r\n\r\n".toByteArray(Charsets.ISO_8859_1))
                output.flush()
            }
        }

        val contentLength = headers.entries
            .firstOrNull { it.key.equals("Content-Length", ignoreCase = true) }
            ?.value?.toIntOrNull()
        val transferEncoding = headers.entries
            .firstOrNull { it.key.equals("Transfer-Encoding", ignoreCase = true) }
            ?.value?.lowercase(Locale.US)

        val body = when {
            transferEncoding?.contains("chunked") == true -> readChunkedBody(input)
            contentLength != null && contentLength > 0 -> {
                require(contentLength <= MAX_BODY_BYTES) { "Request body too large: $contentLength" }
                readExactBytes(input, contentLength)
            }
            else -> ByteArray(0)
        }

        val (path, queryParams) = parseTarget(target)
        return MessageRequest(
            method = method,
            target = target,
            path = path,
            queryParams = queryParams,
            version = version,
            headers = headers,
            body = body,
        )
    }

    fun writeResponse(output: OutputStream, response: MessageResponse) {
        val sb = StringBuilder(256)
        sb.append(response.version).append(' ')
            .append(response.statusCode).append(' ')
            .append(response.reasonPhrase).append("\r\n")

        var hasContentLength = false
        var hasDate = false
        for ((k, v) in response.headers) {
            if (k.equals("Content-Length", ignoreCase = true)) hasContentLength = true
            if (k.equals("Date", ignoreCase = true)) hasDate = true
            sb.append(k).append(": ").append(v).append("\r\n")
        }

        if (!hasDate) {
            sb.append("Date: ").append(formatHttpDate()).append("\r\n")
        }
        // Do not emit Content-Length on 101 Switching Protocols unless explicitly set
        if (!hasContentLength && response.statusCode != 101) {
            sb.append("Content-Length: ").append(response.body.size).append("\r\n")
        }
        sb.append("\r\n")

        output.write(sb.toString().toByteArray(Charsets.ISO_8859_1))
        if (response.body.isNotEmpty()) {
            output.write(response.body)
        }
        output.flush()
    }

    /**
     * Serializes a reverse PTTH HTTP/1.1 request (e.g. `POST /event HTTP/1.1`) sent from the
     * AirPlay receiver back to the client over the upgraded `/reverse` socket.
     */
    fun writeReverseRequest(
        output: OutputStream,
        method: String,
        path: String,
        headers: Map<String, String>,
        body: ByteArray,
    ) {
        val sb = StringBuilder(256)
        sb.append(method).append(' ').append(path).append(" HTTP/1.1\r\n")
        for ((k, v) in headers) {
            sb.append(k).append(": ").append(v).append("\r\n")
        }
        sb.append("Content-Length: ").append(body.size).append("\r\n\r\n")
        output.write(sb.toString().toByteArray(Charsets.ISO_8859_1))
        if (body.isNotEmpty()) {
            output.write(body)
        }
        output.flush()
    }

    fun parseTarget(target: String): Pair<String, Map<String, String>> {
        // Handle absolute URIs such as rtsp://192.168.1.5/123456 or http://host/play?a=1
        val normalized = if (target.startsWith("rtsp://", ignoreCase = true) ||
            target.startsWith("http://", ignoreCase = true) ||
            target.startsWith("https://", ignoreCase = true)
        ) {
            val schemeEnd = target.indexOf("://")
            val slashIdx = target.indexOf('/', schemeEnd + 3)
            if (slashIdx >= 0) target.substring(slashIdx) else "/"
        } else {
            target
        }

        val qIdx = normalized.indexOf('?')
        if (qIdx < 0) return normalized to emptyMap()

        val path = normalized.substring(0, qIdx)
        val query = normalized.substring(qIdx + 1)
        val params = LinkedHashMap<String, String>()
        for (pair in query.split('&')) {
            if (pair.isEmpty()) continue
            val eq = pair.indexOf('=')
            if (eq < 0) {
                params[decodeUrlComponent(pair)] = ""
            } else {
                val key = decodeUrlComponent(pair.substring(0, eq))
                val value = decodeUrlComponent(pair.substring(eq + 1))
                params[key] = value
            }
        }
        return path to params
    }

    private fun decodeUrlComponent(s: String): String {
        return runCatching { URLDecoder.decode(s, "UTF-8") }.getOrDefault(s)
    }

    private fun readLineCrLf(input: InputStream): String? {
        val buf = ByteArrayOutputStream(128)
        var sawAny = false
        while (true) {
            val b = input.read()
            if (b == -1) {
                return if (!sawAny) null else String(buf.toByteArray(), Charsets.ISO_8859_1).trimEnd('\r')
            }
            sawAny = true
            if (b == '\n'.code) {
                return String(buf.toByteArray(), Charsets.ISO_8859_1).trimEnd('\r')
            }
            if (buf.size() >= MAX_HEADER_LINE_LENGTH) {
                throw IllegalArgumentException("Header line exceeds $MAX_HEADER_LINE_LENGTH bytes")
            }
            buf.write(b)
        }
    }

    private fun readExactBytes(input: InputStream, length: Int): ByteArray {
        val out = ByteArray(length)
        var read = 0
        while (read < length) {
            val n = input.read(out, read, length - read)
            if (n < 0) throw EOFException("Expected $length body bytes, got $read")
            read += n
        }
        return out
    }

    private fun readChunkedBody(input: InputStream): ByteArray {
        val out = ByteArrayOutputStream()
        while (true) {
            val sizeLine = readLineCrLf(input) ?: throw EOFException("Unexpected EOF in chunked body")
            val chunkSize = sizeLine.substringBefore(';').trim().toIntOrNull(16)
                ?: throw IllegalArgumentException("Invalid chunk size: $sizeLine")
            if (chunkSize == 0) {
                // Consume trailing headers until blank line
                while (true) {
                    val trailer = readLineCrLf(input) ?: break
                    if (trailer.isEmpty()) break
                }
                break
            }
            require(out.size() + chunkSize <= MAX_BODY_BYTES) { "Chunked body exceeds $MAX_BODY_BYTES" }
            val chunk = readExactBytes(input, chunkSize)
            out.write(chunk)
            // Consume CRLF after chunk data
            readLineCrLf(input)
        }
        return out.toByteArray()
    }

    private fun formatHttpDate(): String {
        val fmt = SimpleDateFormat("EEE, dd MMM yyyy HH:mm:ss 'GMT'", Locale.US).apply {
            timeZone = TimeZone.getTimeZone("GMT")
        }
        return fmt.format(Date())
    }

    fun defaultReasonPhrase(statusCode: Int): String = when (statusCode) {
        101 -> "Switching Protocols"
        200 -> "OK"
        204 -> "No Content"
        400 -> "Bad Request"
        401 -> "Unauthorized"
        403 -> "Forbidden"
        404 -> "Not Found"
        405 -> "Method Not Allowed"
        412 -> "Precondition Failed"
        455 -> "Method Not Valid In This State"
        500 -> "Internal Server Error"
        501 -> "Not Implemented"
        else -> "OK"
    }
}
