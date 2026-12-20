package com.hinnka.mycasting.core.media

import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaCodecList
import android.media.MediaFormat
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.Process
import android.os.SystemClock
import android.util.Log
import android.view.Surface
import com.hinnka.mycasting.core.model.StreamStats
import com.hinnka.mycasting.core.model.VideoCodec
import java.nio.ByteBuffer
import java.util.ArrayDeque
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/**
 * Asynchronous, zero-copy hardware MediaCodec video decoder (H.264 / HEVC) bound directly to a
 * SurfaceView Surface for Miracast and AirPlay screen mirroring on low-to-mid-end TV/projector SoCs.
 *
 * Key optimizations:
 * - Dedicated urgent-display HandlerThread to avoid UI/network jitter
 * - Lock-free codec teardown (MediaCodec.stop()/release() NEVER called while holding [lock])
 * - Low-latency flags on API 30+, KEY_PRIORITY = 0, vendor fallback with safe retry
 * - Vendor SoC hardware codec ranking with automatic software fallback on error/stall
 * - Annex-B SPS/PPS/VPS caching (HEVC combined csd-0, H.264 csd-0/csd-1) and IDR recovery
 * - Bounded pooled input queue with smart P/B frame dropping under backpressure
 */
class LowLatencyVideoDecoder(
    private val bufferPool: ByteBufferPool = ByteBufferPool(),
    private val onVideoSizeChanged: ((width: Int, height: Int) -> Unit)? = null,
    private val onStatsUpdated: ((StreamStats) -> Unit)? = null,
    private val onKeyFrameRequested: (() -> Unit)? = null,
) {

    private data class QueuedFrame(
        val pooledBuffer: ByteBufferPool.PooledBuffer,
        val length: Int,
        val ptsUs: Long,
        val flags: Int,
        val isKeyFrame: Boolean,
        val isConfig: Boolean,
        val enqueuedAtMs: Long,
    )

    private data class RestartSnapshot(
        val generation: Long,
        val oldCodec: MediaCodec?,
        val targetSurface: Surface?,
        val handler: Handler?,
        val codecType: VideoCodec,
        val width: Int,
        val height: Int,
        val preferHw: Boolean,
        val lowLatency: Boolean,
        val vps: ByteArray?,
        val sps: ByteArray?,
        val pps: ByteArray?,
    )

    private val lock = Any()
    private val codecCreateLock = Any()
    private var codecThread: HandlerThread? = null
    private var codecHandler: Handler? = null

    private var mediaCodec: MediaCodec? = null
    private var codecGeneration: Long = 0L
    private var activeCodecName: String = ""
    private var isHardwareAccelerated: Boolean = true

    private var surface: Surface? = null
    private var videoCodec: VideoCodec = VideoCodec.H264
    private var configuredWidth: Int = 1920
    private var configuredHeight: Int = 1080
    private var configuredFps: Int = 30
    private var preferHardware: Boolean = true
    private var lowLatencyMode: Boolean = true

    private val started = AtomicBoolean(false)
    private var waitingForKeyFrame: Boolean = true
    private var csdInjected: Boolean = false
    private var lastKeyFrameRequestMs: Long = 0L

    // Cached codec config NALs in Annex-B format (SPS/PPS for H.264, VPS/SPS/PPS for HEVC)
    private var cachedSps: ByteArray? = null
    private var cachedPps: ByteArray? = null
    private var cachedVps: ByteArray? = null

    // Queues guarded by [lock]
    private val inputBufferIndices = ArrayDeque<Int>()
    private val pendingFrames = ArrayDeque<QueuedFrame>()

    // Telemetry & stall watchdog
    private val totalFrames = AtomicLong(0L)
    private val droppedFrames = AtomicLong(0L)
    private var queuedInputCount = 0L
    private var renderedOutputCount = 0L
    private var lastOutputAtMs = 0L
    private var consecutiveHwStalls = 0
    private var windowFrames = 0L
    private var windowBytes = 0L
    private var windowStartMs = 0L
    private var lastLatencyMs = 0L
    private var reportedWidth = 0
    private var reportedHeight = 0

    // Map ptsUs -> enqueue monotonic ms for decode latency tracking
    private val ptsEnqueueMap = LinkedHashMap<Long, Long>(32)

    fun configure(
        codec: VideoCodec,
        width: Int,
        height: Int,
        fps: Int = 30,
        preferHardware: Boolean = true,
        lowLatencyMode: Boolean = true,
    ) {
        val shouldRestart: Boolean
        synchronized(lock) {
            val changed = this.videoCodec != codec ||
                this.configuredWidth != width ||
                this.configuredHeight != height ||
                this.preferHardware != preferHardware ||
                this.lowLatencyMode != lowLatencyMode

            this.videoCodec = codec
            this.configuredWidth = width.coerceAtLeast(16)
            this.configuredHeight = height.coerceAtLeast(16)
            this.configuredFps = fps.coerceIn(15, 60)
            this.preferHardware = preferHardware
            this.lowLatencyMode = lowLatencyMode

            if (changed) {
                cachedSps = null
                cachedPps = null
                cachedVps = null
                consecutiveHwStalls = 0
            }
            shouldRestart = changed && surface != null && started.get()
        }
        if (shouldRestart) {
            restartCodec()
        }
    }

    fun attachSurface(newSurface: Surface) {
        val shouldRestart: Boolean
        synchronized(lock) {
            if (surface === newSurface && mediaCodec != null) return
            surface = newSurface
            if (!started.get()) {
                started.set(true)
                ensureThreadLocked()
                windowStartMs = SystemClock.elapsedRealtime()
            }
            shouldRestart = true
        }
        if (shouldRestart) {
            restartCodec()
        }
    }

    fun detachSurface(targetSurface: Surface? = null) {
        val oldCodec: MediaCodec?
        synchronized(lock) {
            if (targetSurface != null && surface !== targetSurface) return
            surface = null
            codecGeneration++
            oldCodec = detachCodecLocked()
            clearPendingFramesLocked()
            inputBufferIndices.clear()
            waitingForKeyFrame = true
            csdInjected = false
        }
        // Release MediaCodec OUTSIDE [lock] to prevent AB-BA deadlock with MediaCodec callbacks
        releaseCodecSafely(oldCodec)
    }

    fun start() {
        val hasSurface: Boolean
        synchronized(lock) {
            if (started.getAndSet(true)) return
            ensureThreadLocked()
            windowStartMs = SystemClock.elapsedRealtime()
            hasSurface = surface != null
        }
        if (hasSurface) {
            restartCodec()
        }
    }

    fun stop() {
        val oldCodec: MediaCodec?
        val threadToStop: HandlerThread?
        synchronized(lock) {
            started.set(false)
            codecGeneration++
            oldCodec = detachCodecLocked()
            clearPendingFramesLocked()
            inputBufferIndices.clear()
            ptsEnqueueMap.clear()
            cachedSps = null
            cachedPps = null
            cachedVps = null
            waitingForKeyFrame = true
            csdInjected = false
            consecutiveHwStalls = 0
            queuedInputCount = 0L
            renderedOutputCount = 0L
            lastOutputAtMs = 0L
            totalFrames.set(0L)
            droppedFrames.set(0L)
            threadToStop = codecThread
            codecThread = null
            codecHandler = null
        }
        // Release MediaCodec first outside [lock], then quit the callback thread
        releaseCodecSafely(oldCodec)
        threadToStop?.quitSafely()
    }

    /**
     * Submits a compressed video access unit.
     * @param isAvcc true if [data] uses 4-byte length-prefixed AVCC/HVCC NAL units (e.g. AirPlay);
     *               false if [data] is already Annex-B start-code delimited (e.g. Miracast/MPEG-TS).
     */
    fun submitAccessUnit(
        data: ByteArray,
        offset: Int = 0,
        length: Int = data.size - offset,
        ptsUs: Long,
        isAvcc: Boolean = false,
    ) {
        if (length <= 0 || offset < 0 || offset + length > data.size) return
        if (!started.get()) return

        val annexB = if (isAvcc) {
            convertAvccToAnnexB(data, offset, length)
        } else {
            null
        }
        val srcArray = annexB ?: data
        val srcOffset = if (annexB != null) 0 else offset
        val srcLength = if (annexB != null) annexB.size else length

        val analysis = inspectAnnexB(srcArray, srcOffset, srcLength, videoCodec)
        var triggerStallRecovery = false

        synchronized(lock) {
            if (!started.get()) return

            if (analysis.vps != null) cachedVps = analysis.vps
            if (analysis.sps != null) cachedSps = analysis.sps
            if (analysis.pps != null) cachedPps = analysis.pps

            // If Surface isn't attached yet, retain CSD only and drop media frames cleanly.
            if (mediaCodec == null || surface == null) {
                if (!analysis.isConfigOnly) {
                    droppedFrames.incrementAndGet()
                }
                return
            }

            // Inject cached CSD before the first keyframe when needed.
            if (!csdInjected && !analysis.containsConfig) {
                val csd = buildCombinedCsdLocked()
                if (csd != null) {
                    enqueueFrameLocked(
                        data = csd,
                        offset = 0,
                        length = csd.size,
                        ptsUs = 0L,
                        flags = MediaCodec.BUFFER_FLAG_CODEC_CONFIG,
                        isKeyFrame = false,
                        isConfig = true,
                    )
                    csdInjected = true
                }
            } else if (analysis.containsConfig) {
                csdInjected = true
            }

            if (analysis.isConfigOnly) {
                enqueueFrameLocked(
                    data = srcArray,
                    offset = srcOffset,
                    length = srcLength,
                    ptsUs = 0L,
                    flags = MediaCodec.BUFFER_FLAG_CODEC_CONFIG,
                    isKeyFrame = false,
                    isConfig = true,
                )
                drainInputQueueLocked()
                return
            }

            if (waitingForKeyFrame) {
                if (!analysis.isKeyFrame) {
                    droppedFrames.incrementAndGet()
                    maybeRequestKeyFrameLocked()
                    return
                }
                waitingForKeyFrame = false
            }

            val flags = if (analysis.isKeyFrame) MediaCodec.BUFFER_FLAG_KEY_FRAME else 0
            enqueueFrameLocked(
                data = srcArray,
                offset = srcOffset,
                length = srcLength,
                ptsUs = ptsUs,
                flags = flags,
                isKeyFrame = analysis.isKeyFrame,
                isConfig = false,
            )
            windowBytes += srcLength
            drainInputQueueLocked()
            triggerStallRecovery = checkDecoderStallDetectedLocked()
        }

        if (triggerStallRecovery) {
            restartCodec()
            synchronized(lock) { maybeRequestKeyFrameLocked() }
        }
    }

    private fun ensureThreadLocked() {
        if (codecThread == null) {
            val thread = HandlerThread("MyCasting-VideoDecoder", Process.THREAD_PRIORITY_URGENT_DISPLAY)
            thread.start()
            codecThread = thread
            codecHandler = Handler(thread.looper)
        }
    }

    /**
     * Tears down the previous codec and creates/starts a fresh codec strictly outside [lock]
     * to guarantee zero AB-BA deadlocks with MediaCodec callback dispatch.
     */
    private fun restartCodec() {
        synchronized(codecCreateLock) {
            val snap: RestartSnapshot = synchronized(lock) {
                val old = detachCodecLocked()
                clearPendingFramesLocked()
                inputBufferIndices.clear()
                ptsEnqueueMap.clear()
                waitingForKeyFrame = true
                csdInjected = false
                if (started.get()) {
                    ensureThreadLocked()
                }
                val gen = ++codecGeneration
                RestartSnapshot(
                    generation = gen,
                    oldCodec = old,
                    targetSurface = if (started.get()) surface else null,
                    handler = codecHandler,
                    codecType = videoCodec,
                    width = configuredWidth,
                    height = configuredHeight,
                    preferHw = preferHardware,
                    lowLatency = lowLatencyMode,
                    vps = cachedVps,
                    sps = cachedSps,
                    pps = cachedPps,
                )
            }

            releaseCodecSafely(snap.oldCodec)

            val targetSurface = snap.targetSurface ?: return
            val handler = snap.handler ?: return
            val mime = snap.codecType.mimeType

            val candidates = selectDecoderCandidates(mime, snap.preferHw)
            for ((codecName, hwAccel, caps) in candidates) {
                val created = tryCreateAndStartCodec(codecName, hwAccel, caps, mime, targetSurface, handler, snap)
                if (created != null) {
                    installNewCodecOrRelease(created.first, created.second, hwAccel, snap)
                    return
                }
            }

            // Last-resort platform default decoder
            val fallback = tryCreateAndStartCodec(null, false, null, mime, targetSurface, handler, snap)
            if (fallback != null) {
                installNewCodecOrRelease(fallback.first, fallback.second, false, snap)
            }
        }
    }

    private fun installNewCodecOrRelease(
        newCodec: MediaCodec,
        codecName: String,
        hwAccel: Boolean,
        snap: RestartSnapshot,
    ) {
        var shouldDiscard = false
        synchronized(lock) {
            if (!started.get() || codecGeneration != snap.generation || surface !== snap.targetSurface) {
                shouldDiscard = true
            } else {
                mediaCodec = newCodec
                activeCodecName = codecName
                isHardwareAccelerated = hwAccel
                queuedInputCount = 0L
                renderedOutputCount = 0L
                lastOutputAtMs = SystemClock.elapsedRealtime()
                reportedWidth = snap.width
                reportedHeight = snap.height
            }
        }
        if (shouldDiscard) {
            releaseCodecSafely(newCodec)
        } else {
            Log.i(
                TAG,
                "Started video decoder: $codecName (hw=$hwAccel, ${snap.width}x${snap.height}, lowLatency=${snap.lowLatency})",
            )
        }
    }

    private fun tryCreateAndStartCodec(
        codecName: String?,
        hwAccel: Boolean,
        caps: MediaCodecInfo.CodecCapabilities?,
        mime: String,
        targetSurface: Surface,
        handler: Handler,
        snap: RestartSnapshot,
    ): Pair<MediaCodec, String>? {
        var codec: MediaCodec? = null
        return try {
            codec = if (codecName != null) {
                MediaCodec.createByCodecName(codecName)
            } else {
                MediaCodec.createDecoderByType(mime)
            }

            codec.setCallback(createCallback(), handler)

            val configured = configureWithFallback(codec, caps, mime, targetSurface, handler, snap)
            if (!configured) {
                codec.release()
                return null
            }

            codec.start()
            val resolvedName = codecName ?: codec.name
            codec to resolvedName
        } catch (e: Exception) {
            Log.w(TAG, "Failed to initialize video decoder ${codecName ?: "default"} (hw=$hwAccel)", e)
            runCatching { codec?.release() }
            null
        }
    }

    private fun configureWithFallback(
        codec: MediaCodec,
        caps: MediaCodecInfo.CodecCapabilities?,
        mime: String,
        targetSurface: Surface,
        handler: Handler,
        snap: RestartSnapshot,
    ): Boolean {
        // Attempt 1: full low-latency format hints
        val primaryFormat = buildMediaFormat(mime, caps, snap, includeLowLatencyHints = snap.lowLatency)
        try {
            codec.configure(primaryFormat, targetSurface, null, 0)
            return true
        } catch (e: Exception) {
            Log.w(TAG, "Primary MediaCodec.configure failed; retrying minimal format", e)
        }

        // Attempt 2: minimal safe format for strict/legacy TV SoC OMX decoders
        return try {
            codec.reset()
            codec.setCallback(createCallback(), handler)
            val safeFormat = buildMediaFormat(mime, caps, snap, includeLowLatencyHints = false)
            codec.configure(safeFormat, targetSurface, null, 0)
            true
        } catch (e: Exception) {
            Log.w(TAG, "Minimal MediaCodec.configure also failed", e)
            false
        }
    }

    private fun buildMediaFormat(
        mime: String,
        caps: MediaCodecInfo.CodecCapabilities?,
        snap: RestartSnapshot,
        includeLowLatencyHints: Boolean,
    ): MediaFormat {
        val format = MediaFormat.createVideoFormat(mime, snap.width, snap.height)
        // Cap KEY_MAX_INPUT_SIZE to avoid excessive CMA/ION allocation on 4K streams for 1-2 GB TV boxes
        val maxInputBytes = (snap.width * snap.height / 2).coerceIn(MIN_INPUT_BUFFER_BYTES, MAX_INPUT_BUFFER_BYTES)
        format.setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, maxInputBytes)

        if (includeLowLatencyHints) {
            format.setInteger(MediaFormat.KEY_PRIORITY, 0) // Realtime priority
            format.setInteger(MediaFormat.KEY_OPERATING_RATE, Short.MAX_VALUE.toInt())
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                val supportsLowLatency = caps?.isFeatureSupported(
                    MediaCodecInfo.CodecCapabilities.FEATURE_LowLatency,
                ) ?: true
                if (supportsLowLatency) {
                    format.setInteger(MediaFormat.KEY_LOW_LATENCY, 1)
                }
            } else {
                // Vendor low-latency hint for Android 7-10 TV/projector SoCs (retried without hints if rejected)
                format.setInteger("vendor.low-latency.enable", 1)
            }
        }

        // Supply cached CSD matching Android MediaCodec conventions per codec
        when (snap.codecType) {
            VideoCodec.HEVC -> {
                val combined = concatByteArrays(snap.vps, snap.sps, snap.pps)
                if (combined != null) {
                    format.setByteBuffer("csd-0", ByteBuffer.wrap(combined))
                }
            }
            VideoCodec.H264 -> {
                snap.sps?.let { format.setByteBuffer("csd-0", ByteBuffer.wrap(it)) }
                snap.pps?.let { format.setByteBuffer("csd-1", ByteBuffer.wrap(it)) }
            }
        }

        return format
    }

    private fun createCallback(): MediaCodec.Callback = object : MediaCodec.Callback() {
        override fun onInputBufferAvailable(codec: MediaCodec, index: Int) {
            synchronized(lock) {
                if (codec !== mediaCodec) return
                inputBufferIndices.addLast(index)
                drainInputQueueLocked()
            }
        }

        override fun onOutputBufferAvailable(
            codec: MediaCodec,
            index: Int,
            info: MediaCodec.BufferInfo,
        ) {
            synchronized(lock) {
                if (codec !== mediaCodec) return
                val nowMs = SystemClock.elapsedRealtime()
                val enqueuedAt = ptsEnqueueMap.remove(info.presentationTimeUs)
                if (enqueuedAt != null) {
                    lastLatencyMs = (nowMs - enqueuedAt).coerceAtLeast(0L)
                }

                // Under severe decode backlog in low-latency mode, drop stale frame rather than showing laggy video
                val shouldDrop = lowLatencyMode &&
                    pendingFrames.size >= MAX_QUEUE_LOW_LATENCY &&
                    lastLatencyMs > MAX_STALE_FRAME_LATENCY_MS

                try {
                    if (shouldDrop) {
                        codec.releaseOutputBuffer(index, false)
                        droppedFrames.incrementAndGet()
                    } else if (lowLatencyMode) {
                        codec.releaseOutputBuffer(index, System.nanoTime())
                        totalFrames.incrementAndGet()
                        windowFrames++
                    } else {
                        codec.releaseOutputBuffer(index, true)
                        totalFrames.incrementAndGet()
                        windowFrames++
                    }
                    renderedOutputCount++
                    lastOutputAtMs = nowMs
                    consecutiveHwStalls = 0
                } catch (e: IllegalStateException) {
                    Log.w(TAG, "Output buffer release failed", e)
                }

                maybePublishStatsLocked(nowMs)
            }
        }

        override fun onError(codec: MediaCodec, e: MediaCodec.CodecException) {
            Log.e(TAG, "MediaCodec error (recoverable=${e.isRecoverable}, transient=${e.isTransient})", e)
            var shouldRecover = false
            synchronized(lock) {
                if (codec !== mediaCodec) return
                if (!e.isTransient) {
                    if (preferHardware && isHardwareAccelerated) {
                        preferHardware = false
                    }
                    shouldRecover = true
                }
            }
            if (shouldRecover) {
                restartCodec()
                synchronized(lock) { maybeRequestKeyFrameLocked() }
            }
        }

        override fun onOutputFormatChanged(codec: MediaCodec, format: MediaFormat) {
            val width = extractCroppedWidth(format)
            val height = extractCroppedHeight(format)
            if (width > 0 && height > 0) {
                synchronized(lock) {
                    reportedWidth = width
                    reportedHeight = height
                }
                onVideoSizeChanged?.invoke(width, height)
            }
        }
    }

    private fun enqueueFrameLocked(
        data: ByteArray,
        offset: Int,
        length: Int,
        ptsUs: Long,
        flags: Int,
        isKeyFrame: Boolean,
        isConfig: Boolean,
    ) {
        val maxQueue = if (lowLatencyMode) MAX_QUEUE_LOW_LATENCY else MAX_QUEUE_NORMAL

        if (!isConfig && pendingFrames.size >= maxQueue) {
            // Smart frame drop: evict oldest non-config, non-keyframe frame first.
            val iterator = pendingFrames.iterator()
            var evicted = false
            while (iterator.hasNext()) {
                val frame = iterator.next()
                if (!frame.isConfig && !frame.isKeyFrame) {
                    iterator.remove()
                    frame.pooledBuffer.release()
                    droppedFrames.incrementAndGet()
                    evicted = true
                    break
                }
            }
            if (!evicted) {
                val iter2 = pendingFrames.iterator()
                while (iter2.hasNext()) {
                    val frame = iter2.next()
                    if (!frame.isConfig) {
                        iter2.remove()
                        frame.pooledBuffer.release()
                        droppedFrames.incrementAndGet()
                        break
                    }
                }
            }
        }

        val pooled = bufferPool.acquire(length)
        pooled.buffer.clear()
        pooled.buffer.put(data, offset, length)
        pooled.buffer.flip()

        pendingFrames.addLast(
            QueuedFrame(
                pooledBuffer = pooled,
                length = length,
                ptsUs = ptsUs,
                flags = flags,
                isKeyFrame = isKeyFrame,
                isConfig = isConfig,
                enqueuedAtMs = SystemClock.elapsedRealtime(),
            ),
        )
    }

    private fun drainInputQueueLocked() {
        val codec = mediaCodec ?: return
        while (inputBufferIndices.isNotEmpty() && pendingFrames.isNotEmpty()) {
            val index = inputBufferIndices.removeFirst()
            val frame = pendingFrames.removeFirst()
            try {
                val inputBuffer = codec.getInputBuffer(index)
                if (inputBuffer == null) {
                    frame.pooledBuffer.release()
                    continue
                }
                inputBuffer.clear()
                if (inputBuffer.capacity() < frame.length) {
                    Log.w(TAG, "Frame size ${frame.length} exceeds codec input buffer ${inputBuffer.capacity()}; dropping")
                    codec.queueInputBuffer(index, 0, 0, frame.ptsUs, 0)
                    droppedFrames.incrementAndGet()
                } else {
                    inputBuffer.put(frame.pooledBuffer.buffer)
                    if (!frame.isConfig) {
                        if (ptsEnqueueMap.size > 64) {
                            val oldestKey = ptsEnqueueMap.keys.firstOrNull()
                            if (oldestKey != null) ptsEnqueueMap.remove(oldestKey)
                        }
                        ptsEnqueueMap[frame.ptsUs] = frame.enqueuedAtMs
                        queuedInputCount++
                    }
                    codec.queueInputBuffer(index, 0, frame.length, frame.ptsUs, frame.flags)
                }
            } catch (e: Exception) {
                Log.w(TAG, "Failed to queue input buffer", e)
                waitingForKeyFrame = true
                maybeRequestKeyFrameLocked()
            } finally {
                frame.pooledBuffer.release()
            }
        }
    }

    private fun checkDecoderStallDetectedLocked(): Boolean {
        if (mediaCodec == null || queuedInputCount <= renderedOutputCount + STALL_INFLIGHT_THRESHOLD) {
            return false
        }
        val nowMs = SystemClock.elapsedRealtime()
        if (nowMs - lastOutputAtMs < STALL_WATCHDOG_MS) return false

        Log.w(
            TAG,
            "Video decoder stall detected on $activeCodecName " +
                "(in=$queuedInputCount, out=$renderedOutputCount); scheduling reset",
        )
        if (isHardwareAccelerated) {
            consecutiveHwStalls++
            if (consecutiveHwStalls >= 2) {
                Log.w(TAG, "Repeated HW decoder stalls; falling back to software decoder")
                preferHardware = false
            }
        }
        lastOutputAtMs = nowMs
        return true
    }

    private fun detachCodecLocked(): MediaCodec? {
        val old = mediaCodec
        mediaCodec = null
        return old
    }

    private fun releaseCodecSafely(codec: MediaCodec?) {
        if (codec == null) return
        runCatching { codec.stop() }
        runCatching { codec.release() }
    }

    private fun clearPendingFramesLocked() {
        while (pendingFrames.isNotEmpty()) {
            pendingFrames.removeFirst().pooledBuffer.release()
        }
    }

    private fun buildCombinedCsdLocked(): ByteArray? = concatByteArrays(cachedVps, cachedSps, cachedPps)

    private fun concatByteArrays(vararg arrays: ByteArray?): ByteArray? {
        val parts = arrays.filterNotNull()
        if (parts.isEmpty()) return null
        val total = parts.sumOf { it.size }
        val result = ByteArray(total)
        var pos = 0
        for (part in parts) {
            System.arraycopy(part, 0, result, pos, part.size)
            pos += part.size
        }
        return result
    }

    private fun maybeRequestKeyFrameLocked() {
        val now = SystemClock.elapsedRealtime()
        if (now - lastKeyFrameRequestMs >= KEYFRAME_REQUEST_INTERVAL_MS) {
            lastKeyFrameRequestMs = now
            onKeyFrameRequested?.invoke()
        }
    }

    private fun maybePublishStatsLocked(nowMs: Long) {
        val elapsed = nowMs - windowStartMs
        if (elapsed < STATS_INTERVAL_MS) return

        val fps = (windowFrames * 1000f) / elapsed.coerceAtLeast(1L)
        val bitrateKbps = ((windowBytes * 8L) / elapsed.coerceAtLeast(1L)).toInt()
        windowFrames = 0L
        windowBytes = 0L
        windowStartMs = nowMs

        onStatsUpdated?.invoke(
            StreamStats(
                fps = fps,
                bitrateKbps = bitrateKbps,
                codec = "${videoCodec.name} ($activeCodecName)",
                width = reportedWidth,
                height = reportedHeight,
                droppedFrames = droppedFrames.get(),
                totalFrames = totalFrames.get(),
                latencyMs = lastLatencyMs,
                isHardwareAccelerated = isHardwareAccelerated,
            ),
        )
    }

    private fun selectDecoderCandidates(
        mime: String,
        preferHw: Boolean,
    ): List<Triple<String, Boolean, MediaCodecInfo.CodecCapabilities>> {
        val list = MediaCodecList(MediaCodecList.REGULAR_CODECS)
        val rankedHw = mutableListOf<Pair<Int, Triple<String, Boolean, MediaCodecInfo.CodecCapabilities>>>()
        val swList = mutableListOf<Triple<String, Boolean, MediaCodecInfo.CodecCapabilities>>()

        for (info in list.codecInfos) {
            if (info.isEncoder) continue
            val lower = info.name.lowercase()
            // Skip DRM secure decoders & known unstable legacy OMX wrappers for cleartext streams
            if (lower.endsWith(".secure") || lower.startsWith("omx.ittiam.")) continue
            if (!info.supportedTypes.any { it.equals(mime, ignoreCase = true) }) continue
            val caps = runCatching { info.getCapabilitiesForType(mime) }.getOrNull() ?: continue

            val isHw = isHardwareDecoder(info)
            if (isHw) {
                val vendorScore = if (PREFERRED_TV_HW_PREFIXES.any { lower.startsWith(it) }) 0 else 1
                rankedHw.add(vendorScore to Triple(info.name, true, caps))
            } else {
                swList.add(Triple(info.name, false, caps))
            }
        }
        val hwList = rankedHw.sortedBy { it.first }.map { it.second }
        return if (preferHw) hwList + swList else swList + hwList
    }

    private fun isHardwareDecoder(info: MediaCodecInfo): Boolean {
        val lower = info.name.lowercase()
        if (lower.startsWith("omx.google.") ||
            lower.startsWith("c2.android.") ||
            lower.startsWith("omx.ffmpeg.") ||
            lower.startsWith("omx.pv.") ||
            lower.contains(".sw.")
        ) {
            return false
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            if (info.isSoftwareOnly) return false
            return info.isHardwareAccelerated
        }
        return true
    }

    private fun extractCroppedWidth(format: MediaFormat): Int {
        return if (format.containsKey("crop-right") && format.containsKey("crop-left")) {
            format.getInteger("crop-right") - format.getInteger("crop-left") + 1
        } else if (format.containsKey(MediaFormat.KEY_WIDTH)) {
            format.getInteger(MediaFormat.KEY_WIDTH)
        } else {
            0
        }
    }

    private fun extractCroppedHeight(format: MediaFormat): Int {
        return if (format.containsKey("crop-bottom") && format.containsKey("crop-top")) {
            format.getInteger("crop-bottom") - format.getInteger("crop-top") + 1
        } else if (format.containsKey(MediaFormat.KEY_HEIGHT)) {
            format.getInteger(MediaFormat.KEY_HEIGHT)
        } else {
            0
        }
    }

    internal data class NalAnalysis(
        val isKeyFrame: Boolean = false,
        val containsConfig: Boolean = false,
        val isConfigOnly: Boolean = false,
        val vps: ByteArray? = null,
        val sps: ByteArray? = null,
        val pps: ByteArray? = null,
    )

    companion object {
        private const val TAG = "LowLatencyVideoDecoder"
        private const val MAX_QUEUE_LOW_LATENCY = 6
        private const val MAX_QUEUE_NORMAL = 12
        private const val MAX_STALE_FRAME_LATENCY_MS = 250L
        private const val STATS_INTERVAL_MS = 1000L
        private const val KEYFRAME_REQUEST_INTERVAL_MS = 1500L
        private const val STALL_WATCHDOG_MS = 1500L
        private const val STALL_INFLIGHT_THRESHOLD = 15L
        private const val MIN_INPUT_BUFFER_BYTES = 256 * 1024
        private const val MAX_INPUT_BUFFER_BYTES = 2 * 1024 * 1024

        private val PREFERRED_TV_HW_PREFIXES = listOf(
            "c2.amlogic.", "c2.rk.", "c2.mtk.", "c2.qti.", "c2.allwinner.",
            "c2.realtek.", "c2.hisi.", "c2.exynos.",
            "omx.amlogic.", "omx.rk.", "omx.allwinner.", "omx.mtk.",
            "omx.ms.", "omx.hisi.", "omx.realtek.", "omx.rtk.",
            "omx.qcom.", "omx.hantro.", "omx.action.",
        )

        /**
         * Converts 4-byte length-prefixed AVCC/HVCC NAL units (used by AirPlay mirroring)
         * into Annex-B (`00 00 00 01`) start-code delimited format for MediaCodec.
         */
        fun convertAvccToAnnexB(data: ByteArray, offset: Int = 0, length: Int = data.size - offset): ByteArray {
            val out = ByteArray(length)
            var readPos = offset
            val endPos = offset + length
            var writePos = 0

            while (readPos + 4 <= endPos) {
                val nalLen = ((data[readPos].toInt() and 0xFF) shl 24) or
                    ((data[readPos + 1].toInt() and 0xFF) shl 16) or
                    ((data[readPos + 2].toInt() and 0xFF) shl 8) or
                    (data[readPos + 3].toInt() and 0xFF)
                readPos += 4
                if (nalLen <= 0 || readPos + nalLen > endPos) break

                out[writePos++] = 0
                out[writePos++] = 0
                out[writePos++] = 0
                out[writePos++] = 1
                System.arraycopy(data, readPos, out, writePos, nalLen)
                readPos += nalLen
                writePos += nalLen
            }

            return if (writePos == out.size) out else out.copyOf(writePos)
        }

        internal fun inspectAnnexB(
            data: ByteArray,
            offset: Int,
            length: Int,
            codec: VideoCodec,
        ): NalAnalysis {
            val end = offset + length
            var isKeyFrame = false
            var containsConfig = false
            var hasVclSlice = false
            var vps: ByteArray? = null
            var sps: ByteArray? = null
            var pps: ByteArray? = null

            var pos = findNextStartCode(data, offset, end)
            while (pos in offset until end) {
                val scLen = startCodeLength(data, pos, end)
                val nalStart = pos + scLen
                val nextSc = findNextStartCode(data, nalStart, end)
                val nalEnd = if (nextSc >= 0) nextSc else end

                if (nalStart < nalEnd) {
                    val firstByte = data[nalStart].toInt() and 0xFF
                    when (codec) {
                        VideoCodec.H264 -> {
                            val nalType = firstByte and 0x1F
                            when (nalType) {
                                7 -> {
                                    containsConfig = true
                                    sps = data.copyOfRange(pos, nalEnd)
                                }
                                8 -> {
                                    containsConfig = true
                                    pps = data.copyOfRange(pos, nalEnd)
                                }
                                5 -> {
                                    isKeyFrame = true
                                    hasVclSlice = true
                                }
                                1, 2, 3, 4 -> hasVclSlice = true
                            }
                        }

                        VideoCodec.HEVC -> {
                            val nalType = (firstByte ushr 1) and 0x3F
                            when (nalType) {
                                32 -> {
                                    containsConfig = true
                                    vps = data.copyOfRange(pos, nalEnd)
                                }
                                33 -> {
                                    containsConfig = true
                                    sps = data.copyOfRange(pos, nalEnd)
                                }
                                34 -> {
                                    containsConfig = true
                                    pps = data.copyOfRange(pos, nalEnd)
                                }
                                19, 20, 21 -> {
                                    isKeyFrame = true
                                    hasVclSlice = true
                                }
                                in 0..18 -> hasVclSlice = true
                            }
                        }
                    }
                }
                pos = nextSc
            }

            return NalAnalysis(
                isKeyFrame = isKeyFrame,
                containsConfig = containsConfig,
                isConfigOnly = containsConfig && !hasVclSlice,
                vps = vps,
                sps = sps,
                pps = pps,
            )
        }

        private fun findNextStartCode(data: ByteArray, start: Int, end: Int): Int {
            var i = start
            while (i + 3 < end) {
                if (data[i] == 0.toByte() && data[i + 1] == 0.toByte()) {
                    if (data[i + 2] == 1.toByte()) return i
                    if (i + 3 < end && data[i + 2] == 0.toByte() && data[i + 3] == 1.toByte()) return i
                }
                i++
            }
            return -1
        }

        private fun startCodeLength(data: ByteArray, pos: Int, end: Int): Int {
            return if (pos + 3 < end && data[pos + 2] == 0.toByte() && data[pos + 3] == 1.toByte()) 4 else 3
        }
    }
}
