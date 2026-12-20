package com.hinnka.mycasting.protocol.lanmirror

import android.util.Log
import com.hinnka.mycasting.core.media.ByteBufferPool
import com.hinnka.mycasting.core.model.AppSettings
import java.util.ArrayDeque
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/**
 * Compressed-frame Bluetooth A/V Sync Pacing Queue for 方案 2 (Wi-Fi video + phone BT A2DP audio).
 *
 * Holds incoming Annex-B encoded video access units in a bounded pooled queue *before*
 * `MediaCodec` so hardware decoder output buffer pools on low-end TV/projector SoCs never stall.
 *
 * Key properties:
 * - **Lock-free dynamic [delayMs] (`0..500 ms`)**: can be adjusted live mid-stream without
 *   reconnecting or dropping the session.
 * - **Zero-overhead passthrough at `delayMs == 0`**: when the queue is empty and delay is `0`,
 *   frames emit directly to [onEmit] on the caller's thread with zero copying or thread handoff.
 * - **Accurate PTS-smoothed pacing when `delayMs > 0`**: emits each frame on a high-priority
 *   daemon thread using monotonic `System.nanoTime()` + PTS-anchored jitter smoothing so Wi-Fi
 *   TCP bursts are smoothed out instead of blasting multiple frames into `MediaCodec` in 1 ms,
 *   while strictly preserving FIFO order.
 * - **Bounded backpressure with Zero-Broken-GOP guarantee**: caps buffered depth to [maxFrames]
 *   (default `60`) and [maxBytes] (default `10 MiB`). Never drops a P-frame from the middle of
 *   an active GOP while feeding subsequent P-frames: under overflow, evicts completely superseded
 *   older GOPs first, otherwise tail-drops the incoming P-frame, enters `awaitingKeyFrame` mode
 *   (suppressing all remaining P-frames until the next `IDR`), and invokes [onKeyFrameNeeded]
 *   (rate-limited) so the sender generates a fresh IDR immediately.
 * - **Immediate wake on delay reduction**: lowering [delayMs] immediately signals the pacer thread
 *   so frames already past the new target time flush cleanly without stalling.
 */
class VideoSyncPacer(
    initialDelayMs: Int = 0,
    private val maxFrames: Int = DEFAULT_MAX_FRAMES,
    private val maxBytes: Long = DEFAULT_MAX_BYTES,
    private val bufferPool: ByteBufferPool = ByteBufferPool(),
    private val clockNanoProvider: () -> Long = System::nanoTime,
    private val onKeyFrameNeeded: (() -> Unit)? = null,
    private val keyFrameRequestIntervalNs: Long = DEFAULT_KEYFRAME_REQUEST_INTERVAL_NS,
    private val onEmit: (data: ByteArray, offset: Int, length: Int, ptsUs: Long) -> Unit,
) {

    enum class FrameType {
        CONFIG,
        IDR,
        FRAME,
    }

    private data class QueuedUnit(
        val pooledBuffer: ByteBufferPool.PooledBuffer,
        val length: Int,
        val ptsUs: Long,
        val frameType: FrameType,
        val arrivalMonoNs: Long,
        val scheduledOriginNs: Long,
    )

    private data class CapacityOutcome(
        val accepted: Boolean,
        val needKeyFrame: Boolean,
    )

    private val delayMsAtomic = AtomicInteger(AppSettings.clampBtAudioSyncDelayMs(initialDelayMs))
    private val queuedCountAtomic = AtomicInteger(0)
    private val activePacedCount = AtomicInteger(0)
    private val queuedBytesAtomic = AtomicLong(0L)
    private val droppedFramesAtomic = AtomicLong(0L)
    private val emittedFramesAtomic = AtomicLong(0L)
    private val awaitingKeyFrameAtomic = AtomicBoolean(false)
    private val lastKeyFrameRequestNs = AtomicLong(Long.MIN_VALUE)
    private val stopped = AtomicBoolean(false)

    private val queueLock = ReentrantLock()
    private val queueCondition = queueLock.newCondition()
    private val queue = ArrayDeque<QueuedUnit>()

    // PTS-anchored jitter-smoothing clock state (guarded by [queueLock])
    private var hasClockAnchor = false
    private var clockAnchorOffsetNs = 0L
    private var lastAnchorPtsUs = 0L
    private var lastScheduledOriginNs = Long.MIN_VALUE

    // Guards onEmit invocation so passthrough and pacer drain never interleave out of order.
    private val emitLock = Any()

    private var pacerThread: Thread? = null

    /**
     * Current Bluetooth A/V sync video delay in milliseconds (`0..500`).
     * Reading and updating are thread-safe and lock-free on the hot path; reducing the delay
     * immediately wakes the pacing thread to release newly due frames.
     */
    var delayMs: Int
        get() = delayMsAtomic.get()
        set(value) {
            val clamped = AppSettings.clampBtAudioSyncDelayMs(value)
            val previous = delayMsAtomic.getAndSet(clamped)
            if (clamped != previous && (clamped < previous || activePacedCount.get() > 0)) {
                queueLock.withLock {
                    queueCondition.signalAll()
                }
            }
        }

    val queuedFrameCount: Int
        get() = queuedCountAtomic.get()

    val queuedBytes: Long
        get() = queuedBytesAtomic.get()

    val droppedFrameCount: Long
        get() = droppedFramesAtomic.get()

    val emittedFrameCount: Long
        get() = emittedFramesAtomic.get()

    val isAwaitingKeyFrame: Boolean
        get() = awaitingKeyFrameAtomic.get()

    /**
     * Submits a compressed Annex-B video access unit from a byte slice.
     * When `delayMs == 0` and no backlog is pending, emits immediately with zero copies.
     */
    fun submit(
        data: ByteArray,
        offset: Int = 0,
        length: Int = data.size - offset,
        ptsUs: Long,
        frameType: FrameType = FrameType.FRAME,
    ) {
        if (stopped.get() || length <= 0 || offset < 0 || offset + length > data.size) return

        // Zero-Broken-GOP: never feed P-frames while awaiting a recovery IDR.
        if (frameType == FrameType.FRAME && awaitingKeyFrameAtomic.get()) {
            droppedFramesAtomic.incrementAndGet()
            maybeNotifyKeyFrameNeeded()
            return
        }

        // Fast zero-overhead passthrough when delay is 0 and no paced frames are queued or in-flight.
        if (delayMsAtomic.get() == 0 && activePacedCount.get() == 0) {
            var suppressedByKeyFrameWait = false
            synchronized(emitLock) {
                if (!stopped.get() && delayMsAtomic.get() == 0 && activePacedCount.get() == 0) {
                    if (frameType == FrameType.FRAME && awaitingKeyFrameAtomic.get()) {
                        droppedFramesAtomic.incrementAndGet()
                        suppressedByKeyFrameWait = true
                    } else {
                        if (frameType == FrameType.IDR) {
                            awaitingKeyFrameAtomic.set(false)
                        }
                        emitSafely(data, offset, length, ptsUs)
                        return
                    }
                }
            }
            if (suppressedByKeyFrameWait) {
                maybeNotifyKeyFrameNeeded()
                return
            }
        }

        val pooled = bufferPool.acquire(length)
        val buf = pooled.buffer
        if (buf.hasArray()) {
            System.arraycopy(data, offset, buf.array(), buf.arrayOffset(), length)
        } else {
            buf.clear()
            buf.put(data, offset, length)
        }
        buf.position(0)
        buf.limit(length)

        enqueuePooled(pooled, length, ptsUs, frameType)
    }

    /**
     * Zero-copy submission transferring ownership of [pooledBuffer] to the pacer.
     * The pacer guarantees [pooledBuffer] will be released after emission, drop, clear, or stop.
     */
    fun submitPooled(
        pooledBuffer: ByteBufferPool.PooledBuffer,
        length: Int,
        ptsUs: Long,
        frameType: FrameType,
    ) {
        if (stopped.get() || length <= 0) {
            pooledBuffer.release()
            return
        }

        // Zero-Broken-GOP: never feed P-frames while awaiting a recovery IDR.
        if (frameType == FrameType.FRAME && awaitingKeyFrameAtomic.get()) {
            pooledBuffer.release()
            droppedFramesAtomic.incrementAndGet()
            maybeNotifyKeyFrameNeeded()
            return
        }

        // Fast zero-overhead passthrough when delay is 0 and no paced frames are queued or in-flight.
        if (delayMsAtomic.get() == 0 && activePacedCount.get() == 0) {
            var suppressedByKeyFrameWait = false
            synchronized(emitLock) {
                if (!stopped.get() && delayMsAtomic.get() == 0 && activePacedCount.get() == 0) {
                    if (frameType == FrameType.FRAME && awaitingKeyFrameAtomic.get()) {
                        pooledBuffer.release()
                        droppedFramesAtomic.incrementAndGet()
                        suppressedByKeyFrameWait = true
                    } else {
                        if (frameType == FrameType.IDR) {
                            awaitingKeyFrameAtomic.set(false)
                        }
                        try {
                            emitPooledBuffer(pooledBuffer, length, ptsUs)
                        } finally {
                            pooledBuffer.release()
                        }
                        return
                    }
                }
            }
            if (suppressedByKeyFrameWait) {
                maybeNotifyKeyFrameNeeded()
                return
            }
        }

        enqueuePooled(pooledBuffer, length, ptsUs, frameType)
    }

    /**
     * Drops and releases all currently queued frames immediately without stopping the pacer.
     */
    fun clear() {
        queueLock.withLock {
            clearQueueLocked()
            awaitingKeyFrameAtomic.set(false)
            queueCondition.signalAll()
        }
    }

    /**
     * Permanently stops the pacer, clears and releases all buffered frames, and terminates
     * the pacing thread cleanly.
     */
    fun stop() {
        if (stopped.getAndSet(true)) return
        val threadToJoin: Thread?
        queueLock.withLock {
            clearQueueLocked()
            awaitingKeyFrameAtomic.set(false)
            threadToJoin = pacerThread
            pacerThread = null
            queueCondition.signalAll()
        }
        if (threadToJoin != null && threadToJoin !== Thread.currentThread()) {
            threadToJoin.interrupt()
            runCatching { threadToJoin.join(STOP_JOIN_TIMEOUT_MS) }
        }
    }

    private fun enqueuePooled(
        pooledBuffer: ByteBufferPool.PooledBuffer,
        length: Int,
        ptsUs: Long,
        frameType: FrameType,
    ) {
        val arrivalNs = clockNanoProvider()

        var accepted = false
        var needKeyFrame = false
        queueLock.withLock {
            if (stopped.get()) {
                pooledBuffer.release()
                return
            }

            if (frameType == FrameType.FRAME && awaitingKeyFrameAtomic.get()) {
                needKeyFrame = true
            } else {
                val outcome = ensureCapacityLocked(incomingLength = length, incomingType = frameType)
                needKeyFrame = outcome.needKeyFrame
                if (outcome.accepted) {
                    if (frameType == FrameType.IDR) {
                        awaitingKeyFrameAtomic.set(false)
                    }
                    val scheduledOriginNs = computeScheduledOriginLocked(arrivalNs, ptsUs, frameType)
                    val unit = QueuedUnit(
                        pooledBuffer = pooledBuffer,
                        length = length,
                        ptsUs = ptsUs,
                        frameType = frameType,
                        arrivalMonoNs = arrivalNs,
                        scheduledOriginNs = scheduledOriginNs,
                    )
                    queue.addLast(unit)
                    queuedCountAtomic.set(queue.size)
                    activePacedCount.incrementAndGet()
                    queuedBytesAtomic.addAndGet(length.toLong())
                    ensurePacerThreadLocked()
                    queueCondition.signalAll()
                    accepted = true
                }
            }
        }

        if (!accepted) {
            pooledBuffer.release()
            droppedFramesAtomic.incrementAndGet()
        }
        if (needKeyFrame) {
            maybeNotifyKeyFrameNeeded()
        }
    }

    /**
     * Enforces [maxFrames] and [maxBytes] caps under backpressure while strictly preserving
     * H.264/HEVC GOP integrity (Zero-Broken-GOP policy):
     * - Never drops an early P-frame from the middle of an active GOP while leaving newer
     *   dependent P-frames queued.
     * - Evicts completely superseded older GOPs (all non-CONFIG frames preceding a newer IDR)
     *   first so intact newer GOPs survive cleanly.
     * - If the active GOP overflows on an incoming P-frame, tail-drops the incoming P-frame,
     *   sets `awaitingKeyFrame = true`, and triggers `onKeyFrameNeeded` so playback stays
     *   artifact-free and recovers on the next IDR.
     * - If a new IDR arrives under overflow, evicts tail P-frames of the previous GOP (leaving
     *   an unbroken prefix) and older IDRs as needed while preserving `CONFIG`.
     */
    private fun ensureCapacityLocked(incomingLength: Int, incomingType: FrameType): CapacityOutcome {
        if (fitsBudgetLocked(incomingLength)) {
            return CapacityOutcome(accepted = true, needKeyFrame = false)
        }

        // Pass 1: Evict complete superseded older GOPs (non-CONFIG frames strictly before a newer IDR).
        evictSupersededGopsLocked(incomingLength)
        if (fitsBudgetLocked(incomingLength)) {
            return CapacityOutcome(accepted = true, needKeyFrame = false)
        }

        // Pass 2: Incoming P-frame still overflows the active GOP -> tail-drop incoming P-frame
        // and suppress all remaining P-frames until a fresh IDR arrives (ZERO broken GOPs!).
        if (incomingType == FrameType.FRAME) {
            awaitingKeyFrameAtomic.set(true)
            return CapacityOutcome(accepted = false, needKeyFrame = true)
        }

        // Pass 3 (incoming is IDR or CONFIG):
        // For CONFIG, first evict any older superseded CONFIG frames.
        if (incomingType == FrameType.CONFIG) {
            val cfgIterator = queue.iterator()
            while (cfgIterator.hasNext() && !fitsBudgetLocked(incomingLength)) {
                val candidate = cfgIterator.next()
                if (candidate.frameType == FrameType.CONFIG) {
                    cfgIterator.remove()
                    releaseEvictedUnitLocked(candidate)
                }
            }
            queuedCountAtomic.set(queue.size)
            if (fitsBudgetLocked(incomingLength)) {
                return CapacityOutcome(accepted = true, needKeyFrame = false)
            }
        }

        // Evict tail P-frames (newest first) from the previous GOP. Removing from the tail preserves
        // an unbroken prefix of the previous GOP! If incoming is CONFIG (not IDR), mark
        // awaitingKeyFrame so no future P-frame references an evicted tail P-frame.
        var evictedActiveTail = false
        val tailIterator = queue.descendingIterator()
        while (tailIterator.hasNext() && !fitsBudgetLocked(incomingLength)) {
            val candidate = tailIterator.next()
            if (candidate.frameType == FrameType.FRAME) {
                tailIterator.remove()
                releaseEvictedUnitLocked(candidate)
                evictedActiveTail = true
            }
        }
        queuedCountAtomic.set(queue.size)
        if (fitsBudgetLocked(incomingLength)) {
            val needIdr = incomingType == FrameType.CONFIG && evictedActiveTail
            if (needIdr) awaitingKeyFrameAtomic.set(true)
            return CapacityOutcome(accepted = true, needKeyFrame = needIdr)
        }

        // Pass 4 (extreme overflow with only CONFIG/IDR queued): drop oldest superseded IDR(s)
        // while keeping CONFIG intact so memory remains bounded.
        var evictedIdr = false
        val idrIterator = queue.iterator()
        while (idrIterator.hasNext() && !fitsBudgetLocked(incomingLength)) {
            val candidate = idrIterator.next()
            if (candidate.frameType == FrameType.IDR) {
                idrIterator.remove()
                releaseEvictedUnitLocked(candidate)
                evictedIdr = true
            }
        }
        queuedCountAtomic.set(queue.size)

        val needIdr = incomingType == FrameType.CONFIG && (evictedActiveTail || evictedIdr)
        if (needIdr) awaitingKeyFrameAtomic.set(true)
        // Always allow CONFIG / IDR through once everything droppable has been reclaimed.
        return CapacityOutcome(accepted = true, needKeyFrame = needIdr)
    }

    /**
     * Drops complete older GOPs that precede a newer queued IDR (preserving CONFIG frames)
     * until [fitsBudgetLocked] succeeds or only the newest GOP remains.
     */
    private fun evictSupersededGopsLocked(incomingLength: Int) {
        while (!fitsBudgetLocked(incomingLength)) {
            // Count how many IDRs exist in the queue; need at least one newer IDR to supersede an older GOP.
            var lastIdrIdx = -1
            var idx = 0
            for (u in queue) {
                if (u.frameType == FrameType.IDR) lastIdrIdx = idx
                idx++
            }
            if (lastIdrIdx <= 0) return

            // Find the first non-CONFIG frame before lastIdrIdx and drop everything up to the next IDR.
            var droppedAny = false
            var seenFirstMedia = false
            val iter = queue.iterator()
            var pos = 0
            while (iter.hasNext() && pos < lastIdrIdx) {
                val u = iter.next()
                pos++
                if (u.frameType == FrameType.CONFIG) continue
                if (seenFirstMedia && u.frameType == FrameType.IDR) {
                    // Reached the start of the next complete GOP; stop after dropping one whole GOP.
                    break
                }
                seenFirstMedia = true
                iter.remove()
                releaseEvictedUnitLocked(u)
                droppedAny = true
            }
            queuedCountAtomic.set(queue.size)
            if (!droppedAny) return
        }
    }

    private fun releaseEvictedUnitLocked(unit: QueuedUnit) {
        unit.pooledBuffer.release()
        activePacedCount.decrementAndGet()
        queuedBytesAtomic.addAndGet(-unit.length.toLong())
        droppedFramesAtomic.incrementAndGet()
    }

    private fun fitsBudgetLocked(incomingLength: Int): Boolean {
        return queue.size < maxFrames && (queuedBytesAtomic.get() + incomingLength <= maxBytes)
    }

    /**
     * Computes a monotonic, PTS-anchored schedule origin in local `System.nanoTime()` units.
     * Smooths out Wi-Fi TCP coalescing bursts while gracefully handling arbitrary PTS resets,
     * static-screen pauses, and slight phone-vs-TV clock drift.
     */
    private fun computeScheduledOriginLocked(
        arrivalNs: Long,
        ptsUs: Long,
        frameType: FrameType,
    ): Long {
        if (frameType == FrameType.CONFIG || ptsUs <= 0L) {
            return if (lastScheduledOriginNs != Long.MIN_VALUE) {
                maxOf(arrivalNs, lastScheduledOriginNs)
            } else {
                arrivalNs
            }
        }

        val ptsNs = ptsUs * 1_000L
        val rawOffsetNs = arrivalNs - ptsNs
        val ptsDeltaUs = ptsUs - lastAnchorPtsUs
        val resetAnchor = !hasClockAnchor ||
            ptsDeltaUs <= 0L ||
            ptsDeltaUs > MAX_PTS_JUMP_US

        val scheduledOriginNs = if (resetAnchor) {
            hasClockAnchor = true
            clockAnchorOffsetNs = rawOffsetNs
            lastAnchorPtsUs = ptsUs
            arrivalNs
        } else {
            lastAnchorPtsUs = ptsUs
            if (rawOffsetNs < clockAnchorOffsetNs) {
                // Earlier arrival establishes a tighter (lower-jitter) transit baseline.
                clockAnchorOffsetNs = rawOffsetNs
            } else {
                // Late arrival (Wi-Fi burst) or gentle quartz drift: track drift slowly while
                // keeping the frame anchored to its true PTS cadence.
                clockAnchorOffsetNs += (rawOffsetNs - clockAnchorOffsetNs) / CLOCK_DRIFT_DIVISOR
            }
            val idealOriginNs = clockAnchorOffsetNs + ptsNs
            idealOriginNs.coerceIn(
                arrivalNs - MAX_JITTER_CORRECTION_NS,
                arrivalNs + MAX_FUTURE_SCHEDULE_NS,
            )
        }

        val monotonicOriginNs = if (lastScheduledOriginNs != Long.MIN_VALUE) {
            maxOf(scheduledOriginNs, lastScheduledOriginNs)
        } else {
            scheduledOriginNs
        }
        lastScheduledOriginNs = monotonicOriginNs
        return monotonicOriginNs
    }

    private fun maybeNotifyKeyFrameNeeded() {
        val callback = onKeyFrameNeeded ?: return
        val nowNs = clockNanoProvider()
        while (true) {
            val last = lastKeyFrameRequestNs.get()
            if (last != Long.MIN_VALUE && nowNs - last < keyFrameRequestIntervalNs) {
                return
            }
            if (lastKeyFrameRequestNs.compareAndSet(last, nowNs)) {
                break
            }
        }
        try {
            callback()
        } catch (e: Exception) {
            Log.w(TAG, "VideoSyncPacer onKeyFrameNeeded callback failed", e)
        }
    }

    private fun ensurePacerThreadLocked() {
        val existing = pacerThread
        if (existing != null && existing.isAlive) return
        val thread = Thread(::pacerLoop, "LanMirror-SyncPacer").apply {
            isDaemon = true
            priority = Thread.MAX_PRIORITY
            start()
        }
        pacerThread = thread
    }

    private fun pacerLoop() {
        while (!stopped.get()) {
            var readyUnit: QueuedUnit? = null

            queueLock.withLock {
                while (!stopped.get()) {
                    val head = queue.peekFirst()
                    if (head == null) {
                        try {
                            queueCondition.await()
                        } catch (_: InterruptedException) {
                            if (stopped.get()) return
                        }
                        continue
                    }

                    val targetDelayNs = delayMsAtomic.get().toLong() * NANOS_PER_MS
                    val dueNs = if (targetDelayNs == 0L) {
                        head.arrivalMonoNs
                    } else {
                        head.scheduledOriginNs + targetDelayNs
                    }
                    val remainingNs = dueNs - clockNanoProvider()
                    if (remainingNs <= 0L) {
                        readyUnit = queue.removeFirst()
                        queuedCountAtomic.set(queue.size)
                        queuedBytesAtomic.addAndGet(-head.length.toLong())
                        break
                    }

                    try {
                        queueCondition.awaitNanos(remainingNs)
                    } catch (_: InterruptedException) {
                        if (stopped.get()) return
                    }
                }
            }

            val unit = readyUnit ?: continue
            try {
                synchronized(emitLock) {
                    if (!stopped.get()) {
                        emitPooledBuffer(unit.pooledBuffer, unit.length, unit.ptsUs)
                    }
                }
            } finally {
                activePacedCount.decrementAndGet()
                unit.pooledBuffer.release()
            }
        }
    }

    private fun emitPooledBuffer(
        pooledBuffer: ByteBufferPool.PooledBuffer,
        length: Int,
        ptsUs: Long,
    ) {
        val buf = pooledBuffer.buffer
        if (buf.hasArray()) {
            emitSafely(buf.array(), buf.arrayOffset(), length, ptsUs)
        } else {
            val copy = ByteArray(length)
            val dup = buf.duplicate()
            dup.position(0)
            dup.limit(length)
            dup.get(copy)
            emitSafely(copy, 0, length, ptsUs)
        }
    }

    private fun emitSafely(data: ByteArray, offset: Int, length: Int, ptsUs: Long) {
        try {
            onEmit(data, offset, length, ptsUs)
            emittedFramesAtomic.incrementAndGet()
        } catch (e: Exception) {
            Log.w(TAG, "VideoSyncPacer emit callback failed", e)
        }
    }

    private fun clearQueueLocked() {
        var removed = 0
        while (queue.isNotEmpty()) {
            val item = queue.removeFirst()
            item.pooledBuffer.release()
            removed++
        }
        if (removed > 0) {
            activePacedCount.addAndGet(-removed)
        }
        queuedCountAtomic.set(0)
        queuedBytesAtomic.set(0L)
        hasClockAnchor = false
        clockAnchorOffsetNs = 0L
        lastAnchorPtsUs = 0L
        lastScheduledOriginNs = Long.MIN_VALUE
    }

    companion object {
        private const val TAG = "VideoSyncPacer"
        private const val NANOS_PER_MS = 1_000_000L
        private const val STOP_JOIN_TIMEOUT_MS = 500L

        const val DEFAULT_MAX_FRAMES: Int = 60
        const val DEFAULT_MAX_BYTES: Long = 10L * 1024L * 1024L // 10 MiB cap
        const val DEFAULT_KEYFRAME_REQUEST_INTERVAL_NS: Long = 500_000_000L // 500 ms

        private const val MAX_PTS_JUMP_US: Long = 500_000L // 500 ms
        private const val MAX_JITTER_CORRECTION_NS: Long = 150_000_000L // 150 ms
        private const val MAX_FUTURE_SCHEDULE_NS: Long = 50_000_000L // 50 ms
        private const val CLOCK_DRIFT_DIVISOR: Long = 64L
    }
}
