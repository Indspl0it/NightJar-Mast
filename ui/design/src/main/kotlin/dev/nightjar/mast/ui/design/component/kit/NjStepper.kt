package dev.nightjar.mast.ui.design.component.kit

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.nightjar.mast.ui.design.icon.NjSymbol
import dev.nightjar.mast.ui.design.theme.NjMastTheme

/**
 * One step of [NjStepper]: [title], an optional [status] word next to it ("Granted", "Not active"),
 * what it adds ([detail]), whether it is [done], and an optional action for a step that is not done
 * (for example "Install guide" with the `menu_book` [actionIcon]).
 */
@Immutable
data class NjStep(
    val title: String,
    val detail: String? = null,
    val done: Boolean = false,
    val actionLabel: String? = null,
    val onAction: (() -> Unit)? = null,
    val status: String? = null,
    val actionIcon: String? = null,
)

/* Kit `.stepper .st` geometry: 24 dp node, 16 dp check, 2 dp ring, 14 dp gap, 18 dp between steps, a
 * 2 dp rail centred under the node from 2 dp below it to 2 dp above the next step. Title 14 sp semibold
 * on a 24 sp line, status word 12 sp, detail 13 sp, the action 6 dp under the detail and pulled 10 dp
 * to the start so the text button's label lines up with the detail. */
private val NODE = 24.dp
private val NODE_ICON = 16.dp
private val RING = 2.dp
private val STEP_GAP = 14.dp
private val STEP_BOTTOM = 18.dp
private val RAIL = 2.dp
private val RAIL_TOP = 26.dp
private val RAIL_BOTTOM = 2.dp
private val ACTION_TOP = 6.dp
private val ACTION_PULL = (-10).dp

/**
 * Vertical stepper (mockups monitoring-live, onboarding access, guide-lsposed): a node per step joined
 * by a rail. A done step has a filled `text1` node with a check and a `text3` rail below it. A step that
 * is not done has an empty `text3` ring and a `surface4` rail. Each step says what it adds; a step that
 * is not done can carry one compact text action. The stepper only shows state: it never blocks the next
 * step. An empty list draws nothing.
 */
@Composable
fun NjStepper(
    steps: List<NjStep>,
    modifier: Modifier = Modifier,
) {
    if (steps.isEmpty()) return
    Column(modifier = modifier.fillMaxWidth()) {
        steps.forEachIndexed { index, step ->
            StepRow(step = step, last = index == steps.lastIndex)
        }
    }
}

@Composable
private fun StepRow(step: NjStep, last: Boolean) {
    val colors = NjMastTheme.colors
    val type = NjMastTheme.type
    val railColor = if (step.done) colors.text3 else colors.surface4
    val hasAction = !step.done && !step.actionLabel.isNullOrBlank() && step.onAction != null
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .then(
                if (last) {
                    Modifier
                } else {
                    Modifier.drawBehind {
                        val x = NODE.toPx() / 2f
                        drawLine(
                            color = railColor,
                            start = Offset(x, RAIL_TOP.toPx()),
                            end = Offset(x, size.height - RAIL_BOTTOM.toPx()),
                            strokeWidth = RAIL.toPx(),
                        )
                    }
                },
            )
            .padding(bottom = if (last) 0.dp else STEP_BOTTOM)
            .semantics(mergeDescendants = !hasAction) {},
        horizontalArrangement = Arrangement.spacedBy(STEP_GAP),
    ) {
        Box(
            modifier = Modifier
                .size(NODE)
                .then(
                    if (step.done) {
                        Modifier.background(colors.text1, CircleShape)
                    } else {
                        Modifier.border(RING, colors.text3, CircleShape)
                    },
                ),
            contentAlignment = Alignment.Center,
        ) {
            if (step.done) NjSymbol(name = "check", contentDescription = null, color = colors.bg, size = NODE_ICON)
        }
        Column(modifier = Modifier.weight(1f)) {
            Row(
                modifier = Modifier.heightIn(min = NODE),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = step.title,
                    style = type.rowTitle.copy(fontSize = 14.sp, lineHeight = 24.sp, fontWeight = FontWeight.SemiBold),
                    color = colors.text1,
                    modifier = Modifier.weight(1f, fill = false),
                )
                if (!step.status.isNullOrBlank()) {
                    Text(text = step.status.trim(), style = type.sub.copy(fontSize = 12.sp), color = colors.text3, maxLines = 1)
                }
            }
            if (!step.detail.isNullOrBlank()) {
                Text(
                    text = step.detail,
                    style = type.sub,
                    color = colors.text2,
                    modifier = Modifier.padding(top = 1.dp),
                )
            }
            if (hasAction) {
                NjButton(
                    text = step.actionLabel.orEmpty(),
                    onClick = step.onAction ?: {},
                    style = NjButtonStyle.Text,
                    icon = step.actionIcon?.takeIf { it.isNotBlank() },
                    compact = true,
                    modifier = Modifier
                        .padding(top = ACTION_TOP)
                        .offset(x = ACTION_PULL),
                )
            }
        }
    }
}
