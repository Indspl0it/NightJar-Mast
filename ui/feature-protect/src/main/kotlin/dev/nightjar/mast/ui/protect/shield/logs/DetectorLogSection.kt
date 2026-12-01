package dev.nightjar.mast.ui.protect.shield.logs

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.nightjar.mast.ui.design.component.kit.NjButton
import dev.nightjar.mast.ui.design.component.kit.NjButtonStyle
import dev.nightjar.mast.ui.design.component.kit.NjGroupedList
import dev.nightjar.mast.ui.design.component.kit.NjRow
import dev.nightjar.mast.ui.design.component.kit.NjSectionLabel
import dev.nightjar.mast.ui.design.theme.NjMastTheme
import dev.nightjar.mast.ui.protect.R
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.format.FormatStyle

/**
 * The log part of a detector shield sheet. It shows nothing for a feature without a log.
 *
 * @param featureId the feature of the sheet.
 * @param simIndex the SIM of the sheet, or null for all SIMs.
 */
@Composable
fun DetectorLogSection(featureId: String, simIndex: Int?, onOpenCoarseLocation: () -> Unit = {}) {
    val log = DetectorLog.of(featureId) ?: return
    val viewModel: DetectorLogViewModel = hiltViewModel(key = "log:$featureId:$simIndex")
    LaunchedEffect(log, simIndex) { viewModel.show(log, simIndex) }
    val state by viewModel.uiState.collectAsStateWithLifecycle()
    DetectorLogContent(
        state = state,
        onRevertForwarding = viewModel::onRevertForwarding,
        onAllowForwarding = viewModel::onAllowForwarding,
        onOpenCoarseLocation = onOpenCoarseLocation,
    )
}

/**
 * The stateless log content. "Cancel forwarding" goes to the policy engine, and the coarse
 * location setting shows its value and opens its own sheet; the line under the log says what happened.
 */
@Composable
fun DetectorLogContent(
    state: DetectorLogUiState,
    onRevertForwarding: () -> Unit,
    onAllowForwarding: () -> Unit,
    onOpenCoarseLocation: () -> Unit,
) {
    val log = state.log ?: return
    Column(
        modifier = Modifier.padding(top = NjMastTheme.spacing.m),
        verticalArrangement = Arrangement.spacedBy(NjMastTheme.spacing.s),
    ) {
        NjSectionLabel(title = stringResource(log.titleRes()))
        when (val logState = state.state) {
            DetectorLogState.Loading -> Body(stringResource(R.string.shield_logs_loading))
            DetectorLogState.NotAvailable -> Body(stringResource(R.string.shield_logs_not_available))
            DetectorLogState.NotKnown -> Body(stringResource(R.string.shield_logs_not_known))
            is DetectorLogState.Forwarding -> ForwardingLog(
                state = logState,
                keptOff = state.forwardingKeptOff.isNotEmpty(),
                enabled = !state.saving,
                onRevert = onRevertForwarding,
                onAllow = onAllowForwarding,
            )
            is DetectorLogState.Locations -> LocationLog(
                entries = logState.entries,
                coarseOn = state.coarseLocationOn == true,
                onOpen = onOpenCoarseLocation,
            )
        }
        state.notice?.let { notice ->
            Text(
                text = stringResource(notice.textRes()),
                style = NjMastTheme.type.body,
                color = NjMastTheme.colors.text1,
            )
        }
    }
}

@Composable
private fun ForwardingLog(
    state: DetectorLogState.Forwarding,
    keptOff: Boolean,
    enabled: Boolean,
    onRevert: () -> Unit,
    onAllow: () -> Unit,
) {
    NjGroupedList(items = state.current) { current ->
        val latest = current.latest
        NjRow(
            title = stringResource(current.kind.titleRes()),
            sub = latest?.let { timeText(it.atMs) },
            end = when {
                latest == null -> stringResource(R.string.shield_logs_forwarding_not_checked)
                latest.active == true && latest.target != null ->
                    stringResource(R.string.shield_logs_forwarding_on_to, latest.target)
                latest.active == true -> stringResource(R.string.shield_logs_forwarding_on)
                else -> stringResource(R.string.shield_logs_forwarding_off)
            },
        )
    }
    if (state.current.any { it.latest?.active == true }) {
        NjButton(
            text = stringResource(R.string.shield_logs_forwarding_revert),
            onClick = onRevert,
            enabled = enabled,
            style = NjButtonStyle.Outlined,
            icon = "phone_forwarded",
        )
    }
    if (keptOff) {
        Body(stringResource(R.string.shield_logs_forwarding_kept_off))
        NjButton(
            text = stringResource(R.string.shield_logs_forwarding_allow),
            onClick = onAllow,
            style = NjButtonStyle.Outlined,
            enabled = enabled,
        )
    }
    Text(
        text = stringResource(R.string.shield_logs_forwarding_history),
        style = NjMastTheme.type.rowTitle,
        color = NjMastTheme.colors.text1,
    )
    if (state.history.isEmpty()) {
        Body(stringResource(R.string.shield_logs_empty))
        return
    }
    NjGroupedList(items = state.history) { entry ->
        NjRow(
            title = stringResource(entry.kind.titleRes()),
            sub = meta(entry.atMs, entry.simIndex),
            end = when (entry.active) {
                true -> stringResource(R.string.shield_logs_forwarding_on)
                false -> stringResource(R.string.shield_logs_forwarding_off)
                null -> stringResource(R.string.shield_logs_forwarding_check_failed)
            },
        )
    }
}

@Composable
private fun LocationLog(
    entries: List<LocationEntry>,
    coarseOn: Boolean,
    onOpen: () -> Unit,
) {
    val label = stringResource(R.string.shield_logs_coarse_location)
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(NjMastTheme.spacing.m),
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text(text = label, style = NjMastTheme.type.rowTitle, color = NjMastTheme.colors.text1)
            Text(
                text = stringResource(R.string.shield_logs_coarse_location_sub),
                style = NjMastTheme.type.rowSub,
                color = NjMastTheme.colors.text2,
            )
        }
        Text(
            text = stringResource(
                if (coarseOn) R.string.shield_logs_coarse_location_on else R.string.shield_logs_coarse_location_off,
            ),
            style = NjMastTheme.type.rowTitle,
            color = NjMastTheme.colors.text1,
        )
    }
    // The one control of this setting is on its own sheet. This log shows the value and links there.
    NjButton(
        text = stringResource(R.string.shield_logs_coarse_location_open),
        onClick = onOpen,
        style = NjButtonStyle.Outlined,
    )
    if (entries.isEmpty()) {
        Body(stringResource(R.string.shield_logs_empty))
        return
    }
    NjGroupedList(items = entries) { entry ->
        val details = listOfNotNull(
            stringResource(entry.protocol.textRes()),
            stringResource(R.string.shield_logs_emergency).takeIf { entry.emergency },
            meta(entry.atMs, entry.simIndex),
        )
        NjRow(
            title = stringResource(entry.requestor.textRes()),
            sub = details.joinToString("\n"),
            end = stringResource(
                if (entry.answered) R.string.shield_logs_answered else R.string.shield_logs_not_answered,
            ),
        )
    }
}

@Composable
private fun meta(atMs: Long, simIndex: Int): String {
    val time = timeText(atMs)
    return if (simIndex >= 0) {
        stringResource(R.string.shield_logs_row_meta, time, stringResource(R.string.shield_logs_sim, simIndex + 1))
    } else {
        time
    }
}

private fun timeText(atMs: Long): String =
    TIME_FORMAT.format(Instant.ofEpochMilli(atMs).atZone(ZoneId.systemDefault()))

private val TIME_FORMAT: DateTimeFormatter = DateTimeFormatter.ofLocalizedDateTime(FormatStyle.SHORT)

@Composable
private fun Body(text: String) {
    Text(text = text, style = NjMastTheme.type.body, color = NjMastTheme.colors.text2)
}

private fun DetectorLog.titleRes(): Int = when (this) {
    DetectorLog.FORWARDING -> R.string.shield_logs_forwarding_title
    DetectorLog.LOCATION_REQUESTS -> R.string.shield_logs_location_title
}

private fun ForwardingKind.titleRes(): Int = when (this) {
    ForwardingKind.ALWAYS -> R.string.shield_logs_forwarding_always
    ForwardingKind.WHEN_BUSY -> R.string.shield_logs_forwarding_busy
    ForwardingKind.NO_ANSWER -> R.string.shield_logs_forwarding_no_answer
    ForwardingKind.NOT_REACHABLE -> R.string.shield_logs_forwarding_not_reachable
}

private fun Requestor.textRes(): Int = when (this) {
    Requestor.CARRIER -> R.string.shield_logs_who_carrier
    Requestor.PHONE_MAKER -> R.string.shield_logs_who_maker
    Requestor.APP -> R.string.shield_logs_who_app
    Requestor.NOT_KNOWN -> R.string.shield_logs_who_not_known
}

private fun LocationProtocol.textRes(): Int = when (this) {
    LocationProtocol.CONTROL_PLANE -> R.string.shield_logs_protocol_control
    LocationProtocol.USER_PLANE -> R.string.shield_logs_protocol_user
    LocationProtocol.OLDER_CONTROL_PLANE -> R.string.shield_logs_protocol_older
    LocationProtocol.SUPL_NETWORK -> R.string.shield_logs_protocol_supl_network
    LocationProtocol.SUPL_PHONE -> R.string.shield_logs_protocol_supl_phone
    LocationProtocol.OTHER -> R.string.shield_logs_protocol_other
    LocationProtocol.NOT_KNOWN -> R.string.shield_logs_protocol_not_known
}

private fun LogNotice.textRes(): Int = when (this) {
    LogNotice.NOT_AVAILABLE_YET -> R.string.shield_logs_action_not_available
    LogNotice.REVERT_STARTED -> R.string.shield_logs_forwarding_revert_started
    LogNotice.NO_ALWAYS_FORWARDING -> R.string.shield_logs_forwarding_revert_only_always
    LogNotice.FAILED -> R.string.shield_logs_action_failed
}
