package io.github.tuxwheel.background

/**
 * Per-wheel standby deadlines of the black box session, on the monotonic clock.
 *
 * Two kinds of standby exist:
 * - an ordinary standby (timeout reached, wheel handed over) is lifted as soon as the wheel
 *   stops being present: a wheel that was powered off and comes back deserves a fresh try;
 * - a flapping cooldown survives absence. A bouncing link makes the wheel stop and resume
 *   advertising on every bounce, so presence flickers exactly while the cooldown is needed.
 *   Lifting it on absence let the wheel reconnect as soon as it advertised again, which
 *   restored the screen-off connect/disconnect loop the cooldown was meant to stop.
 */
internal class WheelStandby {
    private val until = mutableMapOf<String, Long>()
    private val survivesAbsence = mutableSetOf<String>()

    fun sleep(address: String, untilMillis: Long, survivesAbsence: Boolean = false) {
        until[address] = untilMillis
        if (survivesAbsence) this.survivesAbsence += address else this.survivesAbsence -= address
    }

    /** Drops expired deadlines, then lifts ordinary standbys of wheels that are no longer present. */
    fun refresh(present: Set<String>, now: Long) {
        val lifted = until.filter { (address, deadline) ->
            deadline <= now || (address !in present && address !in survivesAbsence)
        }.keys
        until.keys.removeAll(lifted)
        survivesAbsence.removeAll(lifted)
    }

    fun isAwake(address: String, now: Long): Boolean = (until[address] ?: 0L) <= now
}
