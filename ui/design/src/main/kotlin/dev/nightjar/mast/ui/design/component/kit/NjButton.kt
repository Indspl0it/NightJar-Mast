package dev.nightjar.mast.ui.design.component.kit

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.indication
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Text
import androidx.compose.material3.minimumInteractiveComponentSize
import androidx.compose.material3.ripple
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.dp
import dev.nightjar.mast.ui.design.budget.RecordPrimaryButton
import dev.nightjar.mast.ui.design.icon.NjSymbol
import dev.nightjar.mast.ui.design.theme.NjColors
import dev.nightjar.mast.ui.design.theme.NjMastTheme

/**
 * Kit button styles (frozen design language §5). Every button is fully round and filled or plain:
 * there is no outline style, and no red or "destructive" style. A screen has at most one [Primary]
 * button.
 */
enum class NjButtonStyle {
    /** `primary` fill, `onPrimary` text. At most one per screen. */
    Primary,

    /** `primaryContainer` fill, `primary` text. */
    Tonal,

    /** `surface3` fill, `text1` text: the quiet second button next to a primary or tonal one. */
    Secondary,

    /** No fill, `primary` text: links and low-weight actions. */
    Text,

    /**
     * Old name of [Secondary]. It no longer draws a border: the frozen language has no outlined
     * buttons. Kept so screens that still use the old name keep compiling; new code uses [Secondary].
     */
    Outlined,
}

/** Fill and text colours of a kit button. A null fill means none. */
internal data class NjButtonColors(val fill: Color?, val content: Color)

/** Colours of [style] in this palette. */
internal fun NjColors.buttonColors(style: NjButtonStyle): NjButtonColors = when (style) {
    NjButtonStyle.Primary -> NjButtonColors(fill = primary, content = onPrimary)
    NjButtonStyle.Tonal -> NjButtonColors(fill = primaryContainer, content = primary)
    NjButtonStyle.Secondary, NjButtonStyle.Outlined -> NjButtonColors(fill = surface3, content = text1)
    NjButtonStyle.Text -> NjButtonColors(fill = null, content = primary)
}

/*
 * Kit button geometry (kit.css `.btn`, `.btn.sm`, `.btn.text`): 40 dp high with 18 dp side padding,
 * 32 dp high with 12 dp side padding when compact, 10 dp side padding for a text button, 6 dp gap,
 * 18 dp glyph. Compact labels use the 13 sp tag style.
 */
private val BUTTON_HEIGHT = 40.dp
private val BUTTON_COMPACT_HEIGHT = 32.dp
private val BUTTON_PADDING = 18.dp
private val BUTTON_PADDING_COMPACT = 12.dp
private val BUTTON_TEXT_PADDING = 10.dp
private val BUTTON_GAP = 6.dp
private val BUTTON_ICON = 18.dp
private const val DISABLED_ALPHA = 0.38f

/**
 * Kit button: a fully round, filled or plain control with an optional leading Material Symbol.
 * [compact] gives the small inline form used inside rows (Restart, Resume, Fix).
 */
@Composable
fun NjButton(
    text: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    style: NjButtonStyle = NjButtonStyle.Primary,
    icon: String? = null,
    enabled: Boolean = true,
    compact: Boolean = false,
) {
    require(text.isNotBlank()) { "A button needs a visible label." }
    if (style == NjButtonStyle.Primary) RecordPrimaryButton()
    val colors = NjMastTheme.colors.buttonColors(style)
    val shape = NjMastTheme.shapes.pill
    val filled = if (colors.fill != null) Modifier.background(colors.fill, shape) else Modifier
    val side = when {
        compact -> BUTTON_PADDING_COMPACT
        style == NjButtonStyle.Text -> BUTTON_TEXT_PADDING
        else -> BUTTON_PADDING
    }
    val interaction = remember { MutableInteractionSource() }
    Row(
        // Native M3 behaviour: the button draws 40 dp (32 dp compact) and takes touches in 48 dp. The
        // click node sits outside the minimum-size layout, so its bounds are the 48 dp touch area; the
        // ripple stays on the visible pill.
        modifier = modifier
            .clickable(
                interactionSource = interaction,
                indication = null,
                enabled = enabled,
                role = Role.Button,
                onClick = onClick,
            )
            .minimumInteractiveComponentSize()
            .heightIn(min = if (compact) BUTTON_COMPACT_HEIGHT else BUTTON_HEIGHT)
            .alpha(if (enabled) 1f else DISABLED_ALPHA)
            .clip(shape)
            .then(filled)
            .indication(interaction, ripple())
            .padding(horizontal = side, vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(BUTTON_GAP, Alignment.CenterHorizontally),
    ) {
        if (icon != null) {
            NjSymbol(
                name = icon,
                contentDescription = null,
                color = colors.content,
                size = BUTTON_ICON,
            )
        }
        Text(
            text = text,
            style = if (compact) NjMastTheme.type.tag else NjMastTheme.type.button,
            color = colors.content,
            textAlign = TextAlign.Center,
        )
    }
}

/**
 * Lays [content] buttons side by side with equal extra width, or stacked when they do not fit on one
 * line.
 */
@Composable
fun NjButtonRow(
    modifier: Modifier = Modifier,
    content: @Composable () -> Unit,
) {
    val gap = NjMastTheme.spacing.s
    Layout(content = content, modifier = modifier.fillMaxWidth()) { measurables, constraints ->
        val gapPx = gap.roundToPx()
        val count = measurables.size
        if (count == 0) return@Layout layout(constraints.minWidth, 0) {}
        val natural = measurables.map { it.maxIntrinsicWidth(Constraints.Infinity) }
        val gaps = gapPx * (count - 1)
        val available = if (constraints.hasBoundedWidth) constraints.maxWidth else Int.MAX_VALUE
        val total = natural.sum().toLong() + gaps
        if (total <= available) {
            val spare = if (available == Int.MAX_VALUE) 0 else ((available - total) / count).toInt()
            val placeables = measurables.mapIndexed { i, m ->
                val width = natural[i] + spare
                m.measure(Constraints(minWidth = width, maxWidth = width))
            }
            val height = placeables.maxOf { it.height }
            val width = placeables.sumOf { it.width } + gaps
            layout(width, height) {
                var x = 0
                placeables.forEach { p ->
                    p.placeRelative(x, (height - p.height) / 2)
                    x += p.width + gapPx
                }
            }
        } else {
            val width = if (constraints.hasBoundedWidth) constraints.maxWidth else natural.max()
            val placeables = measurables.map { it.measure(Constraints(minWidth = width, maxWidth = width)) }
            val height = placeables.sumOf { it.height } + gaps
            layout(width, height) {
                var y = 0
                placeables.forEach { p ->
                    p.placeRelative(0, y)
                    y += p.height + gapPx
                }
            }
        }
    }
}
