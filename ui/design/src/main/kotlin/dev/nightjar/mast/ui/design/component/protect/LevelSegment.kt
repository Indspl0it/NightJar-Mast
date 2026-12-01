package dev.nightjar.mast.ui.design.component.protect

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import dev.nightjar.mast.ui.design.component.kit.NjSegment
import dev.nightjar.mast.ui.design.component.kit.NjSegmented
import dev.nightjar.mast.ui.design.theme.NjMastTheme

private val LEVEL_GAP = 12.dp
private val LEVEL_LINE_PADDING = 4.dp

/**
 * The protection level control of the Protect screen: Watch, Guard and Lockdown as a connected button
 * group with icons, and the one-line meaning of the selected level below.
 *
 * - The selected segment is `primaryContainer` with `primary` text and a filled icon. TalkBack reads
 *   each segment as a radio button with its selected state.
 * - A null [level] means the app cannot read the level. No segment is selected and the line says so.
 * - Every segment is always enabled: a level change applies at once.
 * - Tapping the selected segment does nothing.
 * - When a label does not fit, the segments stack in one column, so no label is cut.
 */
@Composable
fun LevelSegment(
    level: ProtectLevel?,
    onSelect: (ProtectLevel) -> Unit,
    modifier: Modifier = Modifier,
) {
    val levels = ProtectLevel.entries
    val segments = levels.map { NjSegment(label = stringResource(it.labelRes()), icon = it.icon) }
    Column(
        modifier = modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(LEVEL_GAP),
    ) {
        NjSegmented(
            segments = segments,
            selectedIndex = level?.let { levels.indexOf(it) } ?: -1,
            onSelect = { index -> levels[index].takeIf { it != level }?.let(onSelect) },
        )
        Text(
            text = stringResource(levelLineRes(level)),
            style = NjMastTheme.type.sub,
            color = NjMastTheme.colors.text2,
            modifier = Modifier.padding(horizontal = LEVEL_LINE_PADDING),
        )
    }
}
