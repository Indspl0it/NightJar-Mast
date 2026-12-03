package dev.nightjar.mast.ui.status.ui

import androidx.annotation.StringRes
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.width
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import dev.nightjar.mast.core.api.read.MonitoringPart
import dev.nightjar.mast.ui.design.theme.NjMastTheme
import dev.nightjar.mast.ui.status.R
import dev.nightjar.mast.ui.status.vm.BlindCause
import dev.nightjar.mast.ui.status.vm.BlindCauseKind
import java.time.ZoneId

/* Meter geometry: one block per monitoring part in a fixed-width strip, so the count reads at a glance. */
private val METER_WIDTH = 88.dp
private val METER_HEIGHT = 8.dp
private val METER_GAP = 3.dp
private val METER_TEXT_GAP = 10.dp

/** The title of a monitoring part on the hero. */
@StringRes
fun MonitoringPart.heroTitleRes(): Int = when (this) {
    MonitoringPart.ROOT -> R.string.status_part_root
    MonitoringPart.BRIDGE -> R.string.status_part_bridge
    MonitoringPart.MODEM_LINK -> R.string.status_part_modem_link
    MonitoringPart.MODEM_LOGS -> R.string.status_part_modem_logs
    MonitoringPart.CORRELATOR -> R.string.status_part_correlator
    MonitoringPart.STORE -> R.string.status_part_store
    MonitoringPart.BOOT_MODULE -> R.string.status_part_boot_module
    MonitoringPart.HOOK -> R.string.status_part_hook
    MonitoringPart.CHECKS -> R.string.status_part_checks
    MonitoringPart.PROTECTION -> R.string.status_part_protection
    MonitoringPart.SERVICE -> R.string.status_part_service
}

/** The cause line under the part title: what is wrong and since when. */
@Composable
fun partCauseText(cause: BlindCause, zone: ZoneId): String {
    val since = cause.sinceMs?.let { clockTime(LocalContext.current, it, zone) }
        ?: return stringResource(R.string.status_part_cause_failing)
    val res = when (cause.kind) {
        BlindCauseKind.ROOT_NOT_GRANTED -> R.string.status_part_cause_ungranted
        BlindCauseKind.LINK_DOWN -> R.string.status_part_cause_link_down
        BlindCauseKind.STOPPED -> R.string.status_part_cause_stopped
        BlindCauseKind.FAILED_TO_START -> R.string.status_part_cause_failed_start
        BlindCauseKind.NO_DATA -> R.string.status_part_cause_no_data
        BlindCauseKind.PARTLY_FAILING -> R.string.status_part_cause_partly
        BlindCauseKind.UNKNOWN -> return stringResource(R.string.status_part_cause_failing)
    }
    return stringResource(res, since)
}

/**
 * A strip of one block per monitoring part, in the order of the Monitoring screen, then the count of
 * live parts. A live part is a filled `text2` block; a failing part is an empty `surface3` slot, so the
 * gap is the mark and the meter adds no colour. The blocks run right to left in an RTL layout.
 */
@Composable
fun PartMeter(failing: Set<MonitoringPart>, modifier: Modifier = Modifier) {
    val colors = NjMastTheme.colors
    val parts = MonitoringPart.entries
    val live = parts.count { it !in failing }
    val rtl = LocalLayoutDirection.current == LayoutDirection.Rtl
    Row(
        modifier = modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(METER_TEXT_GAP),
    ) {
        Canvas(Modifier.width(METER_WIDTH).height(METER_HEIGHT)) {
            val count = parts.size
            val gap = METER_GAP.toPx()
            val block = (size.width - gap * (count - 1)) / count
            val radius = CornerRadius(2.dp.toPx())
            parts.forEachIndexed { index, part ->
                val slot = if (rtl) count - 1 - index else index
                drawRoundRect(
                    color = if (part in failing) colors.surface3 else colors.text2,
                    topLeft = Offset(slot * (block + gap), 0f),
                    size = Size(block, size.height),
                    cornerRadius = radius,
                )
            }
        }
        Text(
            text = stringResource(R.string.status_parts_live, live, parts.size),
            style = NjMastTheme.type.tag,
            color = colors.text3,
            maxLines = 1,
        )
    }
}
