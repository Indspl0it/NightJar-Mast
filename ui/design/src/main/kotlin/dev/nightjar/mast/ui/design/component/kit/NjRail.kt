package dev.nightjar.mast.ui.design.component.kit

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import dev.nightjar.mast.ui.design.theme.NjMastTheme

/** Width of the time column of a rail row. */
internal val RAIL_TIME_WIDTH = 48.dp

/** Width of the marker column of a rail row. */
internal val RAIL_MARKER_WIDTH = 28.dp

/**
 * One row of a vertical rail: a time column, a marker column joined to the next row by a thin rail,
 * and the content. The last row has no rail below its marker. Used by the incident chain and the
 * change log.
 */
@Composable
internal fun RailRow(
    time: String,
    last: Boolean,
    modifier: Modifier = Modifier,
    marker: @Composable () -> Unit,
    content: @Composable () -> Unit,
) {
    val colors = NjMastTheme.colors
    Row(
        modifier = modifier.fillMaxWidth().height(IntrinsicSize.Min),
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Text(
            text = time,
            style = NjMastTheme.type.sub,
            color = colors.text3,
            modifier = Modifier.width(RAIL_TIME_WIDTH).padding(top = 1.dp),
        )
        Column(
            modifier = Modifier.width(RAIL_MARKER_WIDTH).fillMaxHeight(),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            marker()
            if (!last) {
                // Kit `.cstep` rail: a 1 dp line in the faint divider colour.
                Box(
                    modifier = Modifier
                        .padding(vertical = 2.dp)
                        .width(1.dp)
                        .weight(1f)
                        .background(colors.line),
                )
            }
        }
        Column(
            modifier = Modifier.weight(1f).widthIn(min = 0.dp).padding(bottom = if (last) 0.dp else 14.dp),
            verticalArrangement = Arrangement.spacedBy(2.dp),
        ) {
            content()
        }
    }
}
