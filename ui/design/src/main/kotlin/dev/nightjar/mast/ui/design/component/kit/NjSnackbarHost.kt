package dev.nightjar.mast.ui.design.component.kit

import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Snackbar
import androidx.compose.material3.SnackbarData
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import dev.nightjar.mast.ui.design.R
import dev.nightjar.mast.ui.design.theme.NjMastTheme

/**
 * Kit snackbar host: `surface3` snackbar with 16 dp corners, `text1` message and an optional
 * `primary` action.
 */
@Composable
fun NjSnackbarHost(
    hostState: SnackbarHostState,
    modifier: Modifier = Modifier,
) {
    SnackbarHost(hostState = hostState, modifier = modifier) { data -> NjSnackbar(data) }
}

/**
 * One kit snackbar. [NjSnackbarHost] shows it. Previews and tests show it directly.
 *
 * The action and the optional close action are text buttons at least 48 dp high. The Material
 * snackbar action is only 40 dp high, below the kit touch target. The buttons have no fill, so the
 * snackbar looks the same as before.
 */
@Composable
internal fun NjSnackbar(data: SnackbarData) {
    val colors = NjMastTheme.colors
    val visuals = data.visuals
    val actionLabel = visuals.actionLabel
    val closeLabel = stringResource(R.string.design_kit_close)
    Snackbar(
        modifier = Modifier.padding(NjMastTheme.spacing.l),
        action = if (actionLabel != null) {
            { SnackbarTextButton(label = actionLabel, color = colors.primary, onClick = data::performAction) }
        } else {
            null
        },
        dismissAction = if (visuals.withDismissAction) {
            { SnackbarTextButton(label = closeLabel, color = colors.text2, onClick = data::dismiss) }
        } else {
            null
        },
        shape = NjMastTheme.shapes.tile,
        containerColor = colors.surface3,
        contentColor = colors.text1,
        actionContentColor = colors.primary,
        dismissActionContentColor = colors.text2,
    ) {
        Text(visuals.message)
    }
}

/** A snackbar text button with the kit 48 dp touch target. */
@Composable
private fun SnackbarTextButton(label: String, color: Color, onClick: () -> Unit) {
    TextButton(
        onClick = onClick,
        modifier = Modifier.heightIn(min = NjMastTheme.sizes.button),
        colors = ButtonDefaults.textButtonColors(contentColor = color),
    ) {
        Text(label)
    }
}
