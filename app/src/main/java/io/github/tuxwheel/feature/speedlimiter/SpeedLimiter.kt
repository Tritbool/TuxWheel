package io.github.tuxwheel.feature.speedlimiter

import android.annotation.SuppressLint
import io.github.tuxwheel.AppConfig
import io.github.tuxwheel.ble.BleSessionState
import io.github.tuxwheel.ble.BleSessionViewModel
import io.github.tuxwheel.ble.getWheelType
import io.github.tuxwheel.utils.Constants
import io.github.tritbool.euc.ble.protocols.CommandType
import kotlin.math.abs
import io.github.tritbool.euc.ble.protocols.CommandInput
import io.github.tritbool.euc.ble.protocols.CommandValue
import timber.log.Timber

/**
 * Why a limiter action cannot be applied right now.
 *
 * The limiter used to answer every refusal with a bare `false`, which the UI rendered as
 * "Speed limiter unavailable for this wheel". On a wheel that does support the command that
 * message is wrong and useless: the command exists, something else is missing, and the user
 * has no way to say which. Each refusal now names itself so it can be shown on screen and
 * written to the events log.
 */
sealed interface LimiterBlocker {
    /** No wheel to talk to. */
    data object NotConnected : LimiterBlocker

    /** The connected wheel's contract has no usable SET_SPEED_LIMIT. */
    data object CommandUnsupported : LimiterBlocker

    /** A SET_SPEED_LIMIT descriptor exists but its declared range cannot be driven. */
    data class ContractMismatch(val detail: String) : LimiterBlocker

    /** The stored limiter speed falls outside what this wheel accepts. */
    data class StoredLimitOutOfRange(val limit: Int, val min: Int, val max: Int) : LimiterBlocker

    /**
     * The wheel never told us its own maximum, so there is nothing to park before lowering it.
     * Reached when the tiltback/max-speed field is absent or carries the firmware's "not
     * reported" or "disabled" sentinel rather than a speed.
     */
    data object WheelDoesNotReportMaxSpeed : LimiterBlocker

    /** KingSong encodes the limit alongside the alarm speeds and needs all three first. */
    data object KingsongAlarmsUnknown : LimiterBlocker

    /** Disabling would have to restore a maximum that was never parked. */
    data object NoSavedMaxSpeed : LimiterBlocker

    /** The wheel is rolling: changing the limiter while riding is refused outright. */
    data object WheelMoving : LimiterBlocker
}

/**
 * App-side speed limiter built on [CommandType.SET_SPEED_LIMIT].
 *
 * Activating it stores the user's own wheel max speed and pushes the limiter speed to the
 * wheel; deactivating it pushes the saved value back to the wheel. All state — whether the
 * limiter is on, its speed and the parked maximum — is keyed by wheel address: switching from
 * the S18 limited at 40 km/h to the Rocket must never announce the S18's saved maximum as the
 * Rocket's own.
 */
object SpeedLimiter {
    const val MIN_SPEED = 1
    const val MAX_SPEED = 100

    /** Above this speed the wheel counts as moving and the limiter command is never sent. */
    const val MOVING_SPEED_KMH = 1.0

    private val SPEED_UNITS = setOf("km/h", "kmh")

    private fun rangeOf(state: BleSessionState): CommandInput.Range? =
        state.commandDescriptors.firstOrNull { it.id == CommandType.SET_SPEED_LIMIT.name }
            ?.input as? CommandInput.Range

    /** The first reason [range] cannot be driven, phrased for the events log, or null if fine. */
    private fun rangeProblem(range: CommandInput.Range): String? = when {
        range.unit.lowercase() !in SPEED_UNITS -> "unit '${range.unit}' is not km/h"
        range.scale != 1.0 -> "scale ${range.scale} is not 1.0"
        range.min > range.max -> "min ${range.min} exceeds max ${range.max}"
        range.step <= 0 -> "step ${range.step} is not positive"
        (range.max.toLong() - range.min.toLong()) % range.step.toLong() != 0L ->
            "range ${range.min}..${range.max} is not divisible by step ${range.step}"
        else -> null
    }

    /**
     * Whether this wheel can drive the limiter at all, ignoring the stored speed and the parked
     * maximum. Kept as the contract-level gate so the slider stays reachable for a user who is
     * about to fix an out-of-range stored limit.
     */
    fun contractBlocker(
        session: BleSessionViewModel,
        state: BleSessionState = session.sessionState.value
    ): LimiterBlocker? {
        if (!state.isConnected) return LimiterBlocker.NotConnected
        val range = rangeOf(state) ?: return LimiterBlocker.CommandUnsupported
        rangeProblem(range)?.let { return LimiterBlocker.ContractMismatch(it) }
        if (!session.isCommandSupported(CommandType.SET_SPEED_LIMIT)) {
            return LimiterBlocker.CommandUnsupported
        }
        if (state.getWheelType() == Constants.WHEEL_TYPE.KINGSONG &&
            (reportedMaxSpeed(state) == null || state.alarm1Speed == null ||
                state.alarm2Speed == null || state.alarm3Speed == null)
        ) {
            return LimiterBlocker.KingsongAlarmsUnknown
        }
        return null
    }

    /** Why [enable] would refuse right now, or null when it would go through. */
    fun enableBlocker(
        session: BleSessionViewModel,
        config: AppConfig,
        state: BleSessionState = session.sessionState.value
    ): LimiterBlocker? {
        contractBlocker(session, state)?.let { return it }
        if (abs(state.currentSpeed) > MOVING_SPEED_KMH) return LimiterBlocker.WheelMoving
        val limit = config.speedLimiterSpeedFor(addressOf(state))
        if (!session.isCommandValueSupported(CommandType.SET_SPEED_LIMIT.name, CommandValue.Integer(limit))) {
            val range = rangeOf(state)
            return LimiterBlocker.StoredLimitOutOfRange(limit, range?.min ?: MIN_SPEED, range?.max ?: MAX_SPEED)
        }
        // Refuse rather than invent a maximum: the restore would push it to the wheel.
        if (currentWheelMaxSpeed(state, config) == null) return LimiterBlocker.WheelDoesNotReportMaxSpeed
        return null
    }

    /** Why [disable] would refuse right now, or null when it would go through. */
    fun disableBlocker(
        session: BleSessionViewModel,
        config: AppConfig,
        state: BleSessionState = session.sessionState.value
    ): LimiterBlocker? {
        contractBlocker(session, state)?.let { return it }
        if (abs(state.currentSpeed) > MOVING_SPEED_KMH) return LimiterBlocker.WheelMoving
        val saved = config.speedLimiterSavedMaxSpeedFor(addressOf(state))
        // Nothing parked: sending it would write 0 km/h to the wheel.
        if (saved <= 0) return LimiterBlocker.NoSavedMaxSpeed
        if (!session.isCommandValueSupported(CommandType.SET_SPEED_LIMIT.name, CommandValue.Integer(saved))) {
            val range = rangeOf(state)
            return LimiterBlocker.StoredLimitOutOfRange(saved, range?.min ?: MIN_SPEED, range?.max ?: MAX_SPEED)
        }
        return null
    }

    /** One line identifying the wheel, so a log entry says which machine it was about. */
    private fun describe(state: BleSessionState): String =
        "${state.deviceManufacturer} ${state.deviceModel} fw=${state.firmwareVersion} " +
            "addr=${state.deviceAddress} reportedMax=${reportedMaxSpeed(state)} " +
            "tiltBack=${state.tiltBackSpeed}"

    /** KingSong encodes the limit together with the alarm speeds, so they must be known first. */
    fun isAvailable(
        session: BleSessionViewModel,
        state: BleSessionState = session.sessionState.value
    ): Boolean = contractBlocker(session, state) == null

    private fun addressOf(state: BleSessionState): String = state.deviceAddress.uppercase()

    /**
     * The wheel max speed currently configured by the user (before any limiter is applied), or
     * null when it is unknown.
     *
     * Order of trust:
     *  1. The value the wheel itself reports ([reportedMaxSpeed]) — the only source that is
     *    guaranteed to be accepted back by the wheel on restore. It loses only when it equals the
     *    limiter speed while a parked value exists: right after a disable→re-enable the wheel may
     *    still report the limiter's own ceiling.
     *  2. The parked value from a previous limiter cycle of this wheel.
     *  3. The last max speed the app wrote to this wheel (per wheel address).
     *
     * The app-wide [AppConfig.wheelMaxSpeed] is never used: it is shared by every wheel, so it
     * carried another wheel's 55 km/h into the InMotion V9 (factory ceiling below that), the V9
     * refused the restore and stayed at the limiter speed.
     */
    fun currentWheelMaxSpeed(state: BleSessionState, config: AppConfig): Int? {
        val address = addressOf(state)
        val parked = config.speedLimiterSavedMaxSpeedFor(address).takeIf { it > 0 }
        val reported = reportedMaxSpeed(state)
        val limit = config.speedLimiterSpeedFor(address)
        return when {
            reported != null && (parked == null || reported != limit) -> reported
            parked != null -> parked
            else -> config.wheelCommandValues(state.deviceAddress)[CommandType.SET_SPEED_LIMIT.name]
                ?.takeIf { it > 0 }
        }
    }

    @SuppressLint("MissingPermission")
    fun enable(session: BleSessionViewModel, config: AppConfig): Boolean {
        val state = session.sessionState.value
        val address = addressOf(state)
        if (config.speedLimiterEnabledFor(address)) return true
        val blocker = enableBlocker(session, config, state)
        if (blocker != null) {
            Timber.i(
                "SpeedLimiter enable refused: %s | %s | storedLimit=%d savedMax=%d",
                blocker, describe(state), config.speedLimiterSpeedFor(address),
                config.speedLimiterSavedMaxSpeedFor(address)
            )
            return false
        }
        val limit = config.speedLimiterSpeedFor(address)
        val userMax = currentWheelMaxSpeed(state, config) ?: return false
        config.setSpeedLimiterSavedMaxSpeedFor(address, userMax)
        config.setSpeedLimiterEnabledFor(address, true)
        Timber.i(
            "SpeedLimiter enable: writing SET_SPEED_LIMIT=%d km/h, parking max=%d | %s",
            limit, userMax, describe(state)
        )
        session.sendCommand(CommandType.SET_SPEED_LIMIT.name, CommandValue.Integer(limit))
        return true
    }

    @SuppressLint("MissingPermission")
    fun disable(session: BleSessionViewModel, config: AppConfig): Boolean {
        val state = session.sessionState.value
        val address = addressOf(state)
        if (!config.speedLimiterEnabledFor(address)) return true
        val blocker = disableBlocker(session, config, state)
        if (blocker != null) {
            Timber.i(
                "SpeedLimiter disable refused: %s | %s | savedMax=%d",
                blocker, describe(state), config.speedLimiterSavedMaxSpeedFor(address)
            )
            return false
        }
        val saved = config.speedLimiterSavedMaxSpeedFor(address)
        config.wheelMaxSpeed = saved
        config.setSpeedLimiterEnabledFor(address, false)
        Timber.i(
            "SpeedLimiter disable: restoring SET_SPEED_LIMIT=%d km/h | %s",
            saved, describe(state)
        )
        session.sendCommand(CommandType.SET_SPEED_LIMIT.name, CommandValue.Integer(saved))
        return true
    }

    fun toggle(session: BleSessionViewModel, config: AppConfig): Boolean =
        if (config.speedLimiterEnabledFor(addressOf(session.sessionState.value)))
            disable(session, config) else enable(session, config)

    /** Updates the limiter speed and re-applies it to the wheel when the limiter is active. */
    @SuppressLint("MissingPermission")
    fun setLimit(session: BleSessionViewModel, config: AppConfig, speed: Int): Boolean {
        val state = session.sessionState.value
        val address = addressOf(state)
        val limit = speed
        if (!session.isCommandValueSupported(CommandType.SET_SPEED_LIMIT.name, CommandValue.Integer(limit))) {
            Timber.i("SpeedLimiter setLimit %d rejected by contract | %s", limit, describe(state))
            return false
        }
        config.setSpeedLimiterSpeedFor(address, limit)
        if (config.speedLimiterEnabledFor(address) &&
            isAvailable(session, state)
        ) {
            Timber.i("SpeedLimiter re-apply: writing SET_SPEED_LIMIT=%d km/h | %s", limit, describe(state))
            session.sendCommand(CommandType.SET_SPEED_LIMIT.name, CommandValue.Integer(limit))
        }
        return true
    }

    /**
     * The configured max speed as reported by the wheel itself. The library normalizes it into
     * [BleSessionState.wheelMaxSpeed] for every brand that reports it (KingSong, Gotway,
     * ExtremeBull, Leaperkim, Nosfet, Ninebot Z, InMotion V9/P6), so no brand is special-cased
     * here.
     */
    private fun reportedMaxSpeed(state: BleSessionState): Int? = state.wheelMaxSpeed?.takeIf { it > 0 }
}
