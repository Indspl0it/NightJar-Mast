package dev.nightjar.mast.ui.design.component.protect

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.layout.layout
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import kotlin.math.roundToInt
import dev.nightjar.mast.ui.design.component.kit.NjRowStatus
import dev.nightjar.mast.ui.design.component.kit.NjStatusBadge
import dev.nightjar.mast.ui.design.component.kit.RailRow
import dev.nightjar.mast.ui.design.theme.NjMastTheme

/**
 * One change in the [ChangeLogTimeline]: when it happened, what changed, the old and new value, who
 * asked for it ([source], for example "You" or "Prevent"), and when the read-back matched.
 * [oldValue] null means the old value was not saved.
 */
@Immutable
data class ChangeLogEntry(
    val time: String,
    val change: String,
    val oldValue: String?,
    val newValue: String,
    val source: String,
    val readBack: String? = null,
    val status: NjRowStatus = NjRowStatus.Applied,
    val scope: String? = null,
)

/* Kit change-log marker (`.step .dotc b`): a 9 dp ring with a 2 dp stroke. */
private val LOG_MARKER = 9.dp
private val LOG_RING = 2.dp

/** The most of the row width that the scope text may take. The change title gets the rest. */
private const val SCOPE_MAX_SHARE = 0.4f

private const val SCOPE_MAX_LINES = 3

/**
 * Vertical change log (Change log mockup): per entry the time, the change with its [ChangeLogEntry.scope]
 * at the end ("SIM 1", "All SIMs"), "old → new" in mono, then the source and the read-back time. An
 * applied entry has an accent ring; any other state has a `text2` ring and shows its status word.
 * A long scope text wraps inside 40% of the row, so the change title keeps the rest of the width
 * and wraps at spaces only. Entries with a blank change are dropped. The newest entry should come first; the list shows entries
 * in the order given. An empty list draws nothing.
 */
@Composable
fun ChangeLogTimeline(
    entries: List<ChangeLogEntry>,
    modifier: Modifier = Modifier,
    oldNotSaved: String = "",
    arrow: String = " → ",
) {
    val shown = entries.filter { it.change.isNotBlank() }
    if (shown.isEmpty()) return
    val colors = NjMastTheme.colors
    val type = NjMastTheme.type
    Column(modifier = modifier.fillMaxWidth()) {
        shown.forEachIndexed { index, entry ->
            RailRow(
                time = entry.time,
                last = index == shown.lastIndex,
                modifier = Modifier.semantics(mergeDescendants = true) {},
                marker = {
                    val ring = if (entry.status == NjRowStatus.Applied) colors.primary else colors.text2
                    Canvas(modifier = Modifier.padding(top = 6.dp).size(LOG_MARKER)) {
                        val stroke = LOG_RING.toPx()
                        drawCircle(
                            ring,
                            radius = (size.minDimension - stroke) / 2,
                            center = Offset(size.width / 2, size.height / 2),
                            style = Stroke(width = stroke),
                        )
                    }
                },
                content = {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Text(text = entry.change, style = type.button, color = colors.text1, modifier = Modifier.weight(1f))
                        if (!entry.scope.isNullOrBlank()) {
                            Text(
                                text = entry.scope.trim(),
                                style = type.sub,
                                color = colors.text3,
                                maxLines = SCOPE_MAX_LINES,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.layout { measurable, constraints ->
                                    val cap = if (constraints.hasBoundedWidth) {
                                        (constraints.maxWidth * SCOPE_MAX_SHARE).roundToInt()
                                    } else {
                                        constraints.maxWidth
                                    }
                                    val placeable = measurable.measure(constraints.copy(minWidth = 0, maxWidth = cap))
                                    layout(placeable.width, placeable.height) { placeable.place(0, 0) }
                                },
                            )
                        }
                    }
                    val old = entry.oldValue?.takeIf { it.isNotBlank() } ?: oldNotSaved
                    Text(
                        text = if (old.isBlank()) entry.newValue else old + arrow + entry.newValue,
                        style = type.mono,
                        color = colors.text1,
                    )
                    val meta = listOfNotNull(entry.source.takeIf { it.isNotBlank() }, entry.readBack?.takeIf { it.isNotBlank() })
                    if (meta.isNotEmpty()) {
                        Text(text = meta.joinToString(" · "), style = type.sub, color = colors.text3)
                    }
                    if (entry.status != NjRowStatus.Applied) {
                        NjStatusBadge(status = entry.status, modifier = Modifier.padding(top = 4.dp))
                    }
                },
            )
        }
    }
}
