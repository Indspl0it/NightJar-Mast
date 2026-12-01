package dev.nightjar.mast.ui.design.component.kit

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import dev.nightjar.mast.ui.design.R
import dev.nightjar.mast.ui.design.theme.NjMastTheme

/**
 * One row of [NjKeyValueGroup]. [code] draws the value in the mono face, for hex, raw ids and other
 * machine text. A null or blank [value] shows a dash: the value is not known.
 */
@Immutable
data class NjKeyValue(
    val key: String,
    val value: String?,
    val code: Boolean = false,
)

/**
 * Grouped rows of key and value (SIM serving cell, Cell identifiers): the key at the start in 13 sp
 * `text3`, the value at the end in 13 sp `text1` with tabular figures (mono for [NjKeyValue.code]). Rows follow the grouped list rule: 2 dp gaps,
 * 6 dp inner corners, 26 dp outer corners, `surface1`, no outline. Long values wrap and stay at the
 * end. Rows with a blank key are dropped. An empty list draws nothing.
 */
@Composable
fun NjKeyValueGroup(
    rows: List<NjKeyValue>,
    modifier: Modifier = Modifier,
) {
    val shown = rows.filter { it.key.isNotBlank() }
    NjGroupedList(items = shown, modifier = modifier) { row -> KeyValueRow(row) }
}

@Composable
private fun KeyValueRow(row: NjKeyValue) {
    val colors = NjMastTheme.colors
    val type = NjMastTheme.type
    val value = row.value?.takeIf { it.isNotBlank() } ?: stringResource(R.string.design_kit_no_value)
    Row(
        modifier = Modifier
            .fillMaxWidth()
            // Kit `.kvg > .row` (SIM detail): 42 dp rows, 8 dp vertical, 14/12 dp side padding.
            .heightIn(min = 42.dp)
            .padding(start = 14.dp, end = 12.dp, top = 8.dp, bottom = 8.dp)
            .semantics(mergeDescendants = true) {},
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        Text(text = row.key, style = type.rowSub, color = colors.text3, modifier = Modifier.weight(0.4f))
        Text(
            text = value,
            style = if (row.code) type.mono else type.sub,
            color = colors.text1,
            textAlign = TextAlign.End,
            modifier = Modifier.weight(0.6f),
        )
    }
}
