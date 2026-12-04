package io.github.tuxwheel.settings

import android.content.Context
import android.widget.Toast
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import io.github.tuxwheel.AppConfig
import io.github.tuxwheel.R
import io.github.tuxwheel.ble.BleSessionViewModel
import io.github.tuxwheel.feature.speedlimiter.LimiterBlocker
import io.github.tuxwheel.feature.speedlimiter.SpeedLimiter
import io.github.tritbool.euc.ble.protocols.CommandInput
import io.github.tritbool.euc.ble.protocols.CommandType
import io.github.tritbool.euc.ble.protocols.CommandValue
import io.github.tuxwheel.utils.ThemeIconEnum
import org.koin.compose.koinInject

/**
 * Turns a [LimiterBlocker] into the sentence the user sees. The generic "unavailable for this
 * wheel" wording is kept only as the fallback, because on a wheel that does support the command
 * it sends the user looking in exactly the wrong place.
 */
internal fun blockerText(context: Context, blocker: LimiterBlocker): String = when (blocker) {
    LimiterBlocker.NotConnected -> context.getString(R.string.speed_limiter_blocker_not_connected)
    LimiterBlocker.CommandUnsupported -> context.getString(R.string.speed_limiter_blocker_unsupported)
    is LimiterBlocker.ContractMismatch ->
        context.getString(R.string.speed_limiter_blocker_contract, blocker.detail)
    is LimiterBlocker.StoredLimitOutOfRange -> context.getString(
        R.string.speed_limiter_blocker_limit_out_of_range, blocker.limit, blocker.min, blocker.max
    )
    LimiterBlocker.WheelDoesNotReportMaxSpeed ->
        context.getString(R.string.speed_limiter_blocker_no_reported_max)
    LimiterBlocker.KingsongAlarmsUnknown ->
        context.getString(R.string.speed_limiter_blocker_kingsong_alarms)
    LimiterBlocker.NoSavedMaxSpeed ->
        context.getString(R.string.speed_limiter_blocker_no_saved_max)
    LimiterBlocker.WheelMoving ->
        context.getString(R.string.speed_limiter_blocker_wheel_moving)
}

@Composable
fun speedLimiterScreen(
    appConfig: AppConfig = koinInject(),
    viewModel: BleSessionViewModel = koinInject(),
) {
    val context = LocalContext.current
    val state by viewModel.sessionState.collectAsState()
    val available = SpeedLimiter.isAvailable(viewModel, state)
    val range = state.commandDescriptors
        .firstOrNull { it.id == CommandType.SET_SPEED_LIMIT.name }
        ?.input as? CommandInput.Range
    val storedLimitAllowed = viewModel.isCommandValueSupported(
        CommandType.SET_SPEED_LIMIT.name,
        CommandValue.Integer(appConfig.speedLimiterSpeedFor(state.deviceAddress)),
    )
    val enabled = remember(state.deviceAddress) {
        mutableStateOf(appConfig.speedLimiterEnabledFor(state.deviceAddress))
    }
    var savedMaxSpeed by remember(state.deviceAddress) {
        mutableIntStateOf(appConfig.speedLimiterSavedMaxSpeedFor(state.deviceAddress))
    }
    val blocker = if (enabled.value) SpeedLimiter.disableBlocker(viewModel, appConfig, state)
    else SpeedLimiter.enableBlocker(viewModel, appConfig, state)

    Column(
        modifier = Modifier.verticalScroll(rememberScrollState())
    ) {
        switchPref(
            name = stringResource(R.string.speed_limiter_enabled_title),
            desc = stringResource(R.string.speed_limiter_enabled_description),
            themeIcon = ThemeIconEnum.SettingsSpeedLimiter,
            defaultState = enabled,
            enabled = available && (enabled.value || storedLimitAllowed),
        ) { checked ->
            val applied = if (checked) SpeedLimiter.enable(viewModel, appConfig)
                else SpeedLimiter.disable(viewModel, appConfig)
            if (!applied) {
                // Recomputed here rather than reused from composition: the switch was just
                // flipped, so this is the reason that specific attempt was refused.
                val reason = (
                    if (checked) SpeedLimiter.enableBlocker(viewModel, appConfig)
                    else SpeedLimiter.disableBlocker(viewModel, appConfig)
                    )?.let { blockerText(context, it) }
                    ?: context.getString(R.string.speed_limiter_unavailable)
                Toast.makeText(context, reason, Toast.LENGTH_LONG).show()
            }
            enabled.value = appConfig.speedLimiterEnabledFor(state.deviceAddress)
            savedMaxSpeed = appConfig.speedLimiterSavedMaxSpeedFor(state.deviceAddress)
        }
        blocker?.let {
            Text(text = blockerText(context, it))
        }
        Text(text = stringResource(R.string.stationary_only_warning))
        if (available && range != null) {
            if (!storedLimitAllowed) {
                Text(stringResource(R.string.speed_limiter_contract_invalid))
            }
            sliderPref(
                name = stringResource(R.string.speed_limiter_speed_title),
                desc = stringResource(R.string.speed_limiter_speed_description) + " " +
                    stringResource(R.string.command_bounds_warning),
                position = if (storedLimitAllowed)
                    appConfig.speedLimiterSpeedFor(state.deviceAddress).toFloat()
                    else range.min.toFloat(),
                min = range.min.toFloat(),
                max = range.max.toFloat(),
                step = range.step,
                unit = R.string.kmh,
            ) {
                if (!SpeedLimiter.setLimit(viewModel, appConfig, it.toInt())) {
                    Toast.makeText(context, R.string.speed_limiter_unavailable, Toast.LENGTH_SHORT).show()
                }
            }
        }
        if (enabled.value) {
            baseSettings(
                name = stringResource(R.string.speed_limiter_saved_title),
                desc = stringResource(R.string.speed_limiter_saved_description),
                rightContent = { Text("$savedMaxSpeed ${stringResource(R.string.kmh)}") },
            )
        }
        if (!available) {
            baseSettings(
                name = "",
                desc = stringResource(R.string.speed_limiter_not_connected),
                showDiv = false,
            )
        }
    }
}
