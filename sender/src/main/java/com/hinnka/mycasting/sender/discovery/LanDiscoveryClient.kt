package com.hinnka.mycasting.sender.discovery

import android.content.Context
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.net.wifi.WifiManager
import android.os.Build
import android.os.SystemClock
import android.util.Log
import com.hinnka.mycasting.sender.stream.LanMirrorProtocol
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.Inet4Address
import java.net.InetAddress
import java.net.NetworkInterface
import java.net.SocketTimeoutException
import java.nio.charset.StandardCharsets
import java.util.ArrayDeque
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Dual-layer LAN TV discovery combining:
 * 1. Android [NsdManager] (`_mycasting._tcp.`)
 * 2. UDP broadcast (`MYCAST_DISCOVER_V1` on port 7238 every 2s)
 *
 * Results from both sources are deduplicated by TV `id` (or `ip:port`) into [receivers].
 */
class LanDiscoveryClient(context: Context) {

    private val appContext = context.applicationContext
    private val nsdManager = appContext.getSystemService(NsdManager::class.java)
    private val wifiManager = appContext.getSystemService(WifiManager::class.java)

    private val deduplicator = ReceiverDeduplicator(expiryMs = 15_000L)
    private val _receivers = MutableStateFlow<List<DiscoveredReceiver>>(emptyList())
    val receivers: StateFlow<List<DiscoveredReceiver>> = _receivers.asStateFlow()

    private val _isScanning = MutableStateFlow(false)
    val isScanning: StateFlow<Boolean> = _isScanning.asStateFlow()

    private val running = AtomicBoolean(false)
    private var scope: CoroutineScope? = null
    private var udpJob: Job? = null
    private var multicastLock: WifiManager.MulticastLock? = null

    private var discoveryListener: NsdManager.DiscoveryListener? = null
    private val resolveExecutor = Executors.newSingleThreadExecutor()

    // API 34+ ServiceInfoCallback registrations keyed by service name
    private val serviceInfoCallbacks = ConcurrentHashMap<String, Any>()

    // Legacy (< API 34) serialized resolve queue
    private val legacyResolveQueue = ArrayDeque<NsdServiceInfo>()
    private var legacyResolveInFlight = false

    fun start() {
        if (!running.compareAndSet(false, true)) return
        _isScanning.value = true
        val newScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        scope = newScope

        acquireMulticastLock()
        startNsdDiscovery()
        udpJob = newScope.launch {
            runUdpDiscoveryLoop()
        }
    }

    fun refreshNow() {
        if (!running.get()) {
            start()
            return
        }
        scope?.launch {
            sendUdpDiscoveryProbeOnce()
        }
    }

    fun stop() {
        if (!running.compareAndSet(true, false)) return
        _isScanning.value = false

        stopNsdDiscovery()
        udpJob?.cancel()
        udpJob = null
        scope?.cancel()
        scope = null
        releaseMulticastLock()
    }

    fun clearAndRestart() {
        stop()
        _receivers.value = deduplicator.clear()
        start()
    }

    fun destroy() {
        stop()
        resolveExecutor.shutdownNow()
    }

    private fun acquireMulticastLock() {
        try {
            val lock = wifiManager?.createMulticastLock("MyCastingSenderNsd")?.apply {
                setReferenceCounted(false)
                acquire()
            }
            multicastLock = lock
        } catch (e: Exception) {
            Log.w(TAG, "Unable to acquire MulticastLock: ${e.message}")
        }
    }

    private fun releaseMulticastLock() {
        try {
            val lock = multicastLock
            multicastLock = null
            if (lock != null && lock.isHeld) {
                lock.release()
            }
        } catch (e: Exception) {
            Log.w(TAG, "Unable to release MulticastLock: ${e.message}")
        }
    }

    private fun startNsdDiscovery() {
        val manager = nsdManager ?: return
        val listener = object : NsdManager.DiscoveryListener {
            override fun onDiscoveryStarted(regType: String) {
                Log.d(TAG, "NSD discovery started for $regType")
            }

            override fun onServiceFound(serviceInfo: NsdServiceInfo) {
                if (!running.get()) return
                if (!serviceInfo.serviceType.contains("_mycasting._tcp")) return
                resolveDiscoveredService(serviceInfo)
            }

            override fun onServiceLost(serviceInfo: NsdServiceInfo) {
                unregisterServiceCallback(serviceInfo.serviceName)
            }

            override fun onDiscoveryStopped(serviceType: String) {
                Log.d(TAG, "NSD discovery stopped for $serviceType")
            }

            override fun onStartDiscoveryFailed(serviceType: String, errorCode: Int) {
                Log.w(TAG, "NSD startDiscovery failed: code=$errorCode")
                stopNsdDiscovery()
            }

            override fun onStopDiscoveryFailed(serviceType: String, errorCode: Int) {
                Log.w(TAG, "NSD stopDiscovery failed: code=$errorCode")
            }
        }
        discoveryListener = listener
        try {
            manager.discoverServices(
                LanMirrorProtocol.MDNS_SERVICE_TYPE,
                NsdManager.PROTOCOL_DNS_SD,
                listener
            )
        } catch (e: Exception) {
            Log.w(TAG, "NSD discoverServices threw: ${e.message}")
            discoveryListener = null
        }
    }

    private fun stopNsdDiscovery() {
        val manager = nsdManager
        val listener = discoveryListener
        discoveryListener = null
        if (manager != null && listener != null) {
            try {
                manager.stopServiceDiscovery(listener)
            } catch (e: Exception) {
                Log.w(TAG, "NSD stopServiceDiscovery threw: ${e.message}")
            }
        }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE && manager != null) {
            for ((_, cb) in serviceInfoCallbacks) {
                try {
                    @Suppress("UNCHECKED_CAST")
                    manager.unregisterServiceInfoCallback(cb as NsdManager.ServiceInfoCallback)
                } catch (_: Exception) {
                }
            }
        }
        serviceInfoCallbacks.clear()

        synchronized(legacyResolveQueue) {
            legacyResolveQueue.clear()
            legacyResolveInFlight = false
        }
    }

    private fun unregisterServiceCallback(serviceName: String) {
        val removed = serviceInfoCallbacks.remove(serviceName) ?: return
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            try {
                nsdManager?.unregisterServiceInfoCallback(removed as NsdManager.ServiceInfoCallback)
            } catch (_: Exception) {
            }
        }
    }

    private fun resolveDiscoveredService(serviceInfo: NsdServiceInfo) {
        val manager = nsdManager ?: return
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            if (serviceInfoCallbacks.containsKey(serviceInfo.serviceName)) return
            val callback = object : NsdManager.ServiceInfoCallback {
                override fun onServiceInfoCallbackRegistrationFailed(errorCode: Int) {
                    serviceInfoCallbacks.remove(serviceInfo.serviceName)
                }

                override fun onServiceUpdated(updatedInfo: NsdServiceInfo) {
                    val host = updatedInfo.hostAddresses
                        .firstOrNull { it is Inet4Address && !it.isLoopbackAddress }
                        ?: updatedInfo.hostAddresses.firstOrNull { !it.isLoopbackAddress }
                    val hostIp = host?.hostAddress ?: return
                    val receiver = LanDiscoveryParser.parseNsdAttributes(
                        serviceName = updatedInfo.serviceName,
                        hostIp = hostIp,
                        port = updatedInfo.port,
                        attributes = updatedInfo.attributes,
                        nowMs = SystemClock.elapsedRealtime()
                    )
                    if (receiver != null) {
                        _receivers.value = deduplicator.upsert(receiver)
                    }
                }

                override fun onServiceLost() {
                    serviceInfoCallbacks.remove(serviceInfo.serviceName)
                }

                override fun onServiceInfoCallbackUnregistered() {
                    serviceInfoCallbacks.remove(serviceInfo.serviceName)
                }
            }
            serviceInfoCallbacks[serviceInfo.serviceName] = callback
            try {
                manager.registerServiceInfoCallback(serviceInfo, resolveExecutor, callback)
            } catch (e: Exception) {
                serviceInfoCallbacks.remove(serviceInfo.serviceName)
                Log.w(TAG, "registerServiceInfoCallback failed: ${e.message}")
            }
        } else {
            synchronized(legacyResolveQueue) {
                legacyResolveQueue.addLast(serviceInfo)
                if (!legacyResolveInFlight) {
                    drainLegacyResolveQueueLocked()
                }
            }
        }
    }

    @Suppress("DEPRECATION")
    private fun drainLegacyResolveQueueLocked() {
        val manager = nsdManager ?: return
        val next = legacyResolveQueue.pollFirst()
        if (next == null || !running.get()) {
            legacyResolveInFlight = false
            return
        }
        legacyResolveInFlight = true
        try {
            manager.resolveService(next, object : NsdManager.ResolveListener {
                override fun onResolveFailed(serviceInfo: NsdServiceInfo, errorCode: Int) {
                    synchronized(legacyResolveQueue) {
                        drainLegacyResolveQueueLocked()
                    }
                }

                override fun onServiceResolved(resolved: NsdServiceInfo) {
                    val hostIp = resolved.host?.hostAddress
                    if (!hostIp.isNullOrBlank()) {
                        val receiver = LanDiscoveryParser.parseNsdAttributes(
                            serviceName = resolved.serviceName,
                            hostIp = hostIp,
                            port = resolved.port,
                            attributes = resolved.attributes,
                            nowMs = SystemClock.elapsedRealtime()
                        )
                        if (receiver != null) {
                            _receivers.value = deduplicator.upsert(receiver)
                        }
                    }
                    synchronized(legacyResolveQueue) {
                        drainLegacyResolveQueueLocked()
                    }
                }
            })
        } catch (e: Exception) {
            Log.w(TAG, "Legacy resolveService failed: ${e.message}")
            legacyResolveInFlight = false
        }
    }

    private suspend fun runUdpDiscoveryLoop() {
        val probePayload = LanMirrorProtocol.UDP_DISCOVERY_REQUEST.toByteArray(StandardCharsets.UTF_8)
        val recvBuffer = ByteArray(2048)

        var socket: DatagramSocket? = null
        try {
            socket = DatagramSocket().apply {
                broadcast = true
                soTimeout = UDP_SOCKET_POLL_TIMEOUT_MS
            }
            var lastProbeSentMs = 0L
            while (scope?.isActive == true && running.get()) {
                val nowMs = SystemClock.elapsedRealtime()
                if (nowMs - lastProbeSentMs >= UDP_PROBE_INTERVAL_MS) {
                    broadcastProbe(socket, probePayload)
                    lastProbeSentMs = nowMs
                    _receivers.value = deduplicator.pruneStale(nowMs)
                }

                try {
                    val packet = DatagramPacket(recvBuffer, recvBuffer.size)
                    socket.receive(packet)
                    val body = String(packet.data, packet.offset, packet.length, StandardCharsets.UTF_8)
                    val senderIp = packet.address?.hostAddress.orEmpty()
                    val parsed = LanDiscoveryParser.parseUdpResponse(
                        jsonText = body,
                        fallbackIp = senderIp,
                        nowMs = SystemClock.elapsedRealtime()
                    )
                    if (parsed != null) {
                        _receivers.value = deduplicator.upsert(parsed)
                    }
                } catch (_: SocketTimeoutException) {
                    // Normal poll wake-up to re-check broadcast interval & coroutine active state
                } catch (e: Exception) {
                    if (running.get()) {
                        Log.w(TAG, "UDP receive error: ${e.message}")
                        delay(500L)
                    }
                }
            }
        } catch (e: Exception) {
            Log.w(TAG, "UDP discovery loop failed to initialize: ${e.message}")
        } finally {
            try {
                socket?.close()
            } catch (_: Exception) {
            }
        }
    }

    private fun sendUdpDiscoveryProbeOnce() {
        val probePayload = LanMirrorProtocol.UDP_DISCOVERY_REQUEST.toByteArray(StandardCharsets.UTF_8)
        try {
            DatagramSocket().use { socket ->
                socket.broadcast = true
                socket.soTimeout = 1000
                broadcastProbe(socket, probePayload)
                val deadline = SystemClock.elapsedRealtime() + 1000L
                val buf = ByteArray(2048)
                while (SystemClock.elapsedRealtime() < deadline && running.get()) {
                    try {
                        val packet = DatagramPacket(buf, buf.size)
                        socket.receive(packet)
                        val body = String(packet.data, packet.offset, packet.length, StandardCharsets.UTF_8)
                        val parsed = LanDiscoveryParser.parseUdpResponse(
                            jsonText = body,
                            fallbackIp = packet.address?.hostAddress.orEmpty(),
                            nowMs = SystemClock.elapsedRealtime()
                        )
                        if (parsed != null) {
                            _receivers.value = deduplicator.upsert(parsed)
                        }
                    } catch (_: SocketTimeoutException) {
                        break
                    }
                }
            }
        } catch (e: Exception) {
            Log.w(TAG, "Manual UDP refresh failed: ${e.message}")
        }
    }

    private fun broadcastProbe(socket: DatagramSocket, payload: ByteArray) {
        val targets = collectBroadcastAddresses()
        for (target in targets) {
            try {
                val packet = DatagramPacket(
                    payload,
                    payload.size,
                    target,
                    LanMirrorProtocol.UDP_DISCOVERY_PORT
                )
                socket.send(packet)
            } catch (e: Exception) {
                Log.d(TAG, "UDP broadcast to ${target.hostAddress} failed: ${e.message}")
            }
        }
    }

    private fun collectBroadcastAddresses(): List<InetAddress> {
        val targets = LinkedHashSet<InetAddress>()
        try {
            targets.add(InetAddress.getByName("255.255.255.255"))
        } catch (_: Exception) {
        }
        try {
            val interfaces = NetworkInterface.getNetworkInterfaces()
            while (interfaces != null && interfaces.hasMoreElements()) {
                val iface = interfaces.nextElement()
                if (!iface.isUp || iface.isLoopback) continue
                for (ifaceAddr in iface.interfaceAddresses) {
                    val broadcast = ifaceAddr.broadcast
                    if (broadcast is Inet4Address) {
                        targets.add(broadcast)
                    }
                }
            }
        } catch (e: Exception) {
            Log.d(TAG, "Unable to enumerate interface broadcasts: ${e.message}")
        }
        return targets.toList()
    }

    companion object {
        private const val TAG = "LanDiscoveryClient"
        private const val UDP_PROBE_INTERVAL_MS = 2_000L
        private const val UDP_SOCKET_POLL_TIMEOUT_MS = 500
    }
}
