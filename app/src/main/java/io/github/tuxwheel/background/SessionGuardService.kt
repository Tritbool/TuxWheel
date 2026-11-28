package io.github.tuxwheel.background

import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import io.github.tuxwheel.utils.Constants
import io.github.tuxwheel.utils.NotificationUtil
import org.koin.android.ext.android.inject
import timber.log.Timber

/**
 * Foreground shell that raises the process priority for as long as a wheel session is open.
 *
 * A partial wake lock alone only stops the CPU from sleeping; it does not change how the OS
 * ranks the process, so a phone put in a pocket or another app opened still makes TuxWheel the
 * first candidate for the low-memory killer, and the BLE session dies with it. Running in the
 * foreground moves the process out of the cached set, which is what actually keeps the link up.
 *
 * The wake lock itself deliberately lives in [SessionGuard] and not here: an OEM or Android 12+
 * can refuse a foreground start from the background, and the polling loop must stay awake even
 * when that happens.
 */
class SessionGuardService : Service() {
    private val notifications: NotificationUtil by inject()

    override fun onBind(intent: Intent?): IBinder? = null

    /** Swiping the app away must not drop a live wheel: the guard outlives the task. */
    override fun onTaskRemoved(rootIntent: Intent?) {
        super.onTaskRemoved(rootIntent)
        Timber.i("Task removed; session guard keeps the wheel connection alive")
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        // Must happen within a few seconds of startForegroundService(), otherwise Android kills
        // the service with ForegroundServiceDidNotStartInTimeException.
        try {
            notifications.update()
            val notification = notifications.notification
            if (notification == null) {
                Timber.w("Session guard has no notification to run on; giving up")
                stopSelf()
                return START_NOT_STICKY
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                startForeground(
                    Constants.MAIN_NOTIFICATION_ID,
                    notification,
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE,
                )
            } else {
                startForeground(Constants.MAIN_NOTIFICATION_ID, notification)
            }
        } catch (e: Exception) {
            Timber.w(e, "Session guard could not go foreground")
            stopSelf()
            return START_NOT_STICKY
        }
        return START_STICKY
    }

    @Suppress("DEPRECATION")
    override fun onDestroy() {
        // Detach instead of remove: this id is the app-wide status notification shared with the
        // dashboard and the logging service, cancelling it here would blank their state too.
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) stopForeground(STOP_FOREGROUND_DETACH)
        else stopForeground(false)
        super.onDestroy()
    }
}
