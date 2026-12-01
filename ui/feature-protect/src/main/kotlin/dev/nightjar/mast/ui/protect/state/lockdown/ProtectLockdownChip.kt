package dev.nightjar.mast.ui.protect.state.lockdown

import android.text.format.DateFormat
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import dev.nightjar.mast.core.api.model.policy.LockdownEnd
import dev.nightjar.mast.core.api.read.ProtectionState
import dev.nightjar.mast.ui.design.component.kit.NjButton
import dev.nightjar.mast.ui.design.component.kit.NjButtonStyle
import dev.nightjar.mast.ui.design.component.kit.NjCard
import dev.nightjar.mast.ui.design.component.kit.NjRow
import dev.nightjar.mast.ui.design.icon.NjSymbol
import dev.nightjar.mast.ui.design.theme.NjMastTheme
import dev.nightjar.mast.ui.protect.R
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter

/** When the active lockdown ends. */
sealed interface LockdownUntil {
    /** At a clock time, in UTC epoch milliseconds. */
    data class At(val untilMs: Long) : LockdownUntil

    /** When the user leaves the place. */
    data object LeaveArea : LockdownUntil

    /** When the user stops it. */
    data object UserStops : LockdownUntil
}

/** The steps of "End lockdown" on the lockdown chip. */
enum class LockdownEndStep {
    /** "End lockdown" shows. */
    IDLE,

    /** The lockdown is ending. */
    ENDING,

    /** Ending the lockdown failed. "Try again" shows. */
    FAILED,
}

/**
 * The end of the active lockdown, or null when no lockdown is active. A device-wide lockdown wins
 * over a SIM lockdown. With more than one SIM lockdown, the one that ends first shows.
 */
fun lockdownUntil(state: ProtectionState?): LockdownUntil? {
    val active = state?.policies?.mapNotNull { policy -> policy.lockdown?.let { policy.sim to it } }.orEmpty()
    if (active.isEmpty()) return null
    val lockdown = active.firstOrNull { it.first.isDevice }?.second
        ?: active.minBy { it.second.untilMs ?: Long.MAX_VALUE }.second
    return when (lockdown.end) {
        LockdownEnd.ONE_HOUR -> lockdown.untilMs?.let { LockdownUntil.At(it) } ?: LockdownUntil.UserStops
        LockdownEnd.HERE -> LockdownUntil.LeaveArea
        LockdownEnd.UNTIL_STOPPED -> LockdownUntil.UserStops
    }
}

/**
 * The lockdown chip at the top of Protect: "Lockdown on · until 15:09" with "End lockdown". One
 * tap ends the lockdown.
 *
 * @param canEnd False when no policy engine is bound: no "End lockdown" shows.
 */
@Composable
fun ProtectLockdownChip(
    until: LockdownUntil,
    step: LockdownEndStep,
    canEnd: Boolean,
    onEnd: () -> Unit,
    modifier: Modifier = Modifier,
    zone: ZoneId = ZoneId.systemDefault(),
) {
    val spacing = NjMastTheme.spacing
    val untilText = when (until) {
        is LockdownUntil.At -> stringResource(
            R.string.protect_state_lockdown_until_time,
            clockTime(DateFormat.is24HourFormat(LocalContext.current), until.untilMs, zone),
        )
        LockdownUntil.LeaveArea -> stringResource(R.string.protect_state_lockdown_until_area)
        LockdownUntil.UserStops -> stringResource(R.string.protect_state_lockdown_until_stop)
    }
    NjCard(modifier = modifier.fillMaxWidth()) {
        Column(verticalArrangement = Arrangement.spacedBy(spacing.s)) {
            NjRow(
                title = stringResource(R.string.protect_state_lockdown_on, untilText),
                lead = {
                    NjSymbol(name = "shield_lock", contentDescription = null, color = NjMastTheme.colors.primary)
                },
            )
            Column(
                modifier = Modifier.padding(horizontal = spacing.m),
                verticalArrangement = Arrangement.spacedBy(spacing.s),
            ) {
                when (step) {
                    LockdownEndStep.IDLE -> if (canEnd) {
                        NjButton(
                            text = stringResource(R.string.protect_state_lockdown_end),
                            onClick = onEnd,
                            style = NjButtonStyle.Tonal,
                        )
                    }
                    LockdownEndStep.ENDING -> NjButton(
                        text = stringResource(R.string.protect_state_lockdown_ending),
                        onClick = onEnd,
                        style = NjButtonStyle.Tonal,
                        enabled = false,
                    )
                    LockdownEndStep.FAILED -> {
                        Line(stringResource(R.string.protect_state_lockdown_failed))
                        NjButton(
                            text = stringResource(R.string.protect_state_lockdown_retry),
                            onClick = onEnd,
                            style = NjButtonStyle.Tonal,
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun Line(text: String) {
    Text(text = text, style = NjMastTheme.type.body, color = NjMastTheme.colors.text2)
}

/** The clock time of [ms] in [zone], in the 24-hour or the 12-hour form of the phone. */
internal fun clockTime(is24Hour: Boolean, ms: Long, zone: ZoneId): String {
    val pattern = if (is24Hour) "HH:mm" else "h:mm a"
    return DateTimeFormatter.ofPattern(pattern).format(Instant.ofEpochMilli(ms).atZone(zone))
}
