package com.hinnka.mycasting.protocol.dlna

import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.MulticastSocket
import java.net.NetworkInterface
import java.net.SocketAddress
import java.net.SocketException
import java.net.SocketTimeoutException
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.random.Random

/**
 * Parsed incoming SSDP M-SEARCH request.
 */
data class SsdpSearchRequest(
    val st: String,
    val mxSeconds: Int,
    val man: String?,
)

/**
 * SSDP (Simple Service Discovery Protocol) multicast listener & advertiser for UPnP MediaRenderer:1.
 *
 * Joins `239.255.255.250:1900` on the active network interface with `SO_REUSEADDR`, responds to
 * `M-SEARCH` queries with randomized MX delay, and broadcasts periodic `ssdp:alive` plus shutdown
 * `ssdp:byebye` announcements.
 */
class SsdpServer(
    private val udn: String,
    private val locationProvider: () -> String?,
    private val networkInterfaceProvider: () -> NetworkInterface?,
) {
    private val running = AtomicBoolean(false)
    private val bootId = AtomicInteger((System.currentTimeMillis() / 1000L).toInt().coerceAtLeast(1))
    private val configId = AtomicInteger(1)

    @Volatile
    private var scope: CoroutineScope? = null

    @Volatile
    private var multicastSocket: MulticastSocket? = null

    @Volatile
    private var unicastSocket: DatagramSocket? = null

    @Volatile
    private var joinedInterface: NetworkInterface? = null

    private var listenJob: Job? = null
    private var announceJob: Job? = null

    val isRunning: Boolean
        get() = running.get()

    @Synchronized
    fun start() {
        if (!running.compareAndSet(false, true)) return

        val serverScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        scope = serverScope

        try {
            openSockets()
        } catch (e: Exception) {
            Log.e(TAG, "Failed to open SSDP sockets", e)
            running.set(false)
            closeSockets()
            serverScope.cancel()
            scope = null
            throw e
        }

        listenJob = serverScope.launch {
            receiveLoop()
        }

        announceJob = serverScope.launch {
            // Initial startup announcement burst per UPnP 1.0 recommendation
            sendAliveBurst()
            delay(500L)
            if (isActive) sendAliveBurst()

            while (isActive && running.get()) {
                delay(DlnaConstants.SSDP_ALIVE_INTERVAL_MS)
                if (isActive && running.get()) {
                    sendAliveBurst()
                }
            }
        }
    }

    /**
     * Re-announces SSDP on settings change (e.g., friendlyName) or network/IP change.
     * Re-joins the multicast group if the active NetworkInterface changed.
     */
    @Synchronized
    fun refresh(rebindInterface: Boolean = false) {
        if (!running.get()) return
        configId.incrementAndGet()

        val activeScope = scope ?: return
        activeScope.launch {
            if (rebindInterface) {
                bootId.incrementAndGet()
                sendByeByeBurst()
                synchronized(this@SsdpServer) {
                    if (!running.get()) return@launch
                    listenJob?.cancel()
                    closeSockets()
                    runCatching { openSockets() }
                        .onFailure { Log.w(TAG, "Failed to reopen SSDP sockets on network change", it) }
                    if (multicastSocket != null) {
                        listenJob = activeScope.launch { receiveLoop() }
                    }
                }
            }
            sendAliveBurst()
            delay(300L)
            if (isActive && running.get()) {
                sendAliveBurst()
            }
        }
    }

    @Synchronized
    fun stop() {
        if (!running.compareAndSet(true, false)) return

        // Best-effort ssdp:byebye before tearing down sockets
        runCatching { sendByeByeBurst() }

        listenJob?.cancel()
        announceJob?.cancel()
        listenJob = null
        announceJob = null

        closeSockets()
        scope?.cancel()
        scope = null
    }

    private fun openSockets() {
        val groupAddress = InetAddress.getByName(DlnaConstants.SSDP_MULTICAST_HOST)
        val groupSockAddr = InetSocketAddress(groupAddress, DlnaConstants.SSDP_PORT)
        val netIf = runCatching { networkInterfaceProvider() }.getOrNull()

        val mSocket = MulticastSocket(null).apply {
            reuseAddress = true
            soTimeout = RECEIVE_TIMEOUT_MS
            bind(InetSocketAddress(DlnaConstants.SSDP_PORT))
            runCatching { timeToLive = 4 }
        }

        if (netIf != null) {
            runCatching {
                mSocket.networkInterface = netIf
                mSocket.joinGroup(groupSockAddr, netIf)
                joinedInterface = netIf
            }.onFailure { err ->
                Log.w(TAG, "joinGroup on interface ${netIf.name} failed, falling back to default", err)
                @Suppress("DEPRECATION")
                mSocket.joinGroup(groupAddress)
                joinedInterface = null
            }
        } else {
            @Suppress("DEPRECATION")
            mSocket.joinGroup(groupAddress)
            joinedInterface = null
        }

        multicastSocket = mSocket
        unicastSocket = DatagramSocket().apply {
            reuseAddress = true
        }
    }

    private fun closeSockets() {
        val mSocket = multicastSocket
        multicastSocket = null
        if (mSocket != null) {
            runCatching {
                val groupAddress = InetAddress.getByName(DlnaConstants.SSDP_MULTICAST_HOST)
                val netIf = joinedInterface
                if (netIf != null) {
                    mSocket.leaveGroup(InetSocketAddress(groupAddress, DlnaConstants.SSDP_PORT), netIf)
                } else {
                    @Suppress("DEPRECATION")
                    mSocket.leaveGroup(groupAddress)
                }
            }
            runCatching { mSocket.close() }
        }
        joinedInterface = null

        val uSocket = unicastSocket
        unicastSocket = null
        runCatching { uSocket?.close() }
    }

    private suspend fun receiveLoop() {
        val buffer = ByteArray(2048)
        while (running.get()) {
            val socket = multicastSocket ?: break
            val packet = DatagramPacket(buffer, buffer.size)
            try {
                socket.receive(packet)
                val raw = String(packet.data, packet.offset, packet.length, Charsets.UTF_8)
                val search = parseMSearchRequest(raw) ?: continue
                val remoteAddr = packet.socketAddress
                handleMSearch(search, remoteAddr)
            } catch (_: SocketTimeoutException) {
                // Periodic wakeup to check running flag
            } catch (_: SocketException) {
                if (!running.get()) break
            } catch (e: Exception) {
                if (running.get()) {
                    Log.w(TAG, "Error receiving SSDP datagram", e)
                }
            }
        }
    }

    private fun handleMSearch(request: SsdpSearchRequest, remoteAddress: SocketAddress) {
        val location = locationProvider() ?: return
        val targets = resolveMatchingTargets(request.st, udn)
        if (targets.isEmpty()) return

        val activeScope = scope ?: return
        val currentBootId = bootId.get()
        val currentConfigId = configId.get()
        val maxDelayMs = (request.mxSeconds.coerceIn(1, 5) * 750L).coerceAtLeast(100L)
        val delayMs = Random.nextLong(0L, maxDelayMs)

        activeScope.launch {
            if (delayMs > 0L) delay(delayMs)
            if (!running.get()) return@launch
            val senderSocket = unicastSocket ?: return@launch
            val now = formatHttpDate()
            for (st in targets) {
                val payload = buildMSearchResponse(
                    st = st,
                    udn = udn,
                    location = location,
                    date = now,
                    bootId = currentBootId,
                    configId = currentConfigId,
                ).toByteArray(Charsets.UTF_8)
                runCatching {
                    senderSocket.send(DatagramPacket(payload, payload.size, remoteAddress))
                }.onFailure { err ->
                    Log.d(TAG, "Failed sending SSDP M-SEARCH response to $remoteAddress: ${err.message}")
                }
            }
        }
    }

    private fun sendAliveBurst() {
        val location = locationProvider() ?: return
        val socket = multicastSocket ?: return
        val groupAddr = InetAddress.getByName(DlnaConstants.SSDP_MULTICAST_HOST)
        val currentBootId = bootId.get()
        val currentConfigId = configId.get()

        for (nt in getAllNotificationTypes(udn)) {
            val message = buildNotifyAlive(
                nt = nt,
                udn = udn,
                location = location,
                bootId = currentBootId,
                configId = currentConfigId,
            ).toByteArray(Charsets.UTF_8)
            runCatching {
                socket.send(DatagramPacket(message, message.size, groupAddr, DlnaConstants.SSDP_PORT))
            }.onFailure { err ->
                Log.d(TAG, "Failed sending ssdp:alive for $nt: ${err.message}")
            }
        }
    }

    private fun sendByeByeBurst() {
        val socket = multicastSocket ?: return
        val groupAddr = InetAddress.getByName(DlnaConstants.SSDP_MULTICAST_HOST)
        val currentBootId = bootId.get()
        val currentConfigId = configId.get()

        for (nt in getAllNotificationTypes(udn)) {
            val message = buildNotifyByeBye(
                nt = nt,
                udn = udn,
                bootId = currentBootId,
                configId = currentConfigId,
            ).toByteArray(Charsets.UTF_8)
            runCatching {
                socket.send(DatagramPacket(message, message.size, groupAddr, DlnaConstants.SSDP_PORT))
            }.onFailure { err ->
                Log.d(TAG, "Failed sending ssdp:byebye for $nt: ${err.message}")
            }
        }
    }

    companion object {
        private const val TAG = "SsdpServer"
        private const val RECEIVE_TIMEOUT_MS = 1_500

        /**
         * Returns the canonical list of all 6 UPnP MediaRenderer:1 notification types (NT/ST).
         */
        fun getAllNotificationTypes(udn: String): List<String> {
            val uuidToken = normalizeUuidToken(udn)
            return listOf(
                DlnaConstants.NT_ROOT_DEVICE,
                uuidToken,
                DlnaConstants.DEVICE_TYPE_MEDIA_RENDERER,
                DlnaConstants.SERVICE_TYPE_AV_TRANSPORT,
                DlnaConstants.SERVICE_TYPE_RENDERING_CONTROL,
                DlnaConstants.SERVICE_TYPE_CONNECTION_MANAGER,
            )
        }

        /**
         * Formats the UPnP USN header value for a given [udn] and notification/search target [target].
         */
        fun formatUsn(udn: String, target: String): String {
            val uuidToken = normalizeUuidToken(udn)
            return if (target.equals(uuidToken, ignoreCase = true)) {
                uuidToken
            } else {
                "$uuidToken::$target"
            }
        }

        /**
         * Parses an incoming SSDP datagram; returns [SsdpSearchRequest] only for valid `M-SEARCH` queries.
         */
        fun parseMSearchRequest(raw: String): SsdpSearchRequest? {
            val lines = raw.split("\r\n", "\n")
            if (lines.isEmpty()) return null
            val requestLine = lines[0].trim()
            if (!requestLine.startsWith("M-SEARCH ", ignoreCase = true)) return null

            var st: String? = null
            var mx = 1
            var man: String? = null

            for (i in 1 until lines.size) {
                val line = lines[i].trim()
                if (line.isEmpty()) continue
                val colon = line.indexOf(':')
                if (colon <= 0) continue
                val key = line.substring(0, colon).trim().uppercase(Locale.US)
                val value = line.substring(colon + 1).trim()
                when (key) {
                    "ST" -> st = value
                    "MX" -> mx = value.toIntOrNull()?.coerceIn(1, 5) ?: 1
                    "MAN" -> man = value
                }
            }

            // UPnP requires MAN: "ssdp:discover" (accept if missing only when ST is explicitly valid? Spec requires ssdp:discover)
            if (man != null && !man.contains("ssdp:discover", ignoreCase = true)) return null
            val resolvedSt = st?.takeIf { it.isNotEmpty() } ?: return null
            return SsdpSearchRequest(st = resolvedSt, mxSeconds = mx, man = man)
        }

        /**
         * Resolves which notification targets should be sent in response to a given `ST` header.
         */
        fun resolveMatchingTargets(st: String, udn: String): List<String> {
            val trimmed = st.trim()
            val allTargets = getAllNotificationTypes(udn)
            if (trimmed.equals(DlnaConstants.ST_SSDP_ALL, ignoreCase = true)) {
                return allTargets
            }
            val match = allTargets.firstOrNull { it.equals(trimmed, ignoreCase = true) }
            return if (match != null) listOf(match) else emptyList()
        }

        /**
         * Builds a unicast `HTTP/1.1 200 OK` SSDP M-SEARCH response packet.
         */
        fun buildMSearchResponse(
            st: String,
            udn: String,
            location: String,
            maxAgeSeconds: Int = DlnaConstants.SSDP_MAX_AGE_SECONDS,
            serverHeader: String = DlnaConstants.SERVER_HEADER,
            date: String = formatHttpDate(),
            bootId: Int = 1,
            configId: Int = 1,
        ): String {
            val usn = formatUsn(udn, st)
            return buildString(320) {
                append("HTTP/1.1 200 OK\r\n")
                append("CACHE-CONTROL: max-age=").append(maxAgeSeconds).append("\r\n")
                append("DATE: ").append(date).append("\r\n")
                append("EXT:\r\n")
                append("LOCATION: ").append(location).append("\r\n")
                append("SERVER: ").append(serverHeader).append("\r\n")
                append("ST: ").append(st).append("\r\n")
                append("USN: ").append(usn).append("\r\n")
                append("BOOTID.UPNP.ORG: ").append(bootId).append("\r\n")
                append("CONFIGID.UPNP.ORG: ").append(configId).append("\r\n")
                append("\r\n")
            }
        }

        /**
         * Builds a multicast `NOTIFY * HTTP/1.1` `ssdp:alive` packet.
         */
        fun buildNotifyAlive(
            nt: String,
            udn: String,
            location: String,
            maxAgeSeconds: Int = DlnaConstants.SSDP_MAX_AGE_SECONDS,
            serverHeader: String = DlnaConstants.SERVER_HEADER,
            bootId: Int = 1,
            configId: Int = 1,
        ): String {
            val usn = formatUsn(udn, nt)
            return buildString(320) {
                append("NOTIFY * HTTP/1.1\r\n")
                append("HOST: ").append(DlnaConstants.SSDP_MULTICAST_HOST).append(':').append(DlnaConstants.SSDP_PORT).append("\r\n")
                append("CACHE-CONTROL: max-age=").append(maxAgeSeconds).append("\r\n")
                append("LOCATION: ").append(location).append("\r\n")
                append("NT: ").append(nt).append("\r\n")
                append("NTS: ssdp:alive\r\n")
                append("SERVER: ").append(serverHeader).append("\r\n")
                append("USN: ").append(usn).append("\r\n")
                append("BOOTID.UPNP.ORG: ").append(bootId).append("\r\n")
                append("CONFIGID.UPNP.ORG: ").append(configId).append("\r\n")
                append("\r\n")
            }
        }

        /**
         * Builds a multicast `NOTIFY * HTTP/1.1` `ssdp:byebye` packet.
         */
        fun buildNotifyByeBye(
            nt: String,
            udn: String,
            bootId: Int = 1,
            configId: Int = 1,
        ): String {
            val usn = formatUsn(udn, nt)
            return buildString(256) {
                append("NOTIFY * HTTP/1.1\r\n")
                append("HOST: ").append(DlnaConstants.SSDP_MULTICAST_HOST).append(':').append(DlnaConstants.SSDP_PORT).append("\r\n")
                append("NT: ").append(nt).append("\r\n")
                append("NTS: ssdp:byebye\r\n")
                append("USN: ").append(usn).append("\r\n")
                append("BOOTID.UPNP.ORG: ").append(bootId).append("\r\n")
                append("CONFIGID.UPNP.ORG: ").append(configId).append("\r\n")
                append("\r\n")
            }
        }

        private fun normalizeUuidToken(udn: String): String {
            val trimmed = udn.trim()
            return if (trimmed.startsWith("uuid:", ignoreCase = true)) trimmed else "uuid:$trimmed"
        }

        fun formatHttpDate(date: Date = Date()): String {
            val fmt = SimpleDateFormat("EEE, dd MMM yyyy HH:mm:ss 'GMT'", Locale.US)
            fmt.timeZone = TimeZone.getTimeZone("GMT")
            return fmt.format(date)
        }
    }
}
