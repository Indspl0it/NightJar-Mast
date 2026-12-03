package dev.nightjar.mast.ui.design.component.kit

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import dev.nightjar.mast.ui.design.icon.NjSymbol
import dev.nightjar.mast.ui.design.theme.NjMastTheme

/* Kit empty line geometry (`.emptyline`): 18 dp padding, 12 dp gap, 22 dp glyph. */
private val EMPTY_ICON = 22.dp
private val EMPTY_PADDING = 18.dp
private val EMPTY_GAP = 12.dp

/**
 * Empty line (kit `.emptyline` on the Status mockups): one `surface1` card with 26 dp corners, an
 * optional [icon] in `text3` and the text in `text2`. It stands in for an empty list and names what
 * is empty ("No incidents · 7 days"). There is no illustration and no button. A blank text draws
 * nothing.
 */
@Composable
fun NjEmptyLine(
    text: String,
    modifier: Modifier = Modifier,
    icon: String? = null,
) {
    if (text.isBlank()) return
    val colors = NjMastTheme.colors
    Row(
        modifier = modifier
            .fillMaxWidth()
            .clip(NjMastTheme.shapes.card)
            .background(colors.surface1)
            .padding(EMPTY_PADDING)
            .semantics(mergeDescendants = true) {},
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(EMPTY_GAP),
    ) {
        if (!icon.isNullOrBlank()) {
            NjSymbol(name = icon, contentDescription = null, color = colors.text3, size = EMPTY_ICON)
        }
        Text(text = text.trim(), style = NjMastTheme.type.body, color = colors.text2)
    }
}
