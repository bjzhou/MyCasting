package com.hinnka.mycasting.ui

import com.hinnka.mycasting.ui.util.DoubleBackExitGuard
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class DoubleBackExitGuardTest {

    @Test
    fun `first press prompts and second press within 2 seconds confirms exit`() {
        var now = 10_000L
        val guard = DoubleBackExitGuard(windowMs = 2_000L, nowProvider = { now })

        assertFalse(guard.onBackPressed())
        now += 1_500L
        assertTrue(guard.onBackPressed())
    }

    @Test
    fun `second press at exact boundary confirms exit`() {
        var now = 5_000L
        val guard = DoubleBackExitGuard(windowMs = 2_000L, nowProvider = { now })

        assertFalse(guard.onBackPressed())
        now += 2_000L
        assertTrue(guard.onBackPressed())
    }

    @Test
    fun `second press after window expires starts a new window`() {
        var now = 1_000L
        val guard = DoubleBackExitGuard(windowMs = 2_000L, nowProvider = { now })

        assertFalse(guard.onBackPressed())
        now += 2_001L
        // Expired -> treated as a new first press
        assertFalse(guard.onBackPressed())
        now += 500L
        // Second press within new window -> confirmed
        assertTrue(guard.onBackPressed())
    }

    @Test
    fun `reset clears pending press and confirmed exit resets state`() {
        var now = 1_000L
        val guard = DoubleBackExitGuard(windowMs = 2_000L, nowProvider = { now })

        assertFalse(guard.onBackPressed())
        guard.reset()
        now += 300L
        assertFalse(guard.onBackPressed())

        now += 300L
        assertTrue(guard.onBackPressed())

        // After confirmed exit, next single press must prompt again
        now += 200L
        assertFalse(guard.onBackPressed())
    }
}
