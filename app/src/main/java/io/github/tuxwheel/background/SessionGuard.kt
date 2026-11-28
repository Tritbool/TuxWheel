package io.github.tuxwheel.background

import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.PowerManager
import io.github.tuxwheel.ble.BleSessionViewModel
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import timber.log.Timber

/**
 * Keeps the app alive for as long as a wheel session is open, whatever the screen does.
 *
 * Two independent mechanisms, because they fail independently:
 *
 *  - a partial wake lock, so the CPU keeps running and the library's polling coroutine
 *    (`while(true) { tick(); delay(25) }`) is not frozen when the SoC suspends. A frozen loop
 *    stops polling the wheel, every in-flight query blows its response timeout on resume, and
 *    the link drops;
 *  - [SessionGuardService], a foreground service raising the process priority so the low-memory
 *    killer and the OEM aggressors do not take the app down when the phone is pocketed or
 *    another app is opened.
 *
 * Both are owned by the process, not by an activity: the guard is started from the Application
 * and survives the activities being gone.
 */
class SessionGuard(
    private val context: Context,
    private val session: BleSessionViewModel,
    private val scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate),
) {
    private var wakeLock: PowerManager.WakeLock? = null
    private var releaseJob: Job? = null
    private var refreshJob: Job? = null
    private var started = false

    /** True while the guard is holding the CPU awake. */
    val held: Boolean
        get() = wakeLock?.isHeld == true

    fun start() {
        if (started) return
        started = true
        scope.launch {
            session.sessionState.map { it.isConnected }.distinctUntilChanged().collect { connected ->
                if (connected) keep() else scheduleRelease()
            }
        }
    }

    /**
     * Arms the guard for a live session. Idempotent, and cancels a release already pending so a
     * reconnect during the grace window never lets the guard down.
     */
    internal fun keep() {
        releaseJob?.cancel()
        releaseJob = null
        acquireWakeLock()
        startGuardService()
        refreshJob?.cancel()
        refreshJob = scope.launch {
            while (true) {
                delay(WAKE_LOCK_MAX_MILLIS / 2)
                if (!session.sessionState.value.isConnected) break
                // Re-acquiring a non reference-counted lock only restarts its timeout, so a
                // session left open longer than the cap never loses the CPU.
                wakeLock?.acquire(WAKE_LOCK_MAX_MILLIS)
            }
        }
    }

    /**
     * Lowers the guard, only after a grace period: a dropped link is usually reconnected seconds
     * later, and tearing the guard down and back up would expose the session to a kill right in
     * the middle of the reconnect.
     */
    internal fun scheduleRelease() {
        releaseJob?.cancel()
        releaseJob = scope.launch {
            delay(RELEASE_GRACE_MILLIS)
            if (!session.sessionState.value.isConnected) release()
        }
    }

    internal fun release() {
        releaseJob?.cancel()
        releaseJob = null
        refreshJob?.cancel()
        refreshJob = null
        context.stopService(Intent(context, SessionGuardService::class.java))
        wakeLock?.let { if (it.isHeld) it.release() }
        wakeLock = null
    }

    private fun acquireWakeLock() {
        if (wakeLock != null) return
        val power = context.getSystemService(Context.POWER_SERVICE) as? PowerManager ?: return
        wakeLock = power.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, WAKE_LOCK_TAG).apply {
            setReferenceCounted(false)
            // Bounded so a session left open by a bug cannot hold the CPU forever; the refresh
            // loop re-arms it while the session lives, and the OS drops it with the process.
            acquire(WAKE_LOCK_MAX_MILLIS)
        }
        Timber.i("Session guard acquired the wake lock")
    }

    private fun startGuardService() {
        val intent = Intent(context, SessionGuardService::class.java)
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) context.startForegroundService(intent)
            else context.startService(intent)
        } catch (e: Exception) {
            // Android 12+ rejects a foreground start issued while the app is in the background.
            // The wake lock above still keeps the polling loop running, only the process priority
            // is lost, and the next connection or app resume retries the service.
            Timber.w(e, "Session guard service could not start")
        }
    }

    private companion object {
        const val WAKE_LOCK_TAG = "TuxWheel:SessionGuard"
        const val RELEASE_GRACE_MILLIS = 90_000L
        const val WAKE_LOCK_MAX_MILLIS = 12 * 60 * 60 * 1000L
    }
}
