package dev.nightjar.mast.ui.design.component.kit

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.unit.dp
import dev.nightjar.mast.ui.design.budget.RecordSeverityUse
import dev.nightjar.mast.ui.design.budget.SeverityHue
import dev.nightjar.mast.ui.design.budget.SeverityRole
import dev.nightjar.mast.ui.design.icon.NjSymbol
import dev.nightjar.mast.ui.design.icon.NjSymbolStyle
import dev.nightjar.mast.ui.design.theme.BADGE_TINT_ALPHA
import dev.nightjar.mast.ui.design.theme.NjColors
import dev.nightjar.mast.ui.design.theme.NjMastTheme

/**
 * Tone of the 48 dp badge of a [NjHeaderCard]. [Mid] and [Hi] are the screen's one severity mark;
 * use at most one of them per screen. [Ok] is calm green and is not a severity mark. [Neutral] is for
 * unknown, not visible, starting and every state that is not a fault.
 */
enum class NjBadgeTone { Ok, Mid, Hi, Neutral }

/** Badge circle fill and icon colour of [tone]: the hue at about 16 % with the hue as icon colour. */
internal data class NjBadgeColors(val fill: Color, val icon: Color)

internal fun NjColors.badgeColors(tone: NjBadgeTone): NjBadgeColors = when (tone) {
    NjBadgeTone.Ok -> NjBadgeColors(verdictOk.copy(alpha = BADGE_TINT_ALPHA), verdictOk)
    NjBadgeTone.Mid -> NjBadgeColors(verdictWarn.copy(alpha = BADGE_TINT_ALPHA), verdictWarn)
    NjBadgeTone.Hi -> NjBadgeColors(verdictBad.copy(alpha = BADGE_TINT_ALPHA), verdictBad)
    NjBadgeTone.Neutral -> NjBadgeColors(surface3, text2)
}

internal fun NjBadgeTone.severityHue(): SeverityHue? = when (this) {
    NjBadgeTone.Mid -> SeverityHue.Warn
    NjBadgeTone.Hi -> SeverityHue.Bad
    NjBadgeTone.Ok, NjBadgeTone.Neutral -> null
}

/* Kit `.hero` geometry: 18 dp sides, 16 dp top and bottom, 14 dp gap; a compact button has 12 dp sides. */
private val CARD_SIDE = 18.dp
private val CARD_VERTICAL = 16.dp
private val CARD_GAP = 14.dp
private val BUTTON_SIDE = 12.dp

/* Space between the sub-lines and the [NjHeaderCard] `below` content. */
private val BELOW_GAP = 10.dp

/** Most sub-lines a header card shows. More would push the screen's content down. */
const val NJ_HEADER_MAX_SUB_LINES: Int = 2

/**
 * Header card (frozen language §5): the first block of every screen that has a state. `surface1`,
 * 26 dp corners, a 48 dp tonal circle badge with a filled icon, a 22 sp medium title, up to
 * [NJ_HEADER_MAX_SUB_LINES] sub-lines, and an optional [action] (a compact tonal button) or [trailing]
 * content (a switch) at the end, all centred vertically. [below] is optional content under the
 * sub-lines, in the text column (a small meter).
 *
 * A [NjBadgeTone.Mid] or [NjBadgeTone.Hi] badge counts as the screen's one severity mark. Blank
 * sub-lines are dropped. A blank [title] draws nothing.
 */
@Composable
fun NjHeaderCard(
    title: String,
    icon: String,
    tone: NjBadgeTone,
    modifier: Modifier = Modifier,
    subLines: List<String> = emptyList(),
    actionLabel: String? = null,
    onAction: (() -> Unit)? = null,
    trailing: (@Composable () -> Unit)? = null,
    below: (@Composable () -> Unit)? = null,
) {
    if (title.isBlank()) return
    val colors = NjMastTheme.colors
    val type = NjMastTheme.type
    val badge = colors.badgeColors(tone)
    RecordSeverityUse(tone.severityHue(), SeverityRole.TopMark)
    val lines = subLines.filter { it.isNotBlank() }.take(NJ_HEADER_MAX_SUB_LINES)
    val action: (@Composable () -> Unit)? = when {
        trailing != null -> trailing
        !actionLabel.isNullOrBlank() && onAction != null -> {
            { NjButton(text = actionLabel, onClick = onAction, style = NjButtonStyle.Tonal, compact = true) }
        }
        else -> null
    }
    val textMeasurer = rememberTextMeasurer()
    val density = LocalDensity.current
    BoxWithConstraints(
        modifier = modifier
            .fillMaxWidth()
            .clip(NjMastTheme.shapes.card)
            .background(colors.surface1)
            .padding(horizontal = CARD_SIDE, vertical = CARD_VERTICAL),
    ) {
        // The mockup puts the button at the end of the row. When the title would not fit on one line
        // next to a text button, the button moves under the text, so the title and the sub-lines keep the
        // width. A switch (trailing) is small and always stays at the end.
        val textWidth = maxWidth - NjMastTheme.sizes.heroBadge - CARD_GAP
        val stack = if (trailing == null && action != null && actionLabel != null) {
            with(density) {
                val titlePx = textMeasurer.measure(title, type.heroTitle).size.width
                val labelPx = textMeasurer.measure(actionLabel, type.tag).size.width
                val buttonWidth = labelPx.toDp() + BUTTON_SIDE * 2
                titlePx.toDp() > textWidth - buttonWidth - CARD_GAP
            }
        } else {
            false
        }
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = if (stack) Alignment.Top else Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(CARD_GAP),
        ) {
            Box(
                modifier = Modifier
                    .size(NjMastTheme.sizes.heroBadge)
                    .clip(CircleShape)
                    .background(badge.fill),
                contentAlignment = Alignment.Center,
            ) {
                NjSymbol(
                    name = icon,
                    contentDescription = null,
                    color = badge.icon,
                    size = NjMastTheme.sizes.heroBadgeIcon,
                    style = NjSymbolStyle.Active,
                )
            }
            Column(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(3.dp),
            ) {
                Text(
                    text = title,
                    style = type.heroTitle,
                    color = colors.text1,
                    modifier = Modifier.semantics { heading() },
                )
                lines.forEach { line -> Text(text = line, style = type.sub, color = colors.text2) }
                if (below != null) {
                    Box(modifier = Modifier.padding(top = BELOW_GAP)) { below() }
                }
                if (stack && action != null) {
                    Box(modifier = Modifier.padding(top = 5.dp)) { action() }
                }
            }
            if (!stack && action != null) action()
        }
    }
}
