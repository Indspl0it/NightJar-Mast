package dev.nightjar.mast.ui.onboarding.check.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import dev.nightjar.mast.ui.design.component.kit.NjButton
import dev.nightjar.mast.ui.design.component.kit.NjButtonStyle
import dev.nightjar.mast.ui.design.component.kit.NjTag
import dev.nightjar.mast.ui.design.icon.NjSymbol
import dev.nightjar.mast.ui.design.theme.NjMastTheme
import dev.nightjar.mast.ui.onboarding.R
import dev.nightjar.mast.ui.onboarding.check.model.AddonKind
import dev.nightjar.mast.ui.onboarding.check.model.AddonRow
import dev.nightjar.mast.ui.onboarding.check.model.CheckRow
import dev.nightjar.mast.ui.onboarding.check.model.CheckRowKind
import dev.nightjar.mast.ui.onboarding.check.model.RowAction
import dev.nightjar.mast.ui.onboarding.check.model.RowState

/**
 * One row of the Access step: a lead icon, the title with a Required or Optional tag, one line and
 * a [trailing] state or action. A part that this phone does not offer reads neutral, never as a fault.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun AccessRow(
    icon: String,
    title: String,
    line: String,
    modifier: Modifier = Modifier,
    tag: String? = null,
    done: Boolean = false,
    trailing: (@Composable () -> Unit)? = null,
) {
    val colors = NjMastTheme.colors
    val type = NjMastTheme.type
    Row(
        modifier = modifier
            .fillMaxWidth()
            .heightIn(min = NjMastTheme.sizes.listRowMin)
            .padding(horizontal = NjMastTheme.spacing.l, vertical = ROW_VERTICAL),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(NjMastTheme.spacing.m),
    ) {
        Box(
            modifier = Modifier
                .size(LEAD)
                .background(if (done) colors.primaryContainer else colors.surface3, CircleShape),
            contentAlignment = Alignment.Center,
        ) {
            NjSymbol(name = icon, contentDescription = null, color = if (done) colors.primary else colors.text2, size = LEAD_ICON)
        }
        Column(modifier = Modifier.weight(1f).semantics(mergeDescendants = true) {}) {
            // The tag drops under the title when both do not fit, so no title word breaks.
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(NjMastTheme.spacing.s),
                verticalArrangement = Arrangement.spacedBy(NjMastTheme.spacing.xs),
                itemVerticalAlignment = Alignment.CenterVertically,
            ) {
                Text(title, style = type.rowTitle, color = colors.text1)
                if (!tag.isNullOrBlank()) NjTag(text = tag)
            }
            Text(line, style = type.rowSub, color = colors.text2)
        }
        trailing?.invoke()
    }
}

/** The state word of a row at the end: a check and the word, or plain text. */
@Composable
internal fun StateWord(text: String, done: Boolean = false) {
    val colors = NjMastTheme.colors
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(NjMastTheme.spacing.xs)) {
        if (done) NjSymbol(name = "check", contentDescription = null, color = colors.primary, size = CHECK_ICON)
        Text(text, style = NjMastTheme.type.rowSub, color = if (done) colors.primary else colors.text2)
    }
}

/** One core row of the device check. */
@Composable
internal fun CheckRowItem(row: CheckRow, onAction: (RowAction) -> Unit, modifier: Modifier = Modifier) {
    val passed = row.state == RowState.PASSED
    val action = row.action
    AccessRow(
        icon = iconOf(row.kind),
        title = stringResource(titleRes(row.kind)),
        line = rowLine(row),
        modifier = modifier,
        tag = when {
            row.kind == CheckRowKind.ROOT -> stringResource(R.string.device_check_required)
            row.optional -> stringResource(R.string.device_check_optional)
            else -> null
        },
        done = passed,
        trailing = {
            when {
                action != null -> NjButton(
                    text = stringResource(
                        when (action) {
                            RowAction.GRANT_ROOT -> R.string.device_check_root_grant
                            RowAction.OPEN_NOTIFICATION_SETTINGS, RowAction.OPEN_APP_SETTINGS ->
                                R.string.device_check_open_settings
                            else -> R.string.device_check_allow
                        },
                    ),
                    onClick = { onAction(action) },
                    style = NjButtonStyle.Tonal,
                    compact = true,
                )
                row.state == RowState.RUNNING -> CircularProgressIndicator(
                    modifier = Modifier.size(PROGRESS),
                    color = NjMastTheme.colors.primary,
                    strokeWidth = PROGRESS_STROKE,
                )
                passed -> StateWord(stringResource(passedWord(row.kind)), done = true)
                row.state == RowState.NOT_AVAILABLE -> StateWord(stringResource(R.string.device_check_not_available_word))
                row.state == RowState.NOT_CHECKED -> StateWord(stringResource(R.string.device_check_not_checked))
                // Optional parts that are not granted are not a fault. Only a required part reads as not granted.
                row.optional -> Unit
                else -> StateWord(stringResource(R.string.device_check_not_granted))
            }
        },
    )
}

private fun iconOf(kind: CheckRowKind): String = when (kind) {
    CheckRowKind.ROOT -> "terminal"
    CheckRowKind.MODEM_DATA -> "manage_search"
    CheckRowKind.RADIO_CONTROL -> "alt_route"
    CheckRowKind.NOTIFICATIONS -> "notifications"
    CheckRowKind.LOCATION -> "location_on"
}

private fun titleRes(kind: CheckRowKind): Int = when (kind) {
    CheckRowKind.ROOT -> R.string.device_check_root_title
    CheckRowKind.MODEM_DATA -> R.string.device_check_modem_title
    CheckRowKind.RADIO_CONTROL -> R.string.device_check_radio_title
    CheckRowKind.NOTIFICATIONS -> R.string.device_check_notifications_title
    CheckRowKind.LOCATION -> R.string.device_check_location_title
}

private fun passedWord(kind: CheckRowKind): Int = when (kind) {
    CheckRowKind.MODEM_DATA, CheckRowKind.RADIO_CONTROL -> R.string.device_check_available
    else -> R.string.device_check_granted
}

@Composable
private fun rowLine(row: CheckRow): String {
    if (row.state == RowState.RUNNING) return stringResource(R.string.device_check_running)
    if (row.state == RowState.NOT_CHECKED) return stringResource(R.string.device_check_not_checked)
    val passed = row.state == RowState.PASSED
    row.reason?.let { if (!passed) return it }
    val (ok, missing) = lineRes(row.kind)
    return stringResource(if (passed) ok else missing)
}

/** The line of a passed row and of a failed row. */
private fun lineRes(kind: CheckRowKind): Pair<Int, Int> = when (kind) {
    CheckRowKind.ROOT -> R.string.device_check_root_ok to R.string.device_check_root_missing
    CheckRowKind.MODEM_DATA -> R.string.device_check_modem_ok to R.string.device_check_modem_missing
    CheckRowKind.RADIO_CONTROL -> R.string.device_check_radio_ok to R.string.device_check_radio_missing
    CheckRowKind.NOTIFICATIONS -> R.string.device_check_notifications_ok to R.string.device_check_notifications_missing
    CheckRowKind.LOCATION -> R.string.device_check_location_ok to R.string.device_check_location_line
}

/**
 * One optional add-on row with its "Optional" tag and its state. It never blocks Continue.
 *
 * @param restartNeeded true when the installer added the boot module and it starts only after the
 *   next phone restart. The row then says so, not "Not installed".
 * @param onGuide opens the LSPosed guide. Only the LSPosed row uses it.
 */
@Composable
internal fun AddonRowItem(
    row: AddonRow,
    modifier: Modifier = Modifier,
    restartNeeded: Boolean = false,
    onGuide: () -> Unit = {},
) {
    val boot = row.kind == AddonKind.BOOT_MODULE
    val state = when {
        boot && restartNeeded && row.present != true -> R.string.device_check_boot_restart_needed
        row.present == null -> R.string.device_check_state_unknown
        row.present -> if (boot) R.string.device_check_boot_installed else R.string.device_check_lsposed_active
        else -> if (boot) R.string.device_check_boot_not_installed else 0
    }
    AccessRow(
        icon = if (boot) "memory" else "extension",
        title = stringResource(if (boot) R.string.device_check_boot_title else R.string.device_check_lsposed_title),
        line = stringResource(if (boot) R.string.device_check_boot_line else R.string.device_check_lsposed_line),
        modifier = modifier,
        tag = stringResource(R.string.device_check_optional),
        done = row.present == true,
        trailing = {
            when {
                // The LSPosed row opens its guide until the plug-in is active.
                !boot && row.present != true -> NjButton(
                    text = stringResource(R.string.device_check_lsposed_guide),
                    onClick = onGuide,
                    style = NjButtonStyle.Text,
                    compact = true,
                )
                state != 0 -> StateWord(stringResource(state), done = row.present == true)
            }
        },
    )
}

private val ROW_VERTICAL = 12.dp
private val LEAD = 36.dp
private val LEAD_ICON = 20.dp
private val CHECK_ICON = 18.dp
private val PROGRESS = 22.dp
private val PROGRESS_STROKE = 2.5.dp
