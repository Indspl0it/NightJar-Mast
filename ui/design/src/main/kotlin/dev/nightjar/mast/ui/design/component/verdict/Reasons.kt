package dev.nightjar.mast.ui.design.component.verdict

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import dev.nightjar.mast.ui.design.R
import dev.nightjar.mast.ui.design.component.kit.isLargeFont
import dev.nightjar.mast.ui.design.icon.NjSymbol
import dev.nightjar.mast.ui.design.theme.NjMastTheme

/* Kit weight bar (`.wbar` in the Incident "Signals" list): 12 x 6 dp segments, 2 dp apart. */
private val METER_SEGMENT_WIDTH = 12.dp
private val METER_SEGMENT_HEIGHT = 6.dp
private val METER_GAP = 2.dp
private val METER_WORD_GAP = 8.dp

/* Kit signal row (`.sig .row`): 9 dp vertical and 16 dp side padding, 84 dp strength column. */
private val REASON_MIN_HEIGHT = 52.dp
private val REASON_PADDING_VERTICAL = 9.dp
private val REASON_PADDING_SIDE = 16.dp
private val REASON_GAP = 12.dp
private val REASON_END_MIN = 84.dp
private val LOWERS_ICON = 16.dp

/* Kit list `.can`: 4 dp `text3` bullet, 10 dp to the text, 7 dp between items. */
private val BULLET = 4.dp
private val BULLET_GAP = 10.dp
private val BULLET_ITEM_GAP = 7.dp
private val BULLET_TOP = 8.dp

/**
 * Weight bar of one signal (kit `.wbar` + `.wv`): three 12 x 6 dp segments and the word beside them
 * (Strong, Medium, Weak). Filled segments are `text1`, empty ones `surface4`; the word is `text2`. No
 * severity hue. TalkBack reads only the word.
 */
@Composable
fun StrengthMeter(level: Strength, modifier: Modifier = Modifier) {
    val colors = NjMastTheme.colors
    val word = stringResource(level.wordRes())
    Row(
        modifier = modifier.clearAndSetSemantics { contentDescription = word },
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(METER_WORD_GAP),
    ) {
        Row(horizontalArrangement = Arrangement.spacedBy(METER_GAP)) {
            repeat(METER_SEGMENTS) { index ->
                Box(
                    modifier = Modifier
                        .size(width = METER_SEGMENT_WIDTH, height = METER_SEGMENT_HEIGHT)
                        .background(
                            color = if (isSegmentFilled(level, index)) colors.text1 else colors.surface4,
                            shape = NjMastTheme.shapes.meterSegment,
                        ),
                )
            }
        }
        Text(text = word, style = NjMastTheme.type.sub, color = colors.text2, maxLines = 1)
    }
}

/**
 * One signal in the Incident "Signals" list (kit `.sig .row`): the [title] (what NightJar saw, for
 * example "Null cipher"), an optional [sub] line with the fact ("Cipher A5/0 on Cell 50117") and the
 * weight bar at the end. The row has no fill: it sits flush on the screen, and [divider] draws the
 * faint line under it (leave it off on the last row). TalkBack reads one item: title, sub line,
 * strength word.
 */
@Composable
fun ReasonRow(
    title: String,
    sub: String?,
    strength: Strength,
    modifier: Modifier = Modifier,
    divider: Boolean = false,
) {
    val word = stringResource(strength.wordRes())
    ReasonLayout(title = title, sub = sub, word = word, divider = divider, modifier = modifier) {
        StrengthMeter(level = strength)
    }
}

/**
 * A signal that makes an attack less likely, in the same layout as [ReasonRow]: a neutral `south`
 * arrow and "Lowers concern" in place of the weight bar.
 */
@Composable
fun LowersConcernRow(
    title: String,
    sub: String?,
    modifier: Modifier = Modifier,
    divider: Boolean = false,
) {
    val colors = NjMastTheme.colors
    val word = stringResource(R.string.design_verdict_lowers_concern)
    ReasonLayout(title = title, sub = sub, word = word, divider = divider, modifier = modifier) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            NjSymbol(name = "south", contentDescription = null, color = colors.text2, size = LOWERS_ICON)
            Text(text = word, style = NjMastTheme.type.sub, color = colors.text2, maxLines = 1)
        }
    }
}

@Composable
private fun ReasonLayout(
    title: String,
    sub: String?,
    word: String,
    divider: Boolean,
    modifier: Modifier,
    end: @Composable () -> Unit,
) {
    val colors = NjMastTheme.colors
    val type = NjMastTheme.type
    val spoken = spokenLabel(title, sub, word)
    val texts: @Composable (Modifier) -> Unit = { textModifier ->
        Column(modifier = textModifier, verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(text = title.trim(), style = type.button, color = colors.text1)
            if (!sub.isNullOrBlank()) {
                Text(text = sub.trim(), style = type.sub, color = colors.text2)
            }
        }
    }
    Column(modifier = modifier.fillMaxWidth().clearAndSetSemantics { contentDescription = spoken }) {
        val rowModifier = Modifier
            .fillMaxWidth()
            .heightIn(min = REASON_MIN_HEIGHT)
            .padding(horizontal = REASON_PADDING_SIDE, vertical = REASON_PADDING_VERTICAL)
        if (isLargeFont(LocalDensity.current.fontScale)) {
            // At large font scales the weight bar moves under the text, so the title keeps the full width.
            Column(modifier = rowModifier, verticalArrangement = Arrangement.spacedBy(NjMastTheme.spacing.s)) {
                texts(Modifier.fillMaxWidth())
                end()
            }
        } else {
            Row(
                modifier = rowModifier,
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(REASON_GAP),
            ) {
                texts(Modifier.weight(1f))
                Box(modifier = Modifier.widthIn(min = REASON_END_MIN), contentAlignment = Alignment.CenterEnd) { end() }
            }
        }
        if (divider) {
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = REASON_PADDING_SIDE)
                    .height(1.dp)
                    .background(colors.line),
            )
        }
    }
}

/**
 * "Can also happen when" (Incident mockup, kit `.can`): the section heading and the harmless causes
 * as a bullet list. Each item is a 13 sp `text2` line after a 4 dp `text3` bullet. Blank items are
 * dropped; an empty list shows [CaveatCard]'s careful default line, so the section never claims more
 * than the app knows. TalkBack reads the heading, then each item.
 */
@Composable
fun CaveatList(items: List<String>, modifier: Modifier = Modifier) {
    val colors = NjMastTheme.colors
    val type = NjMastTheme.type
    val shown = items.map { it.trim() }.filter { it.isNotEmpty() }
        .ifEmpty { listOf(stringResource(R.string.design_verdict_caveat_default)) }
    Column(modifier = modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(10.dp)) {
        Text(
            text = stringResource(R.string.design_verdict_caveat_title),
            style = type.section,
            color = colors.text1,
            modifier = Modifier.semantics { heading() },
        )
        Column(verticalArrangement = Arrangement.spacedBy(BULLET_ITEM_GAP)) {
            shown.forEach { item ->
                Row(
                    modifier = Modifier.semantics(mergeDescendants = true) {},
                    horizontalArrangement = Arrangement.spacedBy(BULLET_GAP),
                ) {
                    Box(
                        modifier = Modifier
                            .padding(top = BULLET_TOP)
                            .size(BULLET)
                            .background(colors.text3, NjMastTheme.shapes.pill),
                    )
                    Text(text = item, style = type.sub, color = colors.text2, textAlign = TextAlign.Start)
                }
            }
        }
    }
}

/**
 * One harmless cause as the "Can also happen when" section: same as [CaveatList] with one item. A blank
 * [text] shows the careful default line. Kept for callers that pass a single line.
 */
@Composable
fun CaveatCard(text: String, modifier: Modifier = Modifier) {
    CaveatList(items = listOf(text), modifier = modifier)
}
