package com.hinnka.mycasting.core.media

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ByteBufferPoolTest {

    @Test
    fun acquireAndReleaseReusesBucketedBuffer() {
        val pool = ByteBufferPool(maxTotalBytes = 1024 * 1024)

        val first = pool.acquire(1000)
        assertEquals(4 * 1024, first.buffer.capacity())
        assertEquals(0L, pool.hits)
        assertEquals(1L, pool.misses)

        first.release()
        // Double release must be idempotent
        first.release()
        assertEquals(4 * 1024L, pool.currentPooledBytes)

        val second = pool.acquire(2000)
        assertEquals(1L, pool.hits)
        assertEquals(0L, pool.currentPooledBytes)
        second.release()
    }

    @Test
    fun respectsMaxTotalBytesCap() {
        val pool = ByteBufferPool(maxTotalBytes = 8 * 1024)
        val b1 = pool.acquire(4096)
        val b2 = pool.acquire(4096)
        val b3 = pool.acquire(4096)

        b1.release()
        b2.release()
        b3.release()

        assertTrue(pool.currentPooledBytes <= 8 * 1024)
        pool.clear()
        assertEquals(0L, pool.currentPooledBytes)
    }

    @Test
    fun oversizedBufferIsNotPooled() {
        val pool = ByteBufferPool(maxTotalBytes = 4 * 1024 * 1024)
        val big = pool.acquire(3 * 1024 * 1024)
        assertEquals(3 * 1024 * 1024, big.buffer.capacity())
        big.release()
        assertEquals(0L, pool.currentPooledBytes)
    }
}
