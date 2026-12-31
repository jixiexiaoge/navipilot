package com.jixiexiaoge.drivingassist.data

/**
 * Pure monotonic-time watchdog for stalled telemetry connections.
 *
 * Distinguishes two phases when a socket stays open but stops delivering frames:
 * 1. [WatchdogAction.STALE] after [staleAfterMs] so UI can mark values stale.
 * 2. [WatchdogAction.RESTART] after [currentRestartAfterMs], doubling backoff
 *    up to [maxRestartAfterMs] until fresh data arrives.
 */
internal enum class WatchdogAction { NONE, STALE, RESTART }

internal class DataWatchdog(
    private val staleAfterMs: Long = DEFAULT_STALE_AFTER_MS,
    private val restartAfterMs: Long = DEFAULT_RESTART_AFTER_MS,
    private val maxRestartAfterMs: Long = DEFAULT_MAX_RESTART_AFTER_MS,
) {
    companion object {
        const val DEFAULT_STALE_AFTER_MS = 1_500L
        const val DEFAULT_RESTART_AFTER_MS = 4_000L
        const val DEFAULT_MAX_RESTART_AFTER_MS = 30_000L
    }

    private var lastActivityMs = 0L
    private var armed = false
    private var receiving = false
    @Volatile var lastInterruptionAtMs: Long? = null
        private set

    fun interrupted(wallMs: Long) {
        if (receiving) lastInterruptionAtMs = wallMs
        receiving = false
    }

    var stale: Boolean = false
        private set

    var restarts: Int = 0
        private set

    val currentRestartAfterMs: Long
        get() {
            val shift = restarts.coerceIn(0, 10)
            return (restartAfterMs shl shift).coerceAtMost(maxRestartAfterMs)
        }

    fun connected(nowMs: Long) {
        armed = true
        lastActivityMs = nowMs
        stale = false
    }

    fun reset() {
        armed = false
        receiving = false
        lastInterruptionAtMs = null
        lastActivityMs = 0L
        stale = false
        restarts = 0
    }

    /** Records incoming data; returns true if this ends a stale period. */
    fun onData(nowMs: Long): Boolean {
        receiving = true
        armed = true
        lastActivityMs = nowMs
        restarts = 0
        val wasStale = stale
        stale = false
        return wasStale
    }

    fun check(nowMs: Long): WatchdogAction {
        if (!armed) return WatchdogAction.NONE
        val gap = nowMs - lastActivityMs
        if (gap < 0L) {
            lastActivityMs = nowMs
            return WatchdogAction.NONE
        }
        if (gap >= currentRestartAfterMs) {
            restarts++
            lastActivityMs = nowMs
            stale = true
            return WatchdogAction.RESTART
        }
        if (gap >= staleAfterMs && !stale) {
            stale = true
            return WatchdogAction.STALE
        }
        return WatchdogAction.NONE
    }
}
