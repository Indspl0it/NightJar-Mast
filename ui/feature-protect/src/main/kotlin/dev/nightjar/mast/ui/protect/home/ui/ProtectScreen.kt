package dev.nightjar.mast.ui.protect.home.ui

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
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.nightjar.mast.core.api.model.policy.Level
import dev.nightjar.mast.core.api.nav.Route
import dev.nightjar.mast.ui.design.component.kit.NjCard
import dev.nightjar.mast.ui.design.component.kit.NjEmptyLine
import dev.nightjar.mast.ui.design.component.kit.NjGroupedList
import dev.nightjar.mast.ui.design.component.kit.NjRow
import dev.nightjar.mast.ui.design.component.kit.NjRowAction
import dev.nightjar.mast.ui.design.component.kit.NjRowLead
import dev.nightjar.mast.ui.design.component.kit.NjSectionLabel
import dev.nightjar.mast.ui.design.component.kit.NjSnackbarHost
import dev.nightjar.mast.ui.design.component.kit.NjTopBar
import dev.nightjar.mast.ui.design.component.kit.NjTopBarAction
import dev.nightjar.mast.ui.design.component.protect.AllowedRadioMatrix
import dev.nightjar.mast.ui.design.component.protect.AppliedChangeRow
import dev.nightjar.mast.ui.design.component.protect.LevelSegment
import dev.nightjar.mast.ui.design.component.protect.ShieldCategoryLabel
import dev.nightjar.mast.ui.design.component.protect.ShieldValueRow
import dev.nightjar.mast.ui.design.slot.StateSlotEntry
import dev.nightjar.mast.ui.design.slot.StateSlotHost
import dev.nightjar.mast.ui.design.theme.NjMastTheme
import dev.nightjar.mast.ui.protect.R
import dev.nightjar.mast.ui.protect.home.vm.ApplyOutcome
import dev.nightjar.mast.ui.protect.home.vm.ProtectNotice
import dev.nightjar.mast.ui.protect.home.vm.ProtectReadPart
import dev.nightjar.mast.ui.protect.home.vm.ProtectUiState
import dev.nightjar.mast.ui.protect.home.vm.ProtectViewModel
import dev.nightjar.mast.ui.protect.home.vm.ShieldCategoryKey
import dev.nightjar.mast.ui.protect.home.vm.ShieldItem
import dev.nightjar.mast.ui.protect.home.vm.ShieldValue
import dev.nightjar.mast.ui.protect.rules.modem.ModemRulesViewModel
import dev.nightjar.mast.ui.protect.rules.modem.BackupFlowSheet
import dev.nightjar.mast.ui.protect.shield.ShieldHome
import dev.nightjar.mast.ui.protect.shield.ShieldOrigin
import dev.nightjar.mast.ui.protect.state.lockdown.ProtectLockdownChip
import java.time.ZoneId

/** The state slot at the top of the Protect screen (the lockdown banner). */
const val PROTECT_BANNER_SLOT: String = "protect.banner"

/**
 * The Protect tab.
 *
 * @param onRestoreEverything opens the restore-everything flow.
 * @param navigate opens another route.
 */
@Composable
fun ProtectRoute(
    navigate: (Route) -> Unit,
    onRestoreEverything: () -> Unit,
    viewModel: ProtectViewModel = hiltViewModel(),
    modemViewModel: ModemRulesViewModel = hiltViewModel(),
) {
    val state by viewModel.uiState.collectAsStateWithLifecycle()
    val modem by modemViewModel.uiState.collectAsStateWithLifecycle()
    val snackbar = remember { SnackbarHostState() }
    val notice = state.notice
    val noticeText = notice?.let { stringResource(it.textRes()) }
    LaunchedEffect(notice) {
        if (notice != null && noticeText != null) {
            viewModel.onNoticeShown()
            snackbar.showSnackbar(noticeText)
        }
    }
    Box(modifier = Modifier.fillMaxSize()) {
        ProtectScreen(
            state = state,
            actions = ProtectActions(
                onSettings = { navigate(Route.Settings) },
                onSelectLevel = { level ->
                    if (level == Level.LOCKDOWN) {
                        navigate(Route.LockdownSheet())
                    } else {
                        viewModel.onSelectLevel(level)
                    }
                },
                onOpenShield = { navigate(Route.ShieldSheet(it)) },
                onOpenRules = { navigate(Route.Rules(it)) },
                onOpenChangeLog = { navigate(Route.ChangeLog) },
                onRestoreEverything = onRestoreEverything,
                onRestartModem = viewModel::onRestartModem,
                onResume = viewModel::onResumePaused,
                lockdown = ProtectLockdownActions(onEnd = viewModel::onEndLockdown),
            ),
            modemSettings = {
                ModemSettingsGroup(
                    state = modem,
                    onBackUpNow = {
                        modemViewModel.onOpenBackup()
                        modemViewModel.onStartBackup()
                    },
                    onCopy = {
                        modemViewModel.onOpenBackup()
                        modemViewModel.onCopyBackups()
                    },
                    onOpenShield = {
                        ShieldOrigin.opened(ShieldHome.MODEM_RULES)
                        navigate(Route.ShieldSheet(it))
                    },
                )
            },
        )
        NjSnackbarHost(hostState = snackbar, modifier = Modifier.align(Alignment.BottomCenter))
        if (modem.backupFlowOpen) {
            BackupFlowSheet(
                state = modem,
                onStart = modemViewModel::onStartBackup,
                onCopy = modemViewModel::onCopyBackups,
                onClose = modemViewModel::onCloseBackup,
            )
        }
    }
}

internal fun ProtectNotice.textRes(): Int = when (this) {
    ProtectNotice.ACTION_NOT_AVAILABLE_YET -> R.string.protect_notice_not_available
    ProtectNotice.CHANGE_FAILED -> R.string.protect_notice_failed
    ProtectNotice.RESTART_SKIPPED_CALL -> R.string.protect_notice_restart_skipped
    ProtectNotice.RESTART_FAILED -> R.string.protect_notice_restart_failed
}

private fun ApplyOutcome.textRes(): Int = when (this) {
    ApplyOutcome.APPLIED -> R.string.protect_apply_applied
    ApplyOutcome.FAILED -> R.string.protect_apply_failed
    ApplyOutcome.WAITING_FOR_CALL -> R.string.protect_apply_waiting_call
}

/** The tap of the lockdown chip at the top of Protect. */
data class ProtectLockdownActions(
    val onEnd: () -> Unit = {},
)

/** Everything the Protect screen can do. */
data class ProtectActions(
    val onSettings: () -> Unit = {},
    val onSelectLevel: (Level) -> Unit = {},
    val onOpenShield: (String) -> Unit = {},
    val onOpenRules: (String) -> Unit = {},
    val onOpenChangeLog: () -> Unit = {},
    val onRestoreEverything: () -> Unit = {},
    val onRestartModem: () -> Unit = {},
    val onResume: () -> Unit = {},
    val lockdown: ProtectLockdownActions = ProtectLockdownActions(),
)

/**
 * The stateless Protect screen.
 *
 * @param modemSettings the modem settings group. It has its own state, so the route supplies it.
 * @param zone the zone of the times on the screen.
 */
@Composable
fun ProtectScreen(
    state: ProtectUiState,
    actions: ProtectActions,
    modifier: Modifier = Modifier,
    zone: ZoneId = ZoneId.systemDefault(),
    modemSettings: @Composable () -> Unit = {},
) {
    val spacing = NjMastTheme.spacing
    Column(
        modifier = modifier
            .fillMaxSize()
            .background(NjMastTheme.colors.bg),
    ) {
        NjTopBar(
            title = stringResource(R.string.protect_title),
            actions = listOf(NjTopBarAction("settings", stringResource(R.string.protect_settings), actions.onSettings)),
        )
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = spacing.screenSide, vertical = spacing.m),
            verticalArrangement = Arrangement.spacedBy(spacing.screenGap),
        ) {
            ProtectBanner(state, actions.lockdown)
            if (!state.dataAvailable && !state.loading) {
                val text = if (ProtectReadPart.STATE in state.unreadable) R.string.protect_state_unreadable else R.string.protect_no_data
                NjEmptyLine(text = stringResource(text), icon = "info")
            }
            LevelBlock(state, actions)
            AllowedBlock(state, zone, onOpenUntrusted = { actions.onOpenRules(Route.Rules.SECTION_UNTRUSTED) })
            AppliedBlock(state, actions, zone)
            ShieldsBlock(state, actions.onOpenShield)
            modemSettings()
            RulesBlock(state, actions.onOpenRules)
            LogBlock(state, actions, zone)
        }
    }
}

@Composable
private fun ProtectBanner(state: ProtectUiState, lockdownActions: ProtectLockdownActions) {
    val lockdownText = stringResource(R.string.protect_lockdown_active)
    val until = state.lockdownUntil
    val entries = listOf(
        StateSlotEntry(
            id = "lockdown",
            slot = PROTECT_BANNER_SLOT,
            priority = LOCKDOWN_PRIORITY,
            visible = state.lockdownActive,
            content = {
                if (until != null) {
                    ProtectLockdownChip(
                        until = until,
                        step = state.lockdownEnd,
                        canEnd = state.canEndLockdown,
                        onEnd = lockdownActions.onEnd,
                    )
                } else {
                    NjCard { Text(lockdownText, style = NjMastTheme.type.body, color = NjMastTheme.colors.text1) }
                }
            },
        ),
    )
    StateSlotHost(slot = PROTECT_BANNER_SLOT, entries = entries)
}

@Composable
private fun LevelBlock(state: ProtectUiState, actions: ProtectActions) {
    Column(verticalArrangement = Arrangement.spacedBy(NjMastTheme.spacing.xs)) {
        LevelSegment(
            level = state.level?.toDesign(),
            onSelect = { actions.onSelectLevel(it.toCore()) },
        )
        val line = when (state.level) {
            Level.WATCH -> R.string.protect_level_watch_line
            Level.GUARD -> R.string.protect_level_guard_line
            Level.LOCKDOWN -> R.string.protect_level_lockdown_line
            null -> R.string.protect_level_unknown_line
        }
        Text(text = stringResource(line), style = NjMastTheme.type.sub, color = NjMastTheme.colors.text2)
        state.applyOutcome?.let { outcome ->
            Text(text = stringResource(outcome.textRes()), style = NjMastTheme.type.sub, color = NjMastTheme.colors.text2)
        }
    }
}

@Composable
private fun AllowedBlock(state: ProtectUiState, zone: ZoneId, onOpenUntrusted: () -> Unit) {
    val allowed = state.allowed
    val checked = allowed?.checkedMs?.let { stringResource(R.string.protect_allowed_checked, clockText(it, zone)) }
    Column(verticalArrangement = Arrangement.spacedBy(NjMastTheme.spacing.xs)) {
        NjSectionLabel(title = stringResource(R.string.protect_allowed_title), aside = checked)
        if (allowed == null || allowed.rows.isEmpty()) {
            val text = if (ProtectReadPart.ALLOWED in state.unreadable) R.string.protect_allowed_unreadable else R.string.protect_allowed_unknown
            NjEmptyLine(text = stringResource(text), icon = "info")
            return@Column
        }
        val familiar = stringResource(R.string.protect_wifi_familiar)
        val resources = LocalResources.current
        val connected = state.connected
        val rows = remember(allowed, familiar, connected) {
            allowedMatrixRows(
                allowed = allowed,
                simLabel = { number -> resources.getString(R.string.protect_sim_label, number) },
                familiarText = familiar,
                connected = connected,
            )
        }
        AllowedRadioMatrix(rows = rows)
        if (allowed.avoidedCells > 0) {
            NjGroupedList(items = listOf(allowed.avoidedCells)) { count ->
                NjRow(
                    title = pluralStringResource(R.plurals.protect_cells_avoided, count, count),
                    lead = { NjRowLead("cell_tower") },
                    showChevron = true,
                    onClick = onOpenUntrusted,
                )
            }
        }
    }
}

@Composable
private fun AppliedBlock(state: ProtectUiState, actions: ProtectActions, zone: ZoneId) {
    val count = state.applied.size
    Column(verticalArrangement = Arrangement.spacedBy(NjMastTheme.spacing.xs)) {
        NjSectionLabel(
            title = stringResource(R.string.protect_applied_title),
            aside = if (count > 0) pluralStringResource(R.plurals.protect_applied_count, count, count) else null,
        )
        if (count == 0) {
            if (ProtectReadPart.APPLIED in state.unreadable) {
                NjEmptyLine(text = stringResource(R.string.protect_applied_unreadable), icon = "info")
            } else {
                NjEmptyLine(text = stringResource(R.string.protect_applied_empty), icon = "check")
            }
            return@Column
        }
        val context = LocalContext.current
        NjGroupedList(items = state.applied) { item ->
            val restartLabel = stringResource(R.string.protect_action_restart)
            val resumeLabel = stringResource(R.string.protect_action_resume)
            val row = appliedRowText(item, state.restarting, zone, context)
            AppliedChangeRow(
                title = row.title,
                status = row.status,
                detail = row.detail,
                readBack = row.readBack,
                actionReason = row.reason,
                action = when (row.action) {
                    AppliedAction.RESTART -> NjRowAction(restartLabel, actions.onRestartModem, icon = "restart_alt")
                    AppliedAction.RESUME -> NjRowAction(resumeLabel, actions.onResume, icon = "send")
                    AppliedAction.NONE -> null
                },
                onClick = { actions.onOpenShield(item.featureId) },
            )
        }
    }
}

@Composable
private fun ShieldsBlock(state: ProtectUiState, onOpen: (String) -> Unit) {
    if (state.shields.isEmpty()) {
        if (ProtectReadPart.SHIELDS in state.unreadable) {
            Column(verticalArrangement = Arrangement.spacedBy(NjMastTheme.spacing.xs)) {
                NjSectionLabel(title = stringResource(R.string.protect_shields))
                NjEmptyLine(text = stringResource(R.string.protect_shields_unreadable), icon = "info")
            }
        }
        return
    }
    Column {
        NjSectionLabel(title = stringResource(R.string.protect_shields), aside = state.shields.size.toString())
        ShieldCategoryKey.entries.forEach { category ->
            val items = state.shields.filter { it.category == category }
            if (items.isEmpty()) return@forEach
            ShieldCategoryLabel(text = stringResource(category.labelRes()))
            NjGroupedList(items = items) { item -> ShieldItemRow(item, onOpen) }
        }
    }
}

@Composable
private fun ShieldItemRow(item: ShieldItem, onOpen: (String) -> Unit) {
    ShieldValueRow(
        descriptor = shieldDescriptor(item),
        value = stringResource(item.value.labelRes()),
        onOpen = { onOpen(item.featureId) },
        emphasized = item.value == ShieldValue.ON || item.value == ShieldValue.OFF,
        dimmed = item.value != ShieldValue.LEVEL_DEFAULT && item.value != ShieldValue.ON && item.value != ShieldValue.OFF,
    )
}

@Composable
private fun RulesBlock(state: ProtectUiState, onOpenRules: (String) -> Unit) {
    val rules = state.rules
    val unknown = stringResource(R.string.protect_rules_unknown)
    val unreadable = stringResource(R.string.protect_not_readable)
    val on = stringResource(R.string.protect_rule_on)
    val off = stringResource(R.string.protect_rule_off)
    val attackParts = listOfNotNull(
        rules.lockdownOnAttack?.let { stringResource(R.string.protect_attack_lockdown, if (it) on.lowercase() else off.lowercase()) },
        rules.airplaneOnAttack?.let { stringResource(R.string.protect_attack_airplane, if (it) on.lowercase() else off.lowercase()) },
    )
    val wifiLine = rules.wifiCalling?.let { stringResource(it.labelRes()) }
    Column(verticalArrangement = Arrangement.spacedBy(NjMastTheme.spacing.xs)) {
        NjSectionLabel(title = stringResource(R.string.protect_rules))
        NjGroupedList(items = RULE_SECTIONS) { section ->
            when (section) {
                Route.Rules.SECTION_PLACES -> NjRow(
                    title = stringResource(R.string.protect_rules_places),
                    end = rules.placesCount?.toString() ?: if (ProtectReadPart.PLACES in state.unreadable) unreadable else unknown,
                    showChevron = true,
                    onClick = { onOpenRules(section) },
                )
                Route.Rules.SECTION_SCHEDULE -> NjRow(
                    title = stringResource(R.string.protect_rule_schedule),
                    end = rules.scheduleOn?.let { if (it) on else off } ?: if (ProtectReadPart.SCHEDULE in state.unreadable) unreadable else unknown,
                    showChevron = true,
                    onClick = { onOpenRules(section) },
                )
                Route.Rules.SECTION_WIFI -> NjRow(
                    title = stringResource(R.string.protect_rule_wifi),
                    sub = wifiLine,
                    showChevron = true,
                    onClick = { onOpenRules(section) },
                )
                Route.Rules.SECTION_ATTACK -> NjRow(
                    title = stringResource(R.string.protect_rule_attack),
                    sub = attackParts.joinToString(" · ").ifEmpty { null },
                    showChevron = true,
                    onClick = { onOpenRules(section) },
                )
                else -> NjRow(
                    title = stringResource(R.string.protect_rule_untrusted),
                    end = rules.untrustedCount?.toString() ?: unknown,
                    showChevron = true,
                    onClick = { onOpenRules(section) },
                )
            }
        }
    }
}

@Composable
private fun LogBlock(state: ProtectUiState, actions: ProtectActions, zone: ZoneId) {
    val last = state.lastChangeMs
    val snapshot = state.snapshot
    val context = LocalContext.current
    val rows = listOfNotNull(ROW_LOG, ROW_SNAPSHOT.takeIf { snapshot != null }, ROW_RESTORE)
    NjGroupedList(items = rows) { row ->
        if (row == ROW_SNAPSHOT && snapshot != null) {
            NjRow(
                title = stringResource(R.string.protect_snapshot_title),
                sub = snapshotLine(context, snapshot),
                lead = { NjRowLead("database") },
            )
        } else if (row == ROW_LOG) {
            NjRow(
                title = stringResource(R.string.protect_change_log),
                sub = if (last != null) {
                    stringResource(R.string.protect_change_log_last, dayClockText(last, zone, LocalConfiguration.current.locales[0]))
                } else if (ProtectReadPart.LOG in state.unreadable) {
                    stringResource(R.string.protect_change_log_unreadable)
                } else {
                    stringResource(R.string.protect_change_log_none)
                },
                lead = { NjRowLead("receipt_long") },
                showChevron = true,
                onClick = actions.onOpenChangeLog,
            )
        } else {
            NjRow(
                title = stringResource(R.string.protect_restore),
                sub = stringResource(R.string.protect_restore_line),
                lead = { NjRowLead("settings_backup_restore") },
                showChevron = true,
                onClick = actions.onRestoreEverything,
            )
        }
    }
}

private val RULE_SECTIONS = listOf(
    Route.Rules.SECTION_PLACES,
    Route.Rules.SECTION_SCHEDULE,
    Route.Rules.SECTION_WIFI,
    Route.Rules.SECTION_ATTACK,
    Route.Rules.SECTION_UNTRUSTED,
)

private const val ROW_LOG = 0
private const val ROW_RESTORE = 1
private const val ROW_SNAPSHOT = 2
private const val LOCKDOWN_PRIORITY = 100
