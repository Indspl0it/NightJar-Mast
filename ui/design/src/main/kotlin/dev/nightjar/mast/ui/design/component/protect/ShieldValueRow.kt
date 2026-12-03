package dev.nightjar.mast.ui.design.component.protect

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.nightjar.mast.ui.design.icon.NjSymbol
import dev.nightjar.mast.ui.design.theme.NjMastTheme

/* Kit `.shield .row` geometry: 46 dp minimum, 8 dp vertical padding, 14 / 12 dp sides, 13 sp title,
 * 12 sp value, chevron pulled 4 dp in. `.cat`: 13 sp semibold `text2`, 16 / 18 / 8 dp padding. */
private val SHIELD_ROW_MIN = 46.dp
private val SHIELD_ROW_VERTICAL = 8.dp
private val SHIELD_ROW_START = 14.dp
private val SHIELD_ROW_END = 12.dp
private val SHIELD_ROW_GAP = 12.dp
private val SHIELD_TITLE = 13.sp
private val SHIELD_TITLE_LINE = 17.sp
private val SHIELD_VALUE = 12.sp
private val CHEVRON = 20.dp
private val CHEVRON_PULL = (-4).dp
private val CATEGORY_TOP = 16.dp
private val CATEGORY_SIDE = 18.dp
private val CATEGORY_BOTTOM = 8.dp

/**
 * A shield in the compact shield list on Protect (mockup protect, kit `.group.shield .row`): the shield
 * name, the current value at the end ("Level default", "On", "Off", "Needs LSPosed", "Not on this
 * phone") and a chevron. The row has no switch and no sub line: the sheet holds the description, the
 * Level default, On and Off group and the scope.
 *
 * - [emphasized] draws the value as the kit `.tag` word (semibold `text1`): a value the user set that
 *   differs from the level default, for example "On".
 * - [dimmed] draws the name in `text2`: the shield is not active on this phone (for example it needs
 *   LSPosed). The row still opens its sheet so the user can read why.
 *
 * @param value the value text. A blank value shows nothing at the end.
 */
@Composable
fun ShieldValueRow(
    descriptor: ShieldDescriptor,
    value: String,
    onOpen: () -> Unit,
    modifier: Modifier = Modifier,
    emphasized: Boolean = false,
    dimmed: Boolean = false,
) {
    val colors = NjMastTheme.colors
    val type = NjMastTheme.type
    Row(
        modifier = modifier
            .fillMaxWidth()
            .heightIn(min = SHIELD_ROW_MIN)
            .clickable(role = Role.Button, onClick = onOpen)
            .padding(start = SHIELD_ROW_START, end = SHIELD_ROW_END, top = SHIELD_ROW_VERTICAL, bottom = SHIELD_ROW_VERTICAL)
            .semantics(mergeDescendants = true) {},
        horizontalArrangement = Arrangement.spacedBy(SHIELD_ROW_GAP),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = shieldTitle(descriptor),
            style = type.rowTitle.copy(fontSize = SHIELD_TITLE, lineHeight = SHIELD_TITLE_LINE),
            color = if (dimmed) colors.text2 else colors.text1,
            modifier = Modifier.weight(1f),
        )
        if (value.isNotBlank()) {
            Text(
                text = value,
                style = type.sub.copy(
                    fontSize = SHIELD_VALUE,
                    fontWeight = if (emphasized) FontWeight.SemiBold else FontWeight.Normal,
                ),
                color = if (emphasized) colors.text1 else colors.text3,
                textAlign = TextAlign.End,
                maxLines = 1,
            )
        }
        NjSymbol(
            name = "chevron_right",
            contentDescription = null,
            color = colors.text4,
            size = CHEVRON,
            modifier = Modifier.offset(x = CHEVRON_PULL),
        )
    }
}

/**
 * Category label above a group of shields (kit `.cat`, for example "Network", "Location"): 13 sp
 * semibold `text2`. A blank text draws nothing.
 */
@Composable
fun ShieldCategoryLabel(
    text: String,
    modifier: Modifier = Modifier,
) {
    if (text.isBlank()) return
    Text(
        text = text,
        style = NjMastTheme.type.sub.copy(fontWeight = FontWeight.SemiBold),
        color = NjMastTheme.colors.text2,
        modifier = modifier
            .fillMaxWidth()
            .padding(start = CATEGORY_SIDE, end = CATEGORY_SIDE, top = CATEGORY_TOP, bottom = CATEGORY_BOTTOM)
            .semantics { heading() },
    )
}
