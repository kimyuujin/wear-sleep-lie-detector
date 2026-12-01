package com.worker.sleeplie.service

/** Why the watchdog ends a session. */
enum class SessionEnd {
    /** [SessionBudget.activeLimitMs] of time inside the active window was used up. */
    ACTIVE_LIMIT,

    /** [SessionBudget.hardCapMs] of wall time since the start. */
    HARD_CAP,

    /** The active window closed after the session had already spent time inside it. */
    WINDOW_CLOSED,
}

/**
 * Pure session-bound policy for the monitor service (one call per watchdog tick).
 *
 * - Active time only accrues inside the active window (or during a streak), so waiting for
 *   the ready tap before the window opens does not use up the 45 minute budget.
 * - A COUNTING/PAUSED streak may run past a limit by at most [streakGraceMs]. A streak lasts
 *   at most target + pause budget (10 + 3 minutes); the default grace of 14 minutes adds a
 *   1 minute margin. The hard cap is absolute beyond that.
 * - Once the session has spent time inside the window, leaving it ends the session at once
 *   instead of waiting hours for the next night's window.
 */
class SessionBudget(
    val activeLimitMs: Long,
    val hardCapMs: Long,
    private val streakGraceMs: Long = STREAK_GRACE_MS,
) {
    var activeMs = 0L
        private set

    fun tick(deltaMs: Long, elapsedMs: Long, inWindow: Boolean, streak: Boolean): SessionEnd? {
        if (inWindow || streak) activeMs += deltaMs.coerceAtLeast(0L)
        if (streak) {
            return when {
                elapsedMs >= hardCapMs + streakGraceMs -> SessionEnd.HARD_CAP
                activeMs >= activeLimitMs + streakGraceMs -> SessionEnd.ACTIVE_LIMIT
                else -> null
            }
        }
        return when {
            elapsedMs >= hardCapMs -> SessionEnd.HARD_CAP
            activeMs >= activeLimitMs -> SessionEnd.ACTIVE_LIMIT
            !inWindow && activeMs > 0 -> SessionEnd.WINDOW_CLOSED
            else -> null
        }
    }

    companion object {
        /** 10 min target + 3 min pause budget + 1 min margin. */
        const val STREAK_GRACE_MS = 14 * 60 * 1000L
    }
}
