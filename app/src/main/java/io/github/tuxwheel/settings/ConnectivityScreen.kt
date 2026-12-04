package io.github.tuxwheel.settings

import android.content.Context
import android.content.Intent
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import io.github.tuxwheel.AppConfig
import io.github.tuxwheel.R
import io.github.tuxwheel.background.BackgroundSessionSettingsActivity
import io.github.tuxwheel.utils.ThemeIconEnum
import org.koin.compose.koinInject

/**
 * Connection-related settings gathered in one place: the black box, the saved-wheel priority
 * following, the read-only cohabitation attach and the Bluetooth remote buttons.
 */
@Composable
fun connectivityScreen(
    modifier: Modifier = Modifier,
    config: AppConfig = koinInject(),
    onSelect: (String) -> Unit = {},
) {
    val blackBoxStatus by produceState(
        initialValue = blackBoxSettingStatus(config),
        config,
    ) {
        config.dashboardPreferences().collect { value = blackBoxSettingStatus(config) }
    }
    val context: Context = LocalContext.current
    Column(
        modifier = modifier.verticalScroll(rememberScrollState()),
        verticalArrangement = Arrangement.SpaceBetween,
    ) {
        clickablePref(
            name = stringResource(R.string.background_session_title),
            desc = stringResource(blackBoxStatus),
            themeIcon = ThemeIconEnum.SettingsAutoLog,
        ) {
            context.startActivity(Intent(context, BackgroundSessionSettingsActivity::class.java))
        }
        switchPref(
            name = stringResource(R.string.auto_switch_wheels_title),
            desc = stringResource(R.string.auto_switch_wheels_description),
            themeIcon = ThemeIconEnum.MenuWheelSearch,
            default = config.autoSwitchToPriorityWheel,
        ) {
            config.autoSwitchToPriorityWheel = it
        }
        switchPref(
            name = stringResource(R.string.attach_mode_setting_title),
            desc = stringResource(R.string.attach_wheel_description),
            themeIcon = ThemeIconEnum.TripsShare,
            default = config.cohabitationModeEnabled,
        ) {
            config.cohabitationModeEnabled = it
        }
        clickablePref(
            name = stringResource(R.string.remote_buttons_title),
            themeIcon = ThemeIconEnum.MenuBluetooth,
            showDiv = false,
        ) {
            onSelect(SettingsScreenEnum.RemoteButtons.name)
        }
    }
}

internal fun blackBoxSettingStatus(config: AppConfig): Int = when {
    !config.backgroundSessionEnabled -> R.string.background_session_disabled
    config.backgroundSessionPaused -> R.string.background_session_paused
    else -> R.string.background_session_enabled
}
