package dev.nightjar.mast.ui.design.component.kit

import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.collapse
import androidx.compose.ui.semantics.expand
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.unit.dp
import dev.nightjar.mast.ui.design.R
import dev.nightjar.mast.ui.design.icon.NjSymbol
import dev.nightjar.mast.ui.design.theme.NjMastTheme

/* Kit disclosure geometry (kit.css .n-more): 56 dp summary, 16 dp padding, 14 dp gap, .2s turn. */
private val SUMMARY_MIN_HEIGHT = 56.dp
private val SUMMARY_GAP = 14.dp
private const val CHEVRON_ANIMATION_MS = 200
private const val CHEVRON_OPEN_DEGREES = 180f

/**
 * Kit "n more" disclosure (kit.css `.n-more`): a `surface1` block with 24 dp corners, a summary row
 * of at least 56 dp and a chevron in `text3` that turns 180 degrees when [expanded].
 *
 * The state lives in the caller. TalkBack reads the summary and "Expanded" or "Collapsed", and
 * offers the expand or collapse action.
 */
@Composable
fun NjDisclosure(
    summary: String,
    expanded: Boolean,
    onExpandedChange: (Boolean) -> Unit,
    modifier: Modifier = Modifier,
    lead: (@Composable () -> Unit)? = null,
    sub: String? = null,
    content: @Composable ColumnScope.() -> Unit,
) {
    val colors = NjMastTheme.colors
    val rotation by animateFloatAsState(
        targetValue = if (expanded) CHEVRON_OPEN_DEGREES else 0f,
        animationSpec = tween(durationMillis = CHEVRON_ANIMATION_MS),
        label = "NjDisclosureChevron",
    )
    val state = stringResource(if (expanded) R.string.design_kit_expanded else R.string.design_kit_collapsed)
    Column(
        modifier = modifier
            .fillMaxWidth()
            .clip(NjMastTheme.shapes.card)
            .background(colors.surface1),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(min = SUMMARY_MIN_HEIGHT)
                .clickable(role = Role.Button, onClick = { onExpandedChange(!expanded) })
                .semantics {
                    stateDescription = state
                    if (expanded) {
                        collapse {
                            onExpandedChange(false)
                            true
                        }
                    } else {
                        expand {
                            onExpandedChange(true)
                            true
                        }
                    }
                }
                .padding(horizontal = NjMastTheme.spacing.l),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(SUMMARY_GAP),
        ) {
            if (lead != null) lead()
            Column(Modifier.weight(1f).padding(vertical = 8.dp)) {
                Text(text = summary, style = NjMastTheme.type.rowTitle, color = colors.text1)
                if (!sub.isNullOrBlank()) Text(text = sub, style = NjMastTheme.type.rowSub, color = colors.text2)
            }
            NjSymbol(
                name = "expand_more",
                contentDescription = null,
                color = colors.text3,
                modifier = Modifier.rotate(rotation),
            )
        }
        if (expanded) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(start = NjMastTheme.spacing.l, end = NjMastTheme.spacing.l, bottom = NjMastTheme.spacing.l),
                content = content,
            )
        }
    }
}
