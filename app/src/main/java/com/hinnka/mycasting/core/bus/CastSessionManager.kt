package com.hinnka.mycasting.core.bus

import android.util.Log
import com.hinnka.mycasting.core.model.CastProtocol
import com.hinnka.mycasting.core.model.CastSession
import com.hinnka.mycasting.core.model.MediaSource
import com.hinnka.mycasting.core.model.PlaybackCommand
import com.hinnka.mycasting.core.model.PlaybackState
import com.hinnka.mycasting.core.model.ProtocolStatus
import com.hinnka.mycasting.core.model.ReceiverState
import com.hinnka.mycasting.core.model.StreamStats
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import java.util.ArrayDeque
import java.util.concurrent.ConcurrentHashMap

/**
 * Local playback command handler (typically [com.hinnka.mycasting.core.media.MediaPipelineHost])
 * that executes URL/raw playback controls before or alongside protocol-level notifications.
 */
fun interface PlaybackCommandHandler {
    fun onCommand(session: CastSession, command: PlaybackCommand): Boolean
}

/**
 * Callback notified whenever a session is preempted or stopped so media pipelines can tear down cleanly.
 */
fun interface SessionLifecycleListener {
    fun onSessionChanged(previous: CastSession?, current: CastSession?)
}

/**
 * StateFlow-based single source of truth for receiver state, protocol statuses, active cast session,
 * conflict arbitration (latest cast wins), and bidirectional playback command routing.
 */
class CastSessionManager(
    private val scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Default),
) {

    private val _state = MutableStateFlow(ReceiverState())
    val state: StateFlow<ReceiverState> = _state.asStateFlow()

    private val _commandEvents = MutableSharedFlow<Pair<CastProtocol, PlaybackCommand>>(extraBufferCapacity = 32)
    val commandEvents: SharedFlow<Pair<CastProtocol, PlaybackCommand>> = _commandEvents.asSharedFlow()

    private val sessionLock = Any()
    private val pendingLifecycleEvents = ArrayDeque<Pair<CastSession?, CastSession?>>()
    private var isDrainingLifecycleEvents = false
    private val receivers = ConcurrentHashMap<CastProtocol, ProtocolReceiver>()
    private val lifecycleListeners = ConcurrentHashMap.newKeySet<SessionLifecycleListener>()

    @Volatile
    private var localCommandHandler: PlaybackCommandHandler? = null

    fun registerReceiver(receiver: ProtocolReceiver) {
        receivers[receiver.protocol] = receiver
    }

    fun unregisterReceiver(protocol: CastProtocol) {
        receivers.remove(protocol)
    }

    fun setLocalCommandHandler(handler: PlaybackCommandHandler?) {
        localCommandHandler = handler
    }

    fun addLifecycleListener(listener: SessionLifecycleListener) {
        lifecycleListeners.add(listener)
    }

    fun removeLifecycleListener(listener: SessionLifecycleListener) {
        lifecycleListeners.remove(listener)
    }

    /**
     * Starts a new cast session. If another session is currently active, it is preempted
     * ("last cast wins") and its owning protocol receiver is asked to disconnect its client.
     */
    fun startSession(session: CastSession): Boolean {
        val previous: CastSession?
        val shouldDrain: Boolean
        synchronized(sessionLock) {
            previous = _state.value.activeSession
            _state.update { current ->
                current.copy(activeSession = session)
            }
            shouldDrain = enqueueLifecycleEventLocked(previous, session)
        }

        if (previous != null && previous.sessionId != session.sessionId) {
            Log.i(
                TAG,
                "Preempting session ${previous.sessionId} (${previous.protocol}) " +
                    "with ${session.sessionId} (${session.protocol})",
            )
            if (previous.protocol != session.protocol) {
                val oldReceiver = receivers[previous.protocol]
                if (oldReceiver != null) {
                    scope.launch {
                        runCatching { oldReceiver.disconnectActiveClient() }
                            .onFailure { Log.w(TAG, "Error disconnecting preempted ${previous.protocol}", it) }
                    }
                }
            }
        }

        if (shouldDrain) drainLifecycleEvents()
        return true
    }

    /**
     * Ends the session only if [sessionId] matches the currently active session.
     * Prevents stale teardown callbacks from killing a newly preempted session.
     */
    fun endSession(sessionId: String): Boolean {
        val shouldDrain: Boolean
        synchronized(sessionLock) {
            val active = _state.value.activeSession ?: return false
            if (active.sessionId != sessionId) return false
            _state.update { it.copy(activeSession = null) }
            shouldDrain = enqueueLifecycleEventLocked(active, null)
        }
        if (shouldDrain) drainLifecycleEvents()
        return true
    }

    /**
     * Immediately stops whichever session is currently active (e.g., user presses Back/Stop on TV remote).
     */
    fun stopActiveSession() {
        val previous: CastSession
        val shouldDrain: Boolean
        synchronized(sessionLock) {
            val active = _state.value.activeSession ?: return
            _state.update { it.copy(activeSession = null) }
            previous = active
            shouldDrain = enqueueLifecycleEventLocked(active, null)
        }
        if (shouldDrain) drainLifecycleEvents()

        val receiver = receivers[previous.protocol]
        if (receiver != null) {
            scope.launch {
                runCatching { receiver.disconnectActiveClient() }
                    .onFailure { Log.w(TAG, "Error disconnecting active ${previous.protocol}", it) }
            }
        }
    }

    fun updateMediaSource(sessionId: String, mediaSource: MediaSource) {
        val shouldDrain: Boolean
        synchronized(sessionLock) {
            val active = _state.value.activeSession ?: return
            if (active.sessionId != sessionId) return
            val updated = active.copy(mediaSource = mediaSource)
            _state.update { it.copy(activeSession = updated) }
            shouldDrain = enqueueLifecycleEventLocked(active, updated)
        }
        if (shouldDrain) drainLifecycleEvents()
    }

    fun updatePlaybackState(sessionId: String, transform: (PlaybackState) -> PlaybackState) {
        synchronized(sessionLock) {
            val active = _state.value.activeSession ?: return
            if (active.sessionId != sessionId) return
            val nextPlayback = transform(active.playbackState).copy(
                updatedAtMs = System.currentTimeMillis(),
            )
            _state.update { it.copy(activeSession = active.copy(playbackState = nextPlayback)) }
        }
    }

    fun updateStreamStats(sessionId: String, stats: StreamStats) {
        synchronized(sessionLock) {
            val active = _state.value.activeSession ?: return
            if (active.sessionId != sessionId) return
            _state.update { it.copy(activeSession = active.copy(streamStats = stats)) }
        }
    }

    fun updateProtocolStatus(status: ProtocolStatus) {
        _state.update { current ->
            val updatedMap = current.protocolStatuses.toMutableMap()
            updatedMap[status.protocol] = status.copy(updatedAtMs = System.currentTimeMillis())
            current.copy(protocolStatuses = updatedMap)
        }
    }

    fun updateNetworkInfo(ipAddress: String?, networkName: String?, isConnected: Boolean) {
        _state.update { current ->
            current.copy(
                ipAddress = ipAddress,
                networkName = networkName,
                isNetworkConnected = isConnected,
            )
        }
    }

    fun updateDeviceName(deviceName: String) {
        _state.update { it.copy(deviceName = deviceName) }
    }

    fun setServiceRunning(running: Boolean) {
        _state.update { it.copy(isServiceRunning = running) }
    }

    /**
     * Dispatches a [PlaybackCommand] to the active session's local playback pipeline and
     * owning [ProtocolReceiver].
     */
    fun dispatchCommand(command: PlaybackCommand): Boolean {
        val active = _state.value.activeSession ?: return false
        _commandEvents.tryEmit(active.protocol to command)

        val handledLocally = localCommandHandler?.onCommand(active, command) ?: false

        if (command is PlaybackCommand.Stop) {
            stopActiveSession()
            return true
        }

        val receiver = receivers[active.protocol]
        if (receiver != null) {
            scope.launch {
                runCatching { receiver.handleCommand(command) }
                    .onFailure { Log.w(TAG, "Receiver ${active.protocol} failed command $command", it) }
            }
        }
        return handledLocally || receiver != null
    }

    private fun enqueueLifecycleEventLocked(previous: CastSession?, current: CastSession?): Boolean {
        pendingLifecycleEvents.addLast(previous to current)
        if (isDrainingLifecycleEvents) return false
        isDrainingLifecycleEvents = true
        return true
    }

    /**
     * Delivers queued session transitions in strict FIFO order outside [sessionLock]
     * so concurrent preemptions never deliver stale transitions out of order.
     */
    private fun drainLifecycleEvents() {
        while (true) {
            val next = synchronized(sessionLock) {
                val item = pendingLifecycleEvents.pollFirst()
                if (item == null) {
                    isDrainingLifecycleEvents = false
                    return
                }
                item
            }
            lifecycleListeners.forEach { listener ->
                runCatching { listener.onSessionChanged(next.first, next.second) }
                    .onFailure { Log.w(TAG, "Lifecycle listener threw exception", it) }
            }
        }
    }

    companion object {
        private const val TAG = "CastSessionManager"
    }
}
