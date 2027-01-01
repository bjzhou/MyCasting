package com.hinnka.mycasting.sender.stream

import android.Manifest
import android.app.Activity
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.content.res.Configuration
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioPlaybackCaptureConfiguration
import android.media.AudioRecord
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.net.wifi.WifiManager
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.os.Process
import android.os.SystemClock
import android.util.DisplayMetrics
import android.util.Log
import android.view.Display
import android.view.Surface
import android.view.WindowManager
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import androidx.core.content.IntentCompat
import com.hinnka.mycasting.sender.R
import com.hinnka.mycasting.sender.audio.AudioRouteState
import com.hinnka.mycasting.sender.audio.BluetoothAudioHelper
import com.hinnka.mycasting.sender.ui.SenderMainActivity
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
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/**
 * Foreground service owning `MediaProjection` + `VirtualDisplay` + video-only `HardwareVideoEncoder`
 * + `LanMirrorClient`.
 *
 * Strictly video-only: NEVER captures or mutes phone audio so Bluetooth A2DP stays untouched.
 * Strictly obeys Android 14 / 15 MediaProjection rules:
 * 1. `ServiceCompat.startForeground(..., FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION)` BEFORE `getMediaProjection(...)`.
 * 2. `mediaProjection.registerCallback(...)` BEFORE `createVirtualDisplay(...)`.
 * 3. On phone rotation (portrait <-> landscape), reuses the existing `MediaProjection` and
 *    calls `virtualDisplay.setSurface(newSurface)` + `virtualDisplay.resize(newW, newH, densityDpi)`.
 */
class ScreenMirrorService : Service() {

    private val mainHandler = Handler(Looper.getMainLooper())
    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private var mediaProjection: MediaProjection? = null
    private var virtualDisplay: VirtualDisplay? = null
    private var encoder: HardwareVideoEncoder? = null
    private var mirrorClient: LanMirrorClient? = null
    private var wakeLock: PowerManager.WakeLock? = null
    private var wifiLock: WifiManager.WifiLock? = null

    private var activeConfig: MirrorConfig? = null
    private var negotiatedAck: HelloAck? = null
    private var negotiatedFps: Int = 60
    private var currentVideoSize: VideoSize = VideoSize(1280, 720)
    private var currentDisplayRotation: Int = 0
    private var densityDpi: Int = DisplayMetrics.DENSITY_DEFAULT

    private var startJob: Job? = null
    private var statsJob: Job? = null

    private val encoderLock = Any()
    private val audioLock = Any()
    private var audioRecord: AudioRecord? = null
    private var audioThread: Thread? = null
    private val audioRunning = AtomicBoolean(false)
    private var savedMediaVolume: Int? = null
    private var didMuteLocalMedia: Boolean = false
    private val isStreaming = AtomicBoolean(false)
    private val isReconfiguring = AtomicBoolean(false)
    private val statsTracker = StreamStatsTracker()
    private var bitrateController: BitrateFeedbackController? = null
    private val lastRttMs = AtomicLong(0L)

    private var displayListenerRegistered = false

    private val projectionCallback = object : MediaProjection.Callback() {
        override fun onStop() {
            Log.i(TAG, "MediaProjection stopped by system")
            stopMirroring(errorMessage = null, stopServiceSelf = true)
        }
    }

    private val displayListener = object : DisplayManager.DisplayListener {
        override fun onDisplayAdded(displayId: Int) = Unit
        override fun onDisplayRemoved(displayId: Int) = Unit
        override fun onDisplayChanged(displayId: Int) {
            if (displayId == Display.DEFAULT_DISPLAY) {
                handlePotentialOrientationChange()
            }
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                stopMirroring(errorMessage = null, stopServiceSelf = true)
                return START_NOT_STICKY
            }
            ACTION_START -> {
                val resultCode = intent.getIntExtra(EXTRA_RESULT_CODE, Activity.RESULT_CANCELED)
                val projectionData = IntentCompat.getParcelableExtra(
                    intent,
                    EXTRA_PROJECTION_DATA,
                    Intent::class.java
                )
                val receiverName = intent.getStringExtra(EXTRA_RECEIVER_NAME).orEmpty().ifBlank { "PureCast TV" }
                val ip = intent.getStringExtra(EXTRA_RECEIVER_IP).orEmpty()
                val port = intent.getIntExtra(EXTRA_RECEIVER_PORT, LanMirrorProtocol.DEFAULT_STREAM_PORT)
                val quality = QualityPreset.fromId(intent.getStringExtra(EXTRA_QUALITY_ID))
                val fps = intent.getIntExtra(EXTRA_FPS, 60).coerceIn(15, 60)
                val bitrateMbps = intent.getIntExtra(EXTRA_BITRATE_MBPS, MirrorConfig.DEFAULT_BITRATE_MBPS)
                    .coerceIn(MirrorConfig.MIN_BITRATE_MBPS, MirrorConfig.MAX_BITRATE_MBPS)

                if (resultCode != Activity.RESULT_OK || projectionData == null || ip.isBlank()) {
                    _mirrorState.value = MirrorState.Error(getString(R.string.error_projection_denied))
                    stopSelf()
                    return START_NOT_STICKY
                }

                val config = MirrorConfig(
                    receiverName = receiverName,
                    ip = ip,
                    port = port,
                    quality = quality,
                    fps = fps,
                    bitrateMbps = bitrateMbps
                )
                startMirroring(resultCode, projectionData, config)
            }
        }
        return START_NOT_STICKY
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        handlePotentialOrientationChange()
    }

    override fun onDestroy() {
        stopMirroring(errorMessage = null, stopServiceSelf = false)
        serviceScope.cancel()
        super.onDestroy()
    }

    private fun startMirroring(
        resultCode: Int,
        projectionData: Intent,
        config: MirrorConfig
    ) {
        // Tear down any previous session without blipping UI state back to Idle
        stopMirroring(errorMessage = null, stopServiceSelf = false, resetStateToIdle = false)

        activeConfig = config
        _mirrorState.value = MirrorState.Connecting(
            targetName = config.receiverName,
            targetIp = config.ip,
            targetPort = config.port
        )

        ensureNotificationChannel()
        val notification = buildNotification(
            title = getString(R.string.notif_connecting_title, config.receiverName),
            content = getString(R.string.notif_audio_bt_hint)
        )

        // Android 14/15 Rule #1: MUST enter foreground with FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION
        // BEFORE calling mediaProjectionManager.getMediaProjection(resultCode, projectionData).
        val foregroundType = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION
        } else {
            0
        }
        try {
            ServiceCompat.startForeground(this, NOTIFICATION_ID, notification, foregroundType)
        } catch (t: Throwable) {
            Log.e(TAG, "Failed to enter MediaProjection foreground service", t)
            _mirrorState.value = MirrorState.Error(getString(R.string.error_foreground_failed, t.message ?: ""))
            stopSelf()
            return
        }

        val projectionManager = getSystemService(MediaProjectionManager::class.java)
        val projection = try {
            projectionManager?.getMediaProjection(resultCode, projectionData)
        } catch (t: Throwable) {
            Log.e(TAG, "getMediaProjection failed", t)
            null
        }
        if (projection == null) {
            _mirrorState.value = MirrorState.Error(getString(R.string.error_projection_denied))
            stopMirroring(errorMessage = getString(R.string.error_projection_denied), stopServiceSelf = true)
            return
        }

        // Android 14/15 Rule #2: MUST register MediaProjection.Callback BEFORE createVirtualDisplay(...)
        projection.registerCallback(projectionCallback, mainHandler)
        mediaProjection = projection

        acquireLocks()
        registerDisplayListener()

        startJob = serviceScope.launch {
            runConnectAndStream(config, projection)
        }
    }

    private suspend fun runConnectAndStream(
        config: MirrorConfig,
        projection: MediaProjection
    ) {
        val displaySnapshot = queryCurrentDisplayMetrics()
        densityDpi = displaySnapshot.densityDpi
        currentDisplayRotation = displaySnapshot.rotationDegrees

        val initialSize = HardwareVideoEncoder.constrainToEncoderCapabilities(
            VideoDimensionCalculator.calculate(
                sourceWidth = displaySnapshot.widthPx,
                sourceHeight = displaySnapshot.heightPx,
                qualityMaxWidth = config.quality.maxWidth,
                qualityMaxHeight = config.quality.maxHeight,
                tvMaxWidth = config.quality.maxWidth,
                tvMaxHeight = config.quality.maxHeight
            )
        )

        val client = LanMirrorClient(clockMs = SystemClock::elapsedRealtime)
        mirrorClient = client

        val clientName = Build.MODEL?.takeIf { it.isNotBlank() } ?: "Android Phone"
        val ack = try {
            client.connectAndHandshake(
                host = config.ip,
                port = config.port,
                hello = HelloRequest(
                    ver = LanMirrorProtocol.PROTOCOL_VERSION,
                    clientName = clientName,
                    codec = LanMirrorProtocol.CODEC_H264,
                    width = initialSize.width,
                    height = initialSize.height,
                    fps = config.fps,
                    rotation = currentDisplayRotation
                )
            )
        } catch (t: Throwable) {
            Log.e(TAG, "Handshake failed: ${t.message}", t)
            stopMirroring(
                errorMessage = getString(R.string.error_connect_failed, t.message ?: config.ip),
                stopServiceSelf = true
            )
            return
        }

        negotiatedAck = ack
        negotiatedFps = minOf(config.fps, ack.maxFps).coerceIn(15, 60)

        val negotiatedSize = HardwareVideoEncoder.constrainToEncoderCapabilities(
            VideoDimensionCalculator.calculate(
                sourceWidth = displaySnapshot.widthPx,
                sourceHeight = displaySnapshot.heightPx,
                qualityMaxWidth = config.quality.maxWidth,
                qualityMaxHeight = config.quality.maxHeight,
                tvMaxWidth = ack.maxW,
                tvMaxHeight = ack.maxH
            )
        )
        currentVideoSize = negotiatedSize

        // If TV capped resolution/FPS below our initial HELLO, notify TV of the final negotiated stream dimensions
        if (negotiatedSize != initialSize || negotiatedFps != config.fps) {
            try {
                client.sendHello(
                    HelloRequest(
                        ver = LanMirrorProtocol.PROTOCOL_VERSION,
                        clientName = clientName,
                        codec = LanMirrorProtocol.CODEC_H264,
                        width = negotiatedSize.width,
                        height = negotiatedSize.height,
                        fps = negotiatedFps,
                        rotation = currentDisplayRotation
                    )
                )
            } catch (t: Throwable) {
                Log.w(TAG, "Unable to send negotiated HELLO update: ${t.message}")
            }
        }

        val videoEncoder = try {
            createAndStartEncoder(
                size = negotiatedSize,
                fps = negotiatedFps,
                bitrateBps = config.bitrateMbps * 1_000_000,
                client = client
            )
        } catch (t: Throwable) {
            Log.e(TAG, "Failed to start hardware H.264 encoder", t)
            stopMirroring(
                errorMessage = getString(R.string.error_encoder_failed, t.message ?: ""),
                stopServiceSelf = true
            )
            return
        }

        val display = try {
            projection.createVirtualDisplay(
                VIRTUAL_DISPLAY_NAME,
                negotiatedSize.width,
                negotiatedSize.height,
                densityDpi,
                DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
                videoEncoder.inputSurface,
                null,
                mainHandler
            )
        } catch (t: Throwable) {
            Log.e(TAG, "createVirtualDisplay failed", t)
            videoEncoder.stopAndRelease()
            stopMirroring(
                errorMessage = getString(R.string.error_virtual_display_failed, t.message ?: ""),
                stopServiceSelf = true
            )
            return
        }

        if (display == null) {
            videoEncoder.stopAndRelease()
            stopMirroring(
                errorMessage = getString(R.string.error_virtual_display_failed, "null"),
                stopServiceSelf = true
            )
            return
        }

        synchronized(encoderLock) {
            encoder = videoEncoder
            virtualDisplay = display
        }

        isStreaming.set(true)
        // Start audio route monitor: captures PCM to TV on phone speaker, yields automatically to Bluetooth/wired audio
        startAudioRouteMonitor(projection, client)
        statsTracker.reset(SystemClock.elapsedRealtime())
        bitrateController = BitrateFeedbackController(
            targetBitrateBps = config.bitrateMbps * 1_000_000,
            targetFps = negotiatedFps
        )
        lastRttMs.set(0L)

        updateForegroundNotification(
            title = getString(R.string.notif_casting_title, config.receiverName),
            content = getString(
                R.string.notif_casting_subtitle,
                negotiatedSize.width,
                negotiatedSize.height,
                negotiatedFps
            )
        )

        _mirrorState.value = MirrorState.Streaming(
            targetName = config.receiverName,
            targetIp = config.ip,
            targetPort = config.port,
            stats = SenderStats(
                fps = 0,
                bitrateMbps = 0f,
                rttMs = 0L,
                width = negotiatedSize.width,
                height = negotiatedSize.height,
                tvSyncDelayMs = ack.syncDelayMs
            )
        )

        client.startSessionLoops(
            scope = serviceScope,
            onRequestIdr = {
                synchronized(encoderLock) {
                    encoder?.requestSyncFrame()
                }
            },
            onPong = { rttMs ->
                lastRttMs.set(rttMs)
            },
            onRemoteStop = {
                Log.i(TAG, "TV requested STOP")
                stopMirroring(errorMessage = null, stopServiceSelf = true)
            },
            onError = { err ->
                Log.w(TAG, "Streaming transport error: ${err.message}")
                stopMirroring(
                    errorMessage = getString(R.string.error_stream_disconnected, err.message ?: ""),
                    stopServiceSelf = true
                )
            },
            onHelloAck = { updatedAck ->
                if (updatedAck.accepted) {
                    negotiatedAck = updatedAck
                }
            }
        )

        startStatsLoop(config, ack)
    }

    private fun createAndStartEncoder(
        size: VideoSize,
        fps: Int,
        bitrateBps: Int,
        client: LanMirrorClient
    ): HardwareVideoEncoder {
        val created = HardwareVideoEncoder(
            width = size.width,
            height = size.height,
            fps = fps,
            bitrateBps = bitrateBps,
            onVideoConfig = { configBytes ->
                try {
                    client.sendVideoConfig(configBytes)
                } catch (t: Throwable) {
                    if (isStreaming.get()) {
                        stopMirroring(
                            errorMessage = getString(R.string.error_stream_disconnected, t.message ?: ""),
                            stopServiceSelf = true
                        )
                    }
                }
            },
            onVideoFrame = { data, ptsUs, isKeyFrame ->
                try {
                    client.sendVideoFrame(data, ptsUs, isKeyFrame)
                    statsTracker.recordVideoFrame(
                        sizeBytes = data.size,
                        nowMs = SystemClock.elapsedRealtime(),
                        isCodecConfig = false
                    )
                } catch (t: Throwable) {
                    if (isStreaming.get()) {
                        stopMirroring(
                            errorMessage = getString(R.string.error_stream_disconnected, t.message ?: ""),
                            stopServiceSelf = true
                        )
                    }
                }
            },
            onError = { err ->
                if (isStreaming.get()) {
                    stopMirroring(
                        errorMessage = getString(R.string.error_encoder_failed, err.message ?: ""),
                        stopServiceSelf = true
                    )
                }
            }
        )
        created.start()
        return created
    }

    /**
     * Android 14/15 Rule #3: Reconfigure encoder + VirtualDisplay on portrait <-> landscape
     * rotation WITHOUT recreating MediaProjection.
     */
    private fun handlePotentialOrientationChange() {
        if (!isStreaming.get()) return
        val config = activeConfig ?: return
        val ack = negotiatedAck ?: return

        val snapshot = queryCurrentDisplayMetrics()
        val newSize = HardwareVideoEncoder.constrainToEncoderCapabilities(
            VideoDimensionCalculator.calculate(
                sourceWidth = snapshot.widthPx,
                sourceHeight = snapshot.heightPx,
                qualityMaxWidth = config.quality.maxWidth,
                qualityMaxHeight = config.quality.maxHeight,
                tvMaxWidth = ack.maxW,
                tvMaxHeight = ack.maxH
            )
        )

        if (newSize == currentVideoSize && snapshot.rotationDegrees == currentDisplayRotation) {
            return
        }
        if (newSize == currentVideoSize) {
            currentDisplayRotation = snapshot.rotationDegrees
            return
        }

        if (!isReconfiguring.compareAndSet(false, true)) return

        serviceScope.launch {
            try {
                reconfigureForOrientation(
                    newSize = newSize,
                    newDensityDpi = snapshot.densityDpi,
                    newRotationDegrees = snapshot.rotationDegrees,
                    config = config
                )
            } finally {
                isReconfiguring.set(false)
            }
        }
    }

    private fun reconfigureForOrientation(
        newSize: VideoSize,
        newDensityDpi: Int,
        newRotationDegrees: Int,
        config: MirrorConfig
    ) {
        if (!isStreaming.get()) return
        val client = mirrorClient ?: return

        Log.i(TAG, "Orientation changed: ${currentVideoSize.width}x${currentVideoSize.height} -> ${newSize.width}x${newSize.height}")

        val oldEncoder: HardwareVideoEncoder?
        val activeDisplay: VirtualDisplay?
        synchronized(encoderLock) {
            oldEncoder = encoder
            activeDisplay = virtualDisplay
            encoder = null
        }

        if (activeDisplay == null) return

        // Detach surface briefly while swapping encoders, keeping MediaProjection & VirtualDisplay alive!
        try {
            activeDisplay.setSurface(null)
        } catch (_: Exception) {
        }
        oldEncoder?.stopAndRelease()

        // Send updated HELLO BEFORE starting the new encoder so TV receives HELLO -> VIDEO_CONFIG -> VIDEO_IDR in strict wire order
        try {
            val clientName = Build.MODEL?.takeIf { it.isNotBlank() } ?: "Android Phone"
            client.sendHello(
                HelloRequest(
                    ver = LanMirrorProtocol.PROTOCOL_VERSION,
                    clientName = clientName,
                    codec = LanMirrorProtocol.CODEC_H264,
                    width = newSize.width,
                    height = newSize.height,
                    fps = negotiatedFps,
                    rotation = newRotationDegrees
                )
            )
        } catch (t: Throwable) {
            Log.w(TAG, "Unable to send orientation HELLO update: ${t.message}")
        }

        val freshEncoder = try {
            createAndStartEncoder(
                size = newSize,
                fps = negotiatedFps,
                bitrateBps = config.bitrateMbps * 1_000_000,
                client = client
            )
        } catch (t: Throwable) {
            Log.e(TAG, "Failed to recreate encoder after rotation", t)
            stopMirroring(
                errorMessage = getString(R.string.error_encoder_failed, t.message ?: ""),
                stopServiceSelf = true
            )
            return
        }

        try {
            // Reuse existing MediaProjection by resizing and reattaching surface to VirtualDisplay
            activeDisplay.resize(newSize.width, newSize.height, newDensityDpi)
            activeDisplay.setSurface(freshEncoder.inputSurface)
        } catch (t: Throwable) {
            freshEncoder.stopAndRelease()
            Log.e(TAG, "Failed to resize VirtualDisplay after rotation", t)
            stopMirroring(
                errorMessage = getString(R.string.error_virtual_display_failed, t.message ?: ""),
                stopServiceSelf = true
            )
            return
        }

        synchronized(encoderLock) {
            encoder = freshEncoder
        }

        densityDpi = newDensityDpi
        currentVideoSize = newSize
        currentDisplayRotation = newRotationDegrees
        statsTracker.reset(SystemClock.elapsedRealtime())
        bitrateController?.reset()
        freshEncoder.requestSyncFrame()

        val currentState = _mirrorState.value
        if (currentState is MirrorState.Streaming) {
            _mirrorState.value = currentState.copy(
                stats = currentState.stats.copy(
                    width = newSize.width,
                    height = newSize.height
                )
            )
        }

        updateForegroundNotification(
            title = getString(R.string.notif_casting_title, config.receiverName),
            content = getString(
                R.string.notif_casting_subtitle,
                newSize.width,
                newSize.height,
                negotiatedFps
            )
        )
    }

    private fun startStatsLoop(config: MirrorConfig, ack: HelloAck) {
        statsJob?.cancel()
        statsJob = serviceScope.launch {
            while (isActive && isStreaming.get()) {
                delay(STATS_POLL_INTERVAL_MS)
                if (!isStreaming.get()) break
                val sample = statsTracker.sampleIfReady(SystemClock.elapsedRealtime()) ?: continue

                val adjustedBitrateBps = bitrateController?.evaluate(sample)
                if (adjustedBitrateBps != null) {
                    synchronized(encoderLock) {
                        encoder?.updateBitrate(adjustedBitrateBps)
                    }
                }

                val size = currentVideoSize
                val latestSyncDelay = negotiatedAck?.syncDelayMs ?: ack.syncDelayMs
                _mirrorState.value = MirrorState.Streaming(
                    targetName = config.receiverName,
                    targetIp = config.ip,
                    targetPort = config.port,
                    stats = SenderStats(
                        fps = sample.fps,
                        bitrateMbps = sample.bitrateMbps,
                        rttMs = lastRttMs.get(),
                        width = size.width,
                        height = size.height,
                        tvSyncDelayMs = latestSyncDelay
                    )
                )
            }
        }
    }

    private fun stopMirroring(
        errorMessage: String?,
        stopServiceSelf: Boolean,
        resetStateToIdle: Boolean = true
    ) {
        val wasStreaming = isStreaming.getAndSet(false)
        startJob?.cancel()
        startJob = null
        statsJob?.cancel()
        statsJob = null

        stopAudioRouteMonitor()
        stopAudioCapture()
        unregisterDisplayListener()

        val clientToClose = mirrorClient
        mirrorClient = null
        if (clientToClose != null) {
            if (wasStreaming) {
                clientToClose.sendStopBestEffort()
            }
            clientToClose.close()
        }

        val displayToRelease: VirtualDisplay?
        val encoderToRelease: HardwareVideoEncoder?
        synchronized(encoderLock) {
            displayToRelease = virtualDisplay
            virtualDisplay = null
            encoderToRelease = encoder
            encoder = null
        }

        try {
            displayToRelease?.release()
        } catch (_: Exception) {
        }
        encoderToRelease?.stopAndRelease()

        val projectionToStop = mediaProjection
        mediaProjection = null
        if (projectionToStop != null) {
            try {
                projectionToStop.unregisterCallback(projectionCallback)
            } catch (_: Exception) {
            }
            try {
                projectionToStop.stop()
            } catch (_: Exception) {
            }
        }

        releaseLocks()
        activeConfig = null
        negotiatedAck = null
        bitrateController = null

        if (errorMessage != null) {
            _mirrorState.value = MirrorState.Error(errorMessage)
        } else if (resetStateToIdle) {
            _mirrorState.value = MirrorState.Idle
        }

        if (stopServiceSelf) {
            ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
            stopSelf()
        }
    }

    @Volatile
    private var bluetoothAudioHelper: BluetoothAudioHelper? = null

    @Volatile
    private var audioRouteJob: Job? = null

    private fun startAudioRouteMonitor(projection: MediaProjection, client: LanMirrorClient) {
        stopAudioRouteMonitor()
        val helper = BluetoothAudioHelper(this)
        bluetoothAudioHelper = helper
        helper.start()
        helper.refresh()

        audioRouteJob = serviceScope.launch {
            helper.audioRouteState.collect { route ->
                if (isStreaming.get() && !client.isClosed) {
                    applyAudioRoute(route, projection, client)
                }
            }
        }
    }

    private fun applyAudioRoute(
        route: AudioRouteState,
        projection: MediaProjection,
        client: LanMirrorClient,
    ) {
        when (route) {
            is AudioRouteState.PhoneSpeaker -> {
                if (!audioRunning.get()) {
                    Log.i(TAG, "Audio route is PhoneSpeaker; enabling TV audio capture & local mute")
                    startAudioCapture(projection, client)
                }
            }
            is AudioRouteState.BluetoothConnected,
            is AudioRouteState.WiredConnected,
            -> {
                if (audioRunning.get()) {
                    Log.i(TAG, "External audio connected ($route); stopping TV audio capture and restoring local audio")
                    stopAudioCapture()
                } else {
                    Log.i(TAG, "External audio active ($route); keeping video-only mirror so Bluetooth/wired audio plays locally")
                }
            }
        }
    }

    private fun stopAudioRouteMonitor() {
        audioRouteJob?.cancel()
        audioRouteJob = null
        bluetoothAudioHelper?.stop()
        bluetoothAudioHelper = null
    }

    private fun startAudioCapture(projection: MediaProjection, client: LanMirrorClient) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            Log.i(TAG, "RECORD_AUDIO not granted; continuing video-only (BT audio mode)")
            return
        }
        stopAudioCapture()
        try {
            val captureConfig = AudioPlaybackCaptureConfiguration.Builder(projection)
                .addMatchingUsage(AudioAttributes.USAGE_MEDIA)
                .addMatchingUsage(AudioAttributes.USAGE_GAME)
                .addMatchingUsage(AudioAttributes.USAGE_UNKNOWN)
                .build()
            val audioFormat = AudioFormat.Builder()
                .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                .setSampleRate(AUDIO_SAMPLE_RATE)
                .setChannelMask(AudioFormat.CHANNEL_IN_STEREO)
                .build()
            val minBuf = AudioRecord.getMinBufferSize(
                AUDIO_SAMPLE_RATE,
                AudioFormat.CHANNEL_IN_STEREO,
                AudioFormat.ENCODING_PCM_16BIT
            ).coerceAtLeast(AUDIO_CHUNK_BYTES * 2)

            @Suppress("MissingPermission")
            val record = AudioRecord.Builder()
                .setAudioFormat(audioFormat)
                .setBufferSizeInBytes(maxOf(minBuf, AUDIO_CHUNK_BYTES * 4))
                .setAudioPlaybackCaptureConfig(captureConfig)
                .build()

            if (record.state != AudioRecord.STATE_INITIALIZED) {
                Log.w(TAG, "AudioRecord failed to initialize; falling back to video-only")
                runCatching { record.release() }
                return
            }

            record.startRecording()
            audioRunning.set(true)
            muteLocalMediaForCast()
            val thread = Thread({
                Process.setThreadPriority(Process.THREAD_PRIORITY_AUDIO)
                val pcmBuffer = ByteArray(AUDIO_CHUNK_BYTES)
                val startNano = System.nanoTime()
                Log.i(TAG, "Started system audio capture (${AUDIO_SAMPLE_RATE}Hz stereo PCM)")
                try {
                    while (audioRunning.get() && isStreaming.get() && !client.isClosed) {
                        val read = record.read(pcmBuffer, 0, pcmBuffer.size)
                        if (read > 0) {
                            val ptsUs = (System.nanoTime() - startNano) / 1_000L
                            client.sendAudioPcm(pcmBuffer, read, ptsUs)
                        } else if (read < 0) {
                            Log.w(TAG, "AudioRecord.read returned $read; stopping audio capture")
                            break
                        }
                    }
                } catch (t: Throwable) {
                    if (audioRunning.get() && isStreaming.get()) {
                        Log.w(TAG, "Audio capture stopped: ${t.message}")
                    }
                }
            }, "MyCastAudioCapture").apply {
                isDaemon = true
                start()
            }

            synchronized(audioLock) {
                audioRecord = record
                audioThread = thread
            }
        } catch (t: Throwable) {
            Log.w(TAG, "AudioPlaybackCapture unavailable (${t.message}); continuing video-only")
        }
    }

    private fun stopAudioCapture() {
        audioRunning.set(false)
        val recordToStop: AudioRecord?
        val threadToJoin: Thread?
        synchronized(audioLock) {
            recordToStop = audioRecord
            audioRecord = null
            threadToJoin = audioThread
            audioThread = null
        }
        if (recordToStop != null) {
            runCatching { recordToStop.stop() }
        }
        if (threadToJoin != null && threadToJoin !== Thread.currentThread()) {
            runCatching { threadToJoin.join(500L) }
        }
        if (recordToStop != null) {
            runCatching { recordToStop.release() }
        }
        restoreLocalMediaVolume()
    }

    private fun muteLocalMediaForCast() {
        synchronized(audioLock) {
            if (didMuteLocalMedia) return
            try {
                val am = getSystemService(AudioManager::class.java) ?: return
                val current = am.getStreamVolume(AudioManager.STREAM_MUSIC)
                if (current > 0) {
                    savedMediaVolume = current
                    am.setStreamVolume(AudioManager.STREAM_MUSIC, 0, 0)
                    didMuteLocalMedia = true
                    Log.i(TAG, "Muted local STREAM_MUSIC (saved volume=$current)")
                }
            } catch (t: Throwable) {
                Log.w(TAG, "Unable to mute local media volume: ${t.message}")
            }
        }
    }

    private fun restoreLocalMediaVolume() {
        synchronized(audioLock) {
            if (!didMuteLocalMedia) return
            val toRestore = savedMediaVolume
            savedMediaVolume = null
            didMuteLocalMedia = false
            if (toRestore != null && toRestore > 0) {
                try {
                    val am = getSystemService(AudioManager::class.java) ?: return
                    if (am.getStreamVolume(AudioManager.STREAM_MUSIC) == 0) {
                        am.setStreamVolume(AudioManager.STREAM_MUSIC, toRestore, 0)
                        Log.i(TAG, "Restored local STREAM_MUSIC volume=$toRestore")
                    }
                } catch (t: Throwable) {
                    Log.w(TAG, "Unable to restore local media volume: ${t.message}")
                }
            }
        }
    }

    private fun acquireLocks() {
        try {
            val pm = getSystemService(PowerManager::class.java)
            if (pm != null && wakeLock == null) {
                wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "MyCastingSender:MirrorWakeLock").apply {
                    setReferenceCounted(false)
                    acquire(MAX_WAKELOCK_MS)
                }
            }
        } catch (e: Exception) {
            Log.w(TAG, "Unable to acquire WakeLock: ${e.message}")
        }

        try {
            val wm = applicationContext.getSystemService(WifiManager::class.java)
            if (wm != null && wifiLock == null) {
                val mode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    WifiManager.WIFI_MODE_FULL_LOW_LATENCY
                } else {
                    @Suppress("DEPRECATION")
                    WifiManager.WIFI_MODE_FULL_HIGH_PERF
                }
                wifiLock = wm.createWifiLock(mode, "MyCastingSender:WifiLock").apply {
                    setReferenceCounted(false)
                    acquire()
                }
            }
        } catch (e: Exception) {
            Log.w(TAG, "Unable to acquire WifiLock: ${e.message}")
        }
    }

    private fun releaseLocks() {
        try {
            wakeLock?.let { if (it.isHeld) it.release() }
        } catch (_: Exception) {
        }
        wakeLock = null

        try {
            wifiLock?.let { if (it.isHeld) it.release() }
        } catch (_: Exception) {
        }
        wifiLock = null
    }

    private fun registerDisplayListener() {
        if (displayListenerRegistered) return
        val dm = getSystemService(DisplayManager::class.java) ?: return
        dm.registerDisplayListener(displayListener, mainHandler)
        displayListenerRegistered = true
    }

    private fun unregisterDisplayListener() {
        if (!displayListenerRegistered) return
        val dm = getSystemService(DisplayManager::class.java)
        dm?.unregisterDisplayListener(displayListener)
        displayListenerRegistered = false
    }

    private data class DisplaySnapshot(
        val widthPx: Int,
        val heightPx: Int,
        val densityDpi: Int,
        val rotationDegrees: Int
    )

    private fun queryCurrentDisplayMetrics(): DisplaySnapshot {
        val wm = getSystemService(WindowManager::class.java)
        val dm = getSystemService(DisplayManager::class.java)
        val display = dm?.getDisplay(Display.DEFAULT_DISPLAY)
        val rotationDegrees = when (display?.rotation) {
            Surface.ROTATION_90 -> 90
            Surface.ROTATION_180 -> 180
            Surface.ROTATION_270 -> 270
            else -> 0
        }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R && wm != null) {
            val bounds = wm.maximumWindowMetrics.bounds
            val dpi = resources.configuration.densityDpi.takeIf { it > 0 }
                ?: resources.displayMetrics.densityDpi
            val mode = display?.mode
            val resolved = VideoDimensionCalculator.resolveOrientedBounds(
                boundsWidth = bounds.width(),
                boundsHeight = bounds.height(),
                modePhysicalWidth = mode?.physicalWidth ?: 0,
                modePhysicalHeight = mode?.physicalHeight ?: 0,
                rotationDegrees = rotationDegrees
            )
            return DisplaySnapshot(
                widthPx = resolved.width.coerceAtLeast(160),
                heightPx = resolved.height.coerceAtLeast(160),
                densityDpi = dpi,
                rotationDegrees = rotationDegrees
            )
        }

        val metrics = DisplayMetrics()
        @Suppress("DEPRECATION")
        display?.getRealMetrics(metrics)
        val width = if (metrics.widthPixels > 0) metrics.widthPixels else resources.displayMetrics.widthPixels
        val height = if (metrics.heightPixels > 0) metrics.heightPixels else resources.displayMetrics.heightPixels
        val dpi = if (metrics.densityDpi > 0) metrics.densityDpi else resources.displayMetrics.densityDpi
        return DisplaySnapshot(
            widthPx = width.coerceAtLeast(160),
            heightPx = height.coerceAtLeast(160),
            densityDpi = dpi,
            rotationDegrees = rotationDegrees
        )
    }

    private fun ensureNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val nm = getSystemService(NotificationManager::class.java) ?: return
            if (nm.getNotificationChannel(NOTIFICATION_CHANNEL_ID) == null) {
                val channel = NotificationChannel(
                    NOTIFICATION_CHANNEL_ID,
                    getString(R.string.notif_channel_name),
                    NotificationManager.IMPORTANCE_LOW
                ).apply {
                    description = getString(R.string.notif_channel_desc)
                    setShowBadge(false)
                }
                nm.createNotificationChannel(channel)
            }
        }
    }

    private fun updateForegroundNotification(title: String, content: String) {
        val nm = getSystemService(NotificationManager::class.java) ?: return
        nm.notify(NOTIFICATION_ID, buildNotification(title, content))
    }

    private fun buildNotification(title: String, content: String): Notification {
        val openIntent = Intent(this, SenderMainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val openPendingIntent = PendingIntent.getActivity(
            this,
            REQ_OPEN_APP,
            openIntent,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )

        val stopIntent = Intent(this, ScreenMirrorService::class.java).apply {
            action = ACTION_STOP
        }
        val stopPendingIntent = PendingIntent.getService(
            this,
            REQ_STOP_CAST,
            stopIntent,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )

        return NotificationCompat.Builder(this, NOTIFICATION_CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_cast)
            .setContentTitle(title)
            .setContentText(content)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setContentIntent(openPendingIntent)
            .addAction(R.drawable.ic_stop, getString(R.string.action_stop_casting), stopPendingIntent)
            .build()
    }

    companion object {
        private const val TAG = "ScreenMirrorService"
        private const val VIRTUAL_DISPLAY_NAME = "MyCastingLanMirror"
        private const val NOTIFICATION_CHANNEL_ID = "mycasting_mirror_channel"
        private const val NOTIFICATION_ID = 7237
        private const val REQ_OPEN_APP = 1001
        private const val REQ_STOP_CAST = 1002
        private const val MAX_WAKELOCK_MS = 4 * 60 * 60 * 1000L // 4 hours safety ceiling
        private const val STATS_POLL_INTERVAL_MS = 1_000L
        private const val AUDIO_SAMPLE_RATE = 48_000
        private const val AUDIO_CHUNK_BYTES = 3_840 // 20 ms @ 48 kHz, 16-bit stereo

        const val ACTION_START = "com.hinnka.mycasting.sender.action.START_MIRROR"
        const val ACTION_STOP = "com.hinnka.mycasting.sender.action.STOP_MIRROR"

        private const val EXTRA_RESULT_CODE = "extra_result_code"
        private const val EXTRA_PROJECTION_DATA = "extra_projection_data"
        private const val EXTRA_RECEIVER_NAME = "extra_receiver_name"
        private const val EXTRA_RECEIVER_IP = "extra_receiver_ip"
        private const val EXTRA_RECEIVER_PORT = "extra_receiver_port"
        private const val EXTRA_QUALITY_ID = "extra_quality_id"
        private const val EXTRA_FPS = "extra_fps"
        private const val EXTRA_BITRATE_MBPS = "extra_bitrate_mbps"

        private val _mirrorState = MutableStateFlow<MirrorState>(MirrorState.Idle)
        val mirrorState: StateFlow<MirrorState> = _mirrorState.asStateFlow()

        val connectionStatus: ConnectionStatus
            get() = _mirrorState.value.connectionStatus

        fun startSession(
            context: Context,
            resultCode: Int,
            projectionData: Intent,
            config: MirrorConfig
        ) {
            _mirrorState.value = MirrorState.Connecting(
                targetName = config.receiverName,
                targetIp = config.ip,
                targetPort = config.port
            )
            val startIntent = createStartIntent(
                context = context,
                resultCode = resultCode,
                projectionData = projectionData,
                config = config
            )
            try {
                ContextCompat.startForegroundService(context, startIntent)
            } catch (t: Throwable) {
                _mirrorState.value = MirrorState.Error(
                    context.getString(R.string.error_foreground_failed, t.message ?: "")
                )
            }
        }

        fun clearError() {
            if (_mirrorState.value is MirrorState.Error) {
                _mirrorState.value = MirrorState.Idle
            }
        }

        fun createStartIntent(
            context: Context,
            resultCode: Int,
            projectionData: Intent,
            config: MirrorConfig
        ): Intent {
            return Intent(context, ScreenMirrorService::class.java).apply {
                action = ACTION_START
                putExtra(EXTRA_RESULT_CODE, resultCode)
                putExtra(EXTRA_PROJECTION_DATA, projectionData)
                putExtra(EXTRA_RECEIVER_NAME, config.receiverName)
                putExtra(EXTRA_RECEIVER_IP, config.ip)
                putExtra(EXTRA_RECEIVER_PORT, config.port)
                putExtra(EXTRA_QUALITY_ID, config.quality.id)
                putExtra(EXTRA_FPS, config.fps)
                putExtra(EXTRA_BITRATE_MBPS, config.bitrateMbps)
            }
        }

        fun requestStop(context: Context) {
            val stopIntent = Intent(context, ScreenMirrorService::class.java).apply {
                action = ACTION_STOP
            }
            try {
                context.startService(stopIntent)
            } catch (_: Exception) {
                _mirrorState.value = MirrorState.Idle
            }
        }
    }
}
