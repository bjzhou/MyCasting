package com.hinnka.mycasting.protocol.dlna

import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.io.BufferedReader
import java.io.InputStreamReader
import java.net.InetSocketAddress
import java.net.Socket
import java.net.URI
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/**
 * Active UPnP GENA event subscription.
 */
data class GenaSubscription(
    val sid: String,
    val servicePath: String,
    val callbackUrls: List<String>,
    val timeoutSeconds: Int,
    @Volatile var expiresAtMs: Long,
    val seq: AtomicLong = AtomicLong(0L),
    val consecutiveFailures: AtomicInteger = AtomicInteger(0),
)

/**
 * Result of handling a GENA `SUBSCRIBE` or `UNSUBSCRIBE` HTTP request.
 */
data class GenaResponse(
    val statusCode: Int,
    val statusMessage: String,
    val headers: Map<String, String> = emptyMap(),
)

/**
 * Manages UPnP GENA subscriptions (`SUBSCRIBE` / renewal / `UNSUBSCRIBE`) and delivers
 * asynchronous HTTP `NOTIFY` event messages to subscriber callback endpoints.
 */
class GenaEventManager(
    private val initialEventProvider: (servicePath: String) -> String?,
    private val scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.IO),
) {
    private val subscriptions = ConcurrentHashMap<String, GenaSubscription>()

    fun handleSubscribe(
        servicePath: String,
        headers: Map<String, String>,
    ): GenaResponse {
        val sidHeader = headers["sid"]?.trim()?.takeIf { it.isNotEmpty() }
        val callbackHeader = headers["callback"]?.trim()?.takeIf { it.isNotEmpty() }
        val ntHeader = headers["nt"]?.trim()?.takeIf { it.isNotEmpty() }
        val timeoutSeconds = parseTimeoutSeconds(headers["timeout"])

        // Invalid per UPnP GENA: both SID and CALLBACK/NT present
        if (sidHeader != null && (callbackHeader != null || ntHeader != null)) {
            return GenaResponse(400, "Bad Request")
        }

        // Renewal
        if (sidHeader != null) {
            val existing = subscriptions[sidHeader]
            if (existing == null || existing.servicePath != servicePath || isExpired(existing)) {
                subscriptions.remove(sidHeader)
                return GenaResponse(412, "Precondition Failed")
            }
            existing.expiresAtMs = System.currentTimeMillis() + timeoutSeconds * 1000L
            return GenaResponse(
                statusCode = 200,
                statusMessage = "OK",
                headers = mapOf(
                    "SID" to existing.sid,
                    "TIMEOUT" to "Second-$timeoutSeconds",
                    "SERVER" to DlnaConstants.SERVER_HEADER,
                    "DATE" to SsdpServer.formatHttpDate(),
                ),
            )
        }

        // Initial subscription
        if (ntHeader != null && !ntHeader.equals("upnp:event", ignoreCase = true)) {
            return GenaResponse(412, "Precondition Failed")
        }
        val callbacks = parseCallbackUrls(callbackHeader)
        if (callbacks.isEmpty()) {
            return GenaResponse(412, "Precondition Failed")
        }

        val sid = "uuid:${UUID.randomUUID()}"
        val subscription = GenaSubscription(
            sid = sid,
            servicePath = servicePath,
            callbackUrls = callbacks,
            timeoutSeconds = timeoutSeconds,
            expiresAtMs = System.currentTimeMillis() + timeoutSeconds * 1000L,
        )
        subscriptions[sid] = subscription

        // Schedule initial SEQ: 0 NOTIFY slightly after 200 OK is written so the control point records SID first
        val initialPayload = initialEventProvider(servicePath)
        if (!initialPayload.isNullOrEmpty()) {
            scope.launch {
                delay(INITIAL_NOTIFY_DELAY_MS)
                if (subscriptions.containsKey(sid)) {
                    deliverNotify(subscription, seqValue = 0L, xmlBody = initialPayload)
                }
            }
        }

        return GenaResponse(
            statusCode = 200,
            statusMessage = "OK",
            headers = mapOf(
                "SID" to sid,
                "TIMEOUT" to "Second-$timeoutSeconds",
                "SERVER" to DlnaConstants.SERVER_HEADER,
                "DATE" to SsdpServer.formatHttpDate(),
            ),
        )
    }

    fun handleUnsubscribe(
        servicePath: String,
        headers: Map<String, String>,
    ): GenaResponse {
        val sid = headers["sid"]?.trim()?.takeIf { it.isNotEmpty() }
            ?: return GenaResponse(412, "Precondition Failed")
        val existing = subscriptions[sid]
        if (existing == null || existing.servicePath != servicePath) {
            return GenaResponse(412, "Precondition Failed")
        }
        subscriptions.remove(sid)
        return GenaResponse(200, "OK")
    }

    /**
     * Broadcasts a GENA `NOTIFY` event to all active subscribers of [servicePath].
     */
    fun notifyService(servicePath: String, propertySetXml: String) {
        val now = System.currentTimeMillis()
        val targets = subscriptions.values.filter { sub ->
            if (sub.expiresAtMs < now) {
                subscriptions.remove(sub.sid)
                false
            } else {
                sub.servicePath == servicePath
            }
        }
        if (targets.isEmpty()) return

        for (sub in targets) {
            val nextSeq = nextSequenceNumber(sub)
            scope.launch {
                deliverNotify(sub, nextSeq, propertySetXml)
            }
        }
    }

    fun activeSubscriptionCount(servicePath: String? = null): Int {
        val now = System.currentTimeMillis()
        subscriptions.entries.removeIf { it.value.expiresAtMs < now }
        return if (servicePath == null) {
            subscriptions.size
        } else {
            subscriptions.values.count { it.servicePath == servicePath }
        }
    }

    fun clearAll() {
        subscriptions.clear()
    }

    fun shutdown() {
        subscriptions.clear()
        scope.cancel()
    }

    private fun nextSequenceNumber(sub: GenaSubscription): Long {
        while (true) {
            val current = sub.seq.get()
            val next = if (current >= 0xFFFFFFFFL) 1L else current + 1L
            if (sub.seq.compareAndSet(current, next)) {
                return next
            }
        }
    }

    private fun deliverNotify(sub: GenaSubscription, seqValue: Long, xmlBody: String) {
        val bodyBytes = xmlBody.toByteArray(Charsets.UTF_8)
        var delivered = false

        for (callbackUrl in sub.callbackUrls) {
            if (sendRawNotify(callbackUrl, sub.sid, seqValue, bodyBytes)) {
                delivered = true
                break
            }
        }

        if (delivered) {
            sub.consecutiveFailures.set(0)
        } else {
            val failures = sub.consecutiveFailures.incrementAndGet()
            if (failures >= MAX_CONSECUTIVE_FAILURES) {
                Log.d(TAG, "Removing unreachable GENA subscriber ${sub.sid} after $failures failures")
                subscriptions.remove(sub.sid)
            }
        }
    }

    private fun sendRawNotify(
        callbackUrl: String,
        sid: String,
        seqValue: Long,
        bodyBytes: ByteArray,
    ): Boolean {
        return try {
            val uri = URI(callbackUrl)
            val host = uri.host ?: return false
            val port = if (uri.port > 0) uri.port else 80
            val rawPath = buildString {
                append(uri.rawPath?.takeIf { it.isNotEmpty() } ?: "/")
                if (!uri.rawQuery.isNullOrEmpty()) {
                    append('?').append(uri.rawQuery)
                }
            }
            val hostHeader = if (port == 80) host else "$host:$port"

            Socket().use { socket ->
                socket.connect(InetSocketAddress(host, port), NOTIFY_CONNECT_TIMEOUT_MS)
                socket.soTimeout = NOTIFY_READ_TIMEOUT_MS

                val headerStr = buildString(256) {
                    append("NOTIFY ").append(rawPath).append(" HTTP/1.1\r\n")
                    append("HOST: ").append(hostHeader).append("\r\n")
                    append("CONTENT-TYPE: text/xml; charset=\"utf-8\"\r\n")
                    append("CONTENT-LENGTH: ").append(bodyBytes.size).append("\r\n")
                    append("NT: upnp:event\r\n")
                    append("NTS: upnp:propchange\r\n")
                    append("SID: ").append(sid).append("\r\n")
                    append("SEQ: ").append(seqValue).append("\r\n")
                    append("CONNECTION: close\r\n")
                    append("\r\n")
                }

                val out = socket.getOutputStream()
                out.write(headerStr.toByteArray(Charsets.UTF_8))
                out.write(bodyBytes)
                out.flush()

                // Read HTTP response status line (best effort)
                val statusLine = BufferedReader(InputStreamReader(socket.getInputStream(), Charsets.ISO_8859_1))
                    .readLine()
                statusLine == null || statusLine.contains(" 200")
            }
        } catch (e: Exception) {
            Log.d(TAG, "GENA NOTIFY to $callbackUrl failed: ${e.message}")
            false
        }
    }

    private fun isExpired(sub: GenaSubscription): Boolean = System.currentTimeMillis() > sub.expiresAtMs

    companion object {
        private const val TAG = "GenaEventManager"
        private const val DEFAULT_TIMEOUT_SECONDS = 1800
        private const val MIN_TIMEOUT_SECONDS = 60
        private const val MAX_TIMEOUT_SECONDS = 3600
        private const val INITIAL_NOTIFY_DELAY_MS = 25L
        private const val NOTIFY_CONNECT_TIMEOUT_MS = 3_000
        private const val NOTIFY_READ_TIMEOUT_MS = 3_000
        private const val MAX_CONSECUTIVE_FAILURES = 3

        private val CALLBACK_URL_REGEX = Regex("<(https?://[^>\\s]+)>", RegexOption.IGNORE_CASE)

        fun parseCallbackUrls(callbackHeader: String?): List<String> {
            if (callbackHeader.isNullOrBlank()) return emptyList()
            val bracketed = CALLBACK_URL_REGEX.findAll(callbackHeader)
                .map { it.groupValues[1].trim() }
                .filter { it.isNotEmpty() }
                .toList()
            if (bracketed.isNotEmpty()) return bracketed

            // Fallback if a non-compliant client omits angle brackets
            val trimmed = callbackHeader.trim()
            return if (trimmed.startsWith("http://", ignoreCase = true) ||
                trimmed.startsWith("https://", ignoreCase = true)
            ) {
                listOf(trimmed)
            } else {
                emptyList()
            }
        }

        fun parseTimeoutSeconds(timeoutHeader: String?): Int {
            if (timeoutHeader.isNullOrBlank()) return DEFAULT_TIMEOUT_SECONDS
            val cleaned = timeoutHeader.trim()
            if (cleaned.equals("Second-infinite", ignoreCase = true)) {
                return DEFAULT_TIMEOUT_SECONDS
            }
            val numberStr = if (cleaned.startsWith("Second-", ignoreCase = true)) {
                cleaned.substring("Second-".length)
            } else {
                cleaned
            }
            val parsed = numberStr.trim().toIntOrNull() ?: return DEFAULT_TIMEOUT_SECONDS
            return parsed.coerceIn(MIN_TIMEOUT_SECONDS, MAX_TIMEOUT_SECONDS)
        }
    }
}
