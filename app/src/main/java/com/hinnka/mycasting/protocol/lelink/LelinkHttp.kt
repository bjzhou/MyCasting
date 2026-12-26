package com.hinnka.mycasting.protocol.lelink

import java.io.ByteArrayOutputStream
import java.io.EOFException
import java.io.InputStream
import java.io.OutputStream
import java.util.Locale

internal data class LelinkHttpRequest(
    val method: String,
    val target: String,
    val version: String,
    val headers: Map<String, String>,
    val body: ByteArray,
) {
    val path: String
        get() {
            val raw = target.substringBefore('?').ifEmpty { "/" }
            return if (raw.length > 1) raw.trimEnd('/') else raw
        }

    val isRtsp: Boolean
        get() = version.startsWith("RTSP", ignoreCase = true)

    fun header(name: String): String? = headers[name.lowercase(Locale.US)]

    fun cseq(): String = header("cseq")?.trim().takeUnless { it.isNullOrEmpty() } ?: "0"

    fun isKeepAlive(): Boolean {
        val connection = header("connection")?.lowercase(Locale.US).orEmpty()
        return when {
            connection.contains("close") -> false
            version.equals("HTTP/1.0", ignoreCase = true) -> connection.contains("keep-alive")
            else -> true
        }
    }
}

internal data class LelinkHttpResponse(
    val statusCode: Int = 200,
    val reason: String = reasonFor(statusCode),
    val contentType: String? = null,
    val body: ByteArray = ByteArray(0),
    val headers: Map<String, String> = emptyMap(),
) {
    companion object {
        fun reasonFor(code: Int): String = when (code) {
            200 -> "OK"
            101 -> "Switching Protocols"
            400 -> "Bad Request"
            404 -> "Not Found"
            405 -> "Method Not Allowed"
            413 -> "Payload Too Large"
            500 -> "Internal Server Error"
            501 -> "Not Implemented"
            else -> "OK"
        }
    }
}

/**
 * Bounded HTTP/RTSP request reader over a streaming socket. Unlike BufferedReader it can safely
 * peek at bytes that follow an HTTP handshake, which is required on the Lelink mirror data socket:
 * legacy senders switch from `GET /stream.xml` to raw 128-byte binary frames on that same socket.
 */
internal class LelinkHttpReader(
    private val input: InputStream,
    private val maxHeaderBytes: Int = 64 * 1024,
    private val maxBodyBytes: Int = 2 * 1024 * 1024,
) {
    private var buffer = ByteArray(8 * 1024)
    private var start = 0
    private var end = 0

    private fun available(): Int = end - start

    private fun compact() {
        val size = available()
        if (size > 0 && start > 0) {
            System.arraycopy(buffer, start, buffer, 0, size)
        }
        start = 0
        end = size
    }

    private fun fillMore(): Boolean {
        if (start == end) {
            start = 0
            end = 0
        } else if (end == buffer.size) {
            compact()
        }
        if (end == buffer.size) {
            if (buffer.size >= MAX_BACKING_BUFFER) return false
            buffer = buffer.copyOf(minOf(MAX_BACKING_BUFFER, buffer.size * 2))
        }
        val count = input.read(buffer, end, buffer.size - end)
        if (count <= 0) return false
        end += count
        return true
    }

    fun ensure(count: Int): Boolean {
        if (count < 0 || count > MAX_BACKING_BUFFER) return false
        if (available() >= count) return true
        if (buffer.size < count) {
            buffer = buffer.copyOf(minOf(MAX_BACKING_BUFFER, maxOf(count, buffer.size * 2)))
        }
        if (end + (count - available()) > buffer.size) compact()
        while (available() < count) {
            if (end == buffer.size) compact()
            if (end == buffer.size && buffer.size < count) {
                buffer = buffer.copyOf(minOf(MAX_BACKING_BUFFER, maxOf(count, buffer.size * 2)))
            }
            val read = input.read(buffer, end, buffer.size - end)
            if (read <= 0) return false
            end += read
        }
        return true
    }

    /** Returns a copy of the next [count] bytes without consuming them, or null on clean EOF. */
    fun peek(count: Int): ByteArray? {
        if (count <= 0) return ByteArray(0)
        if (!ensure(count)) return null
        return buffer.copyOfRange(start, start + count)
    }

    fun readExact(count: Int): ByteArray? {
        if (count == 0) return ByteArray(0)
        if (count < 0 || !ensure(count)) return null
        val result = buffer.copyOfRange(start, start + count)
        start += count
        if (start == end) {
            start = 0
            end = 0
        }
        return result
    }

    fun skipExact(count: Int): Boolean {
        if (count < 0 || count > MAX_BACKING_BUFFER) return false
        var remaining = count
        while (remaining > 0) {
            if (available() == 0 && !fillMore()) return false
            val take = minOf(remaining, available())
            start += take
            remaining -= take
            if (start == end) {
                start = 0
                end = 0
            }
        }
        return true
    }

    private fun readHeaderBlock(): ByteArray? {
        val out = ByteArrayOutputStream(512)
        var marker = 0
        while (true) {
            if (start == end && !fillMore()) {
                if (out.size() == 0) return null
                throw EOFException("Truncated HTTP header")
            }
            val value = buffer[start++].toInt() and 0xFF
            out.write(value)
            marker = (marker shl 8) or value
            if (out.size() > maxHeaderBytes) throw IllegalArgumentException("HTTP header too large")
            if (marker == 0x0D0A0D0A) return out.toByteArray()
            if (start == end) {
                start = 0
                end = 0
            }
        }
    }

    /**
     * Reads one request. Returns null only for a clean EOF before any request bytes.
     * An optional [output] receives `100 Continue` for senders that use `Expect`.
     */
    fun readRequest(output: OutputStream? = null): LelinkHttpRequest? {
        val head = readHeaderBlock() ?: return null
        val headerText = String(head, 0, head.size - 4, Charsets.ISO_8859_1)
        val lines = headerText.split("\r\n")
        val requestLine = lines.firstOrNull().orEmpty().split(' ')
        if (requestLine.size < 3) throw IllegalArgumentException("Malformed HTTP request line")
        val method = requestLine[0].uppercase(Locale.US)
        val target = requestLine[1]
        val version = requestLine[2]
        val headers = LinkedHashMap<String, String>()
        for (index in 1 until lines.size) {
            val colon = lines[index].indexOf(':')
            if (colon <= 0) continue
            val name = lines[index].substring(0, colon).trim().lowercase(Locale.US)
            val value = lines[index].substring(colon + 1).trim()
            headers[name] = value
        }
        val lengthText = headers["content-length"]
        val bodyLength = when {
            lengthText.isNullOrBlank() -> 0
            else -> lengthText.trim().toLongOrNull()
                ?: throw IllegalArgumentException("Invalid Content-Length")
        }
        if (bodyLength < 0L || bodyLength > maxBodyBytes.toLong()) {
            throw IllegalArgumentException("Request body too large")
        }
        if (output != null && headers["expect"]?.contains("100-continue", ignoreCase = true) == true) {
            output.write("HTTP/1.1 100 Continue\r\n\r\n".toByteArray(Charsets.US_ASCII))
            output.flush()
        }
        val body = if (bodyLength > 0) {
            readExact(bodyLength.toInt()) ?: throw EOFException("Truncated request body")
        } else {
            ByteArray(0)
        }
        return LelinkHttpRequest(method, target, version, headers, body)
    }

    companion object {
        private const val MAX_BACKING_BUFFER = 16 * 1024 * 1024

        fun looksLikeHttpRequest(prefix: ByteArray): Boolean {
            if (prefix.size < 4) return false
            return when (prefix[0].toInt().toChar()) {
                'G' -> matches(prefix, "GET ")
                'P' -> matches(prefix, "POST ") || matches(prefix, "PUT ")
                'H' -> matches(prefix, "HEAD ")
                'O' -> matches(prefix, "OPTI")
                'A' -> matches(prefix, "ANNO")
                'S' -> matches(prefix, "SETU") || matches(prefix, "SET_")
                'R' -> matches(prefix, "RECO")
                'T' -> matches(prefix, "TEAR")
                else -> false
            }
        }

        private fun matches(prefix: ByteArray, literal: String): Boolean {
            if (prefix.size < literal.length) return false
            for (index in literal.indices) {
                if (prefix[index].toInt().toChar() != literal[index]) return false
            }
            return true
        }
    }
}

internal fun writeLelinkHttpResponse(
    output: OutputStream,
    request: LelinkHttpRequest,
    response: LelinkHttpResponse,
    keepAlive: Boolean,
    headOnly: Boolean = false,
    cseq: String? = request.header("cseq"),
) {
    val protocol = if (request.isRtsp) "RTSP/1.0" else "HTTP/1.1"
    val head = StringBuilder(256)
    head.append(protocol).append(' ').append(response.statusCode).append(' ').append(response.reason).append("\r\n")
    if (cseq != null) head.append("CSeq: ").append(cseq).append("\r\n")
    for ((name, value) in response.headers) {
        if (name.equals("Content-Length", true) ||
            name.equals("Connection", true) ||
            name.equals("CSeq", true)
        ) {
            continue
        }
        head.append(name).append(": ").append(value).append("\r\n")
    }
    if (response.contentType != null) {
        head.append("Content-Type: ").append(response.contentType).append("\r\n")
    }
    head.append("Content-Length: ").append(response.body.size).append("\r\n")
    if (!keepAlive) head.append("Connection: close\r\n")
    head.append("\r\n")
    output.write(head.toString().toByteArray(Charsets.ISO_8859_1))
    if (!headOnly && response.body.isNotEmpty()) output.write(response.body)
    output.flush()
}

internal fun emptyLelinkResponse(contentType: String? = "text/parameters"): LelinkHttpResponse {
    return LelinkHttpResponse(contentType = contentType, body = ByteArray(0))
}
