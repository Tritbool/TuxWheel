package io.github.tuxwheel.utils

import io.github.tuxwheel.ble.BleSessionViewModel

import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Build
import android.view.View
import android.widget.RemoteViews
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import io.github.tuxwheel.*
import io.github.tritbool.euc.ble.core.BLEConstants
import org.koin.core.component.KoinComponent
import org.koin.core.component.inject
import java.util.*

class NotificationUtil(private val context: Context) : KoinComponent {
    private val appConfig: AppConfig by inject()
    private val viewModel: BleSessionViewModel by inject()
    private val builder: NotificationCompat.Builder
    private var kostilTimer: Timer? = null
    private var customText = ""
    private var buildIsSucceed = false
    var notificationMessageId = R.string.disconnected
    var notification: Notification? = null
        private set
    var alarmText: String = ""

    // Re-posting the RemoteViews on every telemetry frame makes the notification shelf
    // rebind while the user taps, so button presses get swallowed. The notification is
    // therefore re-posted only when its visible content changes, and at most once per
    // second while the displayed values (speed, ride time, ...) move.
    private var lastPostedSignature: String? = null
    private var lastPostedAtMs: Long = 0L
    private var pendingSignature: String? = null

    companion object {
        private const val MIN_REPOST_INTERVAL_MS = 1_000L
    }

    init {
        builder = NotificationCompat.Builder(
            context,
            Constants.NOTIFICATION_CHANNEL_ID_NOTIFICATION
        )
        createNotificationChannel()
    }

    private fun createNotificationChannel() {
        // Create the NotificationChannel, but only on API 26+ because
        // the NotificationChannel class is new and not in the support library
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) {
            return
        }
        val channel = NotificationChannel(
            Constants.NOTIFICATION_CHANNEL_ID_NOTIFICATION,
            Constants.notificationChannelName,
            NotificationManager.IMPORTANCE_MIN
        ).apply {
            description = Constants.notificationChannelDescription
        }
        // Register the channel with the system; you can't change the importance
        // or other notification behaviors after this
        with(NotificationManagerCompat.from(context)) {
            createNotificationChannel(channel)
        }
    }

    private fun build(): Notification {
        buildIsSucceed = false
        val notificationIntent = Intent(context, MainActivity::class.java)
        val notificationView = RemoteViews(context.packageName, R.layout.notification_base)
        val buttonSettings = appConfig.notificationButtons
        val intentFlag = if (Build.VERSION.SDK_INT >= 23) PendingIntent.FLAG_IMMUTABLE else 0
        val pendingIntent: PendingIntent =
            PendingIntent.getActivity(context, 0, notificationIntent, intentFlag)

        notificationView.setViewVisibility(
            R.id.ib_actions_layout,
            if (buttonSettings.any()) View.VISIBLE
            else View.GONE
        )

        arrayOf(
            Triple(
                R.id.ib_connection,
                R.string.icon_connection,
                Constants.NOTIFICATION_BUTTON_CONNECTION
            ),
            Triple(R.id.ib_logging, R.string.icon_logging, Constants.NOTIFICATION_BUTTON_LOGGING),
            Triple(R.id.ib_beep, R.string.icon_beep, Constants.NOTIFICATION_BUTTON_BEEP),
            Triple(R.id.ib_light, R.string.icon_light, Constants.NOTIFICATION_BUTTON_LIGHT),
        ).forEach {
            notificationView.setViewVisibility(
                it.first,
                if (buttonSettings.contains(context.getString(it.second))) View.VISIBLE
                else View.GONE
            )
            // Explicit package: some OEM stacks drop implicit broadcast PendingIntents
            // to dynamically registered receivers.
            notificationView.setOnClickPendingIntent(
                it.first,
                PendingIntent.getBroadcast(
                    context, 0, Intent(it.third).setPackage(context.packageName), intentFlag
                )
            )
        }

        val connectionState = viewModel.sessionState.value.connectionState
        val batteryLevel = viewModel.batteryLevel
        val temperature = viewModel.temperatureDouble.toInt()
        val distance = viewModel.distanceDouble
        val speed = viewModel.speedDouble
        val title = customText.ifEmpty { context.getString(notificationMessageId) }
        val titleRide = viewModel.rideTimeString

        notificationView.setTextViewText(R.id.text_title, context.getString(R.string.app_name))
        notificationView.setTextViewText(
            R.id.ib_actions_text,
            context.getString(R.string.notifications_actions_text)
        )
        if (connectionState == BLEConstants.ConnectionState.CONNECTED || distance + temperature + batteryLevel + speed > 0) {
            val messageText =
                context.getString(R.string.notification_text, speed, batteryLevel, temperature, distance)
            notificationView.setTextViewText(R.id.text_message, messageText)
            notificationView.setTextViewText(R.id.text_title, "$title - $titleRide")
            pendingSignature = listOf(
                notificationMessageId, customText, alarmText, connectionState.name,
                LoggingService.isInstanceCreated().toString(),
                buttonSettings.joinToString(","),
                messageText, "$title - $titleRide", titleRide,
            ).joinToString("|")
        } else {
            notificationView.setTextViewText(R.id.text_title, title)
            pendingSignature = listOf(
                notificationMessageId, customText, alarmText, connectionState.name,
                LoggingService.isInstanceCreated().toString(),
                buttonSettings.joinToString(","),
                title,
            ).joinToString("|")
        }
        notificationView.setImageViewResource(
            R.id.ib_connection,
            when (connectionState) {
                BLEConstants.ConnectionState.CONNECTING -> ThemeManager.getId(ThemeIconEnum.NotificationConnecting)
                BLEConstants.ConnectionState.CONNECTED -> ThemeManager.getId(ThemeIconEnum.NotificationConnected)
                else -> ThemeManager.getId(ThemeIconEnum.NotificationDisconnected)
            }
        )
        notificationView.setImageViewResource(
            R.id.ib_logging,
            if (LoggingService.isInstanceCreated()) ThemeManager.getId(ThemeIconEnum.NotificationLogOn)
            else ThemeManager.getId(ThemeIconEnum.NotificationLogOff)
        )
        notificationView.setImageViewResource(
            R.id.ib_beep,
            ThemeManager.getId(ThemeIconEnum.NotificationHorn)
        )
        notificationView.setImageViewResource(
            R.id.ib_light,
            ThemeManager.getId(ThemeIconEnum.NotificationLight)
        )

        builder.setSmallIcon(ThemeManager.getId(ThemeIconEnum.NotificationIcon))
            .setContentIntent(pendingIntent)
            .setContent(notificationView)
            .setCustomBigContentView(notificationView)
            .setChannelId(Constants.NOTIFICATION_CHANNEL_ID_NOTIFICATION)
            .setOngoing(true)
            .priority = NotificationCompat.PRIORITY_MIN

        builder.setContentTitle(
            if (connectionState == BLEConstants.ConnectionState.CONNECTED && distance + temperature + batteryLevel + speed > 0)
                titleRide
            else
                title
        )

        buildIsSucceed = true
        return builder.build()
    }

    @SuppressLint("MissingPermission")
    fun update(force: Boolean = false) {
        notification = build()
        if (!buildIsSucceed) return
        // Always refresh the built notification object (foreground services reuse it),
        // but only re-post to the shelf when something visible changed or was forced.
        val signature = pendingSignature
        val now = android.os.SystemClock.elapsedRealtime()
        if (!force && signature != null && signature == lastPostedSignature) return
        if (!force && now - lastPostedAtMs < MIN_REPOST_INTERVAL_MS) return
        lastPostedSignature = signature
        lastPostedAtMs = now
        with(NotificationManagerCompat.from(context)) {
            notify(Constants.MAIN_NOTIFICATION_ID, notification!!)
        }
    }

    fun setCustomTitle(text: String) {
        customText = text
        update()
    }

    fun close() {}
}
