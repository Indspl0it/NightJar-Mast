package dev.nightjar.mast.ui.design.component.kit

import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.selection.toggleable
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import dev.nightjar.mast.ui.design.theme.NjMastTheme

/* Kit switch timing (thumb transition .2 s). */
private const val SWITCH_ANIMATION_MS = 200
private const val DISABLED_ALPHA = 0.38f

/**
 * Kit switch: a 52 x 32 dp filled track, no outline, inside a 48 dp high hit area.
 *
 * Off: `surface4` track, 16 dp `text3` thumb. On: `primary` track,
 * 24 dp `onPrimary` thumb at the end edge. TalkBack reads the switch role and its on or off state.
 * Give a [contentDescription] when no visible label sits in the same merged row. A blank one is
 * the same as none. A disabled switch is dimmed and ignores taps.
 */
@Composable
fun NjSwitch(
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    contentDescription: String? = null,
) {
    val colors = NjMastTheme.colors
    val track = NjMastTheme.sizes.switchTrack
    val fraction by animateFloatAsState(
        targetValue = if (checked) 1f else 0f,
        animationSpec = tween(durationMillis = SWITCH_ANIMATION_MS),
        label = "NjSwitchThumb",
    )
    val described = if (!contentDescription.isNullOrBlank()) {
        Modifier.semantics { this.contentDescription = contentDescription }
    } else {
        Modifier
    }
    Box(
        modifier = modifier
            .size(width = track.width, height = NjMastTheme.sizes.chipHit)
            .alpha(if (enabled) 1f else DISABLED_ALPHA)
            .toggleable(
                value = checked,
                enabled = enabled,
                role = Role.Switch,
                onValueChange = onCheckedChange,
            )
            .then(described),
        contentAlignment = Alignment.Center,
    ) {
        Canvas(modifier = Modifier.size(track)) {
            val on = fraction >= 0.5f
            drawRoundRect(
                color = if (on) colors.primary else colors.surface4,
                cornerRadius = CornerRadius(size.height / 2),
            )
            val thumb = switchThumb(fraction, layoutDirection)
            drawCircle(
                color = if (on) colors.onPrimary else colors.text3,
                radius = thumb.diameter.toPx() / 2,
                center = Offset(thumb.centerX.toPx(), size.height / 2),
            )
        }
    }
}
