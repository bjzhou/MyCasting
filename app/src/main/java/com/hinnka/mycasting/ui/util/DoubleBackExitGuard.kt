package com.hinnka.mycasting.ui.util

/**
 * Debounce guard requiring two Back key presses within [windowMs] (default 2 seconds)
 * before confirming exit from an active cast session or the standby screen.
 */
class DoubleBackExitGuard(
    private val windowMs: Long = DEFAULT_WINDOW_MS,
    private val nowProvider: () -> Long = { System.currentTimeMillis() },
) {
    private var lastPressMs: Long = UNSET

    /**
     * Records a Back key press.
     * @return `true` if this is the second press within [windowMs] (confirmed exit),
     * `false` if this is the first press (caller should display a confirmation prompt).
     */
    fun onBackPressed(): Boolean {
        val now = nowProvider()
        val previous = lastPressMs
        return if (previous != UNSET && (now - previous) in 0L..windowMs) {
            lastPressMs = UNSET
            true
        } else {
            lastPressMs = now
            false
        }
    }

    /**
     * Clears any pending confirmation window (e.g., when a cast session stops or changes).
     */
    fun reset() {
        lastPressMs = UNSET
    }

    companion object {
        const val DEFAULT_WINDOW_MS = 2_000L
        private const val UNSET = Long.MIN_VALUE
    }
}
