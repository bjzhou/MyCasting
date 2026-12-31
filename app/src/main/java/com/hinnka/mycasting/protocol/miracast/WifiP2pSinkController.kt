package com.hinnka.mycasting.protocol.miracast

import android.Manifest
import android.annotation.SuppressLint
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.net.wifi.p2p.WifiP2pDevice
import android.net.wifi.p2p.WifiP2pGroup
import android.net.wifi.p2p.WifiP2pInfo
import android.net.wifi.p2p.WifiP2pManager
import android.net.wifi.p2p.WifiP2pWfdInfo
import android.os.Build
import android.os.Looper
import android.os.Process
import android.util.Log
import androidx.annotation.RequiresApi
import androidx.core.content.ContextCompat
import androidx.core.content.IntentCompat
import com.hinnka.mycasting.core.model.CastProtocol
import com.hinnka.mycasting.core.model.ProtocolState
import com.hinnka.mycasting.core.model.ProtocolStatus
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Listener notified by [WifiP2pSinkController] about P2P lifecycle, WFD readiness, and peer links.
 */
interface WifiP2pSinkListener {
    fun onStatusChanged(status: ProtocolStatus)
    fun onPeerConnected(sourceIp: String, controlPort: Int, peerName: String)
    fun onPeerDisconnected()
}

/**
 * Manages Android Wi-Fi Direct (`WifiP2pManager`) + Wi-Fi Display (WFD Primary Sink) advertising
 * across Android 7–16+ (API 24–37) with low-end TV/projector SoC resilience.
 *
 * Key resilience measures:
 * - Automatic `ChannelListener` re-initialization on P2P framework disconnect.
 * - Safe `ContextCompat.registerReceiver(..., RECEIVER_NOT_EXPORTED)` for API 33+.
 * - Stale P2P state cleanup (`stopPeerDiscovery` -> `cancelConnect` -> `clearLocalServices` ->
 *   `removeGroup` -> 800ms settle delay) to clear `WifiP2pManager.BUSY` on cheap TV Wi-Fi chips.
 * - Public API 33+ `WifiP2pWfdInfo` / `setWfdInfo` and guarded reflection fallback on API 24–32.
 * - Guarded `setDeviceName` reflection so senders display the configured TV name.
 */
class WifiP2pSinkController(
    context: Context,
    private val listener: WifiP2pSinkListener,
) {

    private val appContext: Context = context.applicationContext
    private val wifiP2pManager: WifiP2pManager? =
        appContext.getSystemService(Context.WIFI_P2P_SERVICE) as? WifiP2pManager

    private val stateMutex = Mutex()
    private val receiverLock = Any()
    private val started = AtomicBoolean(false)
    private val peerConnected = AtomicBoolean(false)
    private val p2pEnabled = AtomicBoolean(true)

    @Volatile
    private var scope: CoroutineScope? = null

    @Volatile
    private var channel: WifiP2pManager.Channel? = null

    @Volatile
    private var receiverRegistered = false

    @Volatile
    private var discoveryJob: Job? = null

    @Volatile
    private var connectionResolveJob: Job? = null

    @Volatile
    private var reinitJob: Job? = null

    @Volatile
    private var currentDeviceName: String = "PrismCast TV"

    @Volatile
    private var lastConnectedPeerIp: String? = null

    private val channelListener = WifiP2pManager.ChannelListener {
        Log.w(TAG, "Wi-Fi P2P channel disconnected; scheduling auto-recovery")
        channel = null
        if (started.get()) {
            scheduleChannelReinit()
        }
    }

    private val p2pBroadcastReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            when (intent.action) {
                WifiP2pManager.WIFI_P2P_STATE_CHANGED_ACTION -> {
                    val state = intent.getIntExtra(
                        WifiP2pManager.EXTRA_WIFI_STATE,
                        WifiP2pManager.WIFI_P2P_STATE_DISABLED,
                    )
                    val enabled = state == WifiP2pManager.WIFI_P2P_STATE_ENABLED
                    val wasEnabled = p2pEnabled.getAndSet(enabled)
                    if (!enabled) {
                        Log.w(TAG, "Wi-Fi P2P disabled on device")
                        stopDiscoveryLoop()
                        listener.onStatusChanged(
                            ProtocolStatus(
                                protocol = CastProtocol.MIRACAST,
                                state = ProtocolState.ERROR,
                                detail = "Wi-Fi Direct is disabled; enable Wi-Fi to use Miracast",
                                errorMessage = "Wi-Fi P2P disabled",
                            ),
                        )
                    } else if (!wasEnabled && started.get() && !peerConnected.get()) {
                        scope?.launch {
                            stateMutex.withLock {
                                if (started.get() && p2pEnabled.get() && !peerConnected.get()) {
                                    configureSinkAndAdvertiseLocked()
                                }
                            }
                        }
                    }
                }

                WifiP2pManager.WIFI_P2P_CONNECTION_CHANGED_ACTION -> {
                    val extraInfo = IntentCompat.getParcelableExtra(
                        intent,
                        WifiP2pManager.EXTRA_WIFI_P2P_INFO,
                        WifiP2pInfo::class.java,
                    )
                    val extraGroup = IntentCompat.getParcelableExtra(
                        intent,
                        WifiP2pManager.EXTRA_WIFI_P2P_GROUP,
                        WifiP2pGroup::class.java,
                    )
                    handleConnectionChanged(extraInfo, extraGroup)
                }

                WifiP2pManager.WIFI_P2P_THIS_DEVICE_CHANGED_ACTION -> {
                    val device = IntentCompat.getParcelableExtra(
                        intent,
                        WifiP2pManager.EXTRA_WIFI_P2P_DEVICE,
                        WifiP2pDevice::class.java,
                    )
                    if (device != null) {
                        Log.d(TAG, "This P2P device: name=${device.deviceName}, status=${device.status}")
                    }
                }

                WifiP2pManager.WIFI_P2P_PEERS_CHANGED_ACTION -> {
                    // Handled passively; sink waits for incoming source connection.
                }
            }
        }
    }

    /**
     * Starts Wi-Fi Direct P2P + WFD Primary Sink advertising.
     * @return true if WFD Sink initialized cleanly; false if hardware/permissions/ROM blocked WFD.
     */
    suspend fun start(deviceName: String): Boolean = stateMutex.withLock {
        currentDeviceName = deviceName

        if (!isMiracastSinkSupported(appContext)) {
            val reason = getUnsupportedReason(appContext)
            Log.i(TAG, "Miracast sink unsupported on this device: $reason")
            listener.onStatusChanged(
                ProtocolStatus(
                    protocol = CastProtocol.MIRACAST,
                    state = ProtocolState.UNSUPPORTED,
                    detail = reason,
                ),
            )
            return@withLock false
        }

        val missingPerm = checkRequiredP2pPermission()
        if (missingPerm != null) {
            listener.onStatusChanged(
                ProtocolStatus(
                    protocol = CastProtocol.MIRACAST,
                    state = ProtocolState.ERROR,
                    detail = "Grant $missingPerm permission to enable Miracast",
                    errorMessage = "Missing $missingPerm permission",
                ),
            )
            return@withLock false
        }

        if (started.get()) {
            setP2pDeviceNameBestEffort(deviceName)
            return@withLock true
        }

        started.set(true)
        peerConnected.set(false)
        p2pEnabled.set(true)
        lastConnectedPeerIp = null
        scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

        registerReceiverSafely()

        if (!ensureChannelInitialized()) {
            started.set(false)
            unregisterReceiverSafely()
            listener.onStatusChanged(
                ProtocolStatus(
                    protocol = CastProtocol.MIRACAST,
                    state = ProtocolState.ERROR,
                    detail = "Failed to initialize Wi-Fi Direct channel",
                    errorMessage = "WifiP2pManager.initialize returned null",
                ),
            )
            return@withLock false
        }

        return@withLock configureSinkAndAdvertiseLocked()
    }

    /**
     * Updates the advertised Wi-Fi Direct device name while running.
     */
    suspend fun updateDeviceName(deviceName: String) = stateMutex.withLock {
        currentDeviceName = deviceName
        if (started.get()) {
            setP2pDeviceNameBestEffort(deviceName)
        }
    }

    /**
     * Disconnects any active P2P group and resumes idle sink discoverability.
     */
    suspend fun disconnectPeer() = stateMutex.withLock {
        connectionResolveJob?.cancel()
        connectionResolveJob = null
        peerConnected.set(false)
        lastConnectedPeerIp = null

        val mgr = wifiP2pManager
        val ch = channel
        if (mgr != null && ch != null) {
            runP2pAction("cancelConnect") { listener ->
                runCatching { mgr.cancelConnect(ch, listener) }
                    .onFailure { listener.onFailure(WifiP2pManager.ERROR) }
            }
            runP2pAction("removeGroup") { listener ->
                runCatching { mgr.removeGroup(ch, listener) }
                    .onFailure { listener.onFailure(WifiP2pManager.ERROR) }
            }
        }

        if (started.get() && p2pEnabled.get()) {
            delay(300L)
            configureWfdSinkInfo()
            startDiscoveryLoop()
        }
    }

    /**
     * Tears down WFD advertising, cancels discovery, removes any P2P group, and unregisters broadcasts.
     */
    suspend fun stop() = stateMutex.withLock {
        if (!started.getAndSet(false)) return@withLock

        stopDiscoveryLoop()
        reinitJob?.cancel()
        reinitJob = null
        connectionResolveJob?.cancel()
        connectionResolveJob = null
        peerConnected.set(false)
        lastConnectedPeerIp = null

        val mgr = wifiP2pManager
        val ch = channel
        if (mgr != null && ch != null) {
            disableWfdSinkBestEffort(mgr, ch)
            stopP2pListeningBestEffort(mgr, ch)
            runP2pAction("stopPeerDiscovery") { listener ->
                runCatching { mgr.stopPeerDiscovery(ch, listener) }
                    .onFailure { listener.onFailure(WifiP2pManager.ERROR) }
            }
            runP2pAction("cancelConnect") { listener ->
                runCatching { mgr.cancelConnect(ch, listener) }
                    .onFailure { listener.onFailure(WifiP2pManager.ERROR) }
            }
            runP2pAction("removeGroup") { listener ->
                runCatching { mgr.removeGroup(ch, listener) }
                    .onFailure { listener.onFailure(WifiP2pManager.ERROR) }
            }
        }

        unregisterReceiverSafely()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1) {
            runCatching { ch?.close() }
        }
        channel = null

        scope?.cancel()
        scope = null
    }

    private suspend fun configureSinkAndAdvertiseLocked(): Boolean {
        if (!ensureChannelInitialized()) return false

        // Stale P2P cleanup to avoid WifiP2pManager.BUSY on budget TV/projector Wi-Fi chipsets.
        cleanupStaleP2pState()

        // Best-effort friendly device name for Android/Windows Miracast scanners.
        setP2pDeviceNameBestEffort(currentDeviceName)

        // Enable WFD Primary Sink IE.
        when (val wfdResult = configureWfdSinkInfo()) {
            WfdConfigResult.Success -> {
                startDiscoveryLoop()
                listener.onStatusChanged(
                    ProtocolStatus(
                        protocol = CastProtocol.MIRACAST,
                        state = ProtocolState.READY,
                        detail = "Ready for Miracast (Wi-Fi Direct)",
                        port = WfdCapabilities.DEFAULT_CONTROL_PORT,
                    ),
                )
                return true
            }
            is WfdConfigResult.Unsupported -> {
                Log.i(TAG, "Miracast sink unsupported at runtime: ${wfdResult.reason}")
                markRuntimeUnsupported(
                    reason = wfdResult.reason,
                    hadConfigureWfdPerm = hasConfigureWifiDisplayPermission(appContext),
                )
                cleanupAfterUnsupportedLocked()
                listener.onStatusChanged(
                    ProtocolStatus(
                        protocol = CastProtocol.MIRACAST,
                        state = ProtocolState.UNSUPPORTED,
                        detail = wfdResult.reason,
                    ),
                )
                return false
            }
            is WfdConfigResult.Error -> {
                listener.onStatusChanged(
                    ProtocolStatus(
                        protocol = CastProtocol.MIRACAST,
                        state = ProtocolState.ERROR,
                        detail = wfdResult.message,
                        errorMessage = wfdResult.message,
                    ),
                )
                return false
            }
        }
    }

    private fun cleanupAfterUnsupportedLocked() {
        started.set(false)
        stopDiscoveryLoop()
        reinitJob?.cancel()
        reinitJob = null
        connectionResolveJob?.cancel()
        connectionResolveJob = null
        peerConnected.set(false)
        lastConnectedPeerIp = null
        unregisterReceiverSafely()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1) {
            runCatching { channel?.close() }
        }
        channel = null
        scope?.cancel()
        scope = null
    }

    /**
     * Executes stale P2P cleanup sequence:
     * `stopPeerDiscovery()` -> `cancelConnect()` -> `clearLocalServices()` -> `removeGroup()` -> 800ms delay.
     */
    @SuppressLint("MissingPermission")
    private suspend fun cleanupStaleP2pState() {
        val mgr = wifiP2pManager ?: return
        val ch = channel ?: return

        Log.d(TAG, "Running stale Wi-Fi P2P cleanup sequence")
        stopP2pListeningBestEffort(mgr, ch)
        runP2pAction("stopPeerDiscovery") { listener ->
            try {
                mgr.stopPeerDiscovery(ch, listener)
            } catch (e: SecurityException) {
                Log.w(TAG, "stopPeerDiscovery permission error", e)
                listener.onFailure(WifiP2pManager.ERROR)
            }
        }
        runP2pAction("cancelConnect") { listener ->
            try {
                mgr.cancelConnect(ch, listener)
            } catch (e: SecurityException) {
                Log.w(TAG, "cancelConnect permission error", e)
                listener.onFailure(WifiP2pManager.ERROR)
            }
        }
        runP2pAction("clearLocalServices") { listener ->
            try {
                mgr.clearLocalServices(ch, listener)
            } catch (e: SecurityException) {
                Log.w(TAG, "clearLocalServices permission error", e)
                listener.onFailure(WifiP2pManager.ERROR)
            }
        }
        runP2pAction("removeGroup") { listener ->
            try {
                mgr.removeGroup(ch, listener)
            } catch (e: SecurityException) {
                Log.w(TAG, "removeGroup permission error", e)
                listener.onFailure(WifiP2pManager.ERROR)
            }
        }

        // Allow low-end Wi-Fi firmware/driver state machine to settle before advertising.
        delay(STALE_CLEANUP_SETTLE_DELAY_MS)
    }

    /**
     * Configures the device as a WFD Primary Sink (control port 7236).
     * @return [WfdConfigResult] distinguishing success, definitive platform unsupport, and transient error.
     */
    private suspend fun configureWfdSinkInfo(): WfdConfigResult {
        val mgr = wifiP2pManager ?: return WfdConfigResult.Unsupported("Wi-Fi Direct service unavailable")
        val ch = channel ?: return WfdConfigResult.Error("Wi-Fi Direct channel unavailable")

        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            Api34WfdHelper.setPrimarySinkWfdInfo(mgr, ch, enabled = true)
        } else {
            configureWfdSinkLegacy(mgr, ch, enabled = true)
        }
    }

    private suspend fun disableWfdSinkBestEffort(
        mgr: WifiP2pManager,
        ch: WifiP2pManager.Channel,
    ) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            runCatching { Api34WfdHelper.setPrimarySinkWfdInfo(mgr, ch, enabled = false) }
        } else {
            runCatching { configureWfdSinkLegacy(mgr, ch, enabled = false) }
        }
    }

    /**
     * API 24–33 guarded reflection fallback for hidden `WifiP2pWfdInfo` and `setWFDInfo`.
     */
    private suspend fun configureWfdSinkLegacy(
        mgr: WifiP2pManager,
        ch: WifiP2pManager.Channel,
        enabled: Boolean,
    ): WfdConfigResult {
        return try {
            val wfdInfoClass = Class.forName("android.net.wifi.p2p.WifiP2pWfdInfo")
            val wfdInfo = wfdInfoClass.getDeclaredConstructor().newInstance()

            invokeBooleanSetter(wfdInfoClass, wfdInfo, listOf("setWfdEnabled", "setEnabled"), enabled)
            if (enabled) {
                // DEVICE_TYPE_PRIMARY_SINK = 1
                wfdInfoClass.getMethod("setDeviceType", Int::class.javaPrimitiveType).invoke(wfdInfo, 1)
                wfdInfoClass.getMethod("setSessionAvailable", Boolean::class.javaPrimitiveType)
                    .invoke(wfdInfo, true)
                wfdInfoClass.getMethod("setControlPort", Int::class.javaPrimitiveType)
                    .invoke(wfdInfo, WfdCapabilities.DEFAULT_CONTROL_PORT)
                wfdInfoClass.getMethod("setMaxThroughput", Int::class.javaPrimitiveType)
                    .invoke(wfdInfo, DEFAULT_MAX_THROUGHPUT_MBPS)
            } else {
                runCatching {
                    wfdInfoClass.getMethod("setSessionAvailable", Boolean::class.javaPrimitiveType)
                        .invoke(wfdInfo, false)
                }
            }

            val setMethod = runCatching {
                mgr.javaClass.getMethod(
                    "setWFDInfo",
                    WifiP2pManager.Channel::class.java,
                    wfdInfoClass,
                    WifiP2pManager.ActionListener::class.java,
                )
            }.getOrElse {
                mgr.javaClass.getMethod(
                    "setWfdInfo",
                    WifiP2pManager.Channel::class.java,
                    wfdInfoClass,
                    WifiP2pManager.ActionListener::class.java,
                )
            }

            var invokeFailure: Throwable? = null
            val result = runP2pAction("setWFDInfo(legacy)") { actionListener ->
                try {
                    setMethod.invoke(mgr, ch, wfdInfo, actionListener)
                } catch (e: Throwable) {
                    invokeFailure = e
                    actionListener.onFailure(WifiP2pManager.ERROR)
                }
            }

            val thrown = invokeFailure
            if (thrown != null) {
                return classifyWfdConfigThrowable(thrown, Build.VERSION.SDK_INT)
            }

            classifyWfdActionResult(result, "Miracast WFD sink registration failed")
        } catch (e: Throwable) {
            classifyWfdConfigThrowable(e, Build.VERSION.SDK_INT)
        }
    }

    private fun invokeBooleanSetter(
        clazz: Class<*>,
        instance: Any,
        methodNames: List<String>,
        value: Boolean,
    ) {
        var lastError: Throwable? = null
        for (name in methodNames) {
            try {
                clazz.getMethod(name, Boolean::class.javaPrimitiveType).invoke(instance, value)
                return
            } catch (e: ReflectiveOperationException) {
                lastError = e
            }
        }
        throw lastError ?: NoSuchMethodException(methodNames.joinToString("/"))
    }

    /**
     * Best-effort guarded reflection call to `WifiP2pManager.setDeviceName` so senders see
     * the user's configured [AppSettings.deviceName].
     */
    private suspend fun setP2pDeviceNameBestEffort(deviceName: String) {
        val mgr = wifiP2pManager ?: return
        val ch = channel ?: return
        val sanitized = deviceName.trim().take(32)
        if (sanitized.isEmpty()) return

        try {
            val method = mgr.javaClass.getMethod(
                "setDeviceName",
                WifiP2pManager.Channel::class.java,
                String::class.java,
                WifiP2pManager.ActionListener::class.java,
            )
            runP2pAction("setDeviceName") { actionListener ->
                try {
                    method.invoke(mgr, ch, sanitized, actionListener)
                } catch (e: Exception) {
                    Log.d(TAG, "setDeviceName invoke ignored: ${e.message}")
                    actionListener.onFailure(WifiP2pManager.ERROR)
                }
            }
        } catch (e: ReflectiveOperationException) {
            Log.d(TAG, "setDeviceName reflection unavailable on this ROM: ${e.message}")
        } catch (e: SecurityException) {
            Log.d(TAG, "setDeviceName denied by ROM: ${e.message}")
        }
    }

    private fun startDiscoveryLoop() {
        stopDiscoveryLoop()
        val currentScope = scope ?: return
        discoveryJob = currentScope.launch {
            while (isActive && started.get() && !peerConnected.get() && p2pEnabled.get()) {
                startP2pListeningBestEffort()
                triggerPeerDiscovery()
                delay(DISCOVERY_REFRESH_INTERVAL_MS)
            }
        }
    }

    private fun stopDiscoveryLoop() {
        discoveryJob?.cancel()
        discoveryJob = null
    }

    @SuppressLint("MissingPermission")
    private suspend fun startP2pListeningBestEffort() {
        val mgr = wifiP2pManager ?: return
        val ch = channel ?: return
        if (checkRequiredP2pPermission() != null) return
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            val result = Api33WfdHelper.startListening(mgr, ch)
            if (result != P2P_ACTION_SUCCESS) {
                Log.d(TAG, "startListening(API33+) returned code=$result")
            }
        }
    }

    @SuppressLint("MissingPermission")
    private suspend fun stopP2pListeningBestEffort(
        mgr: WifiP2pManager,
        ch: WifiP2pManager.Channel,
    ) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            runCatching { Api33WfdHelper.stopListening(mgr, ch) }
        }
    }

    @SuppressLint("MissingPermission")
    private suspend fun triggerPeerDiscovery() {
        val mgr = wifiP2pManager ?: return
        val ch = channel ?: return
        if (checkRequiredP2pPermission() != null) return

        val result = runP2pAction("discoverPeers") { actionListener ->
            try {
                mgr.discoverPeers(ch, actionListener)
            } catch (e: SecurityException) {
                Log.w(TAG, "discoverPeers SecurityException", e)
                actionListener.onFailure(WifiP2pManager.ERROR)
            }
        }
        if (result != P2P_ACTION_SUCCESS) {
            Log.d(TAG, "discoverPeers returned code=$result")
        }
    }

    @SuppressLint("MissingPermission")
    private fun handleConnectionChanged(
        extraInfo: WifiP2pInfo?,
        extraGroup: WifiP2pGroup?,
    ) {
        if (!started.get()) return
        val mgr = wifiP2pManager ?: return
        val ch = channel ?: return

        val currentScope = scope ?: return
        connectionResolveJob?.cancel()
        connectionResolveJob = currentScope.launch {
            val info = extraInfo ?: requestConnectionInfo(mgr, ch)
            if (info == null || !info.groupFormed) {
                if (peerConnected.getAndSet(false)) {
                    lastConnectedPeerIp = null
                    Log.i(TAG, "Wi-Fi P2P group torn down")
                    listener.onPeerDisconnected()
                    if (started.get() && p2pEnabled.get()) {
                        startDiscoveryLoop()
                    }
                }
                return@launch
            }

            // P2P group formed: pause idle discovery/listening while connected.
            stopDiscoveryLoop()
            stopP2pListeningBestEffort(mgr, ch)
            val group = extraGroup ?: requestGroupInfo(mgr, ch)
            val peerDevice = resolveRemotePeerDevice(info, group)
            val peerName = peerDevice?.deviceName?.takeIf { it.isNotBlank() } ?: "Miracast Source"
            val controlPort = extractPeerControlPort(peerDevice)

            val sourceIp = if (!info.isGroupOwner) {
                info.groupOwnerAddress?.hostAddress
            } else {
                // Sink became Group Owner: poll ARP table for the Source client's DHCP IP.
                resolveClientIpFromArpWithRetry(peerDevice?.deviceAddress)
            }

            if (sourceIp.isNullOrBlank()) {
                Log.w(TAG, "P2P group formed (isGO=${info.isGroupOwner}) but failed to resolve Source IP")
                return@launch
            }

            if (peerConnected.get() && lastConnectedPeerIp == sourceIp) {
                return@launch
            }

            peerConnected.set(true)
            lastConnectedPeerIp = sourceIp
            Log.i(
                TAG,
                "Miracast P2P peer connected: name=$peerName, ip=$sourceIp:$controlPort (sinkIsGO=${info.isGroupOwner})",
            )
            listener.onPeerConnected(sourceIp, controlPort, peerName)
        }
    }

    @SuppressLint("MissingPermission")
    private suspend fun requestConnectionInfo(
        mgr: WifiP2pManager,
        ch: WifiP2pManager.Channel,
    ): WifiP2pInfo? {
        val deferred = CompletableDeferred<WifiP2pInfo?>()
        try {
            mgr.requestConnectionInfo(ch) { info ->
                deferred.complete(info)
            }
        } catch (e: SecurityException) {
            Log.w(TAG, "requestConnectionInfo permission error", e)
            deferred.complete(null)
        }
        return withTimeoutOrNull(P2P_ACTION_TIMEOUT_MS) { deferred.await() }
    }

    @SuppressLint("MissingPermission")
    private suspend fun requestGroupInfo(
        mgr: WifiP2pManager,
        ch: WifiP2pManager.Channel,
    ): WifiP2pGroup? {
        val deferred = CompletableDeferred<WifiP2pGroup?>()
        try {
            mgr.requestGroupInfo(ch) { group ->
                deferred.complete(group)
            }
        } catch (e: SecurityException) {
            Log.w(TAG, "requestGroupInfo permission error", e)
            deferred.complete(null)
        }
        return withTimeoutOrNull(P2P_ACTION_TIMEOUT_MS) { deferred.await() }
    }

    private fun resolveRemotePeerDevice(info: WifiP2pInfo, group: WifiP2pGroup?): WifiP2pDevice? {
        if (group == null) return null
        return if (info.isGroupOwner) {
            group.clientList?.firstOrNull()
        } else {
            group.owner
        }
    }

    private fun extractPeerControlPort(device: WifiP2pDevice?): Int {
        if (device == null) return WfdCapabilities.DEFAULT_CONTROL_PORT
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            val port = Api33WfdHelper.getPeerControlPort(device)
            if (port in 1..65535) return port
        } else {
            val reflected = runCatching {
                val getWfdInfo = device.javaClass.getMethod("getWfdInfo")
                val wfdInfo = getWfdInfo.invoke(device) ?: return@runCatching -1
                val getPort = wfdInfo.javaClass.getMethod("getControlPort")
                (getPort.invoke(wfdInfo) as? Int) ?: -1
            }.getOrDefault(-1)
            if (reflected in 1..65535) return reflected
        }
        return WfdCapabilities.DEFAULT_CONTROL_PORT
    }

    private suspend fun resolveClientIpFromArpWithRetry(peerMac: String?): String? {
        val deadline = System.currentTimeMillis() + ARP_POLL_TIMEOUT_MS
        while (System.currentTimeMillis() < deadline && started.get()) {
            val arpText = runCatching { File("/proc/net/arp").readText() }.getOrNull()
            if (!arpText.isNullOrBlank()) {
                val ip = parseArpTableForPeerIp(arpText, peerMac)
                if (ip != null) return ip
            }
            delay(ARP_POLL_INTERVAL_MS)
        }
        return null
    }

    private fun scheduleChannelReinit() {
        reinitJob?.cancel()
        val currentScope = scope ?: return
        reinitJob = currentScope.launch {
            delay(CHANNEL_REINIT_DELAY_MS)
            stateMutex.withLock {
                if (!started.get()) return@withLock
                Log.i(TAG, "Re-initializing Wi-Fi P2P channel after disconnect")
                if (ensureChannelInitialized()) {
                    configureSinkAndAdvertiseLocked()
                }
            }
        }
    }

    private fun ensureChannelInitialized(): Boolean {
        val mgr = wifiP2pManager ?: return false
        if (channel != null) return true
        channel = runCatching {
            mgr.initialize(appContext, Looper.getMainLooper(), channelListener)
        }.onFailure {
            Log.e(TAG, "WifiP2pManager.initialize failed", it)
        }.getOrNull()
        return channel != null
    }

    private fun registerReceiverSafely() {
        synchronized(receiverLock) {
            if (receiverRegistered) return
            val filter = IntentFilter().apply {
                addAction(WifiP2pManager.WIFI_P2P_STATE_CHANGED_ACTION)
                addAction(WifiP2pManager.WIFI_P2P_CONNECTION_CHANGED_ACTION)
                addAction(WifiP2pManager.WIFI_P2P_THIS_DEVICE_CHANGED_ACTION)
                addAction(WifiP2pManager.WIFI_P2P_PEERS_CHANGED_ACTION)
            }
            ContextCompat.registerReceiver(
                appContext,
                p2pBroadcastReceiver,
                filter,
                ContextCompat.RECEIVER_NOT_EXPORTED,
            )
            receiverRegistered = true
        }
    }

    private fun unregisterReceiverSafely() {
        synchronized(receiverLock) {
            if (!receiverRegistered) return
            receiverRegistered = false
            runCatching { appContext.unregisterReceiver(p2pBroadcastReceiver) }
        }
    }

    private fun checkRequiredP2pPermission(): String? {
        return when {
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU -> {
                val granted = ContextCompat.checkSelfPermission(
                    appContext,
                    Manifest.permission.NEARBY_WIFI_DEVICES,
                ) == PackageManager.PERMISSION_GRANTED
                if (granted) null else "Nearby Wi-Fi Devices"
            }
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q -> {
                val granted = ContextCompat.checkSelfPermission(
                    appContext,
                    Manifest.permission.ACCESS_FINE_LOCATION,
                ) == PackageManager.PERMISSION_GRANTED
                if (granted) null else "Location"
            }
            else -> null
        }
    }

    @RequiresApi(Build.VERSION_CODES.UPSIDE_DOWN_CAKE)
    private object Api34WfdHelper {
        @SuppressLint("MissingPermission")
        suspend fun setPrimarySinkWfdInfo(
            mgr: WifiP2pManager,
            ch: WifiP2pManager.Channel,
            enabled: Boolean,
        ): WfdConfigResult {
            return try {
                val wfdInfo = WifiP2pWfdInfo().apply {
                    isEnabled = enabled
                    if (enabled) {
                        deviceType = WifiP2pWfdInfo.DEVICE_TYPE_PRIMARY_SINK
                        isSessionAvailable = true
                        controlPort = WfdCapabilities.DEFAULT_CONTROL_PORT
                        maxThroughput = DEFAULT_MAX_THROUGHPUT_MBPS
                    } else {
                        isSessionAvailable = false
                    }
                }
                var invokeFailure: Throwable? = null
                val result = runP2pAction("setWfdInfo(API34+)") { actionListener ->
                    try {
                        mgr.setWfdInfo(ch, wfdInfo, actionListener)
                    } catch (e: Throwable) {
                        invokeFailure = e
                        actionListener.onFailure(WifiP2pManager.ERROR)
                    }
                }
                val thrown = invokeFailure
                if (thrown != null) {
                    return classifyWfdConfigThrowable(thrown, Build.VERSION.SDK_INT)
                }
                classifyWfdActionResult(result, "Miracast WFD sink setup failed")
            } catch (e: Throwable) {
                classifyWfdConfigThrowable(e, Build.VERSION.SDK_INT)
            }
        }
    }

    @RequiresApi(Build.VERSION_CODES.TIRAMISU)
    private object Api33WfdHelper {
        fun getPeerControlPort(device: WifiP2pDevice): Int {
            return device.wfdInfo?.controlPort ?: -1
        }

        @SuppressLint("MissingPermission")
        suspend fun startListening(
            mgr: WifiP2pManager,
            ch: WifiP2pManager.Channel,
        ): Int = runP2pAction("startListening(API33+)") { actionListener ->
            try {
                mgr.startListening(ch, actionListener)
            } catch (e: Throwable) {
                Log.d(TAG, "startListening ignored: ${e.message}")
                actionListener.onFailure(WifiP2pManager.ERROR)
            }
        }

        @SuppressLint("MissingPermission")
        suspend fun stopListening(
            mgr: WifiP2pManager,
            ch: WifiP2pManager.Channel,
        ): Int = runP2pAction("stopListening(API33+)") { actionListener ->
            try {
                mgr.stopListening(ch, actionListener)
            } catch (e: Throwable) {
                Log.d(TAG, "stopListening ignored: ${e.message}")
                actionListener.onFailure(WifiP2pManager.ERROR)
            }
        }
    }

    internal sealed class WfdConfigResult {
        data object Success : WfdConfigResult()
        data class Unsupported(val reason: String) : WfdConfigResult()
        data class Error(val message: String) : WfdConfigResult()
    }

    companion object {
        private const val TAG = "WifiP2pSinkController"
        const val PERMISSION_CONFIGURE_WIFI_DISPLAY = "android.permission.CONFIGURE_WIFI_DISPLAY"
        private const val STALE_CLEANUP_SETTLE_DELAY_MS = 800L
        private const val DISCOVERY_REFRESH_INTERVAL_MS = 25_000L
        private const val CHANNEL_REINIT_DELAY_MS = 1_000L
        private const val P2P_ACTION_TIMEOUT_MS = 1_500L
        private const val ARP_POLL_TIMEOUT_MS = 5_000L
        private const val ARP_POLL_INTERVAL_MS = 250L
        private const val DEFAULT_MAX_THROUGHPUT_MBPS = 50
        internal const val P2P_ACTION_SUCCESS = -1

        private val runtimeUnsupportedDetected = AtomicBoolean(false)

        @Volatile
        private var runtimeUnsupportedReason: String? = null

        @Volatile
        private var runtimeUnsupportedHadConfigureWfdPerm: Boolean = false

        fun hasConfigureWifiDisplayPermission(context: Context): Boolean {
            val appContext = context.applicationContext ?: context
            return runCatching {
                ContextCompat.checkSelfPermission(
                    appContext,
                    PERMISSION_CONFIGURE_WIFI_DISPLAY,
                ) == PackageManager.PERMISSION_GRANTED
            }.getOrDefault(false)
        }

        fun isSystemOrPrivilegedApp(context: Context): Boolean {
            val appContext = context.applicationContext ?: context
            if (Process.myUid() == Process.SYSTEM_UID) return true
            return runCatching {
                val flags = appContext.applicationInfo?.flags ?: 0
                (flags and (ApplicationInfo.FLAG_SYSTEM or ApplicationInfo.FLAG_UPDATED_SYSTEM_APP)) != 0
            }.getOrDefault(false)
        }

        /**
         * Returns `true` only when the device and app privilege level can act as a Miracast
         * (Wi-Fi Display) Primary Sink.
         *
         * Returns `false` when:
         * - `FEATURE_WIFI_DIRECT` or `WifiP2pManager` is absent.
         * - On Android 10+ (API 29+, including Android 14+ where `setWfdInfo` explicitly requires
         *   `android.permission.CONFIGURE_WIFI_DISPLAY`), neither `CONFIGURE_WIFI_DISPLAY` is granted
         *   nor the app is installed as a system/privileged app.
         * - Runtime WFD registration already detected hidden API blocking or `CONFIGURE_WIFI_DISPLAY` denial
         *   under the current privilege level.
         */
        fun isMiracastSinkSupported(context: Context): Boolean {
            val appContext = context.applicationContext ?: context
            val hasConfigureWfdPerm = hasConfigureWifiDisplayPermission(appContext)
            if (runtimeUnsupportedDetected.get()) {
                // If user granted CONFIGURE_WIFI_DISPLAY after an earlier denial, allow retry immediately.
                if (hasConfigureWfdPerm && !runtimeUnsupportedHadConfigureWfdPerm) {
                    resetRuntimeUnsupported()
                } else {
                    return false
                }
            }
            val hasFeature = runCatching {
                appContext.packageManager.hasSystemFeature(PackageManager.FEATURE_WIFI_DIRECT)
            }.getOrDefault(false)
            val hasManager = runCatching {
                appContext.getSystemService(Context.WIFI_P2P_SERVICE) as? WifiP2pManager != null
            }.getOrDefault(false)
            val isSystemApp = isSystemOrPrivilegedApp(appContext)

            return evaluateMiracastSinkSupport(
                sdkInt = Build.VERSION.SDK_INT,
                hasWifiDirectFeature = hasFeature,
                hasWifiP2pManager = hasManager,
                hasConfigureWifiDisplayPermission = hasConfigureWfdPerm,
                isSystemOrPrivilegedApp = isSystemApp,
                runtimeUnsupported = runtimeUnsupportedDetected.get(),
            )
        }

        fun getUnsupportedReason(context: Context): String {
            runtimeUnsupportedReason?.let { return it }
            val appContext = context.applicationContext ?: context
            val hasFeature = runCatching {
                appContext.packageManager.hasSystemFeature(PackageManager.FEATURE_WIFI_DIRECT)
            }.getOrDefault(false)
            val hasManager = runCatching {
                appContext.getSystemService(Context.WIFI_P2P_SERVICE) as? WifiP2pManager != null
            }.getOrDefault(false)
            val hasConfigureWfdPerm = hasConfigureWifiDisplayPermission(appContext)
            val isSystemApp = isSystemOrPrivilegedApp(appContext)

            return evaluateUnsupportedReason(
                sdkInt = Build.VERSION.SDK_INT,
                hasWifiDirectFeature = hasFeature,
                hasWifiP2pManager = hasManager,
                hasConfigureWifiDisplayPermission = hasConfigureWfdPerm,
                isSystemOrPrivilegedApp = isSystemApp,
            ) ?: "Miracast sink is not supported on this device"
        }

        internal fun evaluateMiracastSinkSupport(
            sdkInt: Int,
            hasWifiDirectFeature: Boolean,
            hasWifiP2pManager: Boolean,
            hasConfigureWifiDisplayPermission: Boolean,
            isSystemOrPrivilegedApp: Boolean = false,
            runtimeUnsupported: Boolean = false,
        ): Boolean {
            if (runtimeUnsupported) return false
            if (!hasWifiDirectFeature || !hasWifiP2pManager) return false
            if (sdkInt >= Build.VERSION_CODES.Q &&
                !hasConfigureWifiDisplayPermission &&
                !isSystemOrPrivilegedApp
            ) {
                return false
            }
            return true
        }

        internal fun evaluateUnsupportedReason(
            sdkInt: Int,
            hasWifiDirectFeature: Boolean,
            hasWifiP2pManager: Boolean,
            hasConfigureWifiDisplayPermission: Boolean,
            isSystemOrPrivilegedApp: Boolean = false,
        ): String? = when {
            !hasWifiDirectFeature || !hasWifiP2pManager ->
                "Wi-Fi Direct is not available on this device"
            sdkInt >= Build.VERSION_CODES.Q &&
                !hasConfigureWifiDisplayPermission &&
                !isSystemOrPrivilegedApp ->
                "Miracast sink requires system permission CONFIGURE_WIFI_DISPLAY on Android 10+ (API $sdkInt)"
            else -> null
        }

        internal fun classifyWfdConfigThrowable(throwable: Throwable, sdkInt: Int): WfdConfigResult {
            val unwrapped = if (throwable is java.lang.reflect.InvocationTargetException) {
                throwable.targetException ?: throwable
            } else {
                throwable
            }
            return when (unwrapped) {
                is SecurityException -> {
                    val msg = unwrapped.message.orEmpty()
                    val isRuntimeP2pPermOnly =
                        (msg.contains("NEARBY_WIFI_DEVICES", ignoreCase = true) ||
                            msg.contains("ACCESS_FINE_LOCATION", ignoreCase = true)) &&
                            !msg.contains("CONFIGURE_WIFI_DISPLAY", ignoreCase = true)
                    if (isRuntimeP2pPermOnly) {
                        WfdConfigResult.Error("Missing Wi-Fi Direct permission for Miracast")
                    } else {
                        WfdConfigResult.Unsupported(
                            "Miracast sink permission denied (${unwrapped.message ?: PERMISSION_CONFIGURE_WIFI_DISPLAY})",
                        )
                    }
                }
                is ReflectiveOperationException, is LinkageError -> {
                    WfdConfigResult.Unsupported(
                        "Miracast hidden WFD API blocked by device ROM (API $sdkInt)",
                    )
                }
                else -> {
                    WfdConfigResult.Error(
                        "Miracast WFD setup failed: ${unwrapped.localizedMessage ?: unwrapped.javaClass.simpleName}",
                    )
                }
            }
        }

        internal fun classifyWfdActionResult(actionResult: Int, failurePrefix: String): WfdConfigResult {
            return when (actionResult) {
                P2P_ACTION_SUCCESS -> WfdConfigResult.Success
                WifiP2pManager.P2P_UNSUPPORTED ->
                    WfdConfigResult.Unsupported("Wi-Fi Direct / Miracast is unsupported by device firmware")
                else ->
                    WfdConfigResult.Error("$failurePrefix (code=$actionResult)")
            }
        }

        private fun markRuntimeUnsupported(reason: String, hadConfigureWfdPerm: Boolean) {
            runtimeUnsupportedReason = reason
            runtimeUnsupportedHadConfigureWfdPerm = hadConfigureWfdPerm
            runtimeUnsupportedDetected.set(true)
        }

        fun resetRuntimeUnsupported() {
            runtimeUnsupportedDetected.set(false)
            runtimeUnsupportedReason = null
            runtimeUnsupportedHadConfigureWfdPerm = false
        }

        internal fun resetRuntimeUnsupportedForTests() {
            resetRuntimeUnsupported()
        }

        private suspend fun runP2pAction(
            actionName: String,
            block: (WifiP2pManager.ActionListener) -> Unit,
        ): Int {
            val deferred = CompletableDeferred<Int>()
            val listener = object : WifiP2pManager.ActionListener {
                override fun onSuccess() {
                    deferred.complete(P2P_ACTION_SUCCESS)
                }

                override fun onFailure(reason: Int) {
                    Log.d(TAG, "$actionName failed: reason=$reason")
                    deferred.complete(reason)
                }
            }
            block(listener)
            return withTimeoutOrNull(P2P_ACTION_TIMEOUT_MS) { deferred.await() }
                ?: WifiP2pManager.BUSY
        }

        /**
         * Parses `/proc/net/arp` content to find a connected P2P client IPv4 address when
         * the Sink acts as Group Owner (`192.168.49.1`).
         */
        internal fun parseArpTableForPeerIp(arpTableContent: String, peerMac: String?): String? {
            val normalizedMac = peerMac?.trim()?.lowercase(Locale.US)
            var fallbackP2pIp: String? = null

            for (rawLine in arpTableContent.lineSequence().drop(1)) {
                val cols = rawLine.trim().split(Regex("\\s+"))
                if (cols.size < 6) continue
                val ip = cols[0]
                val flags = cols[2]
                val mac = cols[3].lowercase(Locale.US)
                val device = cols[5].lowercase(Locale.US)

                if (mac == "00:00:00:00:00:00" || flags == "0x0") continue
                if (ip == "192.168.49.1") continue

                if (normalizedMac != null && mac == normalizedMac) {
                    return ip
                }
                if (device.startsWith("p2p") || ip.startsWith("192.168.49.")) {
                    fallbackP2pIp = ip
                }
            }
            return fallbackP2pIp
        }
    }
}
