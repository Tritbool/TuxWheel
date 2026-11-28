package io.github.tuxwheel.background

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import com.google.common.truth.Truth.assertThat
import io.github.tritbool.euc.ble.core.BLEConstants
import io.github.tuxwheel.ble.BleSessionState
import io.github.tuxwheel.ble.BleSessionViewModel
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [28])
class SessionGuardTest {
    private val context = ApplicationProvider.getApplicationContext<Application>()
    private val state = MutableStateFlow(BleSessionState())
    private val session = mockk<BleSessionViewModel> { every { sessionState } returns state }

    private val connected = BleSessionState(connectionState = BLEConstants.ConnectionState.CONNECTED)

    private fun startedServices() = generateSequence { shadowOf(context).nextStartedService }
        .map { it.component?.className }
        .toList()

    @Test fun `connecting arms the wake lock and the foreground guard`() = runTest {
        val guard = SessionGuard(context, session, backgroundScope)
        guard.start()
        runCurrent()
        assertThat(guard.held).isFalse()

        state.value = connected
        runCurrent()

        assertThat(guard.held).isTrue()
        assertThat(startedServices()).contains(SessionGuardService::class.java.name)
    }

    @Test fun `disconnect keeps the guard through the grace window and drops it after`() = runTest {
        val guard = SessionGuard(context, session, backgroundScope)
        guard.start()
        state.value = connected
        runCurrent()
        assertThat(guard.held).isTrue()

        state.value = BleSessionState()
        runCurrent()
        advanceTimeBy(60_000)
        runCurrent()
        assertThat(guard.held).isTrue()

        advanceTimeBy(40_000)
        runCurrent()
        assertThat(guard.held).isFalse()
    }

    @Test fun `reconnect inside the grace window never lets the guard down`() = runTest {
        val guard = SessionGuard(context, session, backgroundScope)
        guard.start()
        state.value = connected
        runCurrent()

        state.value = BleSessionState()
        advanceTimeBy(30_000)
        runCurrent()
        state.value = connected
        advanceTimeBy(120_000)
        runCurrent()

        assertThat(guard.held).isTrue()
    }

    @Test fun `a session longer than the wake lock cap keeps renewing the guard`() = runTest {
        val guard = SessionGuard(context, session, backgroundScope)
        guard.start()
        state.value = connected
        runCurrent()

        advanceTimeBy(7 * 60 * 60 * 1000L)
        runCurrent()

        assertThat(guard.held).isTrue()
    }

    @Test fun `start is idempotent so a rebooted application cannot stack guards`() = runTest {
        val guard = SessionGuard(context, session, backgroundScope)
        guard.start()
        guard.start()
        state.value = connected
        runCurrent()

        assertThat(startedServices().count { it == SessionGuardService::class.java.name }).isEqualTo(1)
    }
}
