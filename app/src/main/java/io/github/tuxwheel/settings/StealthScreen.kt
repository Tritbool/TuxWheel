package io.github.tuxwheel.settings

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import io.github.tuxwheel.AppConfig
import io.github.tuxwheel.R
import io.github.tuxwheel.ble.BleSessionViewModel
import io.github.tuxwheel.feature.speedlimiter.SpeedLimiter
import io.github.tuxwheel.utils.ThemeIconEnum
import org.koin.compose.koinInject

/**
 * Stealth mode gathered in one place: a master switch that flips every stealth
 * option at once, and the individual options below it that keep working on their own.
 */
@Composable
fun stealthScreen(
    appConfig: AppConfig = koinInject(),
    session: BleSessionViewModel = koinInject(),
) {
    val all = remember { mutableStateOf(appConfig.hideTripSpeeds && appConfig.stealthLogging) }
    Column(
        modifier = Modifier.verticalScroll(rememberScrollState())
    ) {
        switchPref(
            name = stringResource(R.string.stealth_master_title),
            desc = stringResource(R.string.stealth_master_description),
            themeIcon = ThemeIconEnum.SettingsBug,
            defaultState = all,
        ) { checked ->
            appConfig.hideTripSpeeds = checked
            appConfig.stealthLogging = checked
            applyStealthLimiter(appConfig, session, checked)
            all.value = checked
        }
        switchPref(
            name = stringResource(R.string.trip_stealth_mode_title),
            desc = stringResource(R.string.stealth_trip_description),
            default = appConfig.hideTripSpeeds,
        ) {
            appConfig.hideTripSpeeds = it
            all.value = appConfig.hideTripSpeeds && appConfig.stealthLogging
        }
        switchPref(
            name = stringResource(R.string.log_stealth_mode_title),
            desc = stringResource(R.string.stealth_log_description),
            default = appConfig.stealthLogging,
        ) {
            appConfig.stealthLogging = it
            all.value = appConfig.hideTripSpeeds && appConfig.stealthLogging
        }
        switchPref(
            name = stringResource(R.string.stealth_speed_limiter_title),
            desc = stringResource(R.string.stealth_speed_limiter_description),
            default = appConfig.stealthSpeedLimiter,
        ) { checked ->
            appConfig.stealthSpeedLimiter = checked
            if (appConfig.hideTripSpeeds && appConfig.stealthLogging) {
                applyStealthLimiter(appConfig, session, checked)
            }
        }
        Text(text = stringResource(R.string.stationary_only_warning))
    }
}

/**
 * Engages or releases the wheel speed limiter after a stealth-mode change. The command never
 * leaves the phone while the wheel is moving: [SpeedLimiter] refuses it outright, so stealth
 * keeps its app-side options and the limiter simply waits for a stationary wheel.
 */
private fun applyStealthLimiter(
    appConfig: AppConfig,
    session: BleSessionViewModel,
    stealthOn: Boolean,
) {
    if (!appConfig.stealthSpeedLimiter) return
    if (!session.sessionState.value.isConnected) return
    if (stealthOn) SpeedLimiter.enable(session, appConfig) else SpeedLimiter.disable(session, appConfig)
}
