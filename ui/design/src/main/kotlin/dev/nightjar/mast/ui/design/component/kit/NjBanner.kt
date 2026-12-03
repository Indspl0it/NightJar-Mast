package dev.nightjar.mast.ui.design.component.kit

import androidx.compose.foundation.background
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
import androidx.compose.ui.draw.clip
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import dev.nightjar.mast.ui.design.icon.NjSymbol
import dev.nightjar.mast.ui.design.theme.NjMastTheme

/* Kit banner geometry (`.bn`): 14 dp start, 8 dp end, 12 dp vertical padding (6 dp compact), 12 dp gap. */
private val BANNER_ICON = 20.dp
private val BANNER_MIN_HEIGHT = 48.dp
private val BANNER_START = 14.dp
private val BANNER_END = 8.dp
private val BANNER_VERTICAL = 12.dp
private val BANNER_VERTICAL_COMPACT = 6.dp
private val BANNER_GAP = 12.dp

/**
 * Icon-only action at the end of a [NjBanner], for example `expand_less` to fold the call banner.
 * [contentDescription] is what TalkBack reads for the button.
 */
data class NjBannerIconAction(
    val icon: String,
    val contentDescription: String,
    val onClick: () -> Unit,
)

/**
 * Kit banner (`.bn` on the Status mockups: call, lockdown, learning). A `surface2` rounded fill with a
 * neutral [icon] in `text1`, the [text] in 14 sp medium, an optional [sub] line in `text2`, and at most
 * one action at the end: a compact text button ([actionLabel] + [onAction]) or an icon button
 * ([iconAction]). [compact] is the folded form (`.bn.mini`) with less vertical padding.
 *
 * It never uses a severity hue: a banner informs and does not alarm.
 *
 * Semantics: the icon, text and sub line merge into one node, so TalkBack reads the notice once. The
 * action stays its own button next to it, so it can be found and pressed on its own.
 *
 * A blank [text] draws nothing. A blank [sub] is left out. A label without a handler, or a handler
 * without a label, shows no text button. When both actions are given, the text button wins.
 */
@Composable
fun NjBanner(
    text: String,
    modifier: Modifier = Modifier,
    icon: String? = null,
    sub: String? = null,
    actionLabel: String? = null,
    onAction: (() -> Unit)? = null,
    iconAction: NjBannerIconAction? = null,
    compact: Boolean = false,
) {
    if (text.isBlank()) return
    val colors = NjMastTheme.colors
    val type = NjMastTheme.type
    val vertical = if (compact) BANNER_VERTICAL_COMPACT else BANNER_VERTICAL
    val textAction = !actionLabel.isNullOrBlank() && onAction != null
    Row(
        modifier = modifier
            .fillMaxWidth()
            .clip(NjMastTheme.shapes.tile)
            .background(colors.surface2)
            .heightIn(min = BANNER_MIN_HEIGHT)
            .padding(start = BANNER_START, end = BANNER_END, top = vertical, bottom = vertical),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(BANNER_GAP),
    ) {
        Row(
            modifier = Modifier
                .weight(1f)
                .semantics(mergeDescendants = true) {},
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(BANNER_GAP),
        ) {
            if (!icon.isNullOrBlank()) {
                NjSymbol(name = icon, contentDescription = null, color = colors.text1, size = BANNER_ICON)
            }
            Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(text = text.trim(), style = type.button, color = colors.text1)
                if (!sub.isNullOrBlank()) {
                    Text(text = sub.trim(), style = type.sub, color = colors.text2)
                }
            }
        }
        when {
            textAction -> NjButton(
                text = actionLabel.orEmpty(),
                onClick = onAction ?: {},
                style = NjButtonStyle.Text,
                compact = true,
            )
            iconAction != null && iconAction.contentDescription.isNotBlank() -> NjIconButton(
                icon = iconAction.icon,
                contentDescription = iconAction.contentDescription,
                onClick = iconAction.onClick,
            )
        }
    }
}
