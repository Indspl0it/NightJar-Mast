package dev.nightjar.mast.ui.design.component.verdict

import androidx.annotation.StringRes
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import dev.nightjar.mast.ui.design.R
import dev.nightjar.mast.ui.design.theme.NjColors
import dev.nightjar.mast.ui.design.theme.NjMastTheme

/** The word of the pill for [monitoring]: Live, Limited, Not watching or Starting. */
@StringRes
internal fun Monitoring.pillWordRes(): Int = when (this) {
    Monitoring.Live -> R.string.design_verdict_monitoring_live
    Monitoring.Degraded -> R.string.design_verdict_monitoring_limited
    Monitoring.Blind -> R.string.design_verdict_monitoring_not_watching
    Monitoring.Starting -> R.string.design_verdict_monitoring_starting
}

/**
 * Dot colour of the pill: `primary` for Live, `text3` for every other state. The pill never uses a
 * severity hue (green, amber or red), because the header badge is the screen's one severity mark.
 */
internal fun NjColors.pillDot(monitoring: Monitoring): Color = when (monitoring) {
    Monitoring.Live -> primary
    Monitoring.Degraded, Monitoring.Blind, Monitoring.Starting -> text3
}

/* Kit pill geometry: 28 dp high, 12 dp side padding, 6 dp gap, 7 dp dot. */
internal val PILL_HEIGHT = 28.dp
internal val PILL_DOT = 7.dp
private val PILL_SIDE = 12.dp
private val PILL_GAP = 6.dp

/**
 * Monitoring pill for the top bar of the Status tab: a fully round `surface2` pill with a dot and one
 * word (Live, Limited, Not watching, Starting). With [onClick] it opens the Monitoring screen. The
 * word is always there, so the dot colour never carries the meaning alone.
 */
@Composable
fun MonitoringPill(
    monitoring: Monitoring,
    modifier: Modifier = Modifier,
    onClick: (() -> Unit)? = null,
) {
    val colors = NjMastTheme.colors
    val word = stringResource(monitoring.pillWordRes())
    val click = if (onClick != null) Modifier.clickable(role = Role.Button, onClick = onClick) else Modifier
    Row(
        modifier = modifier
            .heightIn(min = PILL_HEIGHT)
            .clip(NjMastTheme.shapes.pill)
            .background(colors.surface2)
            .then(click)
            .padding(horizontal = PILL_SIDE),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(PILL_GAP),
    ) {
        MonitoringDot(monitoring)
        Text(text = word, style = NjMastTheme.type.tag, color = colors.text2)
    }
}

/** The 7 dp dot of the pill and the strip. */
@Composable
internal fun MonitoringDot(monitoring: Monitoring) {
    Box(
        modifier = Modifier
            .size(PILL_DOT)
            .background(NjMastTheme.colors.pillDot(monitoring), NjMastTheme.shapes.pill),
    )
}
