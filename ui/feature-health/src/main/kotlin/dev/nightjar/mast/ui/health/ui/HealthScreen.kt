package dev.nightjar.mast.ui.health.ui

import android.text.format.Formatter
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextAlign
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.nightjar.mast.core.api.nav.Route
import dev.nightjar.mast.core.api.read.MonitoringPart
import dev.nightjar.mast.core.api.read.ProblemAction
import dev.nightjar.mast.core.api.read.SourceState
import dev.nightjar.mast.core.api.ui.StateSlotKey
import dev.nightjar.mast.core.api.ui.StateSlotProvider
import dev.nightjar.mast.core.api.ui.UiContribution
import dev.nightjar.mast.core.api.ui.UiContributionState
import dev.nightjar.mast.dal.api.plugin.SimSlot
import dev.nightjar.mast.ui.design.component.kit.NjBadgeTone
import dev.nightjar.mast.ui.design.component.kit.NjButton
import dev.nightjar.mast.ui.design.component.kit.NjButtonStyle
import dev.nightjar.mast.ui.design.component.kit.NjCard
import dev.nightjar.mast.ui.design.component.kit.NjDisclosure
import dev.nightjar.mast.ui.design.component.kit.NjEmptyLine
import dev.nightjar.mast.ui.design.component.kit.NjGroupedList
import dev.nightjar.mast.ui.design.component.kit.NjHeaderCard
import dev.nightjar.mast.ui.design.component.kit.NjRow
import dev.nightjar.mast.ui.design.component.kit.NjRowLead
import dev.nightjar.mast.ui.design.component.kit.NjSectionLabel
import dev.nightjar.mast.ui.design.component.kit.NjStep
import dev.nightjar.mast.ui.design.component.kit.NjStepper
import dev.nightjar.mast.ui.design.component.kit.NjTopBar
import dev.nightjar.mast.ui.design.icon.NjSymbol
import dev.nightjar.mast.ui.design.slot.UiContributionEntry
import dev.nightjar.mast.ui.design.slot.UiContributionSlot
import dev.nightjar.mast.ui.design.theme.NjMastTheme
import dev.nightjar.mast.ui.health.R
import dev.nightjar.mast.ui.health.detail.RestartsScreen
import dev.nightjar.mast.ui.health.state.bootgap.BootInstallPhase
import dev.nightjar.mast.ui.health.state.lsposed.LsposedRowState
import dev.nightjar.mast.ui.health.vm.BlindCause
import dev.nightjar.mast.ui.health.vm.CapabilitySourceKind
import dev.nightjar.mast.ui.health.vm.CoverageSpanUi
import dev.nightjar.mast.ui.health.vm.MIN_SHOWN_GAP_MS
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.AnnotatedString
import dev.nightjar.mast.ui.health.vm.CapabilitySourceUi
import dev.nightjar.mast.ui.health.vm.FakeBaseStationUse
import dev.nightjar.mast.ui.health.vm.PartUi
import dev.nightjar.mast.core.api.nav.RouteRanges
import java.time.Instant
import dev.nightjar.mast.ui.health.vm.BootModuleAccess
import dev.nightjar.mast.ui.health.vm.CoverageKind
import dev.nightjar.mast.ui.health.vm.CoverageUi
import dev.nightjar.mast.ui.health.vm.HealthHeadline
import dev.nightjar.mast.ui.health.vm.HealthUiState
import dev.nightjar.mast.ui.health.vm.HealthViewModel
import dev.nightjar.mast.ui.health.vm.MonitoringPage
import dev.nightjar.mast.ui.health.vm.ProblemUi
import dev.nightjar.mast.ui.health.vm.RootAccess

/** The contribution slot in the Modem group (OEM rows). */
const val HEALTH_BELOW_SIM_SLOT: String = "health.below_sim"

/** Every user action of the Monitoring screen and its pages. */
class MonitoringActions(
    val onBack: () -> Unit = {},
    val onNavigate: (Route) -> Unit = {},
    val onOpenRestarts: () -> Unit = {},
    val onOpenGuide: () -> Unit = {},
    val onClosePage: () -> Unit = {},
    val onRestartMonitoring: () -> Unit = {},
    val onRestartModem: () -> Unit = {},
    val onInstallBootModule: () -> Unit = {},
)

/**
 * The Monitoring route.
 *
 * @param navigate opens another route.
 * @param onBack goes back from the screen. A page (restarts, guide) goes back to the screen first.
 */
@Composable
fun HealthRoute(
    navigate: (Route) -> Unit,
    onBack: () -> Unit,
    viewModel: HealthViewModel = hiltViewModel(),
    slots: HealthSlotsViewModel = hiltViewModel(),
) {
    val state by viewModel.uiState.collectAsStateWithLifecycle()
    val entries = remember(slots.contributions) { contributionEntries(slots.contributions) }
    val actions = remember(viewModel, navigate, onBack) {
        MonitoringActions(
            onBack = onBack,
            onNavigate = navigate,
            onOpenRestarts = viewModel::onOpenRestarts,
            onOpenGuide = viewModel::onOpenLsposedGuide,
            onClosePage = viewModel::onClosePage,
            onRestartMonitoring = viewModel::onRestartMonitoring,
            onRestartModem = viewModel::onRestartModem,
            onInstallBootModule = viewModel::onInstallBootModule,
        )
    }
    BackHandler(enabled = state.page != MonitoringPage.MAIN, onBack = viewModel::onClosePage)
    HealthScreen(state = state, actions = actions, contributions = entries, providers = slots.providers)
}

/** The stateless Monitoring screen with its pages. It shows monitoring health only, never a threat verdict. */
@Composable
fun HealthScreen(
    state: HealthUiState,
    actions: MonitoringActions,
    contributions: List<UiContributionEntry> = emptyList(),
    providers: List<StateSlotProvider> = emptyList(),
) {
    when (state.page) {
        MonitoringPage.MAIN -> MonitoringContent(state, actions, contributions, providers)
        MonitoringPage.RESTARTS -> RestartsScreen(state, actions)
        MonitoringPage.LSPOSED_GUIDE -> LsposedGuideScreen(state, actions)
    }
}

@Composable
private fun MonitoringContent(
    state: HealthUiState,
    actions: MonitoringActions,
    contributions: List<UiContributionEntry>,
    providers: List<StateSlotProvider>,
) {
    val spacing = NjMastTheme.spacing
    Column(modifier = Modifier.fillMaxSize().background(NjMastTheme.colors.bg)) {
        NjTopBar(title = stringResource(R.string.monitoring_title), onBack = actions.onBack)
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = spacing.screenSide),
            verticalArrangement = Arrangement.spacedBy(spacing.l),
        ) {
            ProviderSlotHost(slot = StateSlotKey.HEALTH_BANNER, providers = providers)
            Header(state, actions)
            Problems(state, actions)
            Access(state, actions)
            Sources(state)
            CoverageBlock(state)
            OemFeatures(state, actions)
            ModemGroup(state, actions, contributions)
            CostGroup(state)
            NotOnThisPhone(state)
        }
    }
}

/** Design slot entries for the contributions, each drawn with the slot state of the screen. */
private fun contributionEntries(contributions: List<UiContribution>): List<UiContributionEntry> =
    contributions.map { contribution ->
        val slotState = UiContributionState(contribution.slot, SimSlot.DEVICE, emptySet())
        UiContributionEntry(
            id = contribution.meta.id,
            slot = contribution.slot.id,
            order = contribution.order,
            available = true,
            content = { contribution.Content(slotState) },
        )
    }

// ---- Header ------------------------------------------------------------------------------------

/** The header tone. Only proof of a fault reads as the severity mark: the user's own stop does not. */
internal fun headerTone(state: HealthUiState): NjBadgeTone = when (state.headline) {
    HealthHeadline.HEALTHY -> NjBadgeTone.Ok
    HealthHeadline.DEGRADED -> NjBadgeTone.Mid
    HealthHeadline.NOT_WATCHING -> if (state.problems.isNotEmpty()) NjBadgeTone.Mid else NjBadgeTone.Neutral
    HealthHeadline.STARTING, HealthHeadline.UNKNOWN, HealthHeadline.NOT_AVAILABLE -> NjBadgeTone.Neutral
}

internal fun headerIcon(headline: HealthHeadline): String = when (headline) {
    HealthHeadline.HEALTHY -> "sensors"
    HealthHeadline.DEGRADED -> "sync_problem"
    HealthHeadline.NOT_WATCHING -> "signal_cellular_off"
    HealthHeadline.STARTING -> "hourglass_top"
    HealthHeadline.UNKNOWN -> "help"
    HealthHeadline.NOT_AVAILABLE -> "cloud_off"
}

@Composable
private fun Header(state: HealthUiState, actions: MonitoringActions) {
    val subs = headerSubLines(state)
    // A bridge that nobody stopped by fault has no problem row. The header then offers to start it.
    val canStart = state.headline == HealthHeadline.NOT_WATCHING && state.problems.isEmpty() &&
        state.canRestartMonitoring
    NjHeaderCard(
        title = stringResource(state.headline.wordRes()),
        icon = headerIcon(state.headline),
        tone = headerTone(state),
        subLines = subs,
        actionLabel = if (canStart) stringResource(R.string.monitoring_action_start) else null,
        onAction = if (canStart) actions.onRestartMonitoring else null,
    )
}

@Composable
private fun headerSubLines(state: HealthUiState): List<String> {
    val first = state.problems.firstOrNull()
    return when (state.headline) {
        HealthHeadline.HEALTHY ->
            state.monitoringSinceMs?.let {
                listOf(stringResource(R.string.monitoring_sub_since, sinceText(it, state.nowMs, state.zone)))
            }.orEmpty()
        HealthHeadline.DEGRADED, HealthHeadline.NOT_WATCHING -> when {
            first != null -> buildList {
                add(
                    stringResource(
                        R.string.monitoring_sub_problem,
                        stringResource(first.part.titleRes()),
                        causeText(first.cause, first.sinceMs, state.nowMs, state.zone),
                    ),
                )
                val more = state.problems.size - 1
                if (more > 0) add(pluralStringResource(R.plurals.monitoring_sub_more_problems, more, more))
            }
            state.headline == HealthHeadline.NOT_WATCHING -> listOf(
                stringResource(
                    if (state.parts.any { it.part == MonitoringPart.BRIDGE && it.state == SourceState.OFF }) {
                        R.string.monitoring_sub_bridge_off
                    } else {
                        R.string.monitoring_sub_no_source_live
                    },
                ),
            )
            else -> emptyList()
        }
        HealthHeadline.STARTING -> listOf(stringResource(R.string.monitoring_sub_starting))
        HealthHeadline.UNKNOWN -> listOf(stringResource(R.string.monitoring_sub_waiting))
        HealthHeadline.NOT_AVAILABLE -> listOf(stringResource(R.string.monitoring_sub_no_source))
    }
}

// ---- Problems ----------------------------------------------------------------------------------

@Composable
private fun Problems(state: HealthUiState, actions: MonitoringActions) {
    if (state.problems.isEmpty()) return
    val spacing = NjMastTheme.spacing
    val firstActionIndex = state.problems.indexOfFirst { actionAvailable(it.action, state) }
    Column(verticalArrangement = Arrangement.spacedBy(spacing.s)) {
        NjSectionLabel(title = stringResource(R.string.monitoring_problems), aside = state.problems.size.toString())
        state.problems.forEachIndexed { index, problem ->
            ProblemBlock(problem, state, actions, primary = index == firstActionIndex)
        }
        state.restartOutcome?.let { outcome ->
            Text(
                text = stringResource(outcome.noteRes()),
                style = NjMastTheme.type.rowSub,
                color = NjMastTheme.colors.text2,
            )
        }
    }
}

/** True when the app can run [action] now: its source is bound, and for the boot module the installer is there. */
internal fun actionAvailable(action: ProblemAction, state: HealthUiState): Boolean = when (action) {
    ProblemAction.GRANT_ROOT, ProblemAction.INSTALL_HOOK -> true
    ProblemAction.RESTART_MONITORING -> state.canRestartMonitoring
    ProblemAction.RESTART_MODEM -> state.canRestartModem
    ProblemAction.INSTALL_BOOT_MODULE -> state.bootInstall.available
    ProblemAction.NONE -> false
}

@Composable
private fun ProblemBlock(problem: ProblemUi, state: HealthUiState, actions: MonitoringActions, primary: Boolean) {
    val colors = NjMastTheme.colors
    val spacing = NjMastTheme.spacing
    NjCard {
        Row(horizontalArrangement = Arrangement.spacedBy(spacing.m)) {
            NjSymbol(name = "sync_problem", contentDescription = null, color = colors.text2)
            Column(verticalArrangement = Arrangement.spacedBy(spacing.xs), modifier = Modifier.weight(1f)) {
                Text(stringResource(problem.part.titleRes()), style = NjMastTheme.type.rowTitle, color = colors.text1)
                Text(
                    causeText(problem.cause, problem.sinceMs, state.nowMs, state.zone),
                    style = NjMastTheme.type.rowSub,
                    color = colors.text2,
                )
                Text(stringResource(problem.part.effectRes()), style = NjMastTheme.type.rowSub, color = colors.text2)
            }
        }
    }
    val label = problem.action.labelRes()
    if (label != null && actionAvailable(problem.action, state)) {
        NjButton(
            text = stringResource(label),
            onClick = { runAction(problem.action, actions) },
            style = if (primary) NjButtonStyle.Primary else NjButtonStyle.Tonal,
            icon = problem.action.icon(),
            enabled = !(state.actionBusy && problem.action.isRestart()) &&
                !(problem.action == ProblemAction.INSTALL_BOOT_MODULE && state.bootInstall.phase is BootInstallPhase.Running),
            modifier = Modifier.fillMaxWidth(),
        )
    }
}

private fun ProblemAction.isRestart(): Boolean =
    this == ProblemAction.RESTART_MONITORING || this == ProblemAction.RESTART_MODEM

private fun runAction(action: ProblemAction, actions: MonitoringActions) {
    when (action) {
        ProblemAction.GRANT_ROOT -> actions.onNavigate(Route.DeviceCheck)
        ProblemAction.RESTART_MONITORING -> actions.onRestartMonitoring()
        ProblemAction.RESTART_MODEM -> actions.onRestartModem()
        ProblemAction.INSTALL_BOOT_MODULE -> actions.onInstallBootModule()
        ProblemAction.INSTALL_HOOK -> actions.onOpenGuide()
        ProblemAction.NONE -> Unit
    }
}

// ---- Access ------------------------------------------------------------------------------------

@Composable
private fun Access(state: HealthUiState, actions: MonitoringActions) {
    val access = state.access
    Column(verticalArrangement = Arrangement.spacedBy(NjMastTheme.spacing.s)) {
        NjSectionLabel(
            title = stringResource(R.string.monitoring_access),
            aside = stringResource(R.string.monitoring_access_aside, access.doneCount),
        )
        NjStepper(steps = accessSteps(state, actions))
    }
}

@Composable
private fun accessSteps(state: HealthUiState, actions: MonitoringActions): List<NjStep> {
    val access = state.access
    val phase = state.bootInstall.phase
    val installedNow = phase is BootInstallPhase.Installed
    val root = NjStep(
        title = stringResource(R.string.part_root),
        detail = stringResource(R.string.access_root_detail),
        done = access.root == RootAccess.GRANTED,
        status = stringResource(
            when (access.root) {
                RootAccess.GRANTED -> R.string.access_root_granted
                RootAccess.NOT_GRANTED -> R.string.access_root_not_granted
                RootAccess.NOT_KNOWN -> R.string.access_not_known
            },
        ),
        actionLabel = if (access.root == RootAccess.NOT_GRANTED) stringResource(R.string.access_root_action) else null,
        onAction = { actions.onNavigate(Route.DeviceCheck) },
        actionIcon = "lock_open",
    )
    val gapMs = state.bootGaps.lastOrNull()?.durationMs
    val bootNote = bootNote(state)
    val canInstall = access.bootModule == BootModuleAccess.NOT_INSTALLED && !installedNow &&
        state.bootInstall.available && phase !is BootInstallPhase.Running
    val bootDetail = listOfNotNull(
        stringResource(R.string.access_boot_detail),
        gapMs?.let { stringResource(R.string.access_boot_gap, durationText(it)) },
        bootNote,
    ).joinToString(" ")
    val boot = NjStep(
        title = stringResource(R.string.part_boot_module),
        detail = bootDetail,
        done = access.bootModule == BootModuleAccess.INSTALLED || installedNow,
        status = stringResource(
            when {
                installedNow || access.bootModule == BootModuleAccess.INSTALLED -> R.string.access_boot_installed
                access.bootModule == BootModuleAccess.NOT_INSTALLED -> R.string.access_boot_not_installed
                else -> R.string.access_not_known
            },
        ),
        actionLabel = if (canInstall) {
            stringResource(
                if (phase is BootInstallPhase.Failed) R.string.access_boot_try_again else R.string.access_boot_install,
            )
        } else {
            null
        },
        onAction = actions.onInstallBootModule,
        actionIcon = "install_mobile",
    )
    val keys = state.lsposedFeatureKeys
    val lsposedDetail = if (!keys.isNullOrEmpty()) {
        pluralStringResource(R.plurals.access_lsposed_adds, keys.size, keys.size)
    } else {
        stringResource(R.string.access_lsposed_detail)
    }
    val lsposed = NjStep(
        title = stringResource(R.string.access_lsposed),
        detail = lsposedDetail,
        done = access.lsposed == LsposedRowState.ACTIVE,
        status = stringResource(access.lsposed.wordRes()),
        actionLabel = if (access.lsposed != LsposedRowState.ACTIVE) stringResource(R.string.access_lsposed_guide) else null,
        onAction = actions.onOpenGuide,
        actionIcon = "menu_book",
    )
    return listOf(root, boot, lsposed)
}

@Composable
private fun bootNote(state: HealthUiState): String? {
    val install = state.bootInstall
    return when (val phase = install.phase) {
        is BootInstallPhase.Running -> stringResource(R.string.access_boot_installing)
        is BootInstallPhase.Installed -> stringResource(
            if (phase.restartNeeded) R.string.access_boot_installed_restart else R.string.access_boot_installed_now,
        )
        is BootInstallPhase.Failed -> if (phase.reason.isBlank()) {
            stringResource(R.string.access_boot_failed)
        } else {
            stringResource(R.string.access_boot_failed_reason, phase.reason)
        }
        BootInstallPhase.Idle ->
            if (!install.available && state.access.bootModule == BootModuleAccess.NOT_INSTALLED) {
                stringResource(R.string.access_boot_install_missing)
            } else {
                null
            }
    }
}

// ---- Sources -----------------------------------------------------------------------------------

@Composable
private fun Sources(state: HealthUiState) {
    val shown = state.parts.filter { it.state != SourceState.NOT_AVAILABLE }
    val capability = state.capabilitySources.filter {
        it.state != SourceState.NOT_AVAILABLE && it.kind != CapabilitySourceKind.SECURITY_EVENTS
    }
    if (shown.isEmpty() && capability.isEmpty()) return
    Column(verticalArrangement = Arrangement.spacedBy(NjMastTheme.spacing.s)) {
        NjSectionLabel(title = stringResource(R.string.monitoring_sources))
        NjGroupedList(items = shown.map { SourceRow.Part(it) } + capability.map { SourceRow.Capability(it) }) { row ->
            when (row) {
                is SourceRow.Part -> NjRow(
                    title = stringResource(row.ui.part.titleRes()),
                    sub = stringResource(row.ui.part.subRes(state.modemLogsEncrypted)),
                    lead = { NjRowLead(row.ui.part.icon()) },
                    end = stringResource(row.ui.state.sourceWordRes()),
                )
                is SourceRow.Capability -> NjRow(
                    title = stringResource(row.ui.kind.titleRes()),
                    sub = stringResource(row.ui.kind.subRes()),
                    lead = { NjRowLead(row.ui.kind.icon()) },
                    end = stringResource(row.ui.state.sourceWordRes()),
                )
            }
        }
    }
}

private sealed interface SourceRow {
    data class Part(val ui: PartUi) : SourceRow
    data class Capability(val ui: CapabilitySourceUi) : SourceRow
}

// ---- Coverage ----------------------------------------------------------------------------------

@Composable
private fun CoverageBlock(state: HealthUiState) {
    val coverage = state.coverage
    val spacing = NjMastTheme.spacing
    val aside = coverage?.seenPercent?.let { stringResource(R.string.monitoring_coverage_aside, percentText(it)) }
        ?: stringResource(R.string.monitoring_coverage_aside_unknown)
    Column(verticalArrangement = Arrangement.spacedBy(spacing.s)) {
        NjSectionLabel(title = stringResource(R.string.monitoring_coverage), aside = aside)
        if (coverage == null) {
            NjEmptyLine(text = stringResource(R.string.coverage_none), icon = "history")
        } else {
            CoverageBars(days = coverage.days)
            CoverageSummary(coverage, state)
        }
    }
}

/** The gaps of a range: how many, how long in total, and the longest one with its cause. */
internal data class GapSummary(val count: Int, val totalMs: Long, val longest: CoverageSpanUi?)

/** The summary of the blind spans of [coverage]. Gaps under the minimum are already merged into their day. */
internal fun gapSummary(coverage: CoverageUi): GapSummary {
    val spans = coverage.days.flatMap { it.spans }.filter { it.kind == CoverageKind.BLIND }
    return GapSummary(
        count = spans.size,
        totalMs = spans.sumOf { it.endMs - it.startMs },
        longest = spans.maxByOrNull { it.endMs - it.startMs },
    )
}

@Composable
private fun CoverageSummary(coverage: CoverageUi, state: HealthUiState) {
    val colors = NjMastTheme.colors
    val summary = gapSummary(coverage)
    val line = if (summary.count == 0 || summary.longest == null) {
        AnnotatedString(stringResource(R.string.coverage_summary_none))
    } else {
        val longest = summary.longest
        val head = pluralStringResource(R.plurals.coverage_summary_gaps, summary.count, summary.count)
        val tail = stringResource(
            R.string.coverage_summary_rest,
            durationText(summary.totalMs),
            durationText(longest.endMs - longest.startMs),
            weekdayText(longest.startMs, state.zone),
            stringResource(longest.cause.causeRes()),
        )
        buildAnnotatedString {
            withStyle(SpanStyle(color = colors.text1, fontWeight = FontWeight.Medium)) { append(head) }
            append(tail)
        }
    }
    Text(text = line, style = NjMastTheme.type.rowSub, color = colors.text2)
}

private fun BlindCause?.causeRes(): Int = when (this) {
    BlindCause.BOOT_GAP -> R.string.coverage_why_boot_gap
    BlindCause.MODEM_RESTART -> R.string.coverage_why_modem_restart
    BlindCause.UNKNOWN, null -> R.string.coverage_why_unknown
}

// ---- Modem and cost ----------------------------------------------------------------------------

@Composable
private fun ModemGroup(state: HealthUiState, actions: MonitoringActions, contributions: List<UiContributionEntry>) {
    val restarts = state.restartsThisWeek
    val latest = restarts?.firstOrNull()
    val sub = when {
        restarts == null -> stringResource(R.string.modem_restarts_not_known)
        latest == null -> stringResource(R.string.modem_restarts_none)
        else -> stringResource(R.string.modem_restarts_latest, weekdayTime(latest.atMs, state.zone))
    }
    Column(verticalArrangement = Arrangement.spacedBy(NjMastTheme.spacing.s)) {
        NjSectionLabel(title = stringResource(R.string.monitoring_modem))
        NjGroupedList(items = listOf(ModemRow.RESTARTS)) { row ->
            when (row) {
                ModemRow.RESTARTS -> NjRow(
                    title = stringResource(R.string.modem_restarts),
                    sub = sub,
                    lead = { NjRowLead("restart_alt") },
                    end = restarts?.let { pluralStringResource(R.plurals.modem_restarts_count, it.size, it.size) },
                    showChevron = restarts != null,
                    onClick = if (restarts != null) actions.onOpenRestarts else null,
                )
            }
        }
        UiContributionSlot(slotId = HEALTH_BELOW_SIM_SLOT, contributions = contributions)
    }
}

private enum class ModemRow { RESTARTS }

/**
 * The OEM features: what each OEM source adds and whether it is active. A feature that needs a part that
 * is not set up reads Off in a neutral tone. It is never a fault.
 */
@Composable
private fun OemFeatures(state: HealthUiState, actions: MonitoringActions) {
    val security = state.capabilitySources.firstOrNull { it.kind == CapabilitySourceKind.SECURITY_EVENTS }
    val showSecurity = security != null && security.state != SourceState.NOT_AVAILABLE
    val showFake = state.fakeBaseStations != null || state.access.lsposed != null
    if (!showSecurity && !showFake) return
    val hookActive = state.access.lsposed == LsposedRowState.ACTIVE
    val fake = state.fakeBaseStations
    Column(verticalArrangement = Arrangement.spacedBy(NjMastTheme.spacing.s)) {
        NjSectionLabel(title = stringResource(R.string.monitoring_oem_features), aside = state.oemName)
        NjGroupedList(items = listOfNotNull(OemRow.FAKE_CELLS.takeIf { showFake }, OemRow.SECURITY_EVENTS.takeIf { showSecurity })) { row ->
            when (row) {
                OemRow.FAKE_CELLS -> {
                    val latest = fake?.latestMs
                    NjRow(
                        title = stringResource(R.string.fake_base_stations),
                        sub = if (latest == null) {
                            stringResource(R.string.fake_base_stations_sub)
                        } else {
                            stringResource(R.string.fake_base_stations_sub_latest, weekdayTime(latest, state.zone))
                        },
                        lead = { NjRowLead("cell_tower") },
                        end = if (hookActive) fake?.count?.toString() ?: stringResource(R.string.oem_state_active) else stringResource(R.string.oem_state_off),
                        showChevron = latest != null,
                        onClick = latest?.let { at ->
                            {
                                val day = Instant.ofEpochMilli(at).atZone(state.zone).toLocalDate()
                                actions.onNavigate(Route.Timeline(day = day.toString(), range = RouteRanges.DAY))
                            }
                        },
                    )
                }
                OemRow.SECURITY_EVENTS -> NjRow(
                    title = stringResource(CapabilitySourceKind.SECURITY_EVENTS.titleRes()),
                    sub = stringResource(CapabilitySourceKind.SECURITY_EVENTS.subRes()),
                    lead = { NjRowLead(CapabilitySourceKind.SECURITY_EVENTS.icon()) },
                    end = stringResource(
                        if (security?.state == SourceState.LIVE) R.string.oem_state_active else R.string.oem_state_off,
                    ),
                )
            }
        }
    }
}

private enum class OemRow { FAKE_CELLS, SECURITY_EVENTS }

@Composable
private fun CostGroup(state: HealthUiState) {
    val context = LocalContext.current
    val battery = state.batteryPercentPerDay?.let { stringResource(R.string.cost_battery_value, batteryText(it)) }
        ?: stringResource(R.string.cost_not_known)
    val rows = listOfNotNull<@Composable () -> Unit>(
        {
            NjRow(
                title = stringResource(R.string.cost_battery),
                sub = stringResource(R.string.cost_battery_sub),
                lead = { NjRowLead("battery_5_bar") },
                end = battery,
            )
        },
        state.storageBytes?.let { bytes ->
            @Composable {
                NjRow(
                    title = stringResource(R.string.cost_storage),
                    sub = stringResource(R.string.cost_storage_sub),
                    lead = { NjRowLead("database") },
                    end = Formatter.formatShortFileSize(context, bytes),
                )
            }
        },
    )
    Column(verticalArrangement = Arrangement.spacedBy(NjMastTheme.spacing.s)) {
        NjSectionLabel(title = stringResource(R.string.monitoring_cost))
        NjGroupedList(items = rows) { it() }
    }
}

// ---- Not on this phone, limits -----------------------------------------------------------------

/** One line of the "Not on this phone" group. */
internal sealed interface NotHereItem {
    data class Part(val part: MonitoringPart) : NotHereItem

    data class Capability(val kind: CapabilitySourceKind) : NotHereItem

    data class Refusal(val textRes: Int) : NotHereItem
}

/** The items of the group: parts that cannot run here, then each refused modem request in plain words. */
internal fun notHereItems(state: HealthUiState): List<NotHereItem> =
    state.parts.filter { it.state == SourceState.NOT_AVAILABLE }.map { NotHereItem.Part(it.part) } +
        state.capabilitySources.filter { it.state == SourceState.NOT_AVAILABLE }.map { NotHereItem.Capability(it.kind) } +
        modemRefusalTextRes(state.modemRefusals).map { NotHereItem.Refusal(it) }

@Composable
private fun NotOnThisPhone(state: HealthUiState) {
    val items = notHereItems(state)
    if (items.isEmpty()) return
    var expanded by rememberSaveable { mutableStateOf(false) }
    NjDisclosure(
        summary = stringResource(R.string.not_here_summary, items.size),
        expanded = expanded,
        onExpandedChange = { expanded = it },
        lead = { NjRowLead("do_not_disturb_on") },
    ) {
        items.forEach { item ->
            when (item) {
                is NotHereItem.Part -> NjRow(
                    title = stringResource(item.part.titleRes()),
                    sub = stringResource(R.string.part_sub_not_available),
                    lead = { NjRowLead(item.part.icon()) },
                )
                is NotHereItem.Capability -> NjRow(
                    title = stringResource(item.kind.titleRes()),
                    sub = stringResource(R.string.part_sub_not_available),
                    lead = { NjRowLead(item.kind.icon()) },
                )
                is NotHereItem.Refusal -> NjRow(title = stringResource(item.textRes))
            }
        }
    }
}
