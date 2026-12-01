package dev.nightjar.mast.ui.design.component.kit

import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import dev.nightjar.mast.ui.design.theme.NjMastTheme

/**
 * A state note under the content: what NightJar cannot show in the current state of the screen, in
 * 13 sp `text3`. Use it only for a state that holds now, for example "some layers could not be read".
 * A fixed disclaimer is not a state and has no place on a screen. It wraps and is never cut. A blank
 * text draws nothing.
 */
@Composable
fun NjLimitLine(
    text: String,
    modifier: Modifier = Modifier,
) {
    if (text.isBlank()) return
    Text(
        text = text,
        style = NjMastTheme.type.sub,
        color = NjMastTheme.colors.text3,
        modifier = modifier
            .fillMaxWidth()
            .padding(start = NjMastTheme.spacing.s, end = NjMastTheme.spacing.s, top = 18.dp, bottom = 24.dp),
    )
}
