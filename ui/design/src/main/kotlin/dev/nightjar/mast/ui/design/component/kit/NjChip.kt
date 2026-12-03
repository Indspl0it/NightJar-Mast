package dev.nightjar.mast.ui.design.component.kit

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.selection.toggleable
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import dev.nightjar.mast.ui.design.icon.NjSymbol
import dev.nightjar.mast.ui.design.theme.NjMastTheme

/** One chip of [NjChipRow]. */
@Immutable
data class NjChipItem(
    val label: String,
    val selected: Boolean,
    val icon: String? = null,
)

/* Kit chip geometry: 32 dp visual height, fully round, no outline, 6 dp gap. */
private val CHIP_ICON = 18.dp
private val CHIP_GAP = 6.dp
private val CHIP_ROW_GAP = 8.dp

/**
 * Kit filter chip: a 32 dp fully round filled chip inside a 48 dp high hit area.
 * Selected: `primaryContainer` fill, `primary` label. Not selected: `surface2` fill, `text2` label.
 * TalkBack reads the label and the selected state.
 */
@Composable
fun NjChip(
    label: String,
    selected: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    icon: String? = null,
) {
    val colors = NjMastTheme.colors
    val type = NjMastTheme.type
    val hit = NjMastTheme.sizes.chipHit
    val inset: Dp = (hit - NjMastTheme.sizes.chip) / 2
    val fill = if (selected) colors.primaryContainer else colors.surface2
    val content = if (selected) colors.primary else colors.text2
    Row(
        modifier = modifier
            .heightIn(min = hit)
            .toggleable(value = selected, role = Role.Checkbox, onValueChange = { onClick() })
            .drawBehind {
                val insetPx = inset.toPx()
                val height = size.height - 2 * insetPx
                drawRoundRect(
                    color = fill,
                    topLeft = Offset(0f, insetPx),
                    size = Size(size.width, height),
                    cornerRadius = CornerRadius(height / 2),
                )
            }
            .padding(horizontal = 12.dp, vertical = inset),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(CHIP_GAP, Alignment.CenterHorizontally),
    ) {
        if (icon != null) {
            NjSymbol(
                name = icon,
                contentDescription = null,
                color = content,
                size = CHIP_ICON,
            )
        }
        Text(
            text = label,
            style = if (selected) type.chipSelected else type.chip,
            color = content,
            textAlign = TextAlign.Center,
        )
    }
}

/**
 * Kit chip row (kit.css `.n-chips`): chips of equal width with 8 dp gaps.
 *
 * At large font scales the chips stack in one full-width column, so no label is cut. An empty
 * list draws nothing.
 */
@Composable
fun NjChipRow(
    chips: List<NjChipItem>,
    onChipClick: (Int) -> Unit,
    modifier: Modifier = Modifier,
) {
    if (chips.isEmpty()) return
    val stacked = isLargeFont(LocalDensity.current.fontScale)
    if (stacked) {
        Column(modifier = modifier.fillMaxWidth()) {
            chips.forEachIndexed { index, chip ->
                NjChip(
                    label = chip.label,
                    selected = chip.selected,
                    onClick = { onChipClick(index) },
                    icon = chip.icon,
                    modifier = Modifier.fillMaxWidth(),
                )
            }
        }
    } else {
        Row(
            modifier = modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(CHIP_ROW_GAP),
        ) {
            chips.forEachIndexed { index, chip ->
                NjChip(
                    label = chip.label,
                    selected = chip.selected,
                    onClick = { onChipClick(index) },
                    icon = chip.icon,
                    modifier = Modifier.weight(1f),
                )
            }
        }
    }
}
