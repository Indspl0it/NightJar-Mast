package dev.nightjar.mast.ui.design.component.sheet

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.nightjar.mast.ui.design.R
import dev.nightjar.mast.ui.design.component.kit.NjButton
import dev.nightjar.mast.ui.design.component.kit.NjButtonStyle
import dev.nightjar.mast.ui.design.component.kit.NjSectionLabel
import dev.nightjar.mast.ui.design.component.kit.NjSegment
import dev.nightjar.mast.ui.design.component.kit.NjSegmented
import dev.nightjar.mast.ui.design.component.kit.NjSheetScaffold
import dev.nightjar.mast.ui.design.component.kit.NjSheetTitle
import dev.nightjar.mast.ui.design.component.kit.isLargeFont
import dev.nightjar.mast.ui.design.component.protect.AllowedRadioMatrix
import dev.nightjar.mast.ui.design.component.protect.MatrixMode
import dev.nightjar.mast.ui.design.component.protect.RadioMatrixRow
import dev.nightjar.mast.ui.design.icon.NjSymbol
import dev.nightjar.mast.ui.design.theme.NjMastTheme

/* Kit sheet-lockdown geometry: 14 dp column gap, 7 dp item gap, 16 dp item icons, 8 dp under a list
 * heading, 12.5 sp items, 11 sp list headings. */
private val COLUMN_GAP = 14.dp
private val ITEM_GAP = 7.dp
private val ITEM_ICON = 16.dp
private val ITEM_ICON_GAP = 7.dp
private val HEADING_GAP = 8.dp
private val SECTION_GAP = 8.dp
private val BUTTON_GAP = 12.dp
private val ITEM_SIZE = 12.5.sp
private val ITEM_LINE = 16.sp
private val LIST_HEADING_SIZE = 11.sp

/**
 * The lockdown sheet (mockup sheet-lockdown): the title and the effect line, the duration segments with
 * an optional place note, the allowed-radio preview, the "Keeps working" and "Stops" columns, a voice
 * note, the limit line, a primary "Lock down" button and a Cancel button.
 *
 * - [simSlot] is the SIM slot number from 1: the title is "Lockdown · SIM 1". Null, zero or negative
 *   shows "Lockdown". [wholePhone] has the same title; it stays for callers that name the scope.
 * - [effect] replaces the default effect line, for example with the end time. Blank counts as null.
 * - Blank and repeated items are dropped from the columns. The columns use neutral marks only: the
 *   sheet adds no severity mark to the screen under it. An empty "Stops" list hides its column.
 * - [selectedDuration] outside [durations] selects none. While durations are on offer and none is
 *   selected, "Lock down" is disabled and the sheet asks for a duration. An empty [durations] list
 *   hides the segments.
 * - [preview] shows the allowed radio after lockdown as a [MatrixMode.Changes] matrix. [changeLabel]
 *   names the changed cells in its legend, for example "Changes from Prevent". An empty list hides it.
 * - [voiceNote] is one line under the columns about what voice depends on, for example "Both SIMs
 *   have VoLTE on, so calls stay on 4G and 5G." Blank counts as null.
 * - The pane title is the sheet title. Back and a tap on the scrim call [onDismiss].
 * - At large font scales the two columns stack.
 */
@Composable
fun LockdownSheet(
    simSlot: Int?,
    keepsWorking: List<String>,
    stops: List<String>,
    durations: List<String>,
    selectedDuration: Int,
    onSelectDuration: (Int) -> Unit,
    onLockDown: () -> Unit,
    onCancel: () -> Unit,
    onDismiss: () -> Unit,
    modifier: Modifier = Modifier,
    placeNote: String? = null,
    wholePhone: Boolean = false,
    preview: List<RadioMatrixRow> = emptyList(),
    effect: String? = null,
    changeLabel: String? = null,
    voiceNote: String? = null,
) {
    val colors = NjMastTheme.colors
    val type = NjMastTheme.type
    val title = when {
        simSlot != null && simSlot > 0 -> stringResource(R.string.design_protect_lockdown_title_sim, simSlot)
        wholePhone -> stringResource(R.string.design_protect_lockdown_title_phone)
        else -> stringResource(R.string.design_protect_lockdown_title)
    }
    val keeps = cleanItems(keepsWorking)
    val stopped = cleanItems(stops)
    val hold = lockdownHold(durations.size, selectedDuration)
    NjSheetScaffold(paneTitle = title, onDismiss = onDismiss, modifier = modifier) {
        NjSheetTitle(
            title = title,
            effect = effect?.takeIf { it.isNotBlank() } ?: stringResource(R.string.design_protect_lockdown_line),
        )
        if (durations.isNotEmpty()) {
            Column(verticalArrangement = Arrangement.spacedBy(SECTION_GAP)) {
                NjSectionLabel(title = stringResource(R.string.design_protect_lockdown_duration))
                NjSegmented(
                    segments = durations.map { NjSegment(label = it) },
                    selectedIndex = selectedDuration,
                    onSelect = { index -> if (index != selectedDuration) onSelectDuration(index) },
                )
                if (!placeNote.isNullOrBlank()) {
                    Text(text = placeNote.trim(), style = type.sub, color = colors.text3)
                }
            }
        }
        if (preview.isNotEmpty()) {
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                NjSectionLabel(
                    title = stringResource(R.string.design_protect_lockdown_radio),
                    aside = stringResource(R.string.design_protect_lockdown_radio_aside),
                )
                AllowedRadioMatrix(rows = preview, mode = MatrixMode.Changes(changeLabel.orEmpty()))
            }
        }
        Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
            LockdownColumns(keeps, stopped)
            if (!voiceNote.isNullOrBlank()) {
                Text(text = voiceNote.trim(), style = type.sub, color = colors.text3)
            }
        }
        Column(verticalArrangement = Arrangement.spacedBy(BUTTON_GAP)) {
            val holdText = when (hold) {
                LockdownHold.NoDuration -> stringResource(R.string.design_protect_lockdown_choose_duration)
                null -> null
            }
            if (holdText != null) {
                Text(text = holdText, style = type.sub, color = colors.text2)
            }
            NjButton(
                text = stringResource(R.string.design_protect_lockdown_action),
                onClick = onLockDown,
                style = NjButtonStyle.Primary,
                icon = "lock",
                enabled = hold == null,
                modifier = Modifier
                    .fillMaxWidth()
                    .then(if (holdText != null) Modifier.semantics { stateDescription = holdText } else Modifier),
            )
            SheetTextButton(text = stringResource(R.string.design_protect_cancel), onClick = onCancel)
        }
    }
}

@Composable
private fun LockdownColumns(keeps: List<String>, stops: List<String>) {
    val stacked = isLargeFont(LocalDensity.current.fontScale)
    val keepsTitle = stringResource(R.string.design_protect_lockdown_keeps)
    val stopsTitle = stringResource(R.string.design_protect_lockdown_stops)
    if (stacked) {
        Column(verticalArrangement = Arrangement.spacedBy(COLUMN_GAP)) {
            LockdownList(keepsTitle, keeps, keep = true, modifier = Modifier.fillMaxWidth())
            if (stops.isNotEmpty()) LockdownList(stopsTitle, stops, keep = false, modifier = Modifier.fillMaxWidth())
        }
    } else {
        Row(horizontalArrangement = Arrangement.spacedBy(COLUMN_GAP)) {
            LockdownList(keepsTitle, keeps, keep = true, modifier = Modifier.weight(1f))
            if (stops.isNotEmpty()) LockdownList(stopsTitle, stops, keep = false, modifier = Modifier.weight(1f))
        }
    }
}

/**
 * One column (kit `.two`): an 11 sp semibold `text3` heading, then items with a 16 dp icon. "Keeps
 * working" items are `text1` with a `text2` check; "Stops" items are `text2` with a `text3` block icon.
 */
@Composable
private fun LockdownList(title: String, items: List<String>, keep: Boolean, modifier: Modifier) {
    val colors = NjMastTheme.colors
    val itemStyle = NjMastTheme.type.sub.copy(fontSize = ITEM_SIZE, lineHeight = ITEM_LINE)
    Column(modifier = modifier, verticalArrangement = Arrangement.spacedBy(ITEM_GAP)) {
        Text(
            text = title,
            style = NjMastTheme.type.sub.copy(fontSize = LIST_HEADING_SIZE, fontWeight = FontWeight.SemiBold),
            color = colors.text3,
            modifier = Modifier
                .padding(bottom = HEADING_GAP - ITEM_GAP)
                .semantics { heading() },
        )
        items.forEach { item ->
            val spoken = stringResource(
                if (keep) R.string.design_protect_lockdown_keeps_item_cd else R.string.design_protect_lockdown_stops_item_cd,
                item,
            )
            Row(
                modifier = Modifier.clearAndSetSemantics { contentDescription = spoken },
                verticalAlignment = Alignment.Top,
                horizontalArrangement = Arrangement.spacedBy(ITEM_ICON_GAP),
            ) {
                NjSymbol(
                    name = if (keep) "check" else "block",
                    contentDescription = null,
                    color = if (keep) colors.text2 else colors.text3,
                    size = ITEM_ICON,
                )
                Text(text = item, style = itemStyle, color = if (keep) colors.text1 else colors.text2)
            }
        }
    }
}
