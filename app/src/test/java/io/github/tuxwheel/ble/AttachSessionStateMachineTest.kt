package io.github.tuxwheel.ble

import com.google.common.truth.Truth.assertThat
import org.junit.Test

class AttachSessionStateMachineTest {

    private class FakeClock(var value: Long = 1_000L) {
        fun advance(ms: Long) {
            value += ms
        }
    }

    private fun machine(clock: FakeClock) = AttachSessionStateMachine(now = { clock.value })

    @Test
    fun `startAttach moves to ATTACHING and emits the address`() {
        val clock = FakeClock()
        val machine = machine(clock)

        val event = machine.startAttach("AA:BB:CC:DD:EE:FF")

        assertThat(event).isEqualTo(AttachSessionEvent.AttachStarted("AA:BB:CC:DD:EE:FF"))
        assertThat(machine.phase).isEqualTo(AttachSessionPhase.ATTACHING)
        assertThat(machine.address).isEqualTo("AA:BB:CC:DD:EE:FF")
    }

    @Test
    fun `a second attach attempt is refused while one is running`() {
        val machine = machine(FakeClock())

        machine.startAttach("AA:BB:CC:DD:EE:FF")

        assertThat(machine.startAttach("11:22:33:44:55:66")).isNull()
        assertThat(machine.address).isEqualTo("AA:BB:CC:DD:EE:FF")
    }

    @Test
    fun `onConnected reports the attach duration`() {
        val clock = FakeClock()
        val machine = machine(clock)
        machine.startAttach("AA:BB:CC:DD:EE:FF")
        clock.advance(1_500)

        val event = machine.onConnected()

        assertThat(event).isEqualTo(AttachSessionEvent.Attached("AA:BB:CC:DD:EE:FF", 1_500))
        assertThat(machine.phase).isEqualTo(AttachSessionPhase.ATTACHED)
    }

    @Test
    fun `onConnected is ignored unless an attach is in progress`() {
        val machine = machine(FakeClock())

        assertThat(machine.onConnected()).isNull()
        assertThat(machine.phase).isEqualTo(AttachSessionPhase.IDLE)

        machine.startAttach("AA:BB:CC:DD:EE:FF")
        machine.onConnected()
        assertThat(machine.onConnected()).isNull()
        assertThat(machine.phase).isEqualTo(AttachSessionPhase.ATTACHED)
    }

    @Test
    fun `failure before the link is up reports the status 133 shape`() {
        val clock = FakeClock()
        val machine = machine(clock)
        machine.startAttach("AA:BB:CC:DD:EE:FF")
        clock.advance(30_000)

        val event = machine.onFailure()

        assertThat(event).isEqualTo(AttachSessionEvent.AttachFailed("AA:BB:CC:DD:EE:FF", 30_000))
        assertThat(machine.phase).isEqualTo(AttachSessionPhase.FAILED)
    }

    @Test
    fun `onFailure is ignored once attached`() {
        val machine = machine(FakeClock())
        machine.startAttach("AA:BB:CC:DD:EE:FF")
        machine.onConnected()

        assertThat(machine.onFailure()).isNull()
        assertThat(machine.phase).isEqualTo(AttachSessionPhase.ATTACHED)
    }

    @Test
    fun `link loss while attached detaches by peer with the attached duration`() {
        val clock = FakeClock()
        val machine = machine(clock)
        machine.startAttach("AA:BB:CC:DD:EE:FF")
        clock.advance(2_000)
        machine.onConnected()
        clock.advance(120_000)

        val event = machine.onLinkLost()

        assertThat(event).isEqualTo(AttachSessionEvent.DetachedByPeer("AA:BB:CC:DD:EE:FF", 120_000))
        assertThat(machine.phase).isEqualTo(AttachSessionPhase.PEER_DETACHED)
    }

    @Test
    fun `onLinkLost is ignored while still attaching`() {
        val machine = machine(FakeClock())
        machine.startAttach("AA:BB:CC:DD:EE:FF")

        assertThat(machine.onLinkLost()).isNull()
        assertThat(machine.phase).isEqualTo(AttachSessionPhase.ATTACHING)
    }

    @Test
    fun `stop resets the machine and allows a fresh attach`() {
        val clock = FakeClock()
        val machine = machine(clock)
        machine.startAttach("AA:BB:CC:DD:EE:FF")
        machine.onConnected()
        clock.advance(500)

        val stopped = machine.stop()

        assertThat(stopped).isEqualTo(AttachSessionEvent.Stopped("AA:BB:CC:DD:EE:FF"))
        assertThat(machine.phase).isEqualTo(AttachSessionPhase.IDLE)
        assertThat(machine.address).isNull()
        assertThat(machine.isAttachingOrAttached).isFalse()

        clock.advance(600)
        val restarted = machine.startAttach("11:22:33:44:55:66")
        assertThat(restarted).isEqualTo(AttachSessionEvent.AttachStarted("11:22:33:44:55:66"))
        assertThat(machine.phase).isEqualTo(AttachSessionPhase.ATTACHING)
    }

    @Test
    fun `stop is idempotent on an idle machine`() {
        val machine = machine(FakeClock())

        assertThat(machine.stop()).isNull()
        assertThat(machine.phase).isEqualTo(AttachSessionPhase.IDLE)
    }

    @Test
    fun `a failed attach can be retried without an intermediate stop`() {
        val machine = machine(FakeClock())
        machine.startAttach("AA:BB:CC:DD:EE:FF")
        machine.onFailure()

        val retried = machine.startAttach("AA:BB:CC:DD:EE:FF")

        assertThat(retried).isEqualTo(AttachSessionEvent.AttachStarted("AA:BB:CC:DD:EE:FF"))
        assertThat(machine.phase).isEqualTo(AttachSessionPhase.ATTACHING)
    }

    @Test
    fun `peer detach clears the active attach before resuming a normal connection`() {
        val machine = machine(FakeClock())
        machine.startAttach("AA:BB:CC:DD:EE:FF")
        machine.onConnected()
        machine.onLinkLost()
        assertThat(machine.isAttachingOrAttached).isFalse()

        // Resuming a normal TuxWheel connection must not be seen as an attach session.
        assertThat(machine.onConnected()).isNull()

        assertThat(machine.stop()).isEqualTo(AttachSessionEvent.Stopped("AA:BB:CC:DD:EE:FF"))
        assertThat(machine.phase).isEqualTo(AttachSessionPhase.IDLE)
    }
}
