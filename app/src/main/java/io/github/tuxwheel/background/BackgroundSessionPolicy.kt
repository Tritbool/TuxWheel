package io.github.tuxwheel.background

/** Monotonic times let the same policy run with the screen off and across wall-clock changes. */
internal class BackgroundSessionPolicy {
    var address: String? = null
        private set
    private var disconnectedAt: Long? = null
    private var choiceStartedAt: Long? = null
    private var lastAttemptAt: Long? = null
    private var connectedAt: Long? = null
    private var rapidDrops = 0

    fun choose(
        wheels: List<String>,
        present: Set<String>,
        blocked: Set<String>,
        now: Long,
        priorityWaitMillis: Long,
    ): String? = pick(wheels.filter { it in present && it !in blocked }, wheels, now, priorityWaitMillis)

    /**
     * Re-evaluates the connection target across every known wheel while a session is running, so a
     * failing or vanished wheel no longer stays pinned. The current wheel is demoted to the end of
     * the candidate list so present alternatives get their turn, without resetting the session
     * grace window.
     */
    fun rechoose(
        wheels: List<String>,
        present: Set<String>,
        blocked: Set<String>,
        now: Long,
        priorityWaitMillis: Long,
    ): String? {
        val current = address ?: return choose(wheels, present, blocked, now, priorityWaitMillis)
        val eligible = wheels.filter { it in present && it !in blocked }
        val demoted = eligible.filter { it != current } + listOfNotNull(current.takeIf { it in eligible })
        return pick(demoted, wheels, now, priorityWaitMillis)
    }

    private fun pick(
        candidates: List<String>,
        wheels: List<String>,
        now: Long,
        priorityWaitMillis: Long,
    ): String? {
        if (candidates.isEmpty()) {
            choiceStartedAt = null
            return null
        }
        val started = choiceStartedAt ?: now.also { choiceStartedAt = it }
        val best = candidates.first()
        if (best != wheels.firstOrNull() && now - started < priorityWaitMillis) return null
        choiceStartedAt = null
        return best
    }

    /** Switches the session to another wheel without resetting the disconnection grace window. */
    fun retarget(address: String, now: Long) {
        this.address = address
        lastAttemptAt = now
        choiceStartedAt = null
    }

    fun begin(address: String, now: Long) {
        this.address = address
        disconnectedAt = now
        lastAttemptAt = now
        choiceStartedAt = null
    }

    fun updateConnection(connected: Boolean, now: Long) {
        if (connected) disconnectedAt = null
        else if (address != null && disconnectedAt == null) disconnectedAt = now
    }

    /**
     * Tracks how long each link actually held. Screen-off BLE drops on aggressive OEMs bounce
     * the link: connect, drop a few seconds later, reconnect. Hammering the wheel every retry
     * slot only spins the loop and floods the shelf with notifications, so a wheel that keeps
     * dropping before its link proved stable goes on an escalating standby instead.
     *
     * Returns the standby duration to impose on the wheel when the drop counter hits the
     * limit, null when no cooldown is due. A link that survives [STABLE_CONNECTION_MILLIS]
     * clears the counter.
     */
    fun updateConnectionStability(connected: Boolean, now: Long): Long? {
        if (connected) {
            if (connectedAt == null) connectedAt = now
            if (now - requireNotNull(connectedAt) >= STABLE_CONNECTION_MILLIS) rapidDrops = 0
            return null
        }
        val startedAt = connectedAt ?: return null
        connectedAt = null
        if (now - startedAt >= STABLE_CONNECTION_MILLIS) {
            rapidDrops = 0
            return null
        }
        rapidDrops++
        if (rapidDrops < RAPID_DROP_LIMIT) return null
        return RAPID_DROP_BACKOFF_MILLIS
            .dropLast(1)
            .getOrNull(rapidDrops - RAPID_DROP_LIMIT)
            ?: RAPID_DROP_BACKOFF_MILLIS.last()
    }

    /** True once the current link has been up long enough to count as stable. */
    fun connectionStable(now: Long): Boolean =
        connectedAt != null && now - requireNotNull(connectedAt) >= CONNECTED_EVENT_STABLE_MILLIS

    fun expired(now: Long, timeoutMillis: Long): Boolean =
        disconnectedAt?.let { now - it >= timeoutMillis } == true

    fun canRetry(now: Long): Boolean = lastAttemptAt?.let { now - it >= 30_000 } != false

    fun attempting(now: Long) {
        lastAttemptAt = now
    }

    fun end() {
        address = null
        disconnectedAt = null
        lastAttemptAt = null
        choiceStartedAt = null
        connectedAt = null
    }

    companion object {
        /** A link that survives this long counts as stable and clears the drop counter. */
        internal const val STABLE_CONNECTION_MILLIS = 60_000L

        /** The connected event is only posted once the link has held this long. */
        internal const val CONNECTED_EVENT_STABLE_MILLIS = 15_000L
        internal const val RAPID_DROP_LIMIT = 3
        internal val RAPID_DROP_BACKOFF_MILLIS = longArrayOf(60_000L, 120_000L, 300_000L, 600_000L)
    }
}
