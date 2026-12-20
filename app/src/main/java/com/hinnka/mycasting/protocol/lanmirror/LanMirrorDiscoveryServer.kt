package com.hinnka.mycasting.protocol.lanmirror

import android.util.Log
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.SocketException
import java.net.SocketTimeoutException
import java.nio.charset.StandardCharsets
import java.util.concurrent.atomic.AtomicBoolean
import javax.jmdns.JmDNS
import javax.jmdns.ServiceInfo

/**
 * Device capabilities and identity descriptor advertised over both mDNS (`_mycasting._tcp.local.`)
 * and UDP broadcast discovery (port `7238`).
 */
data class LanMirrorDeviceInfo(
    val deviceId: String,
    val deviceName: String,
    val maxWidth: Int = 1920,
    val maxHeight: Int = 1080,
    val maxFps: Int = 60,
    val codecs: String = DEFAULT_CODECS,
    val audio: String = LanMirrorDiscoveryServer.AUDIO_MODE_BT,
) {
    companion object {
        const val DEFAULT_CODECS: String = "h264,hevc"
    }
}

/**
 * Dual-layer LAN Mirror discovery server per `docs/lan-mirror-protocol.md` Section 3:
 *
 * 1. **Primary mDNS / DNS-SD (JmDNS)**:
 *    Advertises `_mycasting._tcp.local.` on the active TCP stream port, bound explicitly to the
 *    active LAN IPv4 address (never loopback, link-local, or `0.0.0.0`) with TXT keys:
 *    `ver`, `name`, `maxW`, `maxH`, `maxFps`, `codecs`, `audio`, `id`.
 * 2. **Fallback UDP Broadcast Discovery Responder (port `7238`)**:
 *    Listens with `SO_REUSEADDR = true` and `SO_BROADCAST = true` for exact `MYCAST_DISCOVER_V1`
 *    probes and replies via unicast UDP with the JSON discovery payload.
 */
class LanMirrorDiscoveryServer(
    private val deviceInfoProvider: () -> LanMirrorDeviceInfo,
    private val tcpPortProvider: () -> Int,
    private val ipAddressProvider: () -> String?,
    private val udpPort: Int = DEFAULT_UDP_DISCOVERY_PORT,
    private val udpBindAddress: InetAddress? = null,
    private val enableMdns: Boolean = true,
) {

    private val mdnsLock = Any()
    private var jmdns: JmDNS? = null
    private var serviceInfo: ServiceInfo? = null
    private var boundMdnsIp: Inet4Address? = null

    private val udpRunning = AtomicBoolean(false)
    private var udpSocket: DatagramSocket? = null
    private var udpThread: Thread? = null

    val isMdnsAdvertising: Boolean
        get() = synchronized(mdnsLock) { jmdns != null && serviceInfo != null }

    val isUdpListening: Boolean
        get() = udpRunning.get() && udpSocket?.isClosed == false

    val udpLocalPort: Int
        get() = udpSocket?.localPort ?: -1

    /**
     * Starts both the UDP broadcast responder and (when [enableMdns] is true and [mdnsBindAddress]
     * is a valid LAN IPv4 address) JmDNS `_mycasting._tcp.local.` advertisement.
     */
    fun start(mdnsBindAddress: Inet4Address?) {
        startUdpResponder()
        if (enableMdns) {
            updateMdnsAdvertisement(mdnsBindAddress)
        }
    }

    /**
     * Re-advertises mDNS cleanly after `onSettingsChanged` or `onNetworkChanged`.
     * Passing `null` or a non-LAN address pauses mDNS without stopping the UDP responder.
     */
    fun updateMdnsAdvertisement(bindAddress: Inet4Address?) {
        if (!enableMdns) return
        synchronized(mdnsLock) {
            stopMdnsLocked()
            if (bindAddress == null || !isValidLanIpv4(bindAddress)) {
                Log.i(TAG, "mDNS advertisement paused (no active LAN IPv4 address)")
                return
            }

            val tcpPort = tcpPortProvider()
            if (tcpPort !in 1..65535) {
                Log.w(TAG, "Skipping mDNS advertisement: invalid TCP port $tcpPort")
                return
            }

            val info = deviceInfoProvider()
            val txt = buildTxtRecords(info)
            validateTxtRecords(txt)

            val instanceName = sanitizeInstanceName(info.deviceName)
            val hostName = sanitizeHostName(info.deviceName, info.deviceId)

            val dns = JmDNS.create(bindAddress, hostName)
            val svc = ServiceInfo.create(
                MDNS_SERVICE_TYPE,
                instanceName,
                tcpPort,
                0,
                0,
                txt,
            )
            try {
                dns.registerService(svc)
                jmdns = dns
                serviceInfo = svc
                boundMdnsIp = bindAddress
                Log.i(
                    TAG,
                    "Advertising $MDNS_SERVICE_TYPE '$instanceName' on ${bindAddress.hostAddress}:$tcpPort",
                )
            } catch (e: Exception) {
                runCatching { dns.close() }
                throw e
            }
        }
    }

    /**
     * Stops both mDNS advertisement and the UDP broadcast responder cleanly.
     */
    fun stop() {
        stopUdpResponder()
        synchronized(mdnsLock) {
            stopMdnsLocked()
        }
    }

    private fun startUdpResponder() {
        if (udpRunning.getAndSet(true)) return
        try {
            val socket = DatagramSocket(null).apply {
                reuseAddress = true
                broadcast = true
                soTimeout = UDP_SOCKET_TIMEOUT_MS
                val addr = if (udpBindAddress != null) {
                    InetSocketAddress(udpBindAddress, udpPort)
                } else {
                    InetSocketAddress(udpPort)
                }
                bind(addr)
            }
            udpSocket = socket
            val thread = Thread({ udpListenLoop(socket) }, "LanMirror-UdpDiscovery-${socket.localPort}").apply {
                isDaemon = true
                start()
            }
            udpThread = thread
            Log.i(TAG, "UDP discovery responder listening on port ${socket.localPort}")
        } catch (e: Exception) {
            udpRunning.set(false)
            runCatching { udpSocket?.close() }
            udpSocket = null
            Log.w(TAG, "Failed to bind UDP discovery socket on port $udpPort", e)
        }
    }

    private fun stopUdpResponder() {
        if (!udpRunning.getAndSet(false)) return
        val sock = udpSocket
        udpSocket = null
        runCatching { sock?.close() }
        val thread = udpThread
        udpThread = null
        if (thread != null && thread !== Thread.currentThread()) {
            thread.interrupt()
            runCatching { thread.join(UDP_STOP_JOIN_MS) }
        }
    }

    private fun udpListenLoop(socket: DatagramSocket) {
        val receiveBuffer = ByteArray(UDP_MAX_PACKET_BYTES)
        while (udpRunning.get() && !socket.isClosed) {
            val packet = DatagramPacket(receiveBuffer, receiveBuffer.size)
            try {
                socket.receive(packet)
            } catch (_: SocketTimeoutException) {
                continue
            } catch (_: SocketException) {
                break
            } catch (e: Exception) {
                if (udpRunning.get()) {
                    Log.w(TAG, "UDP discovery receive error", e)
                }
                continue
            }

            val payloadText = String(packet.data, packet.offset, packet.length, StandardCharsets.UTF_8).trim()
            if (payloadText != UDP_DISCOVERY_REQUEST) {
                continue
            }

            val tcpPort = tcpPortProvider()
            if (tcpPort !in 1..65535) continue

            val replyBytes = buildDiscoveryResponseJson(
                deviceInfo = deviceInfoProvider(),
                ipAddress = ipAddressProvider().orEmpty(),
                tcpPort = tcpPort,
            )
            val replyPacket = DatagramPacket(
                replyBytes,
                replyBytes.size,
                packet.address,
                packet.port,
            )
            runCatching {
                socket.send(replyPacket)
            }.onFailure { err ->
                Log.w(TAG, "Failed to send UDP discovery reply to ${packet.address}:${packet.port}", err)
            }
        }
    }

    private fun stopMdnsLocked() {
        val dns = jmdns ?: return
        runCatching { serviceInfo?.let { dns.unregisterService(it) } }
        runCatching { dns.unregisterAllServices() }
        runCatching { dns.close() }
        jmdns = null
        serviceInfo = null
        boundMdnsIp = null
    }

    companion object {
        private const val TAG = "LanMirrorDiscovery"

        const val PROTOCOL_VERSION: Int = LanMirrorFrameCodec.PROTOCOL_VERSION
        const val MDNS_SERVICE_TYPE: String = "_mycasting._tcp.local."
        const val DEFAULT_TCP_PORT: Int = 7237
        const val DEFAULT_UDP_DISCOVERY_PORT: Int = 7238
        const val UDP_DISCOVERY_REQUEST: String = "MYCAST_DISCOVER_V1"
        const val AUDIO_MODE_BT: String = "bt"

        private const val UDP_MAX_PACKET_BYTES = 1024
        private const val UDP_SOCKET_TIMEOUT_MS = 500
        private const val UDP_STOP_JOIN_MS = 500L
        private const val MAX_DNS_LABEL_UTF8_BYTES = 63

        fun isValidLanIpv4(address: InetAddress?): Boolean {
            return address is Inet4Address &&
                !address.isLoopbackAddress &&
                !address.isLinkLocalAddress &&
                !address.isAnyLocalAddress
        }

        fun buildTxtRecords(deviceInfo: LanMirrorDeviceInfo): Map<String, String> {
            return linkedMapOf(
                "ver" to PROTOCOL_VERSION.toString(),
                "name" to deviceInfo.deviceName,
                "maxW" to deviceInfo.maxWidth.toString(),
                "maxH" to deviceInfo.maxHeight.toString(),
                "maxFps" to deviceInfo.maxFps.toString(),
                "codecs" to deviceInfo.codecs,
                "audio" to deviceInfo.audio,
                "id" to deviceInfo.deviceId,
            )
        }

        fun buildDiscoveryResponse(
            deviceInfo: LanMirrorDeviceInfo,
            ipAddress: String,
            tcpPort: Int,
        ): LanMirrorDiscoveryResponse {
            return LanMirrorDiscoveryResponse(
                ver = PROTOCOL_VERSION,
                id = deviceInfo.deviceId,
                name = deviceInfo.deviceName,
                ip = ipAddress,
                port = tcpPort,
                maxW = deviceInfo.maxWidth,
                maxH = deviceInfo.maxHeight,
                maxFps = deviceInfo.maxFps,
                codecs = deviceInfo.codecs,
                audio = deviceInfo.audio,
            )
        }

        fun buildDiscoveryResponseJson(
            deviceInfo: LanMirrorDeviceInfo,
            ipAddress: String,
            tcpPort: Int,
        ): ByteArray {
            return LanMirrorFrameCodec.encodeDiscoveryResponseJson(
                buildDiscoveryResponse(deviceInfo, ipAddress, tcpPort),
            )
        }

        /**
         * Sanitizes a TV display name into a valid DNS-SD instance label (`1..63` UTF-8 bytes,
         * stripping ASCII control characters and `.` which separates DNS labels).
         */
        fun sanitizeInstanceName(rawName: String): String {
            val cleaned = buildString {
                for (ch in rawName.trim()) {
                    if (ch.code >= 0x20 && ch.code != 0x7F && ch != '.') {
                        append(ch)
                    }
                }
            }.trim()
            val base = if (cleaned.isEmpty()) "MyCasting TV" else cleaned
            val bytes = base.toByteArray(StandardCharsets.UTF_8)
            if (bytes.size <= MAX_DNS_LABEL_UTF8_BYTES) return base

            // Truncate cleanly on UTF-8 character boundary within 63 bytes.
            val sb = StringBuilder()
            var usedBytes = 0
            for (ch in base) {
                val charBytes = ch.toString().toByteArray(StandardCharsets.UTF_8).size
                if (usedBytes + charBytes > MAX_DNS_LABEL_UTF8_BYTES) break
                sb.append(ch)
                usedBytes += charBytes
            }
            return sb.toString().trim().ifEmpty { "MyCasting TV" }
        }

        fun validateTxtRecords(txt: Map<String, String>) {
            for ((k, v) in txt) {
                val size = "$k=$v".toByteArray(StandardCharsets.UTF_8).size
                require(size <= 255) { "DNS-SD TXT entry '$k' exceeds 255 bytes ($size bytes)" }
            }
        }

        internal fun sanitizeHostName(name: String, deviceId: String): String {
            val cleaned = name.replace(Regex("[^A-Za-z0-9]+"), "-").trim('-')
            val suffix = deviceId.replace(Regex("[^A-Za-z0-9]"), "").takeLast(4).lowercase()
            val base = if (cleaned.isEmpty()) "mycasting-tv" else cleaned.take(40)
            return if (suffix.isNotEmpty()) "$base-$suffix" else base
        }
    }
}
