package dev.nightjar.mast.ui.protect.rules.modem

import android.text.format.Formatter
import androidx.annotation.StringRes
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.nightjar.mast.core.api.nav.Route
import dev.nightjar.mast.core.api.ui.StateSlotKey
import dev.nightjar.mast.core.api.ui.StateSlotProvider
import dev.nightjar.mast.ui.design.component.kit.NjButton
import dev.nightjar.mast.ui.design.component.kit.NjButtonStyle
import dev.nightjar.mast.ui.design.component.kit.NjCard
import dev.nightjar.mast.ui.design.component.kit.NjGroupedList
import dev.nightjar.mast.ui.design.component.kit.NjRow
import dev.nightjar.mast.ui.design.component.kit.NjSection
import dev.nightjar.mast.ui.design.component.kit.NjSheetScaffold
import dev.nightjar.mast.ui.design.component.kit.NjSnackbarHost
import dev.nightjar.mast.ui.design.component.kit.NjTopBar
import dev.nightjar.mast.ui.design.component.protect.ShieldDescriptor
import dev.nightjar.mast.ui.design.component.protect.ShieldValueRow
import dev.nightjar.mast.ui.design.theme.NjMastTheme
import dev.nightjar.mast.ui.protect.R
import dev.nightjar.mast.ui.protect.home.ui.modemValueRes
import dev.nightjar.mast.ui.protect.home.ui.resolve
import dev.nightjar.mast.ui.protect.home.vm.ShieldAvailability
import dev.nightjar.mast.ui.protect.shield.ShieldHome
import dev.nightjar.mast.ui.protect.shield.ShieldOrigin
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.format.FormatStyle

/**
 * The modem rules screen (`Rules("modem")`).
 *
 * @param navigate opens the shield sheet of a row.
 * @param onBack goes back.
 */
@Composable
fun ModemRulesRoute(
    navigate: (Route) -> Unit,
    onBack: () -> Unit,
    viewModel: ModemRulesViewModel = hiltViewModel(),
    slots: SlotProvidersViewModel = hiltViewModel(),
) {
    val state by viewModel.uiState.collectAsStateWithLifecycle()
    val snackbar = remember { SnackbarHostState() }
    val noticeText = state.notice?.let { modemNoticeText(it) }
    LaunchedEffect(state.notice, state.backupFlowOpen) {
        if (noticeText != null && !state.backupFlowOpen) {
            viewModel.onNoticeShown()
            snackbar.showSnackbar(noticeText)
        }
    }
    Box(modifier = Modifier.fillMaxSize()) {
        ModemRulesScreen(
            state = state,
            providers = slots.providers,
            onBack = onBack,
            onOpenBackup = viewModel::onOpenBackup,
            onOpenFeature = {
                ShieldOrigin.opened(ShieldHome.MODEM_RULES)
                navigate(Route.ShieldSheet(it))
            },
        )
        NjSnackbarHost(hostState = snackbar, modifier = Modifier.align(Alignment.BottomCenter))
        if (state.backupFlowOpen) {
            BackupFlowSheet(
                state = state,
                onStart = viewModel::onStartBackup,
                onCopy = viewModel::onCopyBackups,
                onClose = viewModel::onCloseBackup,
            )
        }
    }
}

/** The stateless modem rules screen. */
@Composable
fun ModemRulesScreen(
    state: ModemRulesUiState,
    providers: List<StateSlotProvider>,
    onBack: () -> Unit,
    onOpenBackup: () -> Unit,
    onOpenFeature: (String) -> Unit,
) {
    val spacing = NjMastTheme.spacing
    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(NjMastTheme.colors.bg),
    ) {
        NjTopBar(title = stringResource(R.string.rules_modem_title), onBack = onBack)
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = spacing.screenSide, vertical = spacing.m),
            verticalArrangement = Arrangement.spacedBy(spacing.screenGap),
        ) {
            ProviderSlotHost(slot = StateSlotKey.RULES_MODEM_BANNER, providers = providers)
            Body(stringResource(R.string.rules_modem_intro))
            BackupHeader(state.backup, onOpenBackup)
            NjSection(title = stringResource(R.string.rules_modem_hardening))
            RuleList(
                items = state.hardening,
                loading = state.loading,
                empty = R.string.rules_modem_none,
                icon = "memory",
                onOpen = onOpenFeature,
            )
            NjSection(title = stringResource(R.string.rules_modem_more))
            RuleList(
                items = state.moreShields,
                loading = state.loading,
                empty = R.string.rules_modem_more_none,
                icon = "shield",
                onOpen = onOpenFeature,
            )
        }
    }
}

@Composable
private fun BackupHeader(backup: ModemBackup, onOpenBackup: () -> Unit) {
    val line = when (backup) {
        ModemBackup.NotAvailable -> stringResource(R.string.rules_modem_backup_not_available)
        ModemBackup.Unknown -> stringResource(R.string.rules_modem_backup_unknown)
        ModemBackup.None -> stringResource(R.string.rules_modem_backup_none)
        is ModemBackup.Present -> stringResource(
            R.string.rules_modem_backup_present,
            DATE_FORMAT.format(Instant.ofEpochMilli(backup.latestMs).atZone(ZoneId.systemDefault())),
        )
    }
    NjCard {
        Text(
            text = stringResource(R.string.rules_modem_backup_title),
            style = NjMastTheme.type.cardTitle,
            color = NjMastTheme.colors.text1,
            modifier = Modifier.semantics { heading() },
        )
        Body(line)
        NjButton(
            text = stringResource(R.string.rules_modem_backup_open),
            onClick = onOpenBackup,
            style = NjButtonStyle.Outlined,
            icon = "history",
        )
    }
}

@Composable
private fun RuleList(
    items: List<ModemRuleItem>,
    loading: Boolean,
    empty: Int,
    icon: String,
    onOpen: (String) -> Unit,
) {
    if (items.isEmpty()) {
        Body(stringResource(if (loading) R.string.rules_modem_loading else empty))
        return
    }
    val context = LocalContext.current
    val fallback = stringResource(R.string.rules_modem_reason_default)
    val restart = stringResource(R.string.rules_modem_restart)
    NjGroupedList(items = items) { item ->
        val title = context.resolve(item.title) ?: item.featureId
        val problem = item.problem?.let { stringResource(ruleProblemText(it)) }
        val line = listOfNotNull(
            problem,
            context.resolve(item.summary) ?: fallback,
            // A row that cannot work now has no value to show, and its text must not disagree with its switch.
            stringResource(currentValueText(item.current))
                .takeIf { problem == null && item.availability == ShieldAvailability.AVAILABLE },
            restart.takeIf { item.restartRequired },
        ).joinToString(" · ")
        ShieldValueRow(
            descriptor = ShieldDescriptor(icon = icon, title = title, line = line, touches = emptySet()),
            value = stringResource(modemValueRes(item)),
            // The shield sheet is the one place that changes a setting. The row shows the value.
            onOpen = { onOpen(item.featureId) },
            emphasized = item.availability == ShieldAvailability.AVAILABLE &&
                (item.current == ModemRuleValue.ON || item.current == ModemRuleValue.OFF),
            dimmed = item.availability != ShieldAvailability.AVAILABLE,
        )
    }
}

/** The backup flow sheet: the backed-up partitions, "Back up now", "Copy backups off this phone", Done. */
@Composable
fun BackupFlowSheet(state: ModemRulesUiState, onStart: () -> Unit, onCopy: () -> Unit, onClose: () -> Unit) {
    val title = stringResource(R.string.rules_modem_flow_title)
    val context = LocalContext.current
    NjSheetScaffold(paneTitle = title, onDismiss = onClose) {
        Text(
            text = title,
            style = NjMastTheme.type.topTitle,
            color = NjMastTheme.colors.text1,
            modifier = Modifier.semantics { heading() },
        )
        Body(stringResource(R.string.rules_modem_flow_intro))
        Text(
            text = stringResource(R.string.rules_modem_flow_partitions),
            style = NjMastTheme.type.rowTitle,
            color = NjMastTheme.colors.text1,
        )
        val backup = state.backup
        val run = state.backupRun
        if (run is ModemBackupRun.Running) {
            NjGroupedList(items = run.partitions.withIndex().toList()) { (index, name) ->
                val sub = when {
                    index < run.donePartitions -> R.string.rules_modem_flow_partition_copied
                    index == run.donePartitions -> R.string.rules_modem_flow_partition_copying
                    else -> R.string.rules_modem_flow_partition_waiting
                }
                NjRow(title = name, sub = stringResource(sub))
            }
            run.percent?.let {
                Text(
                    text = stringResource(R.string.rules_modem_flow_progress, it),
                    style = NjMastTheme.type.body,
                    color = NjMastTheme.colors.text1,
                )
            }
        } else if (backup is ModemBackup.Present) {
            NjGroupedList(items = backup.partitions) { partition ->
                NjRow(
                    title = partition.name,
                    sub = stringResource(
                        R.string.rules_modem_flow_partition_line,
                        Formatter.formatShortFileSize(context, partition.sizeBytes.coerceAtLeast(0)),
                        partition.sha256.take(SHA_PREFIX),
                    ),
                )
            }
        } else {
            Body(stringResource(R.string.rules_modem_flow_no_partitions))
        }
        run?.let { Text(text = backupRunText(it), style = NjMastTheme.type.body, color = NjMastTheme.colors.text1) }
        state.notice?.takeIf { it == ModemNotice.BACKUP_NOT_AVAILABLE || it == ModemNotice.EXPORT_NOT_AVAILABLE }
            ?.let { Text(text = modemNoticeText(it), style = NjMastTheme.type.body, color = NjMastTheme.colors.text1) }
        val running = run is ModemBackupRun.Running
        NjButton(
            text = stringResource(if (running) R.string.rules_modem_flow_running_button else R.string.rules_modem_flow_start),
            onClick = onStart,
            icon = "history",
            enabled = !running,
        )
        if (backup is ModemBackup.Present) {
            val exporting = state.export == ModemBackupExport.Running
            NjButton(
                text = stringResource(R.string.rules_modem_flow_copy),
                onClick = onCopy,
                style = NjButtonStyle.Outlined,
                icon = "ios_share",
                enabled = !exporting,
            )
            state.export?.let {
                Text(text = exportText(it), style = NjMastTheme.type.body, color = NjMastTheme.colors.text1)
            }
        }
        NjButton(
            text = stringResource(R.string.rules_modem_flow_done),
            onClick = onClose,
            style = NjButtonStyle.Tonal,
            modifier = Modifier.fillMaxWidth(),
        )
    }
}

/** The line that says what the newest backup run did. */
@Composable
private fun backupRunText(run: ModemBackupRun): String = when (run) {
    is ModemBackupRun.Running -> pluralStringResource(R.plurals.rules_modem_flow_running, run.partitions.size, run.partitions.size)
    is ModemBackupRun.Done -> pluralStringResource(R.plurals.rules_modem_flow_done_count, run.partitions.size, run.partitions.size)
    is ModemBackupRun.Failed -> {
        val reason = stringResource(backupFailureText(run.reason))
        if (run.partition != null) stringResource(R.string.rules_modem_flow_failed_partition, reason, run.partition) else reason
    }
}

/** The line that says what the newest backup copy did. */
@Composable
private fun exportText(export: ModemBackupExport): String = when (export) {
    ModemBackupExport.Running -> stringResource(R.string.rules_modem_flow_export_running)
    is ModemBackupExport.Done -> stringResource(R.string.rules_modem_flow_export_done, export.path)
    is ModemBackupExport.Failed -> stringResource(exportFailureText(export.reason))
}

/** The message for each reason why a backup copy did not complete. */
@StringRes
internal fun exportFailureText(reason: ModemExportFailure): Int = when (reason) {
    ModemExportFailure.BRIDGE_DOWN -> R.string.rules_modem_flow_export_fail_bridge_down
    ModemExportFailure.NO_BACKUP -> R.string.rules_modem_flow_export_fail_no_backup
    ModemExportFailure.TIMEOUT -> R.string.rules_modem_flow_export_fail_timeout
    ModemExportFailure.COPY_FAILED -> R.string.rules_modem_flow_export_fail_copy
}

/** The message for each reason why a backup run stopped. */
@StringRes
internal fun backupFailureText(reason: ModemBackupFailure): Int = when (reason) {
    ModemBackupFailure.NO_PARTITIONS -> R.string.rules_modem_flow_fail_no_partitions
    ModemBackupFailure.BRIDGE_DOWN -> R.string.rules_modem_flow_fail_bridge_down
    ModemBackupFailure.REFUSED -> R.string.rules_modem_flow_fail_refused
    ModemBackupFailure.BUSY -> R.string.rules_modem_flow_fail_busy
    ModemBackupFailure.TIMEOUT -> R.string.rules_modem_flow_fail_timeout
    ModemBackupFailure.NO_SPACE -> R.string.rules_modem_flow_fail_no_space
    ModemBackupFailure.COPY_FAILED -> R.string.rules_modem_flow_fail_copy
    ModemBackupFailure.STORE_FAILED -> R.string.rules_modem_flow_fail_store
}

/** The text of the value that is on the phone now. */
@StringRes
internal fun currentValueText(value: ModemRuleValue): Int = when (value) {
    ModemRuleValue.ON -> R.string.rules_modem_current_on
    ModemRuleValue.OFF -> R.string.rules_modem_current_off
    ModemRuleValue.CUSTOM -> R.string.rules_modem_current_custom
    ModemRuleValue.UNKNOWN -> R.string.rules_modem_current_unknown
}

/** The message for each reason why the newest change of a modem setting did not apply. */
@StringRes
internal fun ruleProblemText(problem: ModemRuleProblem): Int = when (problem) {
    ModemRuleProblem.CHANGED_BACK -> R.string.rules_modem_problem_changed_back
    ModemRuleProblem.UNSUPPORTED -> R.string.rules_modem_problem_unsupported
    ModemRuleProblem.NOT_AVAILABLE -> R.string.rules_modem_problem_not_available
    ModemRuleProblem.READBACK_MISMATCH -> R.string.rules_modem_problem_readback
    ModemRuleProblem.FAILED -> R.string.rules_modem_problem_failed
    ModemRuleProblem.HOOK_NOT_LINKED -> R.string.rules_modem_problem_hook
}

@Composable
private fun modemNoticeText(notice: ModemNotice): String = when (notice) {
    ModemNotice.CHANGE_NOT_AVAILABLE -> stringResource(R.string.rules_modem_change_not_available)
    ModemNotice.CHANGE_NOT_SAVED -> stringResource(R.string.rules_modem_change_not_saved)
    ModemNotice.BACKUP_NOT_AVAILABLE -> stringResource(R.string.rules_modem_flow_backup_not_available)
    ModemNotice.EXPORT_NOT_AVAILABLE -> stringResource(R.string.rules_modem_flow_export_not_available)
}

@Composable
private fun Body(text: String) {
    Text(text = text, style = NjMastTheme.type.body, color = NjMastTheme.colors.text2)
}

private val DATE_FORMAT: DateTimeFormatter = DateTimeFormatter.ofLocalizedDate(FormatStyle.MEDIUM)
private const val SHA_PREFIX = 12
