package dev.nightjar.mast.ui.design.component.kit

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.sizeIn
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import dev.nightjar.mast.ui.design.theme.NjMastTheme

private val LABEL_MIN_HEIGHT = 24.dp
private val LABEL_SIDE = 4.dp

/**
 * Section label of the kit: a 14 sp medium title in sentence case in `text1`, then at the far end
 * either a plain aside (13 sp, `text3`, for example "8 of 9 live") or an accent link (14 sp medium,
 * `primary`). When both [aside] and a link are given, the link wins, because it is the action.
 * A blank title draws nothing. The title is a heading for TalkBack.
 */
@Composable
fun NjSectionLabel(
    title: String,
    modifier: Modifier = Modifier,
    aside: String? = null,
    linkLabel: String? = null,
    onLink: (() -> Unit)? = null,
) {
    if (title.isBlank()) return
    val colors = NjMastTheme.colors
    val type = NjMastTheme.type
    val hit = NjMastTheme.sizes.iconButton
    Row(
        modifier = modifier
            .fillMaxWidth()
            .heightIn(min = LABEL_MIN_HEIGHT)
            .padding(horizontal = LABEL_SIDE),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(NjMastTheme.spacing.s),
    ) {
        Text(
            text = title,
            style = type.section,
            color = colors.text1,
            modifier = Modifier
                .weight(1f)
                .semantics { heading() },
        )
        if (!linkLabel.isNullOrBlank() && onLink != null) {
            Row(
                modifier = Modifier
                    .sizeIn(minHeight = hit)
                    .clip(NjMastTheme.shapes.chip)
                    .clickable(role = Role.Button, onClick = onLink)
                    .padding(horizontal = LABEL_SIDE),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(text = linkLabel, style = type.section, color = colors.primary)
            }
        } else if (!aside.isNullOrBlank()) {
            Text(text = aside, style = type.sectionAside, color = colors.text3)
        }
    }
}
