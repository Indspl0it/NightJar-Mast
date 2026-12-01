package dev.nightjar.mast.ui.design.component.verdict

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import dev.nightjar.mast.ui.design.R
import dev.nightjar.mast.ui.design.icon.NjSymbol
import dev.nightjar.mast.ui.design.theme.NjMastTheme

/** Tag of the monitoring strip. */
const val MONITORING_STRIP_TAG: String = "monitoring_strip"

/* Strip geometry: the compact banner of the kit (`.bn.mini`): 48 dp high, 14 dp start and 8 dp end padding. */
private val STRIP_MIN_HEIGHT = 48.dp
private val STRIP_START = 14.dp
private val STRIP_END = 8.dp
private val STRIP_VERTICAL = 6.dp
private val STRIP_GAP = 10.dp
private val STRIP_CHEVRON = 20.dp

/**
 * Monitoring strip for the tabs other than Status (concept: "a one-line strip appears only when
 * monitoring is not Live"). One line on a `surface2` banner fill: the monitoring dot, the state word
 * (Limited, Not watching, Starting), an optional technical [line] after a middle dot (for example
 * "Modem log: not readable") and a chevron. A tap calls [onClick], which opens Monitoring.
 *
 * - Live draws nothing, so a stock phone that works shows no strip.
 * - No severity hue: the dot is `text3` for every state the strip shows.
 * - A blank [line] shows the word only. A long line is cut with an ellipsis, so the strip stays one line.
 */
@Composable
fun MonitoringStrip(
    monitoring: Monitoring,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    line: String? = null,
) {
    if (monitoring == Monitoring.Live) return
    val colors = NjMastTheme.colors
    val type = NjMastTheme.type
    val word = stringResource(monitoring.pillWordRes())
    val detail = line?.trim()?.takeIf { it.isNotEmpty() }
    Row(
        modifier = modifier
            .fillMaxWidth()
            .testTag(MONITORING_STRIP_TAG)
            .clip(NjMastTheme.shapes.tile)
            .background(colors.surface2)
            .clickable(role = Role.Button, onClick = onClick)
            .semantics(mergeDescendants = true) {}
            .heightIn(min = STRIP_MIN_HEIGHT)
            .padding(start = STRIP_START, end = STRIP_END, top = STRIP_VERTICAL, bottom = STRIP_VERTICAL),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(STRIP_GAP),
    ) {
        MonitoringDot(monitoring)
        Text(text = word, style = type.button, color = colors.text1, maxLines = 1)
        if (detail != null) {
            Text(
                text = stringResource(R.string.design_verdict_strip_detail, detail),
                style = type.sub,
                color = colors.text2,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f),
            )
        } else {
            Spacer(modifier = Modifier.weight(1f))
        }
        NjSymbol(name = "chevron_right", contentDescription = null, color = colors.text3, size = STRIP_CHEVRON)
    }
}
