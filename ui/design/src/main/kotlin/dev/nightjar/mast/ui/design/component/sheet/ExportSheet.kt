package dev.nightjar.mast.ui.design.component.sheet

import androidx.annotation.StringRes
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.unit.dp
import dev.nightjar.mast.ui.design.R
import dev.nightjar.mast.ui.design.component.kit.NjButton
import dev.nightjar.mast.ui.design.component.kit.NjButtonStyle
import dev.nightjar.mast.ui.design.component.kit.NjGroupedList
import dev.nightjar.mast.ui.design.component.kit.NjSectionLabel
import dev.nightjar.mast.ui.design.component.kit.NjSegment
import dev.nightjar.mast.ui.design.component.kit.NjSegmented
import dev.nightjar.mast.ui.design.component.kit.NjSheetScaffold
import dev.nightjar.mast.ui.design.component.kit.NjSheetTitle
import dev.nightjar.mast.ui.design.icon.NjSymbol
import dev.nightjar.mast.ui.design.icon.NjSymbolStyle
import dev.nightjar.mast.ui.design.theme.NjMastTheme

/* Export sheet geometry (Export sheet mockup): format rows 56 dp, 14/12 dp side padding, 22 dp radio glyph. */
private const val MASK_ROW = 0
private const val LOCATION_ROW = 1
private val OPTION_MIN_HEIGHT = 56.dp
private val OPTION_START = 14.dp
private val OPTION_END = 12.dp
private val OPTION_VERTICAL = 10.dp
private val OPTION_GAP = 12.dp
private val OPTION_RADIO = 22.dp
private val SECTION_GAP = 8.dp

/** The formats in the order the mockup lists them. */
private val FORMAT_ORDER: List<ExportFormat> = listOf(ExportFormat.Summary, ExportFormat.FullLog, ExportFormat.EvidencePack)

/** What each format holds, shown under its name. */
@StringRes
internal fun ExportFormat.subRes(): Int = when (this) {
    ExportFormat.Summary -> R.string.design_protect_export_summary_sub
    ExportFormat.FullLog -> R.string.design_protect_export_full_log_sub
    ExportFormat.EvidencePack -> R.string.design_protect_export_evidence_sub
}

/**
 * Export sheet (Export sheet mockup): title and [subtitle] as the effect line, an optional Range
 * control, the Format radio rows, the Privacy switch rows, the size line, Cancel and Share, and the
 * limit line. `surface2` rows inside the `surface1` sheet; no outlines, no tiles.
 *
 * - Range: [ranges] ("This incident", "Day", "7 days") as a connected button group. An empty list
 *   hides the section. [selectedRange] out of range selects none.
 * - Format: one radio group. The selected row has a filled `primary` radio glyph, so selection is not
 *   shown by colour alone. A null [format] selects none, disables Share and says "Select a format.".
 *   A format in [unavailable] is dimmed, shows its reason as its line and cannot be selected.
 * - Privacy: the identifier switch line says "Recommended" when on, and says that the file shows the
 *   identifiers when off. The cell area switch says what it adds.
 * - A null or blank [sizeLine] says that the size is not known yet.
 * - Cancel calls [onCancel], or [onDismiss] when it is null. Back and a tap on the scrim call [onDismiss].
 * - [footer], when given, is drawn under the buttons, for example the list of recent exports.
 */
@Composable
fun ExportSheet(
    subtitle: String,
    format: ExportFormat?,
    onFormatChange: (ExportFormat) -> Unit,
    maskIdentifiers: Boolean,
    onMaskIdentifiersChange: (Boolean) -> Unit,
    includeLocation: Boolean,
    onIncludeLocationChange: (Boolean) -> Unit,
    sizeLine: String?,
    onShare: () -> Unit,
    onDismiss: () -> Unit,
    modifier: Modifier = Modifier,
    unavailable: Map<ExportFormat, String> = emptyMap(),
    ranges: List<String> = emptyList(),
    selectedRange: Int = 0,
    onRangeChange: (Int) -> Unit = {},
    onCancel: (() -> Unit)? = null,
    footer: (@Composable () -> Unit)? = null,
) {
    val colors = NjMastTheme.colors
    val type = NjMastTheme.type
    val title = stringResource(R.string.design_protect_export_title)
    NjSheetScaffold(paneTitle = title, onDismiss = onDismiss, modifier = modifier) {
        NjSheetTitle(title = title, effect = subtitle.trim().ifEmpty { null })
        val shownRanges = ranges.map { it.trim() }.filter { it.isNotEmpty() }
        if (shownRanges.isNotEmpty()) {
            Column(verticalArrangement = Arrangement.spacedBy(SECTION_GAP)) {
                NjSectionLabel(title = stringResource(R.string.design_protect_export_range))
                NjSegmented(
                    segments = shownRanges.map { NjSegment(it) },
                    selectedIndex = selectedRange,
                    onSelect = onRangeChange,
                )
            }
        }
        Column(verticalArrangement = Arrangement.spacedBy(SECTION_GAP)) {
            NjSectionLabel(title = stringResource(R.string.design_protect_export_format))
            NjGroupedList(items = FORMAT_ORDER, inSheet = true, modifier = Modifier.selectableGroup()) { item ->
                FormatRow(item, item == format, unavailable[item]?.trim()?.ifEmpty { null }, onFormatChange)
            }
        }
        Column(verticalArrangement = Arrangement.spacedBy(SECTION_GAP)) {
            NjSectionLabel(title = stringResource(R.string.design_protect_export_privacy))
            NjGroupedList(items = listOf(MASK_ROW, LOCATION_ROW), inSheet = true) { row ->
                if (row == MASK_ROW) {
                    SheetSwitchRow(
                        title = stringResource(R.string.design_protect_export_mask),
                        line = stringResource(
                            if (maskIdentifiers) R.string.design_protect_export_mask_on else R.string.design_protect_export_mask_off,
                        ),
                        checked = maskIdentifiers,
                        onCheckedChange = onMaskIdentifiersChange,
                    )
                } else {
                    SheetSwitchRow(
                        title = stringResource(R.string.design_protect_export_location),
                        line = stringResource(R.string.design_protect_export_location_line),
                        checked = includeLocation,
                        onCheckedChange = onIncludeLocationChange,
                    )
                }
            }
        }
        Text(
            text = sizeLine?.trim()?.takeIf(String::isNotEmpty)
                ?: stringResource(R.string.design_protect_export_size_unknown),
            style = type.sub,
            color = colors.text2,
            modifier = Modifier.padding(horizontal = 2.dp),
        )
        val chooseFormat = stringResource(R.string.design_protect_export_choose_format)
        if (format == null) {
            Text(text = chooseFormat, style = type.sub, color = colors.text2, modifier = Modifier.padding(horizontal = 2.dp))
        }
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            NjButton(
                text = stringResource(R.string.design_protect_cancel),
                onClick = onCancel ?: onDismiss,
                style = NjButtonStyle.Text,
            )
            NjButton(
                text = stringResource(R.string.design_protect_export_share),
                onClick = onShare,
                style = NjButtonStyle.Primary,
                icon = "ios_share",
                enabled = format != null,
                modifier = Modifier
                    .weight(1f)
                    .then(if (format == null) Modifier.semantics { stateDescription = chooseFormat } else Modifier),
            )
        }
        footer?.invoke()
    }
}

@Composable
private fun FormatRow(
    item: ExportFormat,
    selected: Boolean,
    reason: String?,
    onFormatChange: (ExportFormat) -> Unit,
) {
    val colors = NjMastTheme.colors
    val type = NjMastTheme.type
    val available = reason == null
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .selectable(
                selected = selected,
                enabled = available,
                role = Role.RadioButton,
                onClick = { if (!selected) onFormatChange(item) },
            )
            .heightIn(min = OPTION_MIN_HEIGHT)
            .padding(start = OPTION_START, end = OPTION_END, top = OPTION_VERTICAL, bottom = OPTION_VERTICAL),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(OPTION_GAP),
    ) {
        NjSymbol(
            name = if (selected) "radio_button_checked" else "radio_button_unchecked",
            contentDescription = null,
            color = if (selected) colors.primary else colors.text3,
            size = OPTION_RADIO,
            style = if (selected) NjSymbolStyle.Active else NjSymbolStyle.Regular,
        )
        Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(text = stringResource(item.nameRes), style = type.button, color = if (available) colors.text1 else colors.text3)
            // An unavailable format says why in place of what it holds, so the reason is read too.
            Text(text = reason ?: stringResource(item.subRes()), style = type.sub, color = colors.text2)
        }
        Text(text = stringResource(item.extensionRes), style = type.sub, color = colors.text3, maxLines = 1)
    }
}
