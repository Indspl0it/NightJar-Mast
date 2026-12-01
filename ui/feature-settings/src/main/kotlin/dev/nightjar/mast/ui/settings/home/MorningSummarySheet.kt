package dev.nightjar.mast.ui.settings.home

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.TimePicker
import androidx.compose.material3.TimePickerDefaults
import androidx.compose.material3.rememberTimePickerState
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import dev.nightjar.mast.ui.design.component.kit.NjButton
import dev.nightjar.mast.ui.design.component.kit.NjButtonRow
import dev.nightjar.mast.ui.design.component.kit.NjButtonStyle
import dev.nightjar.mast.ui.design.component.kit.NjSheetScaffold
import dev.nightjar.mast.ui.design.component.kit.NjSheetTitle
import dev.nightjar.mast.ui.design.theme.NjMastTheme
import dev.nightjar.mast.ui.settings.R

/**
 * The sheet that sets the time of the morning summary, in 24-hour time. [minuteOfDay] is the stored
 * time. "Set" stores the time that the dial shows and closes the sheet; "Cancel" closes it and
 * changes nothing. A value that cannot be a time is not stored.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun MorningSummarySheet(
    minuteOfDay: Int,
    onSet: (Int) -> Unit,
    onClose: () -> Unit,
) {
    val colors = NjMastTheme.colors
    val wrapped = Math.floorMod(minuteOfDay, MorningSummaryTime.MINUTES_PER_DAY)
    val state = rememberTimePickerState(
        initialHour = wrapped / MorningSummaryTime.MINUTES_PER_HOUR,
        initialMinute = wrapped % MorningSummaryTime.MINUTES_PER_HOUR,
        is24Hour = true,
    )
    NjSheetScaffold(paneTitle = stringResource(R.string.settings_summary_title), onDismiss = onClose) {
        Column(verticalArrangement = Arrangement.spacedBy(NjMastTheme.spacing.m)) {
            NjSheetTitle(
                title = stringResource(R.string.settings_summary_title),
                effect = stringResource(R.string.settings_summary_effect),
            )
            TimePicker(
                state = state,
                modifier = Modifier.fillMaxWidth(),
                colors = TimePickerDefaults.colors(
                    clockDialColor = colors.surface3,
                    clockDialSelectedContentColor = colors.onPrimary,
                    clockDialContentColor = colors.text1,
                    selectorColor = colors.primary,
                    containerColor = colors.surface2,
                    timeSelectorSelectedContainerColor = colors.primaryContainer,
                    timeSelectorContainerColor = colors.surface3,
                    timeSelectorSelectedContentColor = colors.text1,
                    timeSelectorContentColor = colors.text1,
                ),
            )
            NjButtonRow {
                NjButton(
                    text = stringResource(R.string.settings_summary_cancel),
                    onClick = onClose,
                    style = NjButtonStyle.Secondary,
                )
                NjButton(
                    text = stringResource(R.string.settings_summary_set),
                    onClick = {
                        val minute = MorningSummaryTime.minuteOf(state.hour, state.minute)
                        if (minute != null) onSet(minute)
                        onClose()
                    },
                    style = NjButtonStyle.Primary,
                )
            }
        }
    }
}
