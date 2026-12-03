package dev.nightjar.mast.ui.design.component.protect

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.nightjar.mast.ui.design.component.kit.NjButton
import dev.nightjar.mast.ui.design.component.kit.NjButtonStyle
import dev.nightjar.mast.ui.design.component.kit.NjRowAction
import dev.nightjar.mast.ui.design.component.kit.NjRowLead
import dev.nightjar.mast.ui.design.component.kit.NjRowStatus
import dev.nightjar.mast.ui.design.component.kit.NjStatusBadge
import dev.nightjar.mast.ui.design.theme.NjMastTheme

/* Kit `.group .row` and `.held` geometry: 52 dp minimum, 14 / 12 dp sides, 10 dp vertical padding,
 * 12 dp gap, 8 dp between the row and the action strip, 12 sp strip text. */
private val ROW_MIN = 52.dp
private val ROW_START = 14.dp
private val ROW_END = 12.dp
private val ROW_VERTICAL = 10.dp
private val ROW_GAP = 12.dp
private val STRIP_GAP = 8.dp
private val STRIP_TEXT = 12.sp

/**
 * One row of "Applied now" on Protect (mockup protect, kit `.group .row` with `.stw`): the change, the
 * sub line (scope and read-back time), and the status word at the end (Applied, Held, Failed, Paused).
 * Put rows in an `NjGroupedList`.
 *
 * With an [action] that has a label, the row wraps (kit `.row.wrap` and `.held`): under a hairline, [actionReason] (for
 * example "Needs a modem restart") sits at the start and a compact tonal button at the end. A failed row
 * says the write failed through its status word and detail; NightJar does not retry it.
 *
 * @param icon an optional plain lead glyph. The mockup rows have none; use it only where a screen needs it.
 * @param detail the scope or detail, for example "SIM 1, SIM 2". Blank counts as null.
 * @param readBack the read-back text, for example "read back 14:02". Blank counts as null.
 * @param actionReason the line next to the action button. Blank counts as null.
 * @param onClick opens the shield sheet. Null makes the row static. The row has no chevron, as in the mockup.
 */
@Composable
fun AppliedChangeRow(
    title: String,
    status: NjRowStatus,
    modifier: Modifier = Modifier,
    icon: String? = null,
    detail: String? = null,
    readBack: String? = null,
    action: NjRowAction? = null,
    onClick: (() -> Unit)? = null,
    actionReason: String? = null,
) {
    val colors = NjMastTheme.colors
    val type = NjMastTheme.type
    val sub = listOfNotNull(detail?.takeIf { it.isNotBlank() }, readBack?.takeIf { it.isNotBlank() })
        .joinToString(" · ")
        .ifEmpty { null }
    Column(
        modifier = modifier
            .fillMaxWidth()
            .heightIn(min = ROW_MIN)
            .then(if (onClick != null) Modifier.clickable(role = Role.Button, onClick = onClick) else Modifier)
            .padding(start = ROW_START, end = ROW_END, top = ROW_VERTICAL, bottom = ROW_VERTICAL),
        verticalArrangement = Arrangement.spacedBy(STRIP_GAP),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(min = ROW_MIN - ROW_VERTICAL * 2)
                .semantics(mergeDescendants = true) {},
            horizontalArrangement = Arrangement.spacedBy(ROW_GAP),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            if (!icon.isNullOrBlank()) NjRowLead(icon = icon)
            Column(modifier = Modifier.weight(1f)) {
                Text(text = title, style = type.rowTitle, color = colors.text1)
                if (sub != null) Text(text = sub, style = type.rowSub, color = colors.text2)
            }
            NjStatusBadge(status = status)
        }
        if (action != null && action.label.isNotBlank()) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .drawBehind { drawLine(colors.line, Offset.Zero, Offset(size.width, 0f), strokeWidth = 1.dp.toPx()) }
                    .padding(top = STRIP_GAP),
                horizontalArrangement = Arrangement.spacedBy(10.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = actionReason?.takeIf { it.isNotBlank() }.orEmpty(),
                    style = type.sub.copy(fontSize = STRIP_TEXT),
                    color = colors.text2,
                    modifier = Modifier.weight(1f),
                )
                NjButton(
                    text = action.label,
                    onClick = action.onClick,
                    style = NjButtonStyle.Tonal,
                    icon = action.icon,
                    compact = true,
                )
            }
        }
    }
}
