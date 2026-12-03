package dev.nightjar.mast.ui.design.component.kit

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import dev.nightjar.mast.ui.design.budget.SeverityRole
import dev.nightjar.mast.ui.design.budget.SeverityRoleScope
import dev.nightjar.mast.ui.design.icon.NjSymbol
import dev.nightjar.mast.ui.design.theme.NjMastTheme

/*
 * Kit grouped row geometry (kit.css `.group > .row`): at least 52 dp high, 10 dp vertical padding,
 * 14 dp start and 12 dp end padding, 12 dp gap, 20 dp chevron in `text4`, 24 dp lead column.
 */
private val ROW_MIN_HEIGHT = 52.dp
private val ROW_PADDING_VERTICAL = 10.dp
private val ROW_PADDING_START = 14.dp
private val ROW_PADDING_END = 12.dp
private val ROW_GAP = 12.dp
private val CHEVRON_SIZE = 20.dp
internal val ROW_LEAD_WIDTH = 24.dp
private val ROW_LEAD_ICON = 20.dp

/* Room kept for the status badge when the row decides whether the end text fits beside the title. */
private val BADGE_WIDTH_ESTIMATE = 110.dp

/** The least share of the row inner width, in percent, that the text column keeps beside an end text. */
private const val TEXT_COLUMN_PERCENT = 60
private const val PERCENT = 100

/** A phrase of typical length: a long sub line beside an end text keeps at least this line width. */
private const val READABLE_PHRASE = "Message contents are encrypted"

/**
 * Kit list row (kit.css `.group > .row`): at least 52 dp high, an optional 24 dp [lead], the title in
 * `rowTitle`, an optional [sub] line in `rowSub`, optional [end] text and an optional chevron in
 * `text4`.
 *
 * Title and sub line wrap instead of being cut, so the row grows at large font scales.
 * A blank [sub] or [end] is the same as none. The [end] text sits at the end of the row only when
 * the text column beside it (after the lead icon, the chevron and the end text) keeps at least 60% of the full row width and holds the longest word of the
 * title and the sub line. Otherwise it moves under the sub line, so the text is never squeezed into
 * a narrow column of one or two words per line.
 * When [onClick] is set the whole row is one button for TalkBack.
 *
 * [status] adds a status badge at the end (Applied, Held, Failed, Paused, Not on this phone), with
 * [statusLabel] as an optional replacement word. [actions] add an inline row of compact tonal buttons
 * under the text (Restart, Resume). Show a chevron only when the row opens another screen.
 */
@Composable
fun NjRow(
    title: String,
    modifier: Modifier = Modifier,
    sub: String? = null,
    lead: (@Composable () -> Unit)? = null,
    end: String? = null,
    showChevron: Boolean = false,
    onClick: (() -> Unit)? = null,
    status: NjRowStatus? = null,
    statusLabel: String? = null,
    actions: List<NjRowAction> = emptyList(),
) {
    val badge: (@Composable () -> Unit)? = if (status != null) {
        { NjStatusBadge(status = status, label = statusLabel) }
    } else {
        null
    }
    if (end.isNullOrBlank()) {
        RowBody(title, modifier, sub, lead, null, endBelow = false, showChevron, onClick, badge, actions)
        return
    }
    val type = NjMastTheme.type
    val fit = rememberNjTextFit()
    val density = LocalDensity.current
    BoxWithConstraints(modifier = modifier.fillMaxWidth()) {
        val sides = with(density) { (ROW_PADDING_START + ROW_PADDING_END).roundToPx() }
        val gap = with(density) { ROW_GAP.roundToPx() }
        val leadPx = if (lead != null) with(density) { ROW_LEAD_WIDTH.roundToPx() } + gap else 0
        val chevronPx = if (showChevron) with(density) { CHEVRON_SIZE.roundToPx() } + gap else 0
        val badgePx = if (status != null) with(density) { BADGE_WIDTH_ESTIMATE.roundToPx() } + gap else 0
        val rowInner = constraints.maxWidth - sides
        val inner = rowInner - leadPx - chevronPx - badgePx
        val endPx = fit.line(end, type.rowSub)
        val titleMin = maxOf(
            fit.longestWord(title, type.rowTitle),
            if (sub.isNullOrBlank()) 0 else fit.longestWord(sub, type.rowSub),
        )
        // The text column keeps at least 60% of the row, so a status never squeezes the text into
        // a column of one or two words per line.
        val textColumn = inner - gap - endPx
        // The share counts against the whole row, so the lead icon and the chevron take their part.
        // A long sub line also needs a readable line length at the current font scale: a column
        // narrower than a typical short phrase moves the end text below.
        val readable = sub.isNullOrBlank() || sub.length <= READABLE_PHRASE.length ||
            textColumn >= fit.line(READABLE_PHRASE, type.rowSub)
        val beside = titleMin <= textColumn && readable &&
            textColumn * PERCENT >= rowInner * TEXT_COLUMN_PERCENT
        RowBody(title, Modifier, sub, lead, end, endBelow = !beside, showChevron, onClick, badge, actions)
    }
}

@Composable
private fun RowBody(
    title: String,
    modifier: Modifier,
    sub: String?,
    lead: (@Composable () -> Unit)?,
    end: String?,
    endBelow: Boolean,
    showChevron: Boolean,
    onClick: (() -> Unit)?,
    badge: (@Composable () -> Unit)?,
    actions: List<NjRowAction>,
) {
    val colors = NjMastTheme.colors
    val type = NjMastTheme.type
    val interaction = if (onClick != null) {
        Modifier.clickable(role = Role.Button, onClick = onClick)
    } else {
        Modifier.semantics(mergeDescendants = true) {}
    }
    Row(
        modifier = modifier
            .fillMaxWidth()
            .heightIn(min = ROW_MIN_HEIGHT)
            .then(interaction)
            .padding(start = ROW_PADDING_START, end = ROW_PADDING_END, top = ROW_PADDING_VERTICAL, bottom = ROW_PADDING_VERTICAL),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(ROW_GAP),
    ) {
        if (lead != null) SeverityRoleScope(SeverityRole.RowLead, lead)
        Column(
            modifier = Modifier.weight(1f),
            verticalArrangement = Arrangement.spacedBy(2.dp),
        ) {
            Text(text = title, style = type.rowTitle, color = colors.text1)
            if (!sub.isNullOrBlank()) {
                Text(text = sub, style = type.rowSub, color = colors.text2)
            }
            if (endBelow && !end.isNullOrBlank()) {
                Text(text = end, style = type.rowSub, color = colors.text2)
            }
            if (actions.isNotEmpty()) {
                Row(
                    modifier = Modifier.padding(top = 6.dp),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    actions.forEach { action ->
                        NjButton(
                            text = action.label,
                            onClick = action.onClick,
                            style = NjButtonStyle.Tonal,
                            icon = action.icon,
                            compact = true,
                        )
                    }
                }
            }
        }
        if (!endBelow && !end.isNullOrBlank()) {
            Text(text = end, style = type.rowSub, color = colors.text2, textAlign = TextAlign.End)
        }
        if (badge != null) badge()
        if (showChevron) {
            NjSymbol(
                name = "chevron_right",
                contentDescription = null,
                color = colors.text4,
                size = CHEVRON_SIZE,
            )
        }
    }
}

/** One inline button under a row's text, for example Restart or Resume. */
@Immutable
data class NjRowAction(
    val label: String,
    val onClick: () -> Unit,
    val icon: String? = null,
)

/**
 * Kit row lead (kit.css `.row .lead`, Settings rows): a plain 20 dp glyph in `text2` in a 24 dp column,
 * with no plate behind it. Give a [contentDescription] only when the glyph adds meaning that the row
 * title does not say.
 */
@Composable
fun NjRowLead(
    icon: String,
    modifier: Modifier = Modifier,
    contentDescription: String? = null,
) {
    Box(
        modifier = modifier.width(ROW_LEAD_WIDTH),
        contentAlignment = Alignment.Center,
    ) {
        NjSymbol(name = icon, contentDescription = contentDescription, color = NjMastTheme.colors.text2, size = ROW_LEAD_ICON)
    }
}
