package com.hinnka.mycasting.protocol.airplay

import android.content.Context
import android.util.Log
import com.hinnka.mycasting.core.bus.CastSessionManager
import com.hinnka.mycasting.core.bus.ProtocolReceiver
import com.hinnka.mycasting.core.media.MediaPipelineHost
import com.hinnka.mycasting.core.model.AppSettings
import com.hinnka.mycasting.core.model.CastProtocol
import com.hinnka.mycasting.core.model.PlaybackCommand
import com.hinnka.mycasting.core.model.ProtocolState
import com.hinnka.mycasting.core.model.ProtocolStatus
import com.hinnka.mycasting.core.network.NetworkHelper
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.net.Inet4Address
import java.net.InetAddress
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Complete clean-room AirPlay [ProtocolReceiver] coordinating:
 * - HTTP Media, Photo & Pairing Server ([AirPlayHttpServer] on TCP port 7000)
 * - RTSP Mirroring & RAOP Audio Server ([AirPlayRtspMirrorServer] on TCP port 5000)
 * - JmDNS Bonjour advertisement ([AirPlayMdnsAdvertiser] for `_airplay._tcp` & `_raop._tcp`)
 * - Pure-Kotlin API 24+ Ed25519 / X25519 pairing and UxPlay-compatible [FairPlayDecryptor]
 *   (selector-2 FairPlay v2 + legacy SAP v3 PlayFair) so iOS/macOS screen mirroring works
 */
class AirPlayReceiver(
    @Suppress("unused") private val context: Context,
    private val sessionManager: CastSessionManager,
    private val networkHelper: NetworkHelper,
    private val mediaPipeline: MediaPipelineHost,
    private val fairPlayDecryptorFactory: () -> FairPlayDecryptor = { AirPlayFairPlayDecryptor() },
) : ProtocolReceiver {

    constructor(
        context: Context,
        sessionManager: CastSessionManager,
        networkHelper: NetworkHelper,
        mediaPipeline: MediaPipelineHost,
        fairPlayDecryptor: FairPlayDecryptor,
    ) : this(
        context = context,
        sessionManager = sessionManager,
        networkHelper = networkHelper,
        mediaPipeline = mediaPipeline,
        fairPlayDecryptorFactory = { fairPlayDecryptor },
    )

    private val fairPlaySupported: Boolean by lazy {
        fairPlayDecryptorFactory().isSupported
    }

    override val protocol: CastProtocol = CastProtocol.AIRPLAY

    private val running = AtomicBoolean(false)
    override val isRunning: Boolean
        get() = running.get()

    private val lifecycleMutex = Mutex()

    @Volatile
    private var currentSettings: AppSettings = AppSettings()

    private val identityKeyPair: AirPlayCrypto.Ed25519KeyPair by lazy {
        AirPlayCrypto.deriveDeterministicEd25519KeyPair(networkHelper.getDeviceUuid())
    }

    private var httpServer: AirPlayHttpServer? = null
    private var rtspServer: AirPlayRtspMirrorServer? = null
    private val mdnsAdvertiser = AirPlayMdnsAdvertiser()

    override suspend fun start(settings: AppSettings) {
        lifecycleMutex.withLock {
            currentSettings = settings
            if (running.get()) return

            withContext(Dispatchers.IO) {
                try {
                    val rtsp = AirPlayRtspMirrorServer(
                        sessionManager = sessionManager,
                        deviceInfoProvider = ::buildCurrentDeviceInfo,
                        identityKeyPair = identityKeyPair,
                        videoSinkFactory = { MediaPipelineVideoSink(mediaPipeline) },
                        audioSinkFactory = { MediaPipelineAudioSink(mediaPipeline) },
                        bufferPool = mediaPipeline.bufferPool,
                        fairPlayDecryptorFactory = fairPlayDecryptorFactory,
                        preferredPort = AirPlayMdnsAdvertiser.DEFAULT_RAOP_PORT,
                    )
                    val rtspPort = rtsp.start()

                    val http = AirPlayHttpServer(
                        sessionManager = sessionManager,
                        deviceInfoProvider = ::buildCurrentDeviceInfo,
                        identityKeyPair = identityKeyPair,
                        fairPlayDecryptorFactory = fairPlayDecryptorFactory,
                        preferredPort = AirPlayMdnsAdvertiser.DEFAULT_AIRPLAY_PORT,
                        rtspHandlerFactory = { socket, pairingSession, fpDecryptor ->
                            rtsp.createSessionHandler(socket, pairingSession, fpDecryptor)
                        },
                    )
                    val httpPort = http.start()

                    httpServer = http
                    rtspServer = rtsp
                    running.set(true)

                    val ipv4 = networkHelper.getLocalIpv4Address()
                    startMdnsSafely(ipv4, httpPort, rtspPort)

                    val detail = if (ipv4 != null) {
                        "AirPlay :$httpPort / RAOP :$rtspPort"
                    } else {
                        "Listening :$httpPort (waiting for network)"
                    }
                    sessionManager.updateProtocolStatus(
                        ProtocolStatus(
                            protocol = CastProtocol.AIRPLAY,
                            state = ProtocolState.READY,
                            detail = detail,
                            port = httpPort,
                        ),
                    )
                } catch (e: Exception) {
                    Log.e(TAG, "Failed to start AirPlayReceiver", e)
                    cleanupLocked()
                    sessionManager.updateProtocolStatus(
                        ProtocolStatus(
                            protocol = CastProtocol.AIRPLAY,
                            state = ProtocolState.ERROR,
                            errorMessage = e.localizedMessage ?: e.javaClass.simpleName,
                        ),
                    )
                }
            }
        }
    }

    override suspend fun stop() {
        lifecycleMutex.withLock {
            if (!running.get() && httpServer == null && rtspServer == null) return
            withContext(Dispatchers.IO) {
                cleanupLocked()
            }
            sessionManager.updateProtocolStatus(
                ProtocolStatus(
                    protocol = CastProtocol.AIRPLAY,
                    state = ProtocolState.DISABLED,
                    detail = "Stopped",
                ),
            )
        }
    }

    override suspend fun onSettingsChanged(settings: AppSettings) {
        lifecycleMutex.withLock {
            val previous = currentSettings
            currentSettings = settings
            if (!running.get()) return

            // Device name change requires mDNS re-registration; resolution/FPS updates are read dynamically by /info
            if (previous.deviceName != settings.deviceName) {
                withContext(Dispatchers.IO) {
                    val httpPort = httpServer?.localPort ?: return@withContext
                    val rtspPort = rtspServer?.localPort ?: return@withContext
                    val ipv4 = networkHelper.getLocalIpv4Address()
                    startMdnsSafely(ipv4, httpPort, rtspPort)
                }
            }
        }
    }

    override suspend fun onNetworkChanged(ipAddress: String?) {
        lifecycleMutex.withLock {
            if (!running.get()) return
            withContext(Dispatchers.IO) {
                val httpPort = httpServer?.localPort ?: return@withContext
                val rtspPort = rtspServer?.localPort ?: return@withContext
                val resolvedIp = parseIpv4(ipAddress) ?: networkHelper.getLocalIpv4Address()
                startMdnsSafely(resolvedIp, httpPort, rtspPort)

                val detail = if (resolvedIp != null) {
                    "AirPlay :$httpPort / RAOP :$rtspPort"
                } else {
                    "Listening :$httpPort (waiting for network)"
                }
                sessionManager.updateProtocolStatus(
                    ProtocolStatus(
                        protocol = CastProtocol.AIRPLAY,
                        state = ProtocolState.READY,
                        detail = detail,
                        port = httpPort,
                    ),
                )
            }
        }
    }

    override suspend fun handleCommand(command: PlaybackCommand): Boolean {
        val http = httpServer ?: return false
        return when (command) {
            PlaybackCommand.Play -> {
                http.pushReverseEvent(category = "video", state = "playing")
                true
            }
            PlaybackCommand.Pause -> {
                http.pushReverseEvent(category = "video", state = "paused")
                true
            }
            PlaybackCommand.Stop -> {
                disconnectActiveClient()
                true
            }
            else -> false
        }
    }

    override suspend fun disconnectActiveClient() {
        withContext(Dispatchers.IO) {
            httpServer?.disconnectActiveClients()
            rtspServer?.disconnectActiveClients()
        }
    }

    private fun startMdnsSafely(ipv4: Inet4Address?, httpPort: Int, rtspPort: Int) {
        if (ipv4 == null) {
            mdnsAdvertiser.stop()
            Log.i(TAG, "No IPv4 address available; mDNS advertisement paused")
            return
        }
        runCatching {
            networkHelper.acquireMulticastLock("MyCasting:AirPlayMdns")
            mdnsAdvertiser.start(
                bindAddress = ipv4,
                deviceInfo = buildCurrentDeviceInfo(),
                airplayPort = httpPort,
                raopPort = rtspPort,
            )
        }.onFailure { err ->
            Log.w(TAG, "Failed to start AirPlay mDNS on ${ipv4.hostAddress}", err)
        }
    }

    private fun cleanupLocked() {
        running.set(false)
        runCatching { mdnsAdvertiser.stop() }
        runCatching { httpServer?.stop() }
        runCatching { rtspServer?.stop() }
        httpServer = null
        rtspServer = null
    }

    private fun buildCurrentDeviceInfo(): AirPlayDeviceInfo {
        val settings = currentSettings
        return AirPlayDeviceInfo(
            deviceName = settings.deviceName,
            macAddress = networkHelper.getDeviceMacAddress(),
            macCompact = networkHelper.getDeviceMacCompact(),
            deviceUuid = networkHelper.getDeviceUuid(),
            publicKey = identityKeyPair.publicKey,
            publicKeyHex = identityKeyPair.publicKeyHex,
            maxWidth = settings.maxResolution.width,
            maxHeight = settings.maxResolution.height,
            maxFps = settings.maxFps,
            fairPlaySupported = fairPlaySupported,
        )
    }

    private fun parseIpv4(ipAddress: String?): Inet4Address? {
        if (ipAddress.isNullOrBlank()) return null
        return runCatching { InetAddress.getByName(ipAddress) as? Inet4Address }.getOrNull()
    }

    companion object {
        private const val TAG = "AirPlayReceiver"
    }
}
