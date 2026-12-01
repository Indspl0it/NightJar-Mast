package dev.nightjar.mast.app.shell

import androidx.annotation.StringRes
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import dev.nightjar.mast.R
import dev.nightjar.mast.core.api.read.MonitoringState
import dev.nightjar.mast.ui.design.component.verdict.Monitoring
import dev.nightjar.mast.ui.design.component.verdict.MonitoringStrip

/**
 * Which strip shows: monitoring is starting, sees only part of the data, or sees nothing.
 *
 * The strip shows on the tabs other than Status, and only when monitoring is known and not live.
 * Live and unknown show nothing: a phone that cannot tell is never shown as faulty. The kit strip
 * draws it with the monitoring pill (the state word) and one detail line; the Monitoring screen
 * holds the detail.
 *
 * @property monitoring The state of the kit pill.
 * @property line The detail line next to the pill.
 */
internal enum class ShellStripKind(val monitoring: Monitoring, @StringRes val line: Int) {
    STARTING(Monitoring.Starting, R.string.app_shell_strip_starting),
    LIMITED(Monitoring.Degraded, R.string.app_shell_strip_limited),
    NOT_WATCHING(Monitoring.Blind, R.string.app_shell_strip_not_watching),
    ;

    companion object {
        /** The strip for [state] on [tab], or null for no strip. */
        fun of(state: MonitoringState?, tab: ShellTab?): ShellStripKind? {
            if (tab == null || tab == ShellTab.STATUS) return null
            return when (state) {
                MonitoringState.STARTING -> STARTING
                MonitoringState.DEGRADED -> LIMITED
                MonitoringState.BLIND -> NOT_WATCHING
                MonitoringState.LIVE, null -> null
            }
        }
    }
}

/** The strip under the status bar, drawn by the kit monitoring strip. [onOpen] opens the Monitoring screen. */
@Composable
internal fun ShellMonitoringStrip(
    kind: ShellStripKind,
    onOpen: () -> Unit,
    modifier: Modifier = Modifier,
) {
    MonitoringStrip(
        monitoring = kind.monitoring,
        onClick = onOpen,
        modifier = modifier,
        line = stringResource(kind.line),
    )
}
