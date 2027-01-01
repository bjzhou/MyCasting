package com.hinnka.mycasting.sender.stream

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.Closeable
import java.io.IOException
import java.net.InetSocketAddress
import java.net.Socket
import java.net.SocketTimeoutException
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/**
 * Low-latency TCP client for the MyCasting LAN Mirror v1 wire protocol.
 *
 * Handles:
 * - TCP socket setup (`TCP_NODELAY = true`, `SO_KEEPALIVE = true`, 256 KiB buffers)
 * - `HELLO` -> `HELLO_ACK` handshake
 * - Serialized writes for `VIDEO_CONFIG`, `VIDEO_IDR`, `VIDEO_FRAME`, `PING`, `STOP`
 * - Dedicated reader coroutine for `REQUEST_IDR`, `PONG`, and `STOP`
 * - Periodic `PING` keepalive + RTT calculation + silent link-loss detection
 */
class LanMirrorClient(
    private val clockMs: () -> Long = System::currentTimeMillis
) : Closeable {

    private var socket: Socket? = null
    private var input: BufferedInputStream? = null
    private var output: BufferedOutputStream? = null

    private val writeLock = Any()
    private val closed = AtomicBoolean(false)
    private val lastInboundMs = AtomicLong(0L)

    @Volatile
    private var readerJob: Job? = null

    @Volatile
    private var pingJob: Job? = null

    @Throws(IOException::class)
    fun connectAndHandshake(
        host: String,
        port: Int,
        hello: HelloRequest,
        connectTimeoutMs: Int = LanMirrorProtocol.HANDSHAKE_TIMEOUT_MS
    ): HelloAck {
        val tcpSocket = Socket()
        try {
            tcpSocket.tcpNoDelay = true
            tcpSocket.keepAlive = true
            tcpSocket.sendBufferSize = LanMirrorProtocol.SOCKET_BUFFER_BYTES
            tcpSocket.receiveBufferSize = LanMirrorProtocol.SOCKET_BUFFER_BYTES
            tcpSocket.connect(InetSocketAddress(host, port), connectTimeoutMs)
            tcpSocket.soTimeout = LanMirrorProtocol.HANDSHAKE_TIMEOUT_MS

            val inStream = BufferedInputStream(tcpSocket.getInputStream(), 65_536)
            val outStream = BufferedOutputStream(tcpSocket.getOutputStream(), 65_536)

            socket = tcpSocket
            input = inStream
            output = outStream
            closed.set(false)
            lastInboundMs.set(clockMs())

            sendHello(hello)

            val response = LanMirrorFrameCodec.readFrame(inStream)
                ?: throw LanMirrorProtocolException("Connection closed before HELLO_ACK")
            if (response.type != LanMirrorProtocol.TYPE_HELLO_ACK) {
                throw LanMirrorProtocolException("Expected HELLO_ACK (0x02), got 0x${response.type.toString(16)}")
            }

            val ack = LanMirrorFrameCodec.decodeHelloAck(response.payload)
            if (!ack.accepted) {
                val reason = ack.reason ?: "TV rejected session"
                close()
                throw LanMirrorProtocolException(reason)
            }

            tcpSocket.soTimeout = LanMirrorProtocol.STREAM_READ_TIMEOUT_MS
            lastInboundMs.set(clockMs())
            return ack
        } catch (t: Throwable) {
            closeQuietly(tcpSocket)
            socket = null
            input = null
            output = null
            closed.set(true)
            throw t
        }
    }

    @Throws(IOException::class)
    fun sendHello(hello: HelloRequest) {
        val payload = LanMirrorFrameCodec.encodeHello(hello)
        writePacket(
            type = LanMirrorProtocol.TYPE_HELLO,
            ptsUs = 0L,
            payload = payload
        )
    }

    @Throws(IOException::class)
    fun sendVideoConfig(configBytes: ByteArray) {
        writePacket(
            type = LanMirrorProtocol.TYPE_VIDEO_CONFIG,
            ptsUs = 0L,
            payload = configBytes
        )
    }

    @Throws(IOException::class)
    fun sendVideoFrame(
        accessUnit: ByteArray,
        ptsUs: Long,
        isKeyFrame: Boolean
    ) {
        val frameType = if (isKeyFrame) {
            LanMirrorProtocol.TYPE_VIDEO_IDR
        } else {
            LanMirrorProtocol.TYPE_VIDEO_FRAME
        }
        writePacket(
            type = frameType,
            ptsUs = ptsUs,
            payload = accessUnit
        )
    }

    @Throws(IOException::class)
    fun sendAudioPcm(
        pcmData: ByteArray,
        length: Int = pcmData.size,
        ptsUs: Long = 0L
    ) {
        if (length <= 0) return
        writePacket(
            type = LanMirrorProtocol.TYPE_AUDIO_PCM,
            ptsUs = ptsUs,
            payload = pcmData,
            payloadLength = length
        )
    }

    @Throws(IOException::class)
    fun sendPing(nowMs: Long = clockMs()) {
        writePacket(
            type = LanMirrorProtocol.TYPE_PING,
            ptsUs = nowMs,
            payload = LanMirrorFrame.EMPTY_PAYLOAD
        )
    }

    fun sendStopBestEffort() {
        if (closed.get()) return
        try {
            writePacket(
                type = LanMirrorProtocol.TYPE_STOP,
                ptsUs = 0L,
                payload = LanMirrorFrame.EMPTY_PAYLOAD
            )
        } catch (_: Throwable) {
            // Best effort during teardown
        }
    }

    fun startSessionLoops(
        scope: CoroutineScope,
        pingIntervalMs: Long = LanMirrorProtocol.PING_INTERVAL_MS,
        pongTimeoutMs: Long = LanMirrorProtocol.PONG_TIMEOUT_MS,
        onRequestIdr: () -> Unit,
        onPong: (rttMs: Long) -> Unit,
        onRemoteStop: () -> Unit,
        onError: (Throwable) -> Unit,
        onHelloAck: ((HelloAck) -> Unit)? = null
    ) {
        val inStream = input ?: return
        lastInboundMs.set(clockMs())

        readerJob = scope.launch(Dispatchers.IO) {
            try {
                while (isActive && !closed.get()) {
                    val frame = try {
                        LanMirrorFrameCodec.readFrame(inStream)
                    } catch (_: SocketTimeoutException) {
                        val elapsed = clockMs() - lastInboundMs.get()
                        if (elapsed > pongTimeoutMs) {
                            throw IOException("TV heartbeat timed out (${elapsed}ms)")
                        }
                        continue
                    }

                    if (frame == null) {
                        if (!closed.get()) {
                            onRemoteStop()
                        }
                        break
                    }

                    lastInboundMs.set(clockMs())
                    when (frame.type) {
                        LanMirrorProtocol.TYPE_REQUEST_IDR -> onRequestIdr()
                        LanMirrorProtocol.TYPE_HELLO_ACK -> {
                            val ack = LanMirrorFrameCodec.decodeHelloAck(frame.payload)
                            onHelloAck?.invoke(ack)
                        }
                        LanMirrorProtocol.TYPE_PONG -> {
                            val rtt = (clockMs() - frame.ptsUs).coerceAtLeast(0L)
                            onPong(rtt)
                        }
                        LanMirrorProtocol.TYPE_STOP -> {
                            onRemoteStop()
                            break
                        }
                        LanMirrorProtocol.TYPE_PING -> {
                            try {
                                writePacket(
                                    type = LanMirrorProtocol.TYPE_PONG,
                                    ptsUs = frame.ptsUs,
                                    payload = LanMirrorFrame.EMPTY_PAYLOAD
                                )
                            } catch (_: IOException) {
                                // Will be handled by reader/ping error path
                            }
                        }
                        else -> {
                            // Ignore unexpected known types cleanly
                        }
                    }
                }
            } catch (t: Throwable) {
                if (!closed.get() && isActive) {
                    onError(t)
                }
            }
        }

        pingJob = scope.launch(Dispatchers.IO) {
            while (isActive && !closed.get()) {
                delay(pingIntervalMs)
                if (closed.get() || !isActive) break
                val silenceMs = clockMs() - lastInboundMs.get()
                if (silenceMs > pongTimeoutMs) {
                    onError(IOException("Connection lost (no PONG for ${silenceMs}ms)"))
                    break
                }
                try {
                    sendPing(clockMs())
                } catch (t: Throwable) {
                    if (!closed.get() && isActive) {
                        onError(t)
                    }
                    break
                }
            }
        }
    }

    val isClosed: Boolean
        get() = closed.get()

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        pingJob?.cancel()
        pingJob = null
        readerJob?.cancel()
        readerJob = null
        closeQuietly(socket)
        socket = null
        input = null
        output = null
    }

    @Throws(IOException::class)
    private fun writePacket(
        type: Int,
        ptsUs: Long,
        payload: ByteArray,
        payloadLength: Int = payload.size
    ) {
        synchronized(writeLock) {
            if (closed.get()) {
                throw IOException("LanMirrorClient is closed")
            }
            val out = output ?: throw IOException("Not connected")
            LanMirrorFrameCodec.writeFrame(
                output = out,
                type = type,
                ptsUs = ptsUs,
                payload = payload,
                payloadOffset = 0,
                payloadLength = payloadLength
            )
        }
    }

    private fun closeQuietly(target: Socket?) {
        if (target == null) return
        try {
            target.close()
        } catch (_: Throwable) {
        }
    }
}
