package com.hinnka.mycasting.core.media

import java.nio.ByteBuffer
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/**
 * Bounded, bucketed ByteBuffer pool designed to eliminate per-frame GC pauses
 * on memory-constrained Android TV and projector SoCs.
 */
class ByteBufferPool(
    private val maxTotalBytes: Long = DEFAULT_MAX_TOTAL_BYTES,
    private val direct: Boolean = false,
) {

    class PooledBuffer internal constructor(
        val buffer: ByteBuffer,
        private val bucketIndex: Int,
        private val pool: ByteBufferPool,
    ) {
        private val released = AtomicBoolean(false)

        fun release() {
            if (released.compareAndSet(false, true)) {
                pool.recycle(buffer, bucketIndex)
            }
        }
    }

    private val buckets: Array<ConcurrentLinkedQueue<ByteBuffer>> =
        Array(BUCKET_SIZES.size) { ConcurrentLinkedQueue() }

    private val pooledBytes = AtomicLong(0L)
    private val hitCount = AtomicLong(0L)
    private val missCount = AtomicLong(0L)

    val currentPooledBytes: Long
        get() = pooledBytes.get()

    val hits: Long
        get() = hitCount.get()

    val misses: Long
        get() = missCount.get()

    fun acquire(minCapacity: Int): PooledBuffer {
        val safeCapacity = minCapacity.coerceAtLeast(1)
        val bucketIndex = findBucketIndex(safeCapacity)
        if (bucketIndex >= 0) {
            val recycled = buckets[bucketIndex].poll()
            if (recycled != null) {
                pooledBytes.addAndGet(-recycled.capacity().toLong())
                hitCount.incrementAndGet()
                recycled.clear()
                return PooledBuffer(recycled, bucketIndex, this)
            }
            missCount.incrementAndGet()
            val allocated = allocateBuffer(BUCKET_SIZES[bucketIndex])
            return PooledBuffer(allocated, bucketIndex, this)
        }

        // Oversized buffer: allocate directly and do not retain in pool.
        missCount.incrementAndGet()
        return PooledBuffer(allocateBuffer(safeCapacity), -1, this)
    }

    private fun recycle(buffer: ByteBuffer, bucketIndex: Int) {
        if (bucketIndex < 0 || bucketIndex >= buckets.size) return
        val capacity = buffer.capacity().toLong()
        while (true) {
            val current = pooledBytes.get()
            if (current + capacity > maxTotalBytes) {
                return
            }
            if (pooledBytes.compareAndSet(current, current + capacity)) {
                buffer.clear()
                buckets[bucketIndex].offer(buffer)
                return
            }
        }
    }

    /**
     * Releases half of cached buffers under moderate memory pressure.
     */
    fun trim() {
        for (queue in buckets) {
            var count = queue.size / 2
            while (count > 0) {
                val buf = queue.poll() ?: break
                pooledBytes.addAndGet(-buf.capacity().toLong())
                count--
            }
        }
    }

    /**
     * Clears all cached buffers immediately (e.g. session end or critical memory trim).
     */
    fun clear() {
        for (queue in buckets) {
            while (true) {
                val buf = queue.poll() ?: break
                pooledBytes.addAndGet(-buf.capacity().toLong())
            }
        }
    }

    private fun allocateBuffer(size: Int): ByteBuffer {
        return if (direct) ByteBuffer.allocateDirect(size) else ByteBuffer.allocate(size)
    }

    private fun findBucketIndex(minCapacity: Int): Int {
        for (i in BUCKET_SIZES.indices) {
            if (BUCKET_SIZES[i] >= minCapacity) return i
        }
        return -1
    }

    companion object {
        const val DEFAULT_MAX_TOTAL_BYTES: Long = 8L * 1024L * 1024L // 8 MB cap for low-RAM TVs

        private val BUCKET_SIZES = intArrayOf(
            4 * 1024,
            16 * 1024,
            64 * 1024,
            256 * 1024,
            512 * 1024,
            1024 * 1024,
            2 * 1024 * 1024,
        )
    }
}
