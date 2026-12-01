package dev.nightjar.mast.ui.design.component.evidence

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import dev.nightjar.mast.ui.design.budget.RecordChartMark
import dev.nightjar.mast.ui.design.budget.SeverityHue
import dev.nightjar.mast.ui.design.icon.NjSymbol
import dev.nightjar.mast.ui.design.theme.NjMastTheme

/**
 * The glyph of an [EventRow] (Timeline legend). Each is its own shape, so colour never carries the
 * meaning:
 * - [IncidentDot]: a filled 12 dp dot in the mark hue, a threat.
 * - [IncidentRing]: a 12 dp ring in the mark hue, suspicious.
 * - [Change]: a short vertical accent tick, a change NightJar made.
 * - [Cell]: a cell tower icon, a cell change.
 * - [NotWatching]: an eye with a slash, a gap in the watch.
 * - [Plain]: a small neutral dot for any other event.
 */
enum class EventGlyph {
    IncidentDot,
    IncidentRing,
    Change,
    Cell,
    NotWatching,
    Plain,
}

/* Kit event row geometry. */
private val EVENT_MIN_HEIGHT = 66.dp
private val EVENT_PADDING_START = 16.dp
private val EVENT_PADDING_END = 18.dp
private val EVENT_PADDING_VERTICAL = 14.dp
private val EVENT_GAP = 14.dp
private val GLYPH_COLUMN = 24.dp
private val GLYPH_ICON = 20.dp
private val GLYPH_DOT = 12.dp
private val GLYPH_RING_STROKE = 2.5.dp
private val GLYPH_TICK_WIDTH = 3.dp
private val GLYPH_TICK_HEIGHT = 18.dp
private val GLYPH_PLAIN = 6.dp

/**
 * An event of the Timeline list: the glyph in a 24 dp column, the title in 15 sp medium,
 * an optional sub-line in `text3`, and the time at the end, aligned to the top. The row has no fill
 * of its own: put rows in an `NjGroupedList` for the `surface1` grouped shape. With [onClick] the row
 * opens the event. Incident glyphs are the screen's one chart mark. A blank title draws nothing.
 */
@Composable
fun EventRow(
    time: String,
    glyph: EventGlyph,
    title: String,
    modifier: Modifier = Modifier,
    sub: String? = null,
    onClick: (() -> Unit)? = null,
) {
    if (title.isBlank()) return
    val colors = NjMastTheme.colors
    val type = NjMastTheme.type
    if (glyph == EventGlyph.IncidentDot || glyph == EventGlyph.IncidentRing) RecordChartMark(SeverityHue.Bad)
    val click = if (onClick != null) Modifier.clickable(role = Role.Button, onClick = onClick) else Modifier
    Row(
        modifier = modifier
            .fillMaxWidth()
            .heightIn(min = EVENT_MIN_HEIGHT)
            .then(click)
            .semantics(mergeDescendants = true) {}
            .padding(
                start = EVENT_PADDING_START,
                end = EVENT_PADDING_END,
                top = EVENT_PADDING_VERTICAL,
                bottom = EVENT_PADDING_VERTICAL,
            ),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(EVENT_GAP),
    ) {
        Box(modifier = Modifier.width(GLYPH_COLUMN), contentAlignment = Alignment.Center) { GlyphMark(glyph) }
        Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
            Text(text = title.trim(), style = type.rowTitle, color = colors.text1)
            if (!sub.isNullOrBlank()) Text(text = sub.trim(), style = type.sub, color = colors.text3)
        }
        if (time.isNotBlank()) {
            Text(
                text = time.trim(),
                style = type.sub,
                color = colors.text2,
                maxLines = 1,
                modifier = Modifier.align(Alignment.Top).padding(top = 2.dp),
            )
        }
    }
}

@Composable
private fun GlyphMark(glyph: EventGlyph) {
    val colors = NjMastTheme.colors
    when (glyph) {
        EventGlyph.Cell -> NjSymbol("cell_tower", null, color = colors.text2, size = GLYPH_ICON)
        EventGlyph.NotWatching -> NjSymbol("visibility_off", null, color = colors.text2, size = GLYPH_ICON)
        EventGlyph.Change -> Box(
            modifier = Modifier
                .size(width = GLYPH_TICK_WIDTH, height = GLYPH_TICK_HEIGHT)
                .background(colors.primary, NjMastTheme.shapes.pill),
        )
        EventGlyph.IncidentDot, EventGlyph.IncidentRing, EventGlyph.Plain -> Canvas(modifier = Modifier.size(GLYPH_DOT)) {
            val c = Offset(size.width / 2, size.height / 2)
            when (glyph) {
                EventGlyph.IncidentDot -> drawCircle(colors.chartMark, radius = size.minDimension / 2, center = c)
                EventGlyph.IncidentRing -> {
                    val stroke = GLYPH_RING_STROKE.toPx()
                    drawCircle(
                        colors.chartMark,
                        radius = (size.minDimension - stroke) / 2,
                        center = c,
                        style = Stroke(width = stroke),
                    )
                }
                else -> drawCircle(colors.text3, radius = GLYPH_PLAIN.toPx() / 2, center = c)
            }
        }
    }
}
