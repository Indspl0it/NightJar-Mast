package dev.nightjar.mast.ui.design.component.kit

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import dev.nightjar.mast.ui.design.icon.NjSymbol
import dev.nightjar.mast.ui.design.icon.NjSymbolStyle
import dev.nightjar.mast.ui.design.theme.NjMastTheme
import dev.nightjar.mast.ui.design.theme.NjShapes

/** One segment of [NjSegmented]: a label and an optional 18 dp glyph before it. */
@Immutable
data class NjSegment(
    val label: String,
    val icon: String? = null,
)

/* Connected button group geometry: 40 dp high, 2 dp gaps, 20 dp outer and 8 dp inner corners. */
private val SEGMENT_ICON = 18.dp
private val SEGMENT_GAP = 6.dp
private val SEGMENT_SIDE = 8.dp

/**
 * Shape of segment [index] of [count] in a connected button group. The selected segment is fully
 * round. The others have round outer ends and small inner corners.
 */
internal fun segmentShape(index: Int, count: Int, selected: Boolean, shapes: NjShapes): RoundedCornerShape = when {
    selected || count == 1 -> shapes.segmentSingle
    index == 0 -> shapes.segmentFirst
    index == count - 1 -> shapes.segmentLast
    else -> shapes.segmentMiddle
}

/**
 * Kit connected button group (frozen language §5): equal segments 40 dp high with 2 dp gaps,
 * rounded outer ends, no outline and no check mark. The selected segment is `primaryContainer`
 * with `primary` text. The others are `surface2` with `text2` text. Labels stay on one line; when a
 * word does not fit, the segments stack in a column. A selected segment shows its glyph filled.
 * [selectedIndex] outside the list selects nothing.
 */
@Composable
fun NjSegmented(
    segments: List<NjSegment>,
    selectedIndex: Int,
    onSelect: (Int) -> Unit,
    modifier: Modifier = Modifier,
) {
    require(segments.isNotEmpty()) { "A segmented control needs at least one segment." }
    val type = NjMastTheme.type
    val fit = rememberNjTextFit()
    val density = LocalDensity.current
    BoxWithConstraints(modifier = modifier.fillMaxWidth()) {
        val gap = with(density) { NjMastTheme.spacing.segmentGap.roundToPx() }
        val share = (constraints.maxWidth - gap * (segments.size - 1)) / segments.size
        val wordsFit = segments.all { segment ->
            val icon = if (segment.icon != null) with(density) { (SEGMENT_ICON + SEGMENT_GAP).roundToPx() } else 0
            val side = with(density) { (SEGMENT_SIDE * 2).roundToPx() }
            fit.line(segment.label, type.chipSelected) + icon + side <= share
        }
        if (wordsFit) {
            SegmentedRow(segments, selectedIndex, onSelect)
        } else {
            SegmentedStack(segments, selectedIndex, onSelect)
        }
    }
}

@Composable
private fun SegmentedRow(
    segments: List<NjSegment>,
    selectedIndex: Int,
    onSelect: (Int) -> Unit,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .height(IntrinsicSize.Min)
            .selectableGroup(),
        horizontalArrangement = Arrangement.spacedBy(NjMastTheme.spacing.segmentGap),
    ) {
        segments.forEachIndexed { index, segment ->
            SegmentCell(
                segment = segment,
                shape = segmentShape(index, segments.size, index == selectedIndex, NjMastTheme.shapes),
                selected = index == selectedIndex,
                onClick = { onSelect(index) },
                modifier = Modifier.weight(1f).fillMaxHeight(),
            )
        }
    }
}

@Composable
private fun SegmentedStack(
    segments: List<NjSegment>,
    selectedIndex: Int,
    onSelect: (Int) -> Unit,
) {
    Column(
        modifier = Modifier.fillMaxWidth().selectableGroup(),
        verticalArrangement = Arrangement.spacedBy(NjMastTheme.spacing.segmentGap),
    ) {
        segments.forEachIndexed { index, segment ->
            SegmentCell(
                segment = segment,
                shape = NjMastTheme.shapes.segmentSingle,
                selected = index == selectedIndex,
                onClick = { onSelect(index) },
                modifier = Modifier.fillMaxWidth(),
            )
        }
    }
}

@Composable
private fun SegmentCell(
    segment: NjSegment,
    shape: RoundedCornerShape,
    selected: Boolean,
    onClick: () -> Unit,
    modifier: Modifier,
) {
    val colors = NjMastTheme.colors
    val content = if (selected) colors.primary else colors.text2
    Row(
        modifier = modifier
            .heightIn(min = NjMastTheme.sizes.segmented)
            .clip(shape)
            .background(if (selected) colors.primaryContainer else colors.surface2)
            .selectable(selected = selected, role = Role.RadioButton, onClick = onClick)
            .padding(horizontal = SEGMENT_SIDE, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(SEGMENT_GAP, Alignment.CenterHorizontally),
    ) {
        if (segment.icon != null) {
            NjSymbol(
                name = segment.icon,
                contentDescription = null,
                color = content,
                size = SEGMENT_ICON,
                style = if (selected) NjSymbolStyle.Active else NjSymbolStyle.Regular,
            )
        }
        Box(contentAlignment = Alignment.Center) {
            Text(
                text = segment.label,
                style = NjMastTheme.type.chipSelected,
                color = content,
                textAlign = TextAlign.Center,
                maxLines = 1,
            )
        }
    }
}
