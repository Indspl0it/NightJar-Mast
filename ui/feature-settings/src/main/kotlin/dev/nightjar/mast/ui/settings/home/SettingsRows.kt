package dev.nightjar.mast.ui.settings.home

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.selection.toggleable
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.unit.dp
import dev.nightjar.mast.ui.design.component.kit.NjRowLead
import dev.nightjar.mast.ui.design.component.kit.NjSwitch
import dev.nightjar.mast.ui.design.theme.NjMastTheme

private val ROW_VERTICAL = 12.dp
private val ROW_GAP = 14.dp

/**
 * A kit row with a switch at the end. The whole row toggles the switch. With [value] and [onValue],
 * the value text (a time, for example) is its own button for another action, beside the switch.
 */
@Composable
internal fun SwitchRow(
    icon: String,
    title: String,
    sub: String?,
    checked: Boolean,
    enabled: Boolean,
    onChange: (Boolean) -> Unit,
    value: String? = null,
    onValue: (() -> Unit)? = null,
) {
    val colors = NjMastTheme.colors
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = NjMastTheme.sizes.listRowMin)
            .toggleable(value = checked, enabled = enabled, role = Role.Switch, onValueChange = onChange)
            .padding(horizontal = NjMastTheme.spacing.l, vertical = ROW_VERTICAL),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(ROW_GAP),
    ) {
        NjRowLead(icon = icon)
        Column(modifier = Modifier.weight(1f)) {
            Text(title, style = NjMastTheme.type.rowTitle, color = colors.text1)
            if (!sub.isNullOrBlank()) Text(sub, style = NjMastTheme.type.rowSub, color = colors.text2)
        }
        if (!value.isNullOrBlank()) {
            Text(
                text = value,
                style = NjMastTheme.type.rowSub,
                color = colors.primary,
                modifier = if (onValue != null) {
                    Modifier
                        .heightIn(min = NjMastTheme.sizes.iconButton)
                        .clickable(role = Role.Button, onClick = onValue)
                        .padding(horizontal = NjMastTheme.spacing.s)
                } else {
                    Modifier
                },
            )
        }
        NjSwitch(
            checked = checked,
            onCheckedChange = onChange,
            enabled = enabled,
            modifier = Modifier.clearAndSetSemantics {},
        )
    }
}

/** The thin line between two rows of one card. */
@Composable
internal fun RowDivider() {
    HorizontalDivider(
        modifier = Modifier.padding(start = NjMastTheme.spacing.l),
        thickness = 1.dp,
        color = NjMastTheme.colors.line,
    )
}
