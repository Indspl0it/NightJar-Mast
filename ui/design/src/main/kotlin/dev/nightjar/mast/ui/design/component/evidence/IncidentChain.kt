package dev.nightjar.mast.ui.design.component.evidence

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import dev.nightjar.mast.ui.design.component.kit.RailRow
import dev.nightjar.mast.ui.design.theme.NjMastTheme

/** What a step of the incident chain is. */
enum class IncidentStepKind {
    /** Something the modem or network did. A neutral ring. */
    Event,

    /** A change NightJar made. An accent ring with accent digits. */
    Change,

    /** A step NightJar flags as part of the incident. A filled `text1` disc and a bold title. */
    Incident,
}

/** One numbered step of the [IncidentChain]. */
@Immutable
data class IncidentStep(
    val time: String,
    val title: String,
    val detail: String? = null,
    val kind: IncidentStepKind = IncidentStepKind.Event,
)

/* Kit chain marker (`.cstep .nm` on the Incident mockups): 20 dp circle, 1.5 dp ring. */
private val STEP_MARKER = 20.dp
private val STEP_RING = 1.5.dp

/**
 * The incident chain ("What happened" on Incident, kit `.cstep`): numbered steps down a thin rail, with
 * the time of each step in a column at the start.
 *
 * - An event step is a `text3` ring with `text2` digits.
 * - A NightJar change is a `primary` ring with `primary` digits.
 * - A flagged step is a filled `text1` disc with digits in the screen colour, and its title is bold.
 *
 * No step uses a severity hue: shape and weight carry the flag, so the chain never adds a second
 * severity mark next to the header badge. Steps with a blank title are dropped. An empty chain draws
 * nothing.
 */
@Composable
fun IncidentChain(
    steps: List<IncidentStep>,
    modifier: Modifier = Modifier,
) {
    val shown = steps.filter { it.title.isNotBlank() }
    if (shown.isEmpty()) return
    val colors = NjMastTheme.colors
    val type = NjMastTheme.type
    Column(modifier = modifier.fillMaxWidth()) {
        shown.forEachIndexed { index, step ->
            val flagged = step.kind == IncidentStepKind.Incident
            val ring = when (step.kind) {
                IncidentStepKind.Event -> colors.text3
                IncidentStepKind.Change -> colors.primary
                IncidentStepKind.Incident -> colors.text1
            }
            val ink = when (step.kind) {
                IncidentStepKind.Event -> colors.text2
                IncidentStepKind.Change -> colors.primary
                IncidentStepKind.Incident -> colors.bg
            }
            RailRow(
                time = step.time,
                last = index == shown.lastIndex,
                modifier = Modifier.semantics(mergeDescendants = true) {},
                marker = {
                    Box(modifier = Modifier.size(STEP_MARKER), contentAlignment = Alignment.Center) {
                        Canvas(modifier = Modifier.size(STEP_MARKER)) {
                            val c = Offset(size.width / 2, size.height / 2)
                            if (flagged) {
                                drawCircle(ring, radius = size.minDimension / 2, center = c)
                            } else {
                                val stroke = STEP_RING.toPx()
                                drawCircle(colors.bg, radius = size.minDimension / 2, center = c)
                                drawCircle(
                                    ring,
                                    radius = (size.minDimension - stroke) / 2,
                                    center = c,
                                    style = Stroke(width = stroke),
                                )
                            }
                        }
                        Text(
                            text = (index + 1).toString(),
                            style = if (flagged) type.tag.copy(fontWeight = FontWeight.Bold) else type.tag,
                            color = ink,
                        )
                    }
                },
                content = {
                    Text(
                        text = step.title.trim(),
                        style = if (flagged) type.button.copy(fontWeight = FontWeight.Bold) else type.button,
                        color = colors.text1,
                    )
                    if (!step.detail.isNullOrBlank()) {
                        Text(text = step.detail.trim(), style = type.sub, color = colors.text2)
                    }
                },
            )
        }
    }
}
