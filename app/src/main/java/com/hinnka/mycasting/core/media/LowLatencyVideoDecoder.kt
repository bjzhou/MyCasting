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
 * - Vendor SoC hardware codec ranking with `VideoCapabilities.isSizeSupported` check and automatic
 *   software fallback on unsupported dimensions (e.g. portrait `1080x2336`) or error/stall
 * - Annex-B SPS/PPS/VPS caching (HEVC combined csd-0, H.264 csd-0/csd-1) and IDR recovery
 * - Bounded pooled input queue with Zero-Broken-GOP backpressure (never feeds P-frames after a drop)
 */
class LowLatencyVideoDecoder(
    private val bufferPool: ByteBufferPool = ByteBufferPool(),
    private val onVideoSizeChanged: ((width: Int, height: Int) -> Unit)? = null,
    private val onStatsUpdated: ((StreamStats) -> Unit)? = null,
    private val onKeyFrameRequested: (() -> Unit)? = null,
) {

    internal data class QueuedFrame(
        val pooledBuffer: ByteBufferPool.PooledBuffer,
        val length: Int,
        val ptsUs: Long,
        val flags: Int,
        val isKeyFrame: Boolean,
        val isConfig: Boolean,
        val enqueuedAtMs: Long,
    )

    internal enum class EnqueueOutcome {
        ENQUEUED,
        DROPPED_AWAITING_KEYFRAME,
        DROPPED_OVERFLOW_REQUEST_KEYFRAME,
    }

    /**
     * Bounded input queue enforcing the Zero-Broken-GOP invariant:
     * once any non-config frame is dropped (under backpressure or codec boundary failure),
     * all subsequent non-IDR P-frames are cleanly suppressed until a fresh IDR arrives.
     *
     * Every enqueued frame is synchronously copied into its own [ByteBufferPool.PooledBuffer]
     * so upstream pooled buffers can be recycled immediately without aliasing.
     */
    internal class VideoInputQueue(
        private val bufferPool: ByteBufferPool,
        private val droppedFrames: AtomicLong = AtomicLong(0L),
    ) {
        private val frames = ArrayDeque<QueuedFrame>()

        var waitingForKeyFrame: Boolean = true
            private set

        val size: Int
            get() = frames.size

        fun isEmpty(): Boolean = frames.isEmpty()

        fun isNotEmpty(): Boolean = frames.isNotEmpty()

        fun enqueueConfig(
            data: ByteArray,
            offset: Int,
            length: Int,
            nowMs: Long,
        ) {
            val pooled = copyIntoPooledBuffer(data, offset, length)
            frames.addLast(
                QueuedFrame(
                    pooledBuffer = pooled,
                    length = length,
                    ptsUs = 0L,
                    flags = MediaCodec.BUFFER_FLAG_CODEC_CONFIG,
                    isKeyFrame = false,
                    isConfig = true,
                    enqueuedAtMs = nowMs,
                ),
            )
        }

        /**
         * Prepends a codec config packet ahead of buffered cold-start frames (e.g. an initial
         * AirPlay IDR received while SurfaceView was still creating its Surface).
         */
        fun prependConfigIfNeeded(
            data: ByteArray,
            offset: Int,
            length: Int,
            nowMs: Long,
        ) {
            if (frames.isEmpty() || frames.peekFirst()?.isConfig == true) return
            val pooled = copyIntoPooledBuffer(data, offset, length)
            frames.addFirst(
                QueuedFrame(
                    pooledBuffer = pooled,
                    length = length,
                    ptsUs = 0L,
                    flags = MediaCodec.BUFFER_FLAG_CODEC_CONFIG,
                    isKeyFrame = false,
                    isConfig = true,
                    enqueuedAtMs = nowMs,
                ),
            )
        }

        fun enqueueMedia(
            data: ByteArray,
            offset: Int,
            length: Int,
            ptsUs: Long,
            flags: Int,
            isKeyFrame: Boolean,
            maxQueue: Int,
            nowMs: Long,
        ): EnqueueOutcome {
            if (waitingForKeyFrame) {
                if (!isKeyFrame) {
                    droppedFrames.incrementAndGet()
                    return EnqueueOutcome.DROPPED_AWAITING_KEYFRAME
                }
                waitingForKeyFrame = false
            }

            if (frames.size >= maxQueue) {
                if (isKeyFrame) {
                    // Fresh IDR supersedes all backlogged older-GOP frames; drop stale non-config
                    // frames cleanly so latency stays low and the new GOP starts intact.
                    val iter = frames.iterator()
                    while (iter.hasNext()) {
                        val queued = iter.next()
                        if (!queued.isConfig) {
                            iter.remove()
                            queued.pooledBuffer.release()
                            droppedFrames.incrementAndGet()
                        }
                    }
                } else {
                    // Zero-Broken-GOP: never evict a P-frame from the middle of an active GOP.
                    // Keep the intact queued prefix, tail-drop this P-frame, and wait for IDR.
                    droppedFrames.incrementAndGet()
                    waitingForKeyFrame = true
                    return EnqueueOutcome.DROPPED_OVERFLOW_REQUEST_KEYFRAME
                }
            }

            val pooled = copyIntoPooledBuffer(data, offset, length)
            frames.addLast(
                QueuedFrame(
                    pooledBuffer = pooled,
                    length = length,
                    ptsUs = ptsUs,
                    flags = flags,
                    isKeyFrame = isKeyFrame,
                    isConfig = false,
                    enqueuedAtMs = nowMs,
                ),
            )
            return EnqueueOutcome.ENQUEUED
        }

        fun pollNext(): QueuedFrame? = if (frames.isEmpty()) null else frames.removeFirst()

        /**
         * Handles a frame dropped at the MediaCodec input boundary (oversized buffer or
         * `queueInputBuffer` error). Purges any remaining dependent P-frames of the broken GOP
         * up to the next queued IDR (preserving CONFIG frames), and enters `waitingForKeyFrame`
         * if no intact IDR is already queued.
         *
         * @return `true` if the decoder now needs a fresh IDR keyframe from the sender.
         */
        fun onFrameDroppedAtCodecBoundary(wasConfig: Boolean): Boolean {
            if (wasConfig) return false
            var foundQueuedKeyFrame = false
            val iter = frames.iterator()
            while (iter.hasNext()) {
                val queued = iter.next()
                if (queued.isConfig) continue
                if (queued.isKeyFrame) {
                    foundQueuedKeyFrame = true
                    break
                }
                iter.remove()
                queued.pooledBuffer.release()
                droppedFrames.incrementAndGet()
            }
            if (!foundQueuedKeyFrame) {
                waitingForKeyFrame = true
                return true
            }
            return false
        }

        fun clear(resetWaitingForKeyFrame: Boolean = true) {
            while (frames.isNotEmpty()) {
                frames.removeFirst().pooledBuffer.release()
            }
            if (resetWaitingForKeyFrame) {
                waitingForKeyFrame = true
            }
        }

        private fun copyIntoPooledBuffer(
            data: ByteArray,
            offset: Int,
            length: Int,
        ): ByteBufferPool.PooledBuffer {
            val pooled = bufferPool.acquire(length)
            pooled.buffer.clear()
            pooled.buffer.put(data, offset, length)
            pooled.buffer.flip()
            return pooled
        }
    }

    internal data class DecoderCandidateInfo(
        val name: String,
        val isHardware: Boolean,
        val isSizeSupported: Boolean,
        val vendorScore: Int,
    )

    internal data class StallCheckResult(
        val stalled: Boolean,
        val nextStallCandidateSinceMs: Long,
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
    private var csdInjected: Boolean = false
    private var lastKeyFrameRequestMs: Long = Long.MIN_VALUE

    // Cached codec config NALs in Annex-B format (SPS/PPS for H.264, VPS/SPS/PPS for HEVC)
    private var cachedSps: ByteArray? = null
    private var cachedPps: ByteArray? = null
    private var cachedVps: ByteArray? = null

    // Telemetry & stall watchdog
    private val totalFrames = AtomicLong(0L)
    private val droppedFrames = AtomicLong(0L)

    // Queues guarded by [lock]
    private val inputBufferIndices = ArrayDeque<Int>()
    private val inputQueue = VideoInputQueue(bufferPool, droppedFrames)
    private var queuedInputCount = 0L
    private var renderedOutputCount = 0L
    private var lastOutputAtMs = 0L
    private var stallCandidateSinceMs = 0L
    private var consecutiveHwStalls = 0
    private var windowFrames = 0L
    private var windowBytes = 0L
    private var windowStartMs = 0L
    private var lastLatencyMs = 0L
    private var reportedWidth = 0
    private var reportedHeight = 0

    // Map ptsUs -> enqueue monotonic ms for decode latency tracking
    private val ptsEnqueueMap = LinkedHashMap<Long, Long>(32)
    private var basePtsUs = Long.MIN_VALUE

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
                inputQueue.clear(resetWaitingForKeyFrame = true)
                consecutiveHwStalls = 0
            }
            shouldRestart = changed && surface != null && started.get()
        }
        if (shouldRestart) {
            restartCodec(preservePendingGop = false)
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
            restartCodec(preservePendingGop = true)
        }
    }

    fun detachSurface(targetSurface: Surface? = null) {
        val oldCodec: MediaCodec?
        synchronized(lock) {
            if (targetSurface != null && surface !== targetSurface) return
            surface = null
            codecGeneration++
            oldCodec = detachCodecLocked()
            inputQueue.clear(resetWaitingForKeyFrame = true)
            inputBufferIndices.clear()
            csdInjected = false
            stallCandidateSinceMs = 0L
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
            restartCodec(preservePendingGop = true)
        }
    }

    fun stop() {
        val oldCodec: MediaCodec?
        val threadToStop: HandlerThread?
        synchronized(lock) {
            started.set(false)
            codecGeneration++
            oldCodec = detachCodecLocked()
            inputQueue.clear(resetWaitingForKeyFrame = true)
            inputBufferIndices.clear()
            ptsEnqueueMap.clear()
            basePtsUs = Long.MIN_VALUE
            cachedSps = null
            cachedPps = null
            cachedVps = null
            csdInjected = false
            lastKeyFrameRequestMs = Long.MIN_VALUE
            consecutiveHwStalls = 0
            queuedInputCount = 0L
            renderedOutputCount = 0L
            lastOutputAtMs = 0L
            stallCandidateSinceMs = 0L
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
        var shouldRequestKeyFrame = false

        synchronized(lock) {
            if (!started.get()) return

            if (analysis.vps != null) cachedVps = analysis.vps
            if (analysis.sps != null) cachedSps = analysis.sps
            if (analysis.pps != null) cachedPps = analysis.pps

            val nowMs = SystemClock.elapsedRealtime()

            // While Surface/MediaCodec is still spinning up on cold start, retain CSD AND buffer
            // the latest intact GOP (starting from the first IDR) instead of dropping the initial
            // keyframe. Critical for AirPlay where senders cannot be asked for a fresh IDR.
            if (mediaCodec == null || surface == null) {
                if (!analysis.isConfigOnly) {
                    val maxQueue = if (lowLatencyMode) MAX_QUEUE_LOW_LATENCY else MAX_QUEUE_NORMAL
                    val flags = if (analysis.isKeyFrame) MediaCodec.BUFFER_FLAG_KEY_FRAME else 0
                    inputQueue.enqueueMedia(
                        data = srcArray,
                        offset = srcOffset,
                        length = srcLength,
                        ptsUs = normalizePtsUsLocked(ptsUs),
                        flags = flags,
                        isKeyFrame = analysis.isKeyFrame,
                        maxQueue = maxQueue,
                        nowMs = nowMs,
                    )
                }
                return
            }

            // Inject cached CSD before the first keyframe when needed.
            if (!csdInjected && !analysis.containsConfig) {
                val csd = buildCombinedCsdLocked()
                if (csd != null) {
                    inputQueue.enqueueConfig(
                        data = csd,
                        offset = 0,
                        length = csd.size,
                        nowMs = nowMs,
                    )
                    csdInjected = true
                }
            } else if (analysis.containsConfig) {
                csdInjected = true
            }

            if (analysis.isConfigOnly) {
                inputQueue.enqueueConfig(
                    data = srcArray,
                    offset = srcOffset,
                    length = srcLength,
                    nowMs = nowMs,
                )
                if (drainInputQueueLocked()) {
                    shouldRequestKeyFrame = shouldRequestKeyFrameLocked(nowMs)
                }
            } else {
                val maxQueue = if (lowLatencyMode) MAX_QUEUE_LOW_LATENCY else MAX_QUEUE_NORMAL
                val flags = if (analysis.isKeyFrame) MediaCodec.BUFFER_FLAG_KEY_FRAME else 0
                val outcome = inputQueue.enqueueMedia(
                    data = srcArray,
                    offset = srcOffset,
                    length = srcLength,
                    ptsUs = normalizePtsUsLocked(ptsUs),
                    flags = flags,
                    isKeyFrame = analysis.isKeyFrame,
                    maxQueue = maxQueue,
                    nowMs = nowMs,
                )
                when (outcome) {
                    EnqueueOutcome.DROPPED_AWAITING_KEYFRAME,
                    EnqueueOutcome.DROPPED_OVERFLOW_REQUEST_KEYFRAME,
                    -> {
                        shouldRequestKeyFrame = shouldRequestKeyFrameLocked(nowMs)
                    }

                    EnqueueOutcome.ENQUEUED -> {
                        windowBytes += srcLength
                        if (drainInputQueueLocked()) {
                            shouldRequestKeyFrame = shouldRequestKeyFrameLocked(nowMs)
                        }
                        triggerStallRecovery = checkDecoderStallDetectedLocked(nowMs)
                    }
                }
            }
        }

        if (triggerStallRecovery) {
            restartCodec()
            val notifyAfterRestart = synchronized(lock) {
                shouldRequestKeyFrameLocked(SystemClock.elapsedRealtime())
            }
            if (notifyAfterRestart) {
                onKeyFrameRequested?.invoke()
            }
        } else if (shouldRequestKeyFrame) {
            onKeyFrameRequested?.invoke()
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
     *
     * When [preservePendingGop] is true and there was no previously active codec (cold start),
     * any initial IDR + GOP buffered while waiting for the Surface is preserved so the first
     * frame renders immediately once the decoder starts.
     */
    private fun restartCodec(preservePendingGop: Boolean = false) {
        synchronized(codecCreateLock) {
            val snap: RestartSnapshot = synchronized(lock) {
                val old = detachCodecLocked()
                val keepPendingGop = preservePendingGop && old == null && inputQueue.isNotEmpty()
                if (!keepPendingGop) {
                    inputQueue.clear(resetWaitingForKeyFrame = true)
                    basePtsUs = Long.MIN_VALUE
                }
                inputBufferIndices.clear()
                ptsEnqueueMap.clear()
                csdInjected = false
                stallCandidateSinceMs = 0L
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

            val candidates = selectDecoderCandidates(mime, snap.width, snap.height, snap.preferHw)
            for ((codecName, hwAccel, caps) in candidates) {
                if (tryCreateInstallAndStartCodec(codecName, hwAccel, caps, mime, targetSurface, handler, snap)) {
                    return
                }
            }

            // Last-resort platform default decoder
            tryCreateInstallAndStartCodec(null, false, null, mime, targetSurface, handler, snap)
        }
    }

    /**
     * Creates, configures, installs [mediaCodec] BEFORE calling [MediaCodec.start], and starts
     * the decoder. Installing `mediaCodec` prior to `start()` guarantees that asynchronous
     * `onInputBufferAvailable` callbacks on the urgent-display HandlerThread never race ahead
     * of assignment and drop all initial input buffer indices.
     *
     * @return `true` if a codec was started OR the restart snapshot became stale (caller must stop retrying).
     */
    private fun tryCreateInstallAndStartCodec(
        codecName: String?,
        hwAccel: Boolean,
        caps: MediaCodecInfo.CodecCapabilities?,
        mime: String,
        targetSurface: Surface,
        handler: Handler,
        snap: RestartSnapshot,
    ): Boolean {
        var codec: MediaCodec? = null
        var installed = false
        try {
            codec = if (codecName != null) {
                MediaCodec.createByCodecName(codecName)
            } else {
                MediaCodec.createDecoderByType(mime)
            }

            codec.setCallback(createCallback(), handler)

            val configured = configureWithFallback(codec, caps, mime, targetSurface, handler, snap)
            if (!configured) {
                codec.release()
                return false
            }

            val resolvedName = codecName ?: codec.name
            var shouldDiscard = false
            synchronized(lock) {
                if (!started.get() || codecGeneration != snap.generation || surface !== snap.targetSurface) {
                    shouldDiscard = true
                } else {
                    mediaCodec = codec
                    activeCodecName = resolvedName
                    isHardwareAccelerated = hwAccel
                    inputBufferIndices.clear()
                    queuedInputCount = 0L
                    renderedOutputCount = 0L
                    lastOutputAtMs = SystemClock.elapsedRealtime()
                    stallCandidateSinceMs = 0L
                    reportedWidth = snap.width
                    reportedHeight = snap.height
                    // Ensure any cold-start buffered IDR has CSD queued ahead of it
                    val csd = buildCombinedCsdLocked()
                    if (csd != null && inputQueue.isNotEmpty()) {
                        inputQueue.prependConfigIfNeeded(csd, 0, csd.size, lastOutputAtMs)
                        csdInjected = true
                    }
                    installed = true
                }
            }

            if (shouldDiscard) {
                runCatching { codec.release() }
                return true
            }

            // Start AFTER installing mediaCodec so every onInputBufferAvailable callback is captured.
            codec.start()
            Log.i(
                TAG,
                "Started video decoder: $resolvedName (hw=$hwAccel, ${snap.width}x${snap.height}, lowLatency=${snap.lowLatency})",
            )
            return true
        } catch (e: Exception) {
            Log.w(TAG, "Failed to initialize video decoder ${codecName ?: "default"} (hw=$hwAccel)", e)
            var detachedSelf = false
            if (installed) {
                synchronized(lock) {
                    if (mediaCodec === codec) {
                        mediaCodec = null
                        inputBufferIndices.clear()
                        detachedSelf = true
                    }
                }
            }
            if (!installed || detachedSelf) {
                releaseCodecSafely(codec)
            }
            return false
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
        // Size KEY_MAX_INPUT_SIZE generously for short-edge 1080p portrait/ultrawide (e.g. 1080x2336)
        // complex IDR frames while capping CMA/ION allocation on low-RAM Android TV boxes.
        format.setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, computeMaxInputBufferBytes(snap.width, snap.height))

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
            var shouldRequestKeyFrame = false
            synchronized(lock) {
                if (codec !== mediaCodec) return
                inputBufferIndices.addLast(index)
                if (drainInputQueueLocked()) {
                    shouldRequestKeyFrame = shouldRequestKeyFrameLocked(SystemClock.elapsedRealtime())
                }
            }
            if (shouldRequestKeyFrame) {
                onKeyFrameRequested?.invoke()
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

                // Under severe decode backlog in low-latency mode, drop stale decoded output rather
                // than showing laggy video (safe: already decoded so H.264 reference state stays intact).
                val shouldDrop = lowLatencyMode &&
                    inputQueue.size >= MAX_QUEUE_LOW_LATENCY &&
                    lastLatencyMs > MAX_STALE_FRAME_LATENCY_MS

                try {
                    if (shouldDrop) {
                        codec.releaseOutputBuffer(index, false)
                        droppedFrames.incrementAndGet()
                    } else {
                        // Use releaseOutputBuffer(index, true) so SurfaceFlinger presents smoothly
                        // on the next VSync without System.nanoTime() timestamp-boundary drops.
                        codec.releaseOutputBuffer(index, true)
                        totalFrames.incrementAndGet()
                        windowFrames++
                    }
                    renderedOutputCount++
                    lastOutputAtMs = nowMs
                    stallCandidateSinceMs = 0L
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
                val notify = synchronized(lock) {
                    shouldRequestKeyFrameLocked(SystemClock.elapsedRealtime())
                }
                if (notify) {
                    onKeyFrameRequested?.invoke()
                }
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

    /**
     * Drains queued frames into available MediaCodec input buffers.
     * @return `true` if a frame was dropped at the codec boundary and a recovery IDR should be requested.
     */
    private fun drainInputQueueLocked(): Boolean {
        val codec = mediaCodec ?: return false
        var needsKeyFrame = false
        while (inputBufferIndices.isNotEmpty() && inputQueue.isNotEmpty()) {
            val index = inputBufferIndices.removeFirst()
            val frame = inputQueue.pollNext() ?: break
            try {
                val inputBuffer = codec.getInputBuffer(index)
                if (inputBuffer == null) {
                    if (inputQueue.onFrameDroppedAtCodecBoundary(frame.isConfig)) {
                        needsKeyFrame = true
                    }
                    continue
                }
                inputBuffer.clear()
                if (inputBuffer.capacity() < frame.length) {
                    Log.w(TAG, "Frame size ${frame.length} exceeds codec input buffer ${inputBuffer.capacity()}; dropping GOP until IDR")
                    codec.queueInputBuffer(index, 0, 0, frame.ptsUs, 0)
                    droppedFrames.incrementAndGet()
                    if (inputQueue.onFrameDroppedAtCodecBoundary(frame.isConfig)) {
                        needsKeyFrame = true
                    }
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
                if (inputQueue.onFrameDroppedAtCodecBoundary(frame.isConfig)) {
                    needsKeyFrame = true
                }
            } finally {
                frame.pooledBuffer.release()
            }
        }
        return needsKeyFrame
    }

    private fun checkDecoderStallDetectedLocked(nowMs: Long): Boolean {
        if (mediaCodec == null) {
            stallCandidateSinceMs = 0L
            return false
        }
        val check = evaluateStallWatchdog(
            queuedInputCount = queuedInputCount,
            renderedOutputCount = renderedOutputCount,
            lastOutputAtMs = lastOutputAtMs,
            stallCandidateSinceMs = stallCandidateSinceMs,
            nowMs = nowMs,
        )
        stallCandidateSinceMs = check.nextStallCandidateSinceMs
        if (!check.stalled) return false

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
        stallCandidateSinceMs = 0L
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

    /**
     * Rebases incoming presentation timestamps to small non-negative microseconds starting at 0.
     * Prevents signed 64-bit multiplication overflow (`ptsUs * 1000LL`) inside UBSan-enabled
     * Android 9+ hardware MediaCodec implementations when senders emit large absolute timestamps.
     */
    private fun normalizePtsUsLocked(rawPtsUs: Long): Long {
        if (rawPtsUs == 0L) return 0L
        if (basePtsUs == Long.MIN_VALUE) {
            basePtsUs = rawPtsUs
        }
        val delta = rawPtsUs - basePtsUs
        return if (delta in 0L..MAX_SAFE_PTS_US) {
            delta
        } else {
            basePtsUs = rawPtsUs
            0L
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

    private fun shouldRequestKeyFrameLocked(nowMs: Long): Boolean {
        if (lastKeyFrameRequestMs != Long.MIN_VALUE && nowMs - lastKeyFrameRequestMs < KEYFRAME_REQUEST_INTERVAL_MS) {
            return false
        }
        lastKeyFrameRequestMs = nowMs
        return true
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
        width: Int,
        height: Int,
        preferHw: Boolean,
    ): List<Triple<String, Boolean, MediaCodecInfo.CodecCapabilities>> {
        val list = MediaCodecList(MediaCodecList.REGULAR_CODECS)
        val capsByName = HashMap<String, MediaCodecInfo.CodecCapabilities>()
        val descriptors = mutableListOf<DecoderCandidateInfo>()

        for (info in list.codecInfos) {
            if (info.isEncoder) continue
            val lower = info.name.lowercase()
            // Skip DRM secure decoders & known unstable legacy OMX wrappers for cleartext streams
            if (lower.endsWith(".secure") || lower.startsWith("omx.ittiam.")) continue
            if (!info.supportedTypes.any { it.equals(mime, ignoreCase = true) }) continue
            val caps = runCatching { info.getCapabilitiesForType(mime) }.getOrNull() ?: continue

            val isHw = isHardwareDecoder(info)
            val sizeSupported = runCatching {
                caps.videoCapabilities?.isSizeSupported(width, height) ?: true
            }.getOrDefault(true)
            val vendorScore = if (isHw && PREFERRED_TV_HW_PREFIXES.any { lower.startsWith(it) }) 0 else 1

            capsByName[info.name] = caps
            descriptors.add(
                DecoderCandidateInfo(
                    name = info.name,
                    isHardware = isHw,
                    isSizeSupported = sizeSupported,
                    vendorScore = vendorScore,
                ),
            )
        }

        return rankDecoderCandidates(descriptors, preferHw).mapNotNull { candidate ->
            val caps = capsByName[candidate.name] ?: return@mapNotNull null
            Triple(candidate.name, candidate.isHardware, caps)
        }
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
        internal const val MAX_QUEUE_LOW_LATENCY = 16
        internal const val MAX_QUEUE_NORMAL = 24
        private const val MAX_STALE_FRAME_LATENCY_MS = 250L
        private const val STATS_INTERVAL_MS = 1000L
        internal const val KEYFRAME_REQUEST_INTERVAL_MS = 500L
        internal const val STALL_WATCHDOG_MS = 2500L
        internal const val STALL_INFLIGHT_THRESHOLD = 20L
        private const val MIN_INPUT_BUFFER_BYTES = 512 * 1024
        private const val MAX_INPUT_BUFFER_BYTES = 3 * 1024 * 1024
        private const val MAX_SAFE_PTS_US = Long.MAX_VALUE / 1_000_000L

        internal fun computeMaxInputBufferBytes(width: Int, height: Int): Int {
            return (width.toLong() * height.toLong() * 3L / 4L)
                .coerceIn(MIN_INPUT_BUFFER_BYTES.toLong(), MAX_INPUT_BUFFER_BYTES.toLong())
                .toInt()
        }

        /**
         * Ranks decoder candidates by:
         * 1. Explicit support for target `(width, height)` via `VideoCapabilities.isSizeSupported`
         *    (critical for short-edge 1080p portrait/ultrawide streams like `1080x2336` on TV SoCs
         *    whose HW decoder caps height at 2160 or 1088),
         * 2. Hardware/software preference matching [preferHw],
         * 3. Vendor TV HW priority score.
         *
         * Unsupported candidates are kept at the tail as a safe last-resort fallback for TV ROMs
         * with incomplete XML capability tables.
         */
        internal fun rankDecoderCandidates(
            candidates: List<DecoderCandidateInfo>,
            preferHw: Boolean,
        ): List<DecoderCandidateInfo> {
            return candidates.sortedWith(
                compareBy<DecoderCandidateInfo>(
                    { if (it.isSizeSupported) 0 else 1 },
                    { if (it.isHardware == preferHw) 0 else 1 },
                    { it.vendorScore },
                ),
            )
        }

        /**
         * Evaluates whether the decoder is genuinely stalled while preventing false triggers on
         * static/low-motion screens (where no output was produced for seconds simply because the
         * phone sent few repeat frames, followed by a sudden scroll burst).
         */
        internal fun evaluateStallWatchdog(
            queuedInputCount: Long,
            renderedOutputCount: Long,
            lastOutputAtMs: Long,
            stallCandidateSinceMs: Long,
            nowMs: Long,
        ): StallCheckResult {
            if (queuedInputCount <= renderedOutputCount + STALL_INFLIGHT_THRESHOLD) {
                return StallCheckResult(stalled = false, nextStallCandidateSinceMs = 0L)
            }
            if (stallCandidateSinceMs == 0L) {
                return StallCheckResult(stalled = false, nextStallCandidateSinceMs = nowMs)
            }
            val stalled = (nowMs - lastOutputAtMs >= STALL_WATCHDOG_MS) &&
                (nowMs - stallCandidateSinceMs >= STALL_WATCHDOG_MS)
            return StallCheckResult(
                stalled = stalled,
                nextStallCandidateSinceMs = if (stalled) 0L else stallCandidateSinceMs,
            )
        }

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
                                in 0..18, in 22..31 -> hasVclSlice = true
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
            while (i + 2 < end) {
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
