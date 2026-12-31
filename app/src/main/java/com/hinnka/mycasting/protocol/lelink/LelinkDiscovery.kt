package com.hinnka.mycasting.protocol.lelink

import android.util.Log
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.InterfaceAddress
import java.net.NetworkInterface
import java.net.SocketException
import java.net.SocketTimeoutException
import java.nio.charset.StandardCharsets
import java.util.concurrent.atomic.AtomicBoolean
import javax.jmdns.JmDNS
import javax.jmdns.ServiceInfo

/**
 * Lelink v1 UDP discovery responder. Real Lebo senders broadcast a `PTBL` probe from an ephemeral
 * port but listen for a `LBTP` reply on the well-known browse port 25353. Receivers therefore
 * broadcast the LBTP reply to 25353 *and* unicast it to the probe's source endpoint. Periodic
 * receiver announcements use the same record for senders that only listen for advertisements.
 */
class LelinkUdpDiscovery(
    private val responseProvider: () -> ByteArray,
    private val preferredPort: Int = LelinkProtocol.DISCOVERY_UDP_PORT,
    private val bindAddress: InetAddress? = null,
    private val enableAnnouncements: Boolean = true,
    private val announceIntervalMs: Long = DEFAULT_ANNOUNCE_INTERVAL_MS,
    private val clockMs: () -> Long = { System.currentTimeMillis() },
    private val localAddressesProvider: () -> Set<String> = ::localIpv4AddressStrings,
) {
    private val running = AtomicBoolean(false)

    @Volatile
    private var socket: DatagramSocket? = null

    @Volatile
    private var thread: Thread? = null

    @Volatile
    var localPort: Int = -1
        private set

    val isRunning: Boolean
        get() = running.get()

    @Synchronized
    fun start(): Boolean {
        if (running.get()) return true
        val sock = try {
            DatagramSocket(null).apply {
                reuseAddress = true
                broadcast = true
                soTimeout = SOCKET_TIMEOUT_MS
                bind(InetSocketAddress(bindAddress, preferredPort))
            }
        } catch (e: Exception) {
            Log.w(TAG, "Unable to bind Lelink UDP discovery on port $preferredPort", e)
            return false
        }
        socket = sock
        localPort = sock.localPort
        running.set(true)
        thread = Thread({ runLoop(sock) }, "Lelink-UDP-$localPort").apply {
            isDaemon = true
            start()
        }
        return true
    }

    @Synchronized
    fun stop() {
        if (!running.getAndSet(false)) return
        val sock = socket
        socket = null
        runCatching { sock?.close() }
        val worker = thread
        thread = null
        if (worker != null && worker !== Thread.currentThread()) {
            worker.interrupt()
            runCatching { worker.join(500L) }
        }
        localPort = -1
    }

    /** Sends one receiver advertisement now (also used by the startup/periodic path). */
    fun announce(): Boolean {
        val sock = socket ?: return false
        return broadcast(sock, responseProvider())
    }

    /** Sends a discovery record to limited broadcast and every active interface broadcast. */
    private fun broadcast(sock: DatagramSocket, payload: ByteArray): Boolean {
        var sent = false
        for (target in broadcastTargets()) {
            try {
                sock.send(DatagramPacket(payload, payload.size, InetAddress.getByName(target), sock.localPort))
                sent = true
            } catch (_: Exception) {
                // Try the remaining interfaces / limited broadcast.
            }
        }
        return sent
    }

    private fun runLoop(sock: DatagramSocket) {
        var lastAnnounce = Long.MIN_VALUE
        while (running.get() && !sock.isClosed) {
            val now = clockMs()
            if (enableAnnouncements && (lastAnnounce == Long.MIN_VALUE || now - lastAnnounce >= announceIntervalMs)) {
                lastAnnounce = now
                announce()
            }
            val packet = DatagramPacket(ByteArray(UDP_RECEIVE_BYTES), UDP_RECEIVE_BYTES)
            try {
                sock.receive(packet)
            } catch (_: SocketTimeoutException) {
                continue
            } catch (_: SocketException) {
                break
            } catch (e: Exception) {
                if (running.get()) Log.d(TAG, "Lelink UDP receive failed", e)
                continue
            }
            val message = LelinkProtocol.parseDiscoveryMessage(packet.data, packet.offset, packet.length)
                ?: continue
            if (!message.type.equals("search", ignoreCase = true)) continue
            val sourceIp = packet.address?.hostAddress.orEmpty()
            if (packet.port == sock.localPort && sourceIp in localAddressesProvider()) {
                continue // Our own search echo; never create a reply loop.
            }
            val reply = responseProvider()
            // The sender's listen socket is normally bound to 25353 rather than its probe's
            // ephemeral source port, so both broadcast and unicast delivery are required.
            broadcast(sock, reply)
            try {
                sock.send(DatagramPacket(reply, reply.size, packet.address, packet.port))
            } catch (e: Exception) {
                Log.d(TAG, "Lelink UDP reply to $sourceIp:${packet.port} failed", e)
            }
        }
    }

    private fun broadcastTargets(): Set<String> {
        val targets = LinkedHashSet<String>()
        targets += "255.255.255.255"
        try {
            val interfaces = NetworkInterface.getNetworkInterfaces() ?: return targets
            while (interfaces.hasMoreElements()) {
                val iface = interfaces.nextElement()
                if (!iface.isUp || iface.isLoopback || iface.isVirtual) continue
                val name = iface.name.lowercase()
                if (name.startsWith("p2p") || name.startsWith("tun") || name.startsWith("tap")) continue
                for (address in iface.interfaceAddresses) {
                    handleInterfaceAddress(address, targets)
                }
            }
        } catch (_: Exception) {
            // Keep limited broadcast.
        }
        return targets
    }

    private fun handleInterfaceAddress(address: InterfaceAddress, targets: MutableSet<String>) {
        val broadcast = address.broadcast as? Inet4Address ?: return
        if (!broadcast.isAnyLocalAddress) targets += broadcast.hostAddress.orEmpty()
    }

    companion object {
        private const val TAG = "LelinkUdpDiscovery"
        private const val UDP_RECEIVE_BYTES = 4096
        private const val SOCKET_TIMEOUT_MS = 1000
        private const val DEFAULT_ANNOUNCE_INTERVAL_MS = 30_000L

        fun localIpv4AddressStrings(): Set<String> {
            val result = LinkedHashSet<String>()
            try {
                val interfaces = NetworkInterface.getNetworkInterfaces() ?: return result
                while (interfaces.hasMoreElements()) {
                    val iface = interfaces.nextElement()
                    if (!iface.isUp) continue
                    val addresses = iface.inetAddresses
                    while (addresses.hasMoreElements()) {
                        val address = addresses.nextElement()
                        if (address is Inet4Address) {
                            address.hostAddress?.let(result::add)
                        }
                    }
                }
            } catch (_: Exception) {
                // Empty set is safe; own-packet loop filtering is best effort.
            }
            return result
        }
    }
}

/**
 * Registers `_leboremote._tcp.local.` with exact TXT fields required by Lebo's discovery clients.
 * JmDNS is already used by the AirPlay and LAN Mirror receivers, so no new dependency is added.
 */
class LelinkMdnsAdvertiser(
    private val advertisementProvider: () -> LelinkProtocol.Advertisement,
) {
    private val lock = Any()
    private var jmdns: JmDNS? = null
    private var serviceInfo: ServiceInfo? = null
    private var boundAddress: Inet4Address? = null

    val isAdvertising: Boolean
        get() = synchronized(lock) { jmdns != null && serviceInfo != null }

    fun start(bindAddress: Inet4Address?) {
        update(bindAddress)
    }

    /** Re-registers cleanly after a device-name or LAN-IP change. */
    fun update(bindAddress: Inet4Address?) {
        synchronized(lock) {
            stopLocked()
            if (bindAddress == null || !isValidLanIpv4(bindAddress)) {
                Log.i(TAG, "Lelink mDNS advertisement paused (no active LAN IPv4 address)")
                return
            }
            val ad = advertisementProvider()
            if (ad.controlPort !in 1..65535) return
            val txt = LelinkProtocol.buildTxtRecords(ad)
            validateTxtRecords(txt)
            val instanceName = sanitizeInstanceName(ad.deviceNameForWire)
            val hostName = sanitizeHostName(ad.deviceNameForWire, ad.macCompact)
            val dns = JmDNS.create(bindAddress, hostName)
            val service = ServiceInfo.create(
                LelinkProtocol.MDNS_SERVICE_TYPE,
                instanceName,
                ad.controlPort,
                0,
                0,
                txt,
            )
            try {
                dns.registerService(service)
                jmdns = dns
                serviceInfo = service
                boundAddress = bindAddress
                Log.i(
                    TAG,
                    "Advertising ${LelinkProtocol.MDNS_SERVICE_TYPE} '$instanceName' on " +
                        "${bindAddress.hostAddress}:${ad.controlPort}",
                )
            } catch (e: Exception) {
                runCatching { dns.close() }
                throw e
            }
        }
    }

    fun stop() {
        synchronized(lock) { stopLocked() }
    }

    private fun stopLocked() {
        val dns = jmdns ?: return
        runCatching { serviceInfo?.let { dns.unregisterService(it) } }
        runCatching { dns.unregisterAllServices() }
        runCatching { dns.close() }
        jmdns = null
        serviceInfo = null
        boundAddress = null
    }

    companion object {
        private const val TAG = "LelinkMdnsAdvertiser"
        private const val MAX_DNS_LABEL_BYTES = 63

        fun isValidLanIpv4(address: InetAddress?): Boolean {
            return address is Inet4Address &&
                !address.isLoopbackAddress &&
                !address.isLinkLocalAddress &&
                !address.isAnyLocalAddress
        }

        fun sanitizeInstanceName(rawName: String): String {
            val cleaned = buildString {
                for (ch in rawName.trim()) {
                    if (ch.code >= 0x20 && ch.code != 0x7F && ch != '.') append(ch)
                }
            }.trim()
            val base = cleaned.ifEmpty { "PrismCast TV" }
            val bytes = base.toByteArray(StandardCharsets.UTF_8)
            if (bytes.size <= MAX_DNS_LABEL_BYTES) return base
            val truncated = StringBuilder()
            var used = 0
            for (ch in base) {
                val size = ch.toString().toByteArray(StandardCharsets.UTF_8).size
                if (used + size > MAX_DNS_LABEL_BYTES) break
                truncated.append(ch)
                used += size
            }
            return truncated.toString().trim().ifEmpty { "PrismCast TV" }
        }

        internal fun sanitizeHostName(name: String, macCompact: String): String {
            val cleaned = name.replace(Regex("[^A-Za-z0-9]+"), "-").trim('-')
            val suffix = macCompact.replace(Regex("[^A-Za-z0-9]"), "").takeLast(4).lowercase()
            val base = cleaned.ifEmpty { "prismcast-tv" }.take(32).trim('-')
            val prefix = "lelink-${base.ifEmpty { "prismcast-tv" }}"
            return if (suffix.isNotEmpty()) "$prefix-$suffix" else prefix
        }

        fun validateTxtRecords(txt: Map<String, String>) {
            for ((key, value) in txt) {
                val size = "$key=$value".toByteArray(StandardCharsets.UTF_8).size
                require(size <= 255) { "DNS-SD TXT entry '$key' exceeds 255 bytes ($size bytes)" }
            }
        }
    }
}
