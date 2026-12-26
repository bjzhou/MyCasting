package com.hinnka.mycasting.protocol.lelink

import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.EOFException
import java.io.IOException
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketException
import java.net.SocketTimeoutException
import java.security.SecureRandom
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

fun interface LelinkMirrorVideoSink {
    fun submitVideoAccessUnit(
        data: ByteArray,
        offset: Int,
        length: Int,
        ptsUs: Long,
        isAvcc: Boolean,
    )
}

fun interface LelinkMirrorAudioSink {
    fun submitCompressedAudio(data: ByteArray, offset: Int, length: Int, ptsUs: Long)
}

/**
 * Owns the Lelink v1 screen-mirror data listener (TXT field `mirror`), the single active mirror
 * session, H.264 parameter-set replay, optional AES-CBC I-frame decryption, and the RTP AAC-ELD
 * audio socket negotiated over RTSP.
 *
 * This class is independent of Android so the full wire path can be exercised by JVM loopback
 * tests through [LelinkMirrorVideoSink] / [LelinkMirrorAudioSink].
 */
internal class LelinkMirrorManager(
    private val videoSink: LelinkMirrorVideoSink,
    private val audioSink: LelinkMirrorAudioSink?,
    private val callbacks: Callbacks,
    private val defaultWidthProvider: () -> Int = { 1920 },
    private val defaultHeightProvider: () -> Int = { 1080 },
    private val clockMs: () -> Long = { System.currentTimeMillis() },
    private val frameHeaderObserver: (LelinkMirrorHeader, ByteArray) -> Unit = { _, _ -> },
    private val requestObserver: (LelinkHttpRequest, String) -> Unit = { _, _ -> },
) {
    interface Callbacks {
        fun onMirrorStarted(remoteIp: String, width: Int, height: Int)
        fun onMirrorStopped()
        fun onMirrorDimensionsChanged(width: Int, height: Int) = Unit
    }

    val sessionToken: String = (10_000_000 + SecureRandom().nextInt(90_000_000)).toString()

    private val running = AtomicBoolean(false)
    private val connectionCount = AtomicInteger(0)
    private val lifecycleLock = Any()
    private val lock = Any()

    private var serverSocket: ServerSocket? = null
    private var acceptThread: Thread? = null
    private var watchdogThread: Thread? = null

    @Volatile
    var dataPort: Int = -1
        private set

    private var active = false
    private var activeRemoteIp = ""
    private var activeRawSocket: Socket? = null
    private var startedAtMs = 0L
    private var lastMediaAtMs = 0L
    private var frameCount = 0L

    private var iv: ByteArray? = null
    private var streamTime: String? = null
    private var currentWidth = 0
    private var currentHeight = 0
    private var latestConfig: ByteArray? = null

    private var firstFrameNs = -1L
    private var lastPtsUs = 0L

    private var audioSocket: DatagramSocket? = null
    private var audioThread: Thread? = null
    private var audioRemotePort = 0
    private var audioSequence = 0
    private var audioSequenceValid = false
    private var audioFirstNs = -1L
    private var audioLastPtsUs = 0L
    var receivedAudioPackets: Long = 0L
        private set

    val isActive: Boolean
        get() = synchronized(lock) { active }

    @Synchronized
    fun start(
        bindAddress: InetAddress? = null,
        preferredPort: Int = LelinkProtocol.DEFAULT_MIRROR_PORT,
    ): Int {
        if (running.get()) return dataPort
        val server = bindServer(bindAddress, preferredPort)
        serverSocket = server
        dataPort = server.localPort
        running.set(true)
        acceptThread = Thread({ acceptLoop(server) }, "Lelink-Mirror-Accept-$dataPort").apply {
            isDaemon = true
            start()
        }
        watchdogThread = Thread({ watchdogLoop() }, "Lelink-Mirror-Watchdog").apply {
            isDaemon = true
            start()
        }
        return dataPort
    }

    @Synchronized
    fun stop() {
        if (!running.getAndSet(false)) return
        val server = serverSocket
        serverSocket = null
        runCatching { server?.close() }
        endActive(notify = true)
        val accept = acceptThread
        val watchdog = watchdogThread
        acceptThread = null
        watchdogThread = null
        if (accept != null && accept !== Thread.currentThread()) {
            accept.interrupt()
            runCatching { accept.join(500L) }
        }
        if (watchdog != null && watchdog !== Thread.currentThread()) {
            watchdog.interrupt()
            runCatching { watchdog.join(500L) }
        }
        dataPort = -1
    }

    /**
     * Starts (or replaces) the single active mirror session. The RTSP handshake calls this before
     * applying `Stream-Time` so a stale IV from a previous sender can never carry over.
     */
    fun ensureStarted(remoteIp: String): Boolean {
        var oldRaw: Socket? = null
        var oldAudio: DatagramSocket? = null
        var notify = false
        synchronized(lock) {
            if (!running.get()) return false
            if (active && activeRemoteIp == remoteIp) return true
            if (active) {
                oldRaw = activeRawSocket
                oldAudio = audioSocket
                activeRawSocket = null
                audioSocket = null
                audioThread = null
            }
            active = true
            activeRemoteIp = remoteIp
            startedAtMs = clockMs()
            lastMediaAtMs = startedAtMs
            frameCount = 0L
            iv = null
            streamTime = null
            currentWidth = 0
            currentHeight = 0
            latestConfig = null
            firstFrameNs = -1L
            lastPtsUs = 0L
            audioRemotePort = 0
            audioSequence = 0
            audioSequenceValid = false
            audioFirstNs = -1L
            audioLastPtsUs = 0L
            receivedAudioPackets = 0L
            notify = true
        }
        runCatching { oldRaw?.close() }
        runCatching { oldAudio?.close() }
        if (notify) {
            callbacks.onMirrorStarted(
                remoteIp,
                defaultWidthProvider(),
                defaultHeightProvider(),
            )
        }
        return true
    }

    fun setStreamTime(value: String?) {
        if (value.isNullOrBlank()) return
        val nextIv = LelinkCrypto.deriveMirrorIv(value)
        synchronized(lock) {
            streamTime = value
            iv = nextIv
        }
    }

    fun endSession() {
        endActive(notify = true)
    }

    /**
     * Stops sending into the shared decoder when another protocol preempts this session.
     * Does not notify session state because the preempting protocol already owns the session.
     */
    fun cancelActive() {
        endActive(notify = false)
    }

    /**
     * Called on the control port after `POST /stream`: responds were already written and the same
     * TCP connection now switches to the 128-byte mirror framing.
     */
    internal fun consumeHijackedRawStream(
        reader: LelinkHttpReader,
        socket: Socket,
        remoteIp: String,
    ) {
        if (!running.get()) return
        ensureStarted(remoteIp)
        attachRawSocket(socket)
        try {
            socket.soTimeout = STREAM_READ_TIMEOUT_MS
            while (running.get() && isRawSocketActive(socket)) {
                val header = reader.readExact(LelinkProtocol.MIRROR_FRAME_HEADER_SIZE) ?: break
                if (!processFrame(header, reader, socket, remoteIp)) break
            }
        } catch (_: SocketTimeoutException) {
            // Sender went silent; end the mirror session below.
        } catch (_: SocketException) {
            // Closed by TEARDOWN / preemption / server stop.
        } catch (_: EOFException) {
            // Sender disconnected.
        } catch (_: IOException) {
            // Treat any read failure as the end of this mirror socket.
        } finally {
            detachRawSocket(socket)
        }
    }

    fun streamInfoPlist(): ByteArray {
        val width: Int
        val height: Int
        synchronized(lock) {
            width = currentWidth.takeIf { it > 0 } ?: defaultWidthProvider().coerceAtLeast(16)
            height = currentHeight.takeIf { it > 0 } ?: defaultHeightProvider().coerceAtLeast(16)
        }
        return com.hinnka.mycasting.protocol.airplay.PlistCodec.encodeXml(
            linkedMapOf(
                "width" to width,
                "height" to height,
                "refreshRate" to LelinkProtocol.MIRROR_REFRESH_RATE,
                "overscanned" to false,
                "streams" to listOf(
                    linkedMapOf(
                        "type" to LelinkProtocol.MIRROR_STREAM_TYPE,
                        "dataPort" to dataPort,
                        "controlPort" to dataPort,
                    ),
                ),
            ),
        )
    }

    /** Opens (once) the UDP audio port echoed in the RTSP audio `Transport` response. */
    fun ensureAudioPort(): Int {
        var createdThread: Thread? = null
        val port: Int
        synchronized(lock) {
            val existing = audioSocket
            if (existing != null && !existing.isClosed) return existing.localPort
            val socket = DatagramSocket(null).apply {
                reuseAddress = true
                runCatching { receiveBufferSize = AUDIO_RECEIVE_BUFFER_BYTES }
                bind(InetSocketAddress(0))
            }
            audioSocket = socket
            port = socket.localPort
            createdThread = Thread({ audioLoop(socket) }, "Lelink-Mirror-Audio-$port").apply {
                isDaemon = true
            }
            audioThread = createdThread
        }
        createdThread?.start()
        return port
    }

    private fun bindServer(bindAddress: InetAddress?, preferredPort: Int): ServerSocket {
        if (preferredPort > 0) {
            try {
                return ServerSocket().apply {
                    reuseAddress = true
                    bind(InetSocketAddress(bindAddress, preferredPort))
                }
            } catch (_: IOException) {
                // Fall through to an ephemeral port.
            }
        }
        return ServerSocket().apply {
            reuseAddress = true
            bind(InetSocketAddress(bindAddress, 0))
        }
    }

    private fun acceptLoop(server: ServerSocket) {
        while (running.get() && !server.isClosed) {
            val socket = try {
                server.accept()
            } catch (_: SocketException) {
                break
            } catch (_: IOException) {
                if (!running.get()) break
                continue
            }
            if (connectionCount.incrementAndGet() > MAX_CONNECTIONS) {
                connectionCount.decrementAndGet()
                runCatching { socket.close() }
                continue
            }
            Thread(
                {
                    try {
                        handleDataConnection(socket)
                    } finally {
                        connectionCount.decrementAndGet()
                    }
                },
                "Lelink-Mirror-Data",
            ).apply {
                isDaemon = true
                start()
            }
        }
    }

    private fun handleDataConnection(socket: Socket) {
        val remoteIp = socket.inetAddress?.hostAddress.orEmpty()
        try {
            socket.tcpNoDelay = true
            socket.keepAlive = true
            runCatching { socket.receiveBufferSize = DATA_RECEIVE_BUFFER_BYTES }
            socket.soTimeout = STREAM_READ_TIMEOUT_MS
            val reader = LelinkHttpReader(
                BufferedInputStream(socket.getInputStream(), DATA_INPUT_BUFFER_BYTES),
            )
            val output = BufferedOutputStream(socket.getOutputStream(), 8 * 1024)
            while (running.get()) {
                val prefix = reader.peek(5) ?: break
                if (LelinkHttpReader.looksLikeHttpRequest(prefix)) {
                    val request = try {
                        reader.readRequest(output)
                    } catch (_: Exception) {
                        break
                    } ?: break
                    if (!handleDataHttpRequest(request, reader, output, socket, remoteIp)) break
                } else {
                    val header = reader.readExact(LelinkProtocol.MIRROR_FRAME_HEADER_SIZE) ?: break
                    if (!processFrame(header, reader, socket, remoteIp)) break
                }
            }
        } catch (_: SocketTimeoutException) {
            // Idle mirror connection.
        } catch (_: SocketException) {
            // Normal close.
        } catch (_: EOFException) {
            // Peer disconnected.
        } catch (_: IOException) {
            // Tear the socket down without affecting the rest of the receiver.
        } finally {
            detachRawSocket(socket)
            runCatching { socket.close() }
        }
    }

    private fun handleDataHttpRequest(
        request: LelinkHttpRequest,
        reader: LelinkHttpReader,
        output: BufferedOutputStream,
        socket: Socket,
        remoteIp: String,
    ): Boolean {
        val method = request.method
        val path = request.path
        runCatching { requestObserver(request, remoteIp) }
        if (method == "POST" && (path == "/stop" || path == "/app_stop_url")) {
            writeLelinkHttpResponse(output, request, emptyLelinkResponse(), keepAlive = true)
            endSession()
            return false
        }
        if (path == "/feedback" || path == "/heartbat" || path == "/lelink-feedback") {
            writeLelinkHttpResponse(output, request, emptyLelinkResponse(), keepAlive = true)
            return true
        }
        if (method != "GET" && method != "HEAD" && method != "POST") {
            writeLelinkHttpResponse(output, request, emptyLelinkResponse(), keepAlive = true)
            return true
        }
        if (path != "/" && !path.startsWith("/stream")) {
            writeLelinkHttpResponse(output, request, emptyLelinkResponse(), keepAlive = true)
            return true
        }

        if (!running.get() || !ensureStarted(remoteIp)) return false
        request.header("stream-time")?.let(::setStreamTime)
        attachRawSocket(socket)
        val response = LelinkHttpResponse(
            contentType = "text/x-apple-plist+xml",
            body = streamInfoPlist(),
            headers = mapOf("Session" to sessionToken),
        )
        writeLelinkHttpResponse(
            output = output,
            request = request,
            response = response,
            keepAlive = true,
            headOnly = method == "HEAD",
        )
        // Old senders switch to raw frames directly after GET /stream.xml on this socket.
        // Newer senders send POST /stream first and then frames; the outer loop handles both.
        if (method == "POST" && path == "/stream") {
            socket.soTimeout = STREAM_READ_TIMEOUT_MS
        }
        return true
    }

    private fun processFrame(
        headerBytes: ByteArray,
        reader: LelinkHttpReader,
        socket: Socket,
        remoteIp: String,
    ): Boolean {
        val header = try {
            LelinkMirrorCodec.parseHeader(headerBytes)
        } catch (_: Exception) {
            return false
        }
        runCatching { frameHeaderObserver(header, headerBytes) }
        if (header.frameLength < 0L || header.frameLength > LelinkProtocol.MAX_MIRROR_FRAME_BYTES) {
            return false
        }
        val frameLength = header.frameLength.toInt()

        // Byte 4 is the payload type in the AirPlay/UxPlay-compatible layout used by real Lebo
        // phone clients, and the low byte of the type in legacy Lelink. Values above 1 are
        // timing/metadata packets: they have a regular length but are not H.264 data.
        if (header.payloadType > 1) {
            return if (frameLength == 0) true else reader.skipExact(frameLength)
        }

        // IMPORTANT: a real Lebo phone sends codec config as payloadType=1 while keeping the
        // legacy fixed marker 262. Classifying by marker first turned that SPS/PPS record into a
        // fake video NAL, so the decoder had no SPS/PPS and the receiver stayed black while the
        // RTSP session and media timestamps looked perfectly healthy.
        val isAvccConfig = header.payloadType == 1 ||
            (header.payloadType == 0 && header.marker == LelinkMirrorCodec.MARKER_CONFIG_AVCC)
        val isLegacyConfig = header.payloadType == 0 &&
            header.marker == LelinkMirrorCodec.MARKER_CONFIG_LEGACY
        val isNormal = header.payloadType == 0 && !isAvccConfig && !isLegacyConfig

        if (isNormal) {
            if (frameLength == 0) return true // heartbeat
            if (!running.get() || !ensureStarted(remoteIp)) return false
            attachRawSocket(socket)
            val rawPayload = readFramedPayload(reader, frameLength) ?: return false

            var currentIv: ByteArray? = null
            var config: ByteArray? = null
            synchronized(lock) {
                currentIv = iv
                config = latestConfig
            }
            val decoded = LelinkMirrorCodec.decodeVideoFrame(
                rawPayload = rawPayload,
                keyFrameFlag = header.keyFrameFlag,
                iv = currentIv,
                // A real HappyCast/AirPlay-style phone leaves byte 127 at zero and sends
                // plaintext IDRs even though it also sends a Stream-Time header. Decrypting
                // every NAL type 5 corrupted those frames (ffmpeg: "non-existing PPS 1").
                // Byte 127 == 1 is the explicit legacy encryption marker.
                decryptKeyFrames = header.encryptionFlag,
            ) ?: return false
            updateDimensions(header.width, header.height)

            val accessUnit = if (decoded.isKeyFrame && config != null &&
                !startsWith(decoded.annexB, config!!)
            ) {
                config!! + decoded.annexB
            } else {
                decoded.annexB
            }
            val ptsUs = markMediaFrameAndNextPts()
            runCatching {
                videoSink.submitVideoAccessUnit(accessUnit, 0, accessUnit.size, ptsUs, false)
            }
            return true
        }

        if (isAvccConfig) {
            if (frameLength <= 0) return true
            if (!running.get() || !ensureStarted(remoteIp)) return false
            attachRawSocket(socket)
            val record = readFramedPayload(reader, frameLength) ?: return false
            val config = LelinkMirrorCodec.configRecordToAnnexB(record) ?: return false
            synchronized(lock) { latestConfig = config }
            runCatching {
                videoSink.submitVideoAccessUnit(config, 0, config.size, 0L, false)
            }
            return true
        }

        if (isLegacyConfig) {
            if (!running.get() || !ensureStarted(remoteIp)) return false
            attachRawSocket(socket)
            val config = readLegacyConfig(reader) ?: return false
            synchronized(lock) { latestConfig = config }
            runCatching {
                videoSink.submitVideoAccessUnit(config, 0, config.size, 0L, false)
            }
            return true
        }

        // Unknown/extension marker: preserve forward compatibility by skipping its payload.
        return if (frameLength == 0) true else reader.skipExact(frameLength)
    }

    private fun readFramedPayload(reader: LelinkHttpReader, frameLength: Int): ByteArray? {
        if (frameLength <= 0) return ByteArray(0)
        var payloadLength = frameLength
        if (frameLength > 4) {
            val prefix = reader.peek(4)
            if (prefix != null) {
                val prefixed = readUInt32Be(prefix)
                if (prefixed == frameLength - 4 || prefixed == frameLength) {
                    if (!reader.skipExact(4)) return null
                    payloadLength = prefixed
                }
            }
        }
        if (payloadLength <= 0 || payloadLength > LelinkProtocol.MAX_MIRROR_FRAME_BYTES) return null
        return reader.readExact(payloadLength)
    }

    private fun readLegacyConfig(reader: LelinkHttpReader): ByteArray? {
        reader.readExact(4) ?: return null // version, profile, compatibility, level
        val marker = reader.readExact(2) ?: return null
        if (marker.size != 2 || (marker[0].toInt() and 0xFF) != 0xFF || (marker[1].toInt() and 0xFF) != 0xE1) {
            return null
        }
        val spsLengthBytes = reader.readExact(2) ?: return null
        val spsLength = ((spsLengthBytes[0].toInt() and 0xFF) shl 8) or (spsLengthBytes[1].toInt() and 0xFF)
        if (spsLength <= 0 || spsLength > LelinkProtocol.MAX_MIRROR_FRAME_BYTES) return null
        val sps = reader.readExact(spsLength) ?: return null
        val ppsCount = (reader.readExact(1) ?: return null)[0].toInt() and 0xFF
        var lastPps: ByteArray? = null
        repeat(ppsCount.coerceAtLeast(1)) {
            val lengthBytes = reader.readExact(2) ?: return null
            val length = ((lengthBytes[0].toInt() and 0xFF) shl 8) or (lengthBytes[1].toInt() and 0xFF)
            if (length <= 0 || length > LelinkProtocol.MAX_MIRROR_FRAME_BYTES) return null
            lastPps = reader.readExact(length) ?: return null
        }
        return LelinkMirrorCodec.buildAnnexBConfig(sps, lastPps ?: return null)
    }

    private fun updateDimensions(width: Int, height: Int) {
        if (width !in 16..4096 || height !in 16..4096) return
        var changed = false
        synchronized(lock) {
            if (active && (currentWidth != width || currentHeight != height)) {
                currentWidth = width
                currentHeight = height
                changed = true
            }
        }
        if (changed) callbacks.onMirrorDimensionsChanged(width, height)
    }

    private fun markMediaFrameAndNextPts(): Long {
        val nowNs = System.nanoTime()
        synchronized(lock) {
            if (firstFrameNs < 0L) firstFrameNs = nowNs
            var pts = (nowNs - firstFrameNs) / 1000L
            if (pts <= lastPtsUs) pts = lastPtsUs + 1L
            lastPtsUs = pts
            frameCount++
            lastMediaAtMs = clockMs()
            return pts
        }
    }

    private fun attachRawSocket(socket: Socket) {
        var old: Socket? = null
        synchronized(lock) {
            if (!active) return
            if (activeRawSocket !== socket) {
                old = activeRawSocket
                activeRawSocket = socket
            }
        }
        if (old != null && old !== socket) runCatching { old.close() }
    }

    private fun isRawSocketActive(socket: Socket): Boolean = synchronized(lock) {
        active && activeRawSocket === socket
    }

    private fun detachRawSocket(socket: Socket) {
        val resources = synchronized(lock) {
            if (!active || activeRawSocket !== socket) null else endActiveLocked()
        }
        if (resources != null) {
            resources.close()
            callbacks.onMirrorStopped()
        }
    }

    private fun endActive(notify: Boolean) {
        val resources = synchronized(lock) { endActiveLocked() } ?: return
        resources.close()
        if (notify) callbacks.onMirrorStopped()
    }

    /** Must be called while holding [lock]. Returns sockets to close after releasing the lock. */
    private fun endActiveLocked(): ActiveResources? {
        if (!active) return null
        active = false
        val resources = ActiveResources(activeRawSocket, audioSocket)
        activeRawSocket = null
        audioSocket = null
        audioThread = null
        activeRemoteIp = ""
        iv = null
        streamTime = null
        currentWidth = 0
        currentHeight = 0
        latestConfig = null
        frameCount = 0L
        firstFrameNs = -1L
        lastPtsUs = 0L
        audioRemotePort = 0
        audioSequenceValid = false
        audioFirstNs = -1L
        audioLastPtsUs = 0L
        return resources
    }

    private data class ActiveResources(val rawSocket: Socket?, val audioSocket: DatagramSocket?) {
        fun close() {
            runCatching { rawSocket?.close() }
            runCatching { audioSocket?.close() }
        }
    }

    private fun watchdogLoop() {
        while (running.get()) {
            try {
                Thread.sleep(WATCHDOG_INTERVAL_MS)
            } catch (_: InterruptedException) {
                break
            }
            val now = clockMs()
            val shouldEnd = synchronized(lock) {
                if (!active) {
                    false
                } else if (frameCount == 0L) {
                    now - startedAtMs > NO_FRAMES_TIMEOUT_MS
                } else {
                    now - lastMediaAtMs > FRAME_TIMEOUT_MS
                }
            }
            if (shouldEnd) endActive(notify = true)
        }
    }

    private fun audioLoop(socket: DatagramSocket) {
        val buffer = ByteArray(4096)
        runCatching { socket.soTimeout = 1000 }
        while (running.get() && !socket.isClosed) {
            val packet = DatagramPacket(buffer, buffer.size)
            try {
                socket.receive(packet)
            } catch (_: SocketTimeoutException) {
                continue
            } catch (_: Exception) {
                break
            }
            val rtp = LelinkMirrorCodec.parseAudioRtp(packet.data, packet.length) ?: continue
            val remoteIp = packet.address?.hostAddress.orEmpty()
            val nowNs = System.nanoTime()
            var ptsUs = 0L
            val accepted = synchronized(lock) {
                if (!active || audioSocket !== socket || remoteIp != activeRemoteIp) {
                    false
                } else if (audioRemotePort != 0 && audioRemotePort != packet.port) {
                    false
                } else {
                    if (audioSequenceValid) {
                        val delta = (rtp.sequenceNumber - audioSequence) and 0xFFFF
                        if (delta == 0 || delta >= 0x8000) return@synchronized false
                    }
                    audioRemotePort = packet.port
                    audioSequence = rtp.sequenceNumber
                    audioSequenceValid = true
                    if (audioFirstNs < 0L) audioFirstNs = nowNs
                    ptsUs = (nowNs - audioFirstNs) / 1000L
                    if (ptsUs <= audioLastPtsUs) ptsUs = audioLastPtsUs + 1L
                    audioLastPtsUs = ptsUs
                    receivedAudioPackets++
                    true
                }
            }
            if (!accepted) continue
            val sink = audioSink ?: continue
            runCatching { sink.submitCompressedAudio(rtp.payload, 0, rtp.payload.size, ptsUs) }
        }
    }

    private fun startsWith(data: ByteArray, prefix: ByteArray): Boolean {
        if (data.size < prefix.size) return false
        for (index in prefix.indices) {
            if (data[index] != prefix[index]) return false
        }
        return true
    }

    private fun readUInt32Be(data: ByteArray): Int =
        ((data[0].toInt() and 0xFF) shl 24) or
            ((data[1].toInt() and 0xFF) shl 16) or
            ((data[2].toInt() and 0xFF) shl 8) or
            (data[3].toInt() and 0xFF)

    companion object {
        private const val MAX_CONNECTIONS = 8
        private const val DATA_INPUT_BUFFER_BYTES = 64 * 1024
        private const val DATA_RECEIVE_BUFFER_BYTES = 1024 * 1024
        private const val AUDIO_RECEIVE_BUFFER_BYTES = 256 * 1024
        private const val STREAM_READ_TIMEOUT_MS = 20_000
        private const val WATCHDOG_INTERVAL_MS = 2_000L
        private const val NO_FRAMES_TIMEOUT_MS = 30_000L
        private const val FRAME_TIMEOUT_MS = 20_000L
    }
}
