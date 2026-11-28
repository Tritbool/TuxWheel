package io.github.tuxwheel

import android.app.Application
import android.content.res.Configuration
import io.github.tuxwheel.di.*
import org.koin.android.ext.koin.androidContext
import org.koin.core.context.startKoin
import timber.log.Timber
import io.github.tuxwheel.background.BackgroundWheelManager
import io.github.tuxwheel.background.SessionGuard
import org.koin.core.context.GlobalContext

class TuxWheel : Application() {
    lateinit var eventsLoggingTree: EventsLoggingTree
        private set

    override fun onCreate() {
        super.onCreate()
        startKoin {
            androidContext(this@TuxWheel)
            modules(listOf(settingModule, notificationsModule, volumeKeyModule, dbModule, bleModule, dashboardModule))
        }
        if (BuildConfig.DEBUG) {
            Timber.plant(Timber.DebugTree())
        }
        // Planted for the whole process: background-session events that happen after the
        // activities are gone (reboot wake, heartbeat, service death cause) must still reach
        // the in-app events page, which is the only diagnosis surface available without adb.
        eventsLoggingTree = EventsLoggingTree(this).also { Timber.plant(it) }
        GlobalContext.get().get<BackgroundWheelManager>().start()
        // Armed before any activity exists: a session opened from the background (black box,
        // presence trigger) must be protected from the very first telemetry tick.
        GlobalContext.get().get<SessionGuard>().start()
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        LocaleManager.setLocale(this)
    }
}