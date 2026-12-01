package dev.nightjar.mast.ui.protect.rules.overrides

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import dev.nightjar.mast.ui.design.component.kit.NjGroupedList
import dev.nightjar.mast.ui.design.component.kit.NjRow
import dev.nightjar.mast.ui.design.component.kit.NjRowLead
import dev.nightjar.mast.ui.design.component.kit.NjSectionLabel
import dev.nightjar.mast.ui.design.theme.NjMastTheme

/**
 * One override rule: its title, what it does, and its choices as radio rows. The row of the current value
 * shows a filled radio. A value that NightJar cannot read shows no filled radio, so the screen never
 * claims a choice it does not know.
 *
 * @param choiceLabel The label of a choice. Null is the level value.
 * @param choiceSub One line under the label of a choice, or null for none.
 * @param onChoice Called with the chosen value. Ignored while the rule is written.
 */
@Composable
fun OverrideRuleCard(
    row: OverrideRuleRow,
    title: String,
    sub: String,
    saving: Boolean,
    choiceLabel: @Composable (String?) -> String,
    onChoice: (String?) -> Unit,
    modifier: Modifier = Modifier,
    choiceSub: @Composable (String?) -> String? = { null },
) {
    val spacing = NjMastTheme.spacing
    Column(modifier = modifier, verticalArrangement = Arrangement.spacedBy(spacing.xs)) {
        NjSectionLabel(title = title)
        Text(text = sub, style = NjMastTheme.type.sub, color = NjMastTheme.colors.text2)
        NjGroupedList(items = row.choices) { value ->
            val selected = row.known && row.selected == value
            NjRow(
                title = choiceLabel(value),
                sub = choiceSub(value),
                lead = { NjRowLead(if (selected) "radio_button_checked" else "radio_button_unchecked") },
                onClick = { if (!saving) onChoice(value) },
            )
        }
    }
}
