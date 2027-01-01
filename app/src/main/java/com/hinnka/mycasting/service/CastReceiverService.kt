package com.hinnka.mycasting.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import androidx.lifecycle.LifecycleService
import androidx.lifecycle.lifecycleScope
import com.hinnka.mycasting.R
import com.hinnka.mycasting.core.CastAppContainer
import com.hinnka.mycasting.core.bus.ProtocolReceiver
import com.hinnka.mycasting.core.model.AppSettings
import com.hinnka.mycasting.core.model.CastProtocol
import com.hinnka.mycasting.core.model.ProtocolState
import com.hinnka.mycasting.core.model.ProtocolStatus
import com.hinnka.mycasting.protocol.miracast.WifiP2pSinkController
import com.hinnka.mycasting.ui.MainActivity
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Long-lived foreground service that owns all casting protocol receivers (DLNA, AirPlay, Miracast),
 * acquires Wi-Fi/Multicast/Wake locks, observes settings and network changes, and keeps the
 * receiver discoverable even when the TV screen idles.
 */
class CastReceiverService : LifecycleService() {

    private lateinit var container: CastAppContainer
    private val receivers = mutableMapOf<CastProtocol, ProtocolReceiver>()
    private val lifecycleMutex = Mutex()
    private var lastAppliedSettings: AppSettings? = null
    private var lastKnownIp: String? = null
    private var settingsJob: Job? = null
    private var networkJob: Job? = null
    private var notificationJob: Job? = null
    private var foregroundLaunchJob: Job? = null
    private var repairJob: Job? = null
    private var lastLaunchedSessionId: String? = null

    override fun onCreate() {
        super.onCreate()
        container = CastAppContainer.get(this)

        createNotificationChannel()
        startForegroundSafely(buildNotification(container.settingsRepository.settings.value.deviceName, null))

        container.networkHelper.acquireWakeLock()
        container.networkHelper.acquireWifiLock()
        container.networkHelper.acquireMulticastLock()
        container.sessionManager.setServiceRunning(true)

        val created = container.protocolRegistry.createAll(
            context = applicationContext,
            sessionManager = container.sessionManager,
            networkHelper = container.networkHelper,
            mediaPipeline = container.mediaPipeline,
        )
        receivers.putAll(created)
        receivers.values.forEach { container.sessionManager.registerReceiver(it) }

        observeSettings()
        observeNetwork()
        observeSessionForNotification()
        observeSessionForForegroundLaunch()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        super.onStartCommand(intent, flags, startId)
        when (intent?.action) {
            ACTION_STOP -> {
                stopSelf()
                return START_NOT_STICKY
            }
            ACTION_RESTART_PROTOCOLS -> {
                repairJob?.cancel()
                repairJob = lifecycleScope.launch(Dispatchers.IO) {
                    restartAllProtocols()
                }
            }
        }
        return START_STICKY
    }

    private suspend fun restartAllProtocols() {
        Log.i(TAG, "One-click repair: restarting all enabled protocols and refreshing locks")
        WifiP2pSinkController.resetRuntimeUnsupported()
        container.networkHelper.releaseMulticastLock()
        container.networkHelper.acquireMulticastLock()
        val settings = container.settingsRepository.settings.value
        lifecycleMutex.withLock {
            receivers.values.forEach { receiver ->
                if (receiver.isRunning) {
                    runCatching { receiver.stop() }
                        .onFailure { Log.w(TAG, "Error stopping ${receiver.protocol} during repair", it) }
                }
            }
            lastAppliedSettings = null
        }
        applySettings(settings)
    }

    override fun onDestroy() {
        Log.i(TAG, "Stopping CastReceiverService")
        // Cancel background observers first so they cannot contend for lifecycleMutex during teardown
        settingsJob?.cancel()
        networkJob?.cancel()
        notificationJob?.cancel()
        foregroundLaunchJob?.cancel()
        repairJob?.cancel()

        runBlocking(Dispatchers.IO) {
            withTimeoutOrNull(SHUTDOWN_TIMEOUT_MS) {
                lifecycleMutex.withLock {
                    receivers.values.forEach { receiver ->
                        runCatching { receiver.stop() }
                            .onFailure { Log.w(TAG, "Error stopping ${receiver.protocol}", it) }
                        container.sessionManager.unregisterReceiver(receiver.protocol)
                    }
                }
            } ?: Log.w(TAG, "Timed out waiting for protocol receivers to stop during onDestroy")
        }
        container.sessionManager.stopActiveSession()
        container.sessionManager.setServiceRunning(false)
        container.networkHelper.releaseAllLocks()
        super.onDestroy()
    }

    private fun observeSettings() {
        settingsJob = lifecycleScope.launch(Dispatchers.IO) {
            container.settingsRepository.settings.collectLatest { settings ->
                container.sessionManager.updateDeviceName(settings.deviceName)
                applySettings(settings)
            }
        }
    }

    private fun observeNetwork() {
        networkJob = lifecycleScope.launch(Dispatchers.IO) {
            container.networkHelper.observeNetworkChanges().collectLatest { info ->
                container.sessionManager.updateNetworkInfo(
                    ipAddress = info.ipAddress,
                    networkName = info.networkName,
                    isConnected = info.isConnected,
                )
                val ipChanged = info.ipAddress != lastKnownIp
                lastKnownIp = info.ipAddress
                if (ipChanged) {
                    lifecycleMutex.withLock {
                        receivers.values.forEach { receiver ->
                            if (receiver.isRunning) {
                                runCatching { receiver.onNetworkChanged(info.ipAddress) }
                                    .onFailure { Log.w(TAG, "Network change failed for ${receiver.protocol}", it) }
                            }
                        }
                    }
                }
            }
        }
    }

    private fun observeSessionForNotification() {
        notificationJob = lifecycleScope.launch(Dispatchers.Main.immediate) {
            container.sessionManager.state
                .map { state ->
                    val active = state.activeSession
                    val subtitle = when {
                        active != null -> "Casting via ${active.protocol.displayName} (${active.clientName})"
                        state.ipAddress != null -> "Ready on ${state.ipAddress}"
                        else -> "Waiting for network..."
                    }
                    state.deviceName to subtitle
                }
                .distinctUntilChanged()
                .collect { (deviceName, subtitle) ->
                    val manager = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
                    manager.notify(NOTIFICATION_ID, buildNotification(deviceName, subtitle))
                }
        }
    }

    private fun observeSessionForForegroundLaunch() {
        foregroundLaunchJob = lifecycleScope.launch(Dispatchers.Main.immediate) {
            container.sessionManager.state
                .map { it.activeSession?.sessionId }
                .distinctUntilChanged()
                .collect { sessionId ->
                    if (sessionId == null) {
                        lastLaunchedSessionId = null
                    } else if (sessionId != lastLaunchedSessionId) {
                        lastLaunchedSessionId = sessionId
                        bringMainActivityToFront(sessionId)
                    }
                }
        }
    }

    private fun bringMainActivityToFront(sessionId: String) {
        if (isActivityForeground) {
            return
        }
        val launchIntent = Intent(this, MainActivity::class.java).apply {
            action = ACTION_OPEN_FOR_SESSION
            putExtra(EXTRA_SESSION_ID, sessionId)
            addFlags(
                Intent.FLAG_ACTIVITY_NEW_TASK or
                    Intent.FLAG_ACTIVITY_SINGLE_TOP or
                    Intent.FLAG_ACTIVITY_CLEAR_TOP or
                    Intent.FLAG_ACTIVITY_REORDER_TO_FRONT,
            )
        }
        runCatching {
            startActivity(launchIntent)
            Log.i(TAG, "Brought MainActivity to front for cast session $sessionId")
        }.onFailure { err ->
            Log.w(TAG, "Unable to launch MainActivity for cast session $sessionId", err)
        }
    }

    private suspend fun applySettings(settings: AppSettings) {
        lifecycleMutex.withLock {
            val previous = lastAppliedSettings
            lastAppliedSettings = settings

            syncProtocol(CastProtocol.DLNA, settings.enableDlna, settings, previous)
            syncProtocol(CastProtocol.AIRPLAY, settings.enableAirplay, settings, previous)
            syncProtocol(CastProtocol.MIRACAST, settings.enableMiracast, settings, previous)
            syncProtocol(CastProtocol.LAN_MIRROR, settings.enableLanMirror, settings, previous)
            syncProtocol(CastProtocol.LELINK, settings.enableLelink, settings, previous)
        }
    }

    private suspend fun syncProtocol(
        protocol: CastProtocol,
        enabled: Boolean,
        settings: AppSettings,
        previous: AppSettings?,
    ) {
        val receiver = receivers[protocol] ?: return
        try {
            if (!enabled) {
                if (receiver.isRunning) {
                    receiver.stop()
                }
                container.sessionManager.updateProtocolStatus(
                    ProtocolStatus(protocol = protocol, state = ProtocolState.DISABLED, detail = "Disabled"),
                )
            } else if (!receiver.isRunning) {
                container.sessionManager.updateProtocolStatus(
                    ProtocolStatus(protocol = protocol, state = ProtocolState.STARTING, detail = "Starting..."),
                )
                receiver.start(settings)
            } else if (previous != null && previous != settings) {
                receiver.onSettingsChanged(settings)
            }
        } catch (e: Exception) {
            Log.e(TAG, "Failed syncing protocol $protocol", e)
            container.sessionManager.updateProtocolStatus(
                ProtocolStatus(
                    protocol = protocol,
                    state = ProtocolState.ERROR,
                    errorMessage = e.localizedMessage ?: e.javaClass.simpleName,
                ),
            )
        }
    }

    private fun startForegroundSafely(notification: Notification) {
        val serviceType = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK
        } else {
            0
        }
        ServiceCompat.startForeground(this, NOTIFICATION_ID, notification, serviceType)
    }

    private fun buildNotification(deviceName: String, subtitle: String?): Notification {
        val launchIntent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val pendingIntent = PendingIntent.getActivity(
            this,
            0,
            launchIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )

        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.mipmap.ic_launcher)
            .setContentTitle(deviceName)
            .setContentText(subtitle ?: "Cast receiver active")
            .setOngoing(true)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setContentIntent(pendingIntent)
            .build()
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                "PureCast Receiver",
                NotificationManager.IMPORTANCE_LOW,
            ).apply {
                description = "Keeps DLNA, AirPlay, Miracast, LAN Mirror, and Lelink receivers discoverable."
                setShowBadge(false)
            }
            val manager = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            manager.createNotificationChannel(channel)
        }
    }

    companion object {
        private const val TAG = "CastReceiverService"
        private const val CHANNEL_ID = "mycasting_receiver_channel"
        private const val NOTIFICATION_ID = 1001
        private const val SHUTDOWN_TIMEOUT_MS = 2_000L
        const val ACTION_START = "com.hinnka.mycasting.action.START_RECEIVER"
        const val ACTION_STOP = "com.hinnka.mycasting.action.STOP_RECEIVER"
        const val ACTION_RESTART_PROTOCOLS = "com.hinnka.mycasting.action.RESTART_PROTOCOLS"
        const val ACTION_OPEN_FOR_SESSION = "com.hinnka.mycasting.action.OPEN_FOR_SESSION"
        const val EXTRA_SESSION_ID = "extra_session_id"

        @Volatile
        private var isActivityForeground: Boolean = false

        fun setActivityForeground(foreground: Boolean) {
            isActivityForeground = foreground
        }

        fun start(context: Context) {
            val intent = Intent(context, CastReceiverService::class.java).apply {
                action = ACTION_START
            }
            runCatching {
                ContextCompat.startForegroundService(context, intent)
            }.onFailure { err ->
                // On Android 14/15+, ForegroundServiceStartNotAllowedException may fire at boot;
                // service will cleanly start when MainActivity opens.
                Log.w(TAG, "Unable to start CastReceiverService", err)
            }
        }

        fun restartProtocols(context: Context) {
            val intent = Intent(context, CastReceiverService::class.java).apply {
                action = ACTION_RESTART_PROTOCOLS
            }
            runCatching {
                ContextCompat.startForegroundService(context, intent)
            }.onFailure { err ->
                Log.w(TAG, "Unable to restart protocols in CastReceiverService", err)
            }
        }

        fun stop(context: Context) {
            val intent = Intent(context, CastReceiverService::class.java).apply {
                action = ACTION_STOP
            }
            runCatching { context.stopService(intent) }
        }
    }
}
