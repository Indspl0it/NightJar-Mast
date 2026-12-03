package dev.nightjar.mast.ui.design.component.sheet

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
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
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import dev.nightjar.mast.ui.design.component.kit.NjSwitch
import dev.nightjar.mast.ui.design.component.verdict.spokenLabel
import dev.nightjar.mast.ui.design.icon.NjSymbol
import dev.nightjar.mast.ui.design.theme.NjMastTheme

/* Shared sheet parts: 14 dp row gap (kit.css .n-row), 8 dp vertical padding. */
private val ROW_GAP = 14.dp
private val ROW_PADDING_VERTICAL = 8.dp

/**
 * A text-only button in `primary` (the design "Cancel" link): full width and at least 48 dp high. It is
 * for actions that change nothing, so it never uses a fill.
 */
@Composable
internal fun SheetTextButton(text: String, onClick: () -> Unit, modifier: Modifier = Modifier) {
    Box(
        modifier = modifier
            .fillMaxWidth()
            .heightIn(min = NjMastTheme.sizes.button)
            .clip(NjMastTheme.shapes.pill)
            .clickable(role = Role.Button, onClick = onClick)
            .padding(horizontal = 24.dp, vertical = 12.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text = text,
            style = NjMastTheme.type.button,
            color = NjMastTheme.colors.primary,
            textAlign = TextAlign.Center,
        )
    }
}

/**
 * A row with a title, an optional line, an optional lead icon and a switch at the end.
 *
 * TalkBack has one stop: the switch, which reads the title and the line, then its role and state.
 * The text is not read a second time. A blank [line] is the same as none.
 */
@Composable
internal fun SheetSwitchRow(
    title: String,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit,
    modifier: Modifier = Modifier,
    line: String? = null,
    icon: String? = null,
    enabled: Boolean = true,
) {
    val colors = NjMastTheme.colors
    val type = NjMastTheme.type
    val side = NjMastTheme.spacing.l
    Row(
        modifier = modifier
            .fillMaxWidth()
            .heightIn(min = NjMastTheme.sizes.listRowMin)
            .padding(start = side, end = side, top = ROW_PADDING_VERTICAL, bottom = ROW_PADDING_VERTICAL),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(ROW_GAP),
    ) {
        if (icon != null) {
            NjSymbol(name = icon, contentDescription = null, color = colors.text2)
        }
        Column(
            modifier = Modifier
                .weight(1f)
                .clearAndSetSemantics {},
            verticalArrangement = Arrangement.spacedBy(2.dp),
        ) {
            Text(text = title, style = type.rowTitle, color = colors.text1)
            if (!line.isNullOrBlank()) {
                Text(text = line, style = type.rowSub, color = colors.text2)
            }
        }
        NjSwitch(
            checked = checked,
            onCheckedChange = onCheckedChange,
            enabled = enabled,
            contentDescription = spokenLabel(title, line),
        )
    }
}
