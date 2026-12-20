package com.hinnka.mycasting.core.network

import android.annotation.SuppressLint
import android.content.Context
import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.Network
import android.net.NetworkCapabilities
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.net.wifi.WifiInfo
import android.net.wifi.WifiManager
import android.os.Build
import android.os.PowerManager
import android.provider.Settings
import android.util.Log
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import java.net.Inet4Address
import java.net.InetAddress
import java.net.NetworkInterface
import java.security.MessageDigest
import java.util.UUID

data class NetworkInfo(
    val ipAddress: String? = null,
    val p2pIpAddress: String? = null,
    val networkName: String? = null,
    val isConnected: Boolean = false,
    val isEthernet: Boolean = false,
    val interfaceName: String? = null,
)

interface NsdRegistrationHandle {
    fun unregister()
}

/**
 * Central network, hardware identity, NSD/mDNS, and power/multicast lock helper.
 */
class NetworkHelper(context: Context) {

    private val appContext: Context = context.applicationContext
    private val connectivityManager: ConnectivityManager =
        appContext.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
    private val wifiManager: WifiManager? =
        appContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
    private val powerManager: PowerManager? =
        appContext.getSystemService(Context.POWER_SERVICE) as? PowerManager
    private val nsdManager: NsdManager? =
        appContext.getSystemService(Context.NSD_SERVICE) as? NsdManager

    private val lockGuard = Any()
    private var multicastLock: WifiManager.MulticastLock? = null
    private var wifiLock: WifiManager.WifiLock? = null
    private var wakeLock: PowerManager.WakeLock? = null

    fun getCurrentNetworkInfo(): NetworkInfo {
        val activeNetwork = connectivityManager.activeNetwork
        val capabilities = activeNetwork?.let { connectivityManager.getNetworkCapabilities(it) }
        val isEthernet = capabilities?.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) == true
        val isWifi = capabilities?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true
        val isConnected = capabilities != null && (
            isEthernet ||
                isWifi ||
                capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
            )

        val (ifaceName, ipv4) = findPreferredIpv4()
        val p2pIpv4 = findP2pIpv4()
        val networkName = resolveNetworkName(capabilities, isEthernet, isWifi)

        return NetworkInfo(
            ipAddress = ipv4?.hostAddress,
            p2pIpAddress = p2pIpv4?.hostAddress,
            networkName = networkName,
            isConnected = isConnected && ipv4 != null,
            isEthernet = isEthernet,
            interfaceName = ifaceName,
        )
    }

    fun getLocalIpv4Address(): Inet4Address? = findPreferredIpv4().second

    fun getP2pIpv4Address(): Inet4Address? = findP2pIpv4()

    fun getActiveNetworkInterface(): NetworkInterface? {
        val preferred = findPreferredIpv4().first ?: return null
        return runCatching { NetworkInterface.getByName(preferred) }.getOrNull()
    }

    /**
     * Returns a stable colon-separated uppercase MAC address (e.g. "02:A1:B2:C3:D4:E5").
     * Falls back to a deterministic locally-administered unicast MAC on Android 10+ where
     * hardware MAC reading is restricted.
     */
    fun getDeviceMacAddress(): String {
        val prefs = appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        prefs.getString(KEY_DEVICE_MAC, null)?.let { cached ->
            if (isValidNonDummyMac(cached)) return cached
        }

        val hardwareMac = readHardwareMac()
        val resolved = if (hardwareMac != null && isValidNonDummyMac(hardwareMac)) {
            hardwareMac
        } else {
            generateDeterministicMac()
        }

        prefs.edit().putString(KEY_DEVICE_MAC, resolved).apply()
        return resolved
    }

    /**
     * Returns the MAC address without colons (12 uppercase hex chars), used in AirPlay RAOP names.
     */
    fun getDeviceMacCompact(): String = getDeviceMacAddress().replace(":", "")

    /**
     * Returns a stable UUID string derived from the device identity for DLNA UDN and AirPlay pi.
     */
    fun getDeviceUuid(): String {
        val seed = "mycasting-receiver:${getDeviceMacAddress()}"
        return UUID.nameUUIDFromBytes(seed.toByteArray(Charsets.UTF_8)).toString()
    }

    fun observeNetworkChanges(): Flow<NetworkInfo> = callbackFlow {
        trySend(getCurrentNetworkInfo())

        val callback = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) {
                trySend(getCurrentNetworkInfo())
            }

            override fun onLost(network: Network) {
                trySend(getCurrentNetworkInfo())
            }

            override fun onLinkPropertiesChanged(network: Network, linkProperties: LinkProperties) {
                trySend(getCurrentNetworkInfo())
            }

            override fun onCapabilitiesChanged(network: Network, networkCapabilities: NetworkCapabilities) {
                trySend(getCurrentNetworkInfo())
            }
        }

        runCatching {
            connectivityManager.registerDefaultNetworkCallback(callback)
        }.onFailure { err ->
            Log.w(TAG, "Failed to register network callback", err)
        }

        awaitClose {
            runCatching {
                connectivityManager.unregisterNetworkCallback(callback)
            }
        }
    }.distinctUntilChanged()

    fun acquireMulticastLock(tag: String = "MyCasting:Multicast") {
        synchronized(lockGuard) {
            val wm = wifiManager ?: return
            if (multicastLock == null) {
                multicastLock = wm.createMulticastLock(tag).apply {
                    setReferenceCounted(false)
                }
            }
            if (multicastLock?.isHeld == false) {
                runCatching { multicastLock?.acquire() }
                    .onFailure { Log.w(TAG, "Failed to acquire MulticastLock", it) }
            }
        }
    }

    fun releaseMulticastLock() {
        synchronized(lockGuard) {
            if (multicastLock?.isHeld == true) {
                runCatching { multicastLock?.release() }
            }
        }
    }

    @Suppress("DEPRECATION")
    fun acquireWifiLock(tag: String = "MyCasting:Wifi") {
        synchronized(lockGuard) {
            val wm = wifiManager ?: return
            if (wifiLock == null) {
                val mode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    WifiManager.WIFI_MODE_FULL_LOW_LATENCY
                } else {
                    WifiManager.WIFI_MODE_FULL_HIGH_PERF
                }
                wifiLock = wm.createWifiLock(mode, tag).apply {
                    setReferenceCounted(false)
                }
            }
            if (wifiLock?.isHeld == false) {
                runCatching { wifiLock?.acquire() }
                    .onFailure { Log.w(TAG, "Failed to acquire WifiLock", it) }
            }
        }
    }

    fun releaseWifiLock() {
        synchronized(lockGuard) {
            if (wifiLock?.isHeld == true) {
                runCatching { wifiLock?.release() }
            }
        }
    }

    @SuppressLint("WakelockTimeout")
    fun acquireWakeLock(tag: String = "MyCasting:ServiceWakeLock") {
        synchronized(lockGuard) {
            val pm = powerManager ?: return
            if (wakeLock == null) {
                wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, tag).apply {
                    setReferenceCounted(false)
                }
            }
            if (wakeLock?.isHeld == false) {
                runCatching { wakeLock?.acquire() }
                    .onFailure { Log.w(TAG, "Failed to acquire WakeLock", it) }
            }
        }
    }

    fun releaseWakeLock() {
        synchronized(lockGuard) {
            if (wakeLock?.isHeld == true) {
                runCatching { wakeLock?.release() }
            }
        }
    }

    fun releaseAllLocks() {
        releaseMulticastLock()
        releaseWifiLock()
        releaseWakeLock()
    }

    /**
     * Convenience wrapper over Android's NsdManager for advertising mDNS services.
     * Note: Protocols needing custom binary/exact TXT record control across legacy Android TV
     * builds may alternatively use JmDNS with [getLocalIpv4Address].
     */
    fun registerNsdService(
        serviceName: String,
        serviceType: String,
        port: Int,
        txtRecords: Map<String, String> = emptyMap(),
        onRegistered: ((String) -> Unit)? = null,
        onError: ((Int) -> Unit)? = null,
    ): NsdRegistrationHandle? {
        val manager = nsdManager ?: return null
        val serviceInfo = NsdServiceInfo().apply {
            this.serviceName = serviceName
            this.serviceType = serviceType
            this.port = port
            txtRecords.forEach { (key, value) ->
                setAttribute(key, value)
            }
        }

        val listener = object : NsdManager.RegistrationListener {
            override fun onServiceRegistered(info: NsdServiceInfo) {
                onRegistered?.invoke(info.serviceName)
            }

            override fun onRegistrationFailed(info: NsdServiceInfo, errorCode: Int) {
                Log.w(TAG, "NSD registration failed ($serviceType): code=$errorCode")
                onError?.invoke(errorCode)
            }

            override fun onServiceUnregistered(info: NsdServiceInfo) = Unit

            override fun onUnregistrationFailed(info: NsdServiceInfo, errorCode: Int) {
                Log.w(TAG, "NSD unregistration failed ($serviceType): code=$errorCode")
            }
        }

        return try {
            manager.registerService(serviceInfo, NsdManager.PROTOCOL_DNS_SD, listener)
            object : NsdRegistrationHandle {
                @Volatile
                private var unregistered = false

                override fun unregister() {
                    if (unregistered) return
                    unregistered = true
                    runCatching { manager.unregisterService(listener) }
                }
            }
        } catch (e: Exception) {
            Log.e(TAG, "Exception registering NSD service $serviceType", e)
            null
        }
    }

    private fun findPreferredIpv4(): Pair<String?, Inet4Address?> {
        val candidates = mutableListOf<Triple<Int, String, Inet4Address>>()
        try {
            val interfaces = NetworkInterface.getNetworkInterfaces() ?: return null to null
            while (interfaces.hasMoreElements()) {
                val iface = interfaces.nextElement()
                if (!iface.isUp || iface.isLoopback || iface.isVirtual) continue
                val name = iface.name.lowercase()
                if (name.startsWith("p2p") ||
                    name.startsWith("tun") ||
                    name.startsWith("tap") ||
                    name.startsWith("rmnet") ||
                    name.startsWith("ccmni") ||
                    name.startsWith("docker")
                ) {
                    continue
                }

                val addresses = iface.inetAddresses
                while (addresses.hasMoreElements()) {
                    val addr = addresses.nextElement()
                    if (addr is Inet4Address && !addr.isLoopbackAddress && !addr.isLinkLocalAddress) {
                        val priority = when {
                            name.startsWith("eth") -> 0
                            name.startsWith("wlan") -> 1
                            name.startsWith("en") -> 2
                            else -> 3
                        }
                        candidates.add(Triple(priority, iface.name, addr))
                    }
                }
            }
        } catch (e: Exception) {
            Log.w(TAG, "Error enumerating network interfaces", e)
        }

        val best = candidates.minByOrNull { it.first }
        return if (best != null) best.second to best.third else null to null
    }

    private fun findP2pIpv4(): Inet4Address? {
        try {
            val interfaces = NetworkInterface.getNetworkInterfaces() ?: return null
            while (interfaces.hasMoreElements()) {
                val iface = interfaces.nextElement()
                if (!iface.isUp || iface.isLoopback) continue
                if (!iface.name.lowercase().startsWith("p2p")) continue
                val addresses = iface.inetAddresses
                while (addresses.hasMoreElements()) {
                    val addr = addresses.nextElement()
                    if (addr is Inet4Address && !addr.isLoopbackAddress && !addr.isLinkLocalAddress) {
                        return addr
                    }
                }
            }
        } catch (e: Exception) {
            Log.w(TAG, "Error enumerating P2P interfaces", e)
        }
        return null
    }

    @Suppress("DEPRECATION")
    private fun resolveNetworkName(
        capabilities: NetworkCapabilities?,
        isEthernet: Boolean,
        isWifi: Boolean,
    ): String? {
        if (isEthernet) return "Ethernet"
        if (!isWifi) return null

        val wifiInfo: WifiInfo? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            capabilities?.transportInfo as? WifiInfo ?: runCatching { wifiManager?.connectionInfo }.getOrNull()
        } else {
            runCatching { wifiManager?.connectionInfo }.getOrNull()
        }

        val rawSsid = wifiInfo?.ssid?.trim()?.removePrefix("\"")?.removeSuffix("\"")
        return when {
            rawSsid.isNullOrEmpty() -> "Wi-Fi"
            rawSsid.equals("<unknown ssid>", ignoreCase = true) -> "Wi-Fi"
            else -> rawSsid
        }
    }

    private fun readHardwareMac(): String? {
        return try {
            val preferredIface = getActiveNetworkInterface()
            val bytes = preferredIface?.hardwareAddress
                ?: NetworkInterface.getByName("wlan0")?.hardwareAddress
                ?: NetworkInterface.getByName("eth0")?.hardwareAddress
                ?: return null
            if (bytes.size != 6) return null
            bytes.joinToString(":") { "%02X".format(it) }
        } catch (_: Exception) {
            null
        }
    }

    @SuppressLint("HardwareIds")
    private fun generateDeterministicMac(): String {
        val androidId = runCatching {
            Settings.Secure.getString(appContext.contentResolver, Settings.Secure.ANDROID_ID)
        }.getOrNull().orEmpty()
        val seed = "$androidId:${Build.BOARD}:${Build.MODEL}:mycasting"
        val digest = MessageDigest.getInstance("SHA-256").digest(seed.toByteArray(Charsets.UTF_8))
        val mac = ByteArray(6)
        System.arraycopy(digest, 0, mac, 0, 6)
        // Set locally administered bit (bit 1) and clear multicast bit (bit 0)
        mac[0] = ((mac[0].toInt() and 0xFE) or 0x02).toByte()
        return mac.joinToString(":") { "%02X".format(it) }
    }

    private fun isValidNonDummyMac(mac: String): Boolean {
        if (mac == "02:00:00:00:00:00" || mac == "00:00:00:00:00:00") return false
        return mac.split(":").size == 6
    }

    companion object {
        private const val TAG = "NetworkHelper"
        private const val PREFS_NAME = "mycasting_network"
        private const val KEY_DEVICE_MAC = "device_mac"

        fun isValidIpv4(address: InetAddress?): Boolean {
            return address is Inet4Address && !address.isLoopbackAddress && !address.isLinkLocalAddress
        }
    }
}
