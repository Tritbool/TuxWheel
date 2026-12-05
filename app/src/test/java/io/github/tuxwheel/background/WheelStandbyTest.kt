package io.github.tuxwheel.background

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class WheelStandbyTest {
    private val wheel = "AA:BB:CC:DD:EE:01"

    /**
     * Regression: screen off, the link bounces. After three short links the policy imposes a
     * cooldown, but the bouncing wheel briefly stops advertising, so it leaves the presence
     * set. The cooldown used to be wiped at that moment and the wheel reconnected as soon as
     * it advertised again, so the loop never stopped.
     */
    @Test fun `flapping cooldown survives the wheel briefly leaving presence`() {
        val policy = BackgroundSessionPolicy()
        val standby = WheelStandby()
        var now = 0L
        var cooldown: Long? = null
        repeat(BackgroundSessionPolicy.RAPID_DROP_LIMIT) {
            policy.updateConnectionStability(true, now)
            now += 5_000
            cooldown = policy.updateConnectionStability(false, now)
            now += 1_000
        }
        val imposed = requireNotNull(cooldown)
        assertEquals(BackgroundSessionPolicy.RAPID_DROP_BACKOFF_MILLIS.first(), imposed)
        standby.sleep(wheel, now + imposed, survivesAbsence = true)

        standby.refresh(present = emptySet(), now = now + 1_000)
        standby.refresh(present = setOf(wheel), now = now + 2_000)
        assertFalse(standby.isAwake(wheel, now + 2_000))

        standby.refresh(present = setOf(wheel), now = now + imposed)
        assertTrue(standby.isAwake(wheel, now + imposed))
    }

    @Test fun `ordinary standby is still lifted when the wheel goes away`() {
        val standby = WheelStandby()
        standby.sleep(wheel, 900_000)
        standby.refresh(present = setOf(wheel), now = 1_000)
        assertFalse(standby.isAwake(wheel, 1_000))
        standby.refresh(present = emptySet(), now = 2_000)
        assertTrue(standby.isAwake(wheel, 2_000))
    }

    @Test fun `an ordinary standby replaces a cooldown and loses its absence protection`() {
        val standby = WheelStandby()
        standby.sleep(wheel, 60_000, survivesAbsence = true)
        standby.sleep(wheel, 120_000)
        standby.refresh(present = emptySet(), now = 1_000)
        assertTrue(standby.isAwake(wheel, 1_000))
    }

    @Test fun `expired cooldown is forgotten so a later absence does not keep it`() {
        val standby = WheelStandby()
        standby.sleep(wheel, 60_000, survivesAbsence = true)
        standby.refresh(present = emptySet(), now = 60_000)
        standby.sleep(wheel, 200_000)
        standby.refresh(present = emptySet(), now = 61_000)
        assertEquals(true, standby.isAwake(wheel, 61_000))
    }
}
