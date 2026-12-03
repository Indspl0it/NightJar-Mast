package dev.nightjar.mast.ui.design.component.kit

import androidx.annotation.StringRes
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import dev.nightjar.mast.ui.design.R
import dev.nightjar.mast.ui.design.icon.NjSymbol
import dev.nightjar.mast.ui.design.icon.NjSymbolStyle
import dev.nightjar.mast.ui.design.theme.NjMastTheme

/**
 * State of a change or a control, shown as a badge at the end of a row. No state uses a severity
 * colour: the icon and the word carry the meaning. [Failed] is the one state that draws a filled
 * icon and heavier text, so it stands out without red.
 */
enum class NjRowStatus(val icon: String, @StringRes internal val labelRes: Int) {
    /** The change is in place and the read-back matched. */
    Applied("check", R.string.design_kit_status_applied),

    /** The change waits: a call is active, or an outside change is held. */
    Held("pause", R.string.design_kit_status_held),

    /** The write failed. The old value is still in place. */
    Failed("error", R.string.design_kit_status_failed),

    /** The user paused the function. */
    Paused("hourglass_top", R.string.design_kit_status_paused),

    /** This phone does not have the part the function needs. Never a fault. */
    NotOnPhone("block", R.string.design_kit_status_not_on_phone),
}

private val BADGE_ICON = 17.dp

/** Held and Failed need a look, so they read heavier (kit `.stw.b`). */
internal fun NjRowStatus.emphasized(): Boolean = this == NjRowStatus.Held || this == NjRowStatus.Failed

/**
 * Status word at the end of a row (kit `.stw` on Protect and the lockdown result): the status icon and
 * the word, with no fill and no outline. Applied and Paused read in `text2`; Held and Failed read in
 * `text1`, medium weight, with a filled icon; Not on this phone reads in `text3`. No state uses a
 * severity colour. Give [label] to replace the default word, for example "Applied 14:02".
 */
@Composable
fun NjStatusBadge(
    status: NjRowStatus,
    modifier: Modifier = Modifier,
    label: String? = null,
) {
    val colors = NjMastTheme.colors
    val strong = status.emphasized()
    val content = when {
        strong -> colors.text1
        status == NjRowStatus.NotOnPhone -> colors.text3
        else -> colors.text2
    }
    Row(
        modifier = modifier,
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        NjSymbol(
            name = status.icon,
            contentDescription = null,
            color = content,
            size = BADGE_ICON,
            style = if (strong) NjSymbolStyle.Active else NjSymbolStyle.Regular,
        )
        Text(
            text = label?.takeIf { it.isNotBlank() } ?: stringResource(status.labelRes),
            style = if (strong) NjMastTheme.type.tag else NjMastTheme.type.sub,
            color = content,
            maxLines = 1,
        )
    }
}
