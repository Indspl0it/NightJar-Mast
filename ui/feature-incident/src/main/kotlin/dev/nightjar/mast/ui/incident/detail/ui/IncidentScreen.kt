package dev.nightjar.mast.ui.incident.detail.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.res.stringResource
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.nightjar.mast.core.api.model.detection.Verdict
import dev.nightjar.mast.core.api.nav.Route
import dev.nightjar.mast.core.api.read.CheckKind
import dev.nightjar.mast.core.api.ui.FeatureNavigator
import dev.nightjar.mast.ui.design.component.kit.NjButton
import dev.nightjar.mast.ui.design.component.kit.NjButtonStyle
import dev.nightjar.mast.ui.design.component.kit.NjCard
import dev.nightjar.mast.ui.design.component.kit.NjEmptyLine
import dev.nightjar.mast.ui.design.component.kit.NjGroupedList
import dev.nightjar.mast.ui.design.component.kit.NjHeaderCard
import dev.nightjar.mast.ui.design.component.kit.NjRow
import dev.nightjar.mast.ui.design.component.kit.NjRowLead
import dev.nightjar.mast.ui.design.component.kit.NjSectionLabel
import dev.nightjar.mast.ui.design.component.kit.NjTag
import dev.nightjar.mast.ui.design.component.kit.NjTopBar
import dev.nightjar.mast.ui.design.component.verdict.CaveatList
import dev.nightjar.mast.ui.design.component.verdict.ReasonRow
import dev.nightjar.mast.ui.design.component.verdict.Strength
import dev.nightjar.mast.ui.design.theme.NjMastTheme
import dev.nightjar.mast.ui.incident.R
import dev.nightjar.mast.ui.incident.detail.vm.IncidentUiState
import dev.nightjar.mast.ui.incident.detail.vm.IncidentViewModel
import dev.nightjar.mast.ui.incident.detail.vm.ReasonStrength
import dev.nightjar.mast.ui.incident.detail.vm.SaveState
import dev.nightjar.mast.ui.incident.port.IncidentPrimaryAction
import java.time.Instant

/** Every user action of the incident screen. */
class IncidentActions(
    val onBack: () -> Unit,
    val onNavigate: (Route) -> Unit,
    val onMarkFalseAlarm: () -> Unit,
    val onMarkUntrusted: () -> Unit,
    val onClearUntrusted: () -> Unit,
)

/** The incident screen, wired to its view model. */
@Composable
fun IncidentRoute(route: Route.Incident, navigator: FeatureNavigator) {
    val vm: IncidentViewModel = hiltViewModel()
    LaunchedEffect(route.incidentId) { vm.load(route.incidentId) }
    val state by vm.uiState.collectAsStateWithLifecycle()
    IncidentScreen(
        state = state,
        actions = IncidentActions(
            onBack = navigator::back,
            onNavigate = navigator::navigate,
            onMarkFalseAlarm = vm::markFalseAlarm,
            onMarkUntrusted = vm::markUntrusted,
            onClearUntrusted = vm::clearUntrusted,
        ),
    )
}

/**
 * The incident screen: one header card with the verdict, what happened, the network around it,
 * the signals, the harmless causes, the cell, the actions, and the technical details in one
 * disclosure. The header badge is the one severity mark of the screen. A chart may carry one more.
 *
 * @param technicalExpanded the first state of the technical details section.
 */
@Composable
fun IncidentScreen(
    state: IncidentUiState,
    actions: IncidentActions,
    modifier: Modifier = Modifier,
    technicalExpanded: Boolean = false,
) {
    Column(modifier.fillMaxSize().background(NjMastTheme.colors.bg)) {
        NjTopBar(title = stringResource(R.string.incident_title), onBack = actions.onBack)
        when (state) {
            IncidentUiState.Loading -> Message(R.string.incident_loading)
            IncidentUiState.Unavailable -> Message(R.string.incident_unavailable)
            IncidentUiState.NotFound -> Message(R.string.incident_not_found)
            is IncidentUiState.Ready -> ReadyContent(state, actions, technicalExpanded)
        }
    }
}

@Composable
private fun Message(title: Int) {
    Column(Modifier.fillMaxWidth().padding(NjMastTheme.spacing.screenSide)) {
        NjCard {
            NjRow(title = stringResource(title), sub = null, lead = { NjRowLead("info") })
        }
    }
}

@Composable
private fun ReadyContent(state: IncidentUiState.Ready, actions: IncidentActions, technicalExpanded: Boolean) {
    val detail = state.detail
    val spacing = NjMastTheme.spacing
    var expanded by rememberSaveable { mutableStateOf(technicalExpanded) }
    Column(
        Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(horizontal = spacing.screenSide),
        verticalArrangement = Arrangement.spacedBy(spacing.l),
    ) {
        Header(state)
        WhatHappened(state)
        NetworkSection(state)
        Signals(state)
        WhyBox(state)
        CaveatList(items = stringArrayResource(harmlessRes(detail.type, detail.verdict, detail.simSetting)))
        SimSettingAdvice(state)
        CellSection(state, actions)
        Actions(state, actions)
        TechnicalDetails(state, expanded) { expanded = it }
    }
}

@Composable
private fun stringArrayResource(id: Int): List<String> {
    val resources = LocalContext.current.resources
    return resources.getStringArray(id).toList()
}

@Composable
private fun Header(state: IncidentUiState.Ready) {
    val detail = state.detail
    val context = LocalContext.current
    val kind = stringResource(kindRes(detail.type, detail.verdict, detail.simSetting))
    val first = detail.simIndex?.let { stringResource(R.string.incident_header_sim, it + 1, kind) }
        ?: stringResource(R.string.incident_header_device, kind)
    NjHeaderCard(
        title = stringResource(detail.verdict.wordRes()),
        icon = detail.verdict.icon(),
        tone = detail.verdict.tone(),
        subLines = listOf(
            first,
            rangeLabel(context, detail.startMs, detail.endMs, detail.open, state.nowMs, state.zone),
        ),
    )
}

/**
 * The advice of a SIM setting incident: the SIM sends its identity in clear, so only the carrier can
 * fix it. No cell action applies. Other incidents show nothing here.
 */
@Composable
private fun SimSettingAdvice(state: IncidentUiState.Ready) {
    if (!state.detail.simSetting) return
    val colors = NjMastTheme.colors
    val spacing = NjMastTheme.spacing
    Row(
        Modifier.fillMaxWidth().background(colors.surface1, NjMastTheme.shapes.card).padding(spacing.m),
        horizontalArrangement = Arrangement.spacedBy(spacing.s),
    ) {
        NjRowLead("sim_card")
        Column(verticalArrangement = Arrangement.spacedBy(spacing.xs)) {
            Text(
                stringResource(R.string.incident_suci_clear_action_title),
                style = NjMastTheme.type.rowTitle,
                color = colors.text1,
            )
            Text(
                stringResource(R.string.incident_suci_clear_action_body),
                style = NjMastTheme.type.rowSub,
                color = colors.text2,
            )
        }
    }
}

@Composable
private fun WhyBox(state: IncidentUiState.Ready) {
    val detail = state.detail
    val noStrong = detail.reasons.none { it.strength == ReasonStrength.STRONG }
    // The verdict header says Info, so Info has no box. A likely attack has none either. A worth a look
    // incident with a strong signal has nothing honest to say here.
    if (detail.verdict != Verdict.WORTH_A_LOOK || !noStrong) return
    val body = buildList {
        add(stringResource(R.string.incident_why_no_strong))
        if (detail.change == null) add(stringResource(R.string.incident_why_no_change))
    }.joinToString(" ")
    val colors = NjMastTheme.colors
    val spacing = NjMastTheme.spacing
    Row(
        Modifier.fillMaxWidth().background(colors.surface1, NjMastTheme.shapes.card).padding(spacing.m),
        horizontalArrangement = Arrangement.spacedBy(spacing.s),
    ) {
        NjRowLead("info")
        Column(verticalArrangement = Arrangement.spacedBy(spacing.xs)) {
            Text(
                stringResource(R.string.incident_why_worth_title),
                style = NjMastTheme.type.rowTitle,
                color = colors.text1,
            )
            Text(body, style = NjMastTheme.type.rowSub, color = colors.text2)
        }
    }
}

@Composable
private fun Signals(state: IncidentUiState.Ready) {
    val reasons = state.detail.reasons
    if (reasons.isEmpty()) return
    val resources = LocalResources.current
    Column(verticalArrangement = Arrangement.spacedBy(NjMastTheme.spacing.s)) {
        NjSectionLabel(title = stringResource(R.string.incident_signals))
        Column {
            reasons.forEachIndexed { index, reason ->
                ReasonRow(
                    title = reason.text,
                    sub = neighbourDetail(LocalContext.current, reason.reason, reason.cellId, reason.net)
                        ?: reason.atMs?.let { resources.getString(R.string.incident_signal_seen, clockLabel(it, state.zone)) },
                    strength = when (reason.strength) {
                        ReasonStrength.STRONG -> Strength.Strong
                        ReasonStrength.MEDIUM -> Strength.Medium
                        ReasonStrength.WEAK -> Strength.Weak
                    },
                    divider = index != reasons.lastIndex,
                )
            }
        }
    }
}

@Composable
private fun CellSection(state: IncidentUiState.Ready, actions: IncidentActions) {
    val cell = state.detail.cell ?: return
    CellBlock(
        cell = cell,
        untrusted = state.cellUntrusted,
        onOpenCell = { actions.onNavigate(Route.Cell(cell.cellKey)) },
        onShowOnMap = {
            actions.onNavigate(Route.Map(focusCellKey = cell.cellKey, focusIncidentId = state.detail.id))
        },
    )
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun Actions(state: IncidentUiState.Ready, actions: IncidentActions) {
    val detail = state.detail
    val spacing = NjMastTheme.spacing
    Column(verticalArrangement = Arrangement.spacedBy(spacing.s)) {
        PrimaryAction(state, actions)
        FlowRow(horizontalArrangement = Arrangement.spacedBy(spacing.xs)) {
            FalseAlarm(state, actions)
            NjButton(
                text = stringResource(R.string.incident_show_timeline),
                onClick = {
                    val day = Instant.ofEpochMilli(detail.startMs).atZone(state.zone).toLocalDate().toString()
                    actions.onNavigate(Route.Timeline(day = day, incidentId = detail.id))
                },
                style = NjButtonStyle.Text,
            )
            NjButton(
                text = stringResource(R.string.incident_export),
                onClick = { actions.onNavigate(Route.ExportSheet(detail.id)) },
                style = NjButtonStyle.Text,
            )
        }
        val check = detail.checkKey?.let { CheckKind.fromKey(it) }
        if (detail.verdict == Verdict.WORTH_A_LOOK && check != null) {
            NjGroupedList(items = listOf(check)) { kind ->
                NjRow(
                    title = stringResource(R.string.incident_mute),
                    lead = { NjRowLead("notifications_off") },
                    showChevron = true,
                    onClick = { actions.onNavigate(Route.MuteSheet(kind)) },
                )
            }
        }
    }
}

@Composable
private fun FalseAlarm(state: IncidentUiState.Ready, actions: IncidentActions) {
    when {
        state.markedFalseAlarm -> NjTag(text = stringResource(R.string.incident_false_alarm_done))
        state.markSafe == SaveState.UNAVAILABLE -> Unit
        else -> NjButton(
            text = stringResource(R.string.incident_false_alarm),
            onClick = actions.onMarkFalseAlarm,
            style = NjButtonStyle.Text,
            enabled = state.markSafe != SaveState.SAVING,
        )
    }
    if (state.markSafe == SaveState.FAILED) NjEmptyLine(text = stringResource(R.string.incident_false_alarm_failed))
}

@Composable
private fun PrimaryAction(state: IncidentUiState.Ready, actions: IncidentActions) {
    val detail = state.detail
    val primary = detail.primary ?: return
    val sim = detail.actionSimIndex
    when (primary.featureId) {
        IncidentPrimaryAction.LOCKDOWN_FEATURE -> NjButton(
            text = primary.label ?: sim?.let { stringResource(R.string.incident_action_lockdown_sim, it + 1) }
                ?: stringResource(R.string.incident_action_lockdown_all),
            onClick = { actions.onNavigate(Route.LockdownSheet(sim)) },
            modifier = Modifier.fillMaxWidth(),
            icon = "lock",
        )
        IncidentPrimaryAction.MARK_UNTRUSTED_FEATURE -> MarkUntrusted(state, actions, primary.label)
        else -> primary.label?.let { label ->
            NjButton(
                text = label,
                onClick = { actions.onNavigate(Route.ShieldSheet(primary.featureId, sim)) },
                modifier = Modifier.fillMaxWidth(),
            )
        }
    }
}

/** "Mark untrusted" marks the cell of the incident. It has no cell to mark without a cell ID, so it is hidden then. */
@Composable
private fun MarkUntrusted(state: IncidentUiState.Ready, actions: IncidentActions, label: String?) {
    if (state.detail.cell == null || state.trust == SaveState.UNAVAILABLE) return
    val saving = state.trust == SaveState.SAVING
    Column(verticalArrangement = Arrangement.spacedBy(NjMastTheme.spacing.xs)) {
        if (state.cellUntrusted) {
            NjButton(
                text = stringResource(R.string.incident_action_clear_untrusted),
                onClick = actions.onClearUntrusted,
                modifier = Modifier.fillMaxWidth(),
                style = NjButtonStyle.Tonal,
                icon = "close",
                enabled = !saving,
            )
        } else {
            NjButton(
                text = label ?: stringResource(R.string.incident_action_mark_untrusted),
                onClick = actions.onMarkUntrusted,
                modifier = Modifier.fillMaxWidth(),
                icon = "block",
                enabled = !saving,
            )
        }
        if (state.trust == SaveState.FAILED) NjEmptyLine(text = stringResource(R.string.incident_untrusted_failed))
    }
}
