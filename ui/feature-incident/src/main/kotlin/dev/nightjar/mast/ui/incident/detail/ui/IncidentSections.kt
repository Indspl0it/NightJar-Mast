package dev.nightjar.mast.ui.incident.detail.ui

import android.content.Context
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import dev.nightjar.mast.core.api.model.detection.Verdict
import dev.nightjar.mast.core.api.read.TowerTrust
import dev.nightjar.mast.ui.design.chart.core.ChartLegend
import dev.nightjar.mast.ui.design.chart.core.ChartMarkLevel
import dev.nightjar.mast.ui.design.chart.core.ChartSpan
import dev.nightjar.mast.ui.design.chart.core.LegendItem
import dev.nightjar.mast.ui.design.chart.core.LegendSwatch
import dev.nightjar.mast.ui.design.chart.core.SpanState
import dev.nightjar.mast.ui.design.chart.core.incidentMarkSwatch
import dev.nightjar.mast.ui.design.chart.incident.MessageSequence
import dev.nightjar.mast.ui.design.chart.incident.SequenceChartData
import dev.nightjar.mast.ui.design.chart.incident.SequenceDirection
import dev.nightjar.mast.ui.design.chart.incident.SequenceEntry
import dev.nightjar.mast.ui.design.chart.incident.SequenceParty
import dev.nightjar.mast.ui.design.chart.incident.WindowChange
import dev.nightjar.mast.ui.design.chart.incident.WindowLadder
import dev.nightjar.mast.ui.design.chart.incident.WindowLadderData
import dev.nightjar.mast.ui.design.chart.incident.WindowMark
import dev.nightjar.mast.ui.design.chart.time.RateBins
import dev.nightjar.mast.ui.design.chart.time.RateBinsData
import dev.nightjar.mast.ui.design.chart.tower.MiniMap
import dev.nightjar.mast.ui.design.chart.tower.MiniMapCentre
import dev.nightjar.mast.ui.design.chart.tower.MiniMapData
import dev.nightjar.mast.ui.design.component.evidence.EvidenceHeader
import dev.nightjar.mast.ui.design.component.evidence.EvidenceLine
import dev.nightjar.mast.ui.design.component.evidence.IncidentChain
import dev.nightjar.mast.ui.design.component.evidence.IncidentStep
import dev.nightjar.mast.ui.design.component.evidence.IncidentStepKind
import dev.nightjar.mast.ui.design.component.kit.NjButton
import dev.nightjar.mast.ui.design.component.kit.NjButtonStyle
import dev.nightjar.mast.ui.design.component.kit.NjDisclosure
import dev.nightjar.mast.ui.design.component.kit.NjEmptyLine
import dev.nightjar.mast.ui.design.component.kit.NjKeyValue
import dev.nightjar.mast.ui.design.component.kit.NjKeyValueGroup
import dev.nightjar.mast.ui.design.component.kit.NjNetTypeChip
import dev.nightjar.mast.ui.design.component.kit.NjRowLead
import dev.nightjar.mast.ui.design.component.kit.NjSectionLabel
import dev.nightjar.mast.ui.design.component.kit.NjTag
import dev.nightjar.mast.ui.design.theme.NjMastTheme
import dev.nightjar.mast.ui.incident.R
import dev.nightjar.mast.ui.incident.detail.vm.EventSource
import dev.nightjar.mast.ui.incident.detail.vm.IncidentCell
import dev.nightjar.mast.ui.incident.detail.vm.IncidentDetail
import dev.nightjar.mast.ui.incident.detail.vm.IncidentUiState
import dev.nightjar.mast.ui.incident.detail.vm.MessageWay
import dev.nightjar.mast.ui.incident.detail.vm.RateHistory
import dev.nightjar.mast.ui.incident.detail.vm.RawEvent
import dev.nightjar.mast.ui.incident.detail.vm.StepItem
import dev.nightjar.mast.ui.incident.detail.vm.StepKind
import java.time.Instant
import java.time.ZoneId
import nightjar.contract.v1.NetType
import java.time.format.TextStyle

/** The chart mark level of a verdict, or null for a note: a note carries no severity. */
private fun Verdict.markLevel(): ChartMarkLevel? = when (this) {
    Verdict.LIKELY_ATTACK -> ChartMarkLevel.Bad
    Verdict.WORTH_A_LOOK -> ChartMarkLevel.Warn
    Verdict.INFO -> null
}

/** "What happened": the numbered steps of the incident, one line each. */
@Composable
internal fun WhatHappened(state: IncidentUiState.Ready) {
    val steps = state.detail.steps
    if (steps.isEmpty()) return
    val context = LocalContext.current
    val items = remember(steps, state.zone) { steps.mapNotNull { stepOf(context, it, state.zone) } }
    if (items.isEmpty()) return
    Column(verticalArrangement = Arrangement.spacedBy(NjMastTheme.spacing.s)) {
        NjSectionLabel(title = stringResource(R.string.incident_what_happened))
        IncidentChain(steps = items)
    }
}

/** The reasons about an empty neighbour list. They show the cell ID and the SIBs that are empty. */
private val NEIGHBOUR_LIST_REASONS = setOf("no_neighbours", "sib_no_neighbours")

/** The system information blocks that hold the neighbour list of [net], or null when the network type has none. */
internal fun neighbourSibRes(net: NetType?): Int? = when (net) {
    NetType.NET_TYPE_LTE -> R.string.incident_sib_lte
    NetType.NET_TYPE_NR_SA, NetType.NET_TYPE_NR_NSA, NetType.NET_TYPE_NTN_NR -> R.string.incident_sib_nr
    NetType.NET_TYPE_UMTS -> R.string.incident_sib_umts
    NetType.NET_TYPE_GSM -> R.string.incident_sib_gsm
    else -> null
}

/** "CID 123 · SIB4/5 empty" for an empty neighbour list, or null when the reason or the data does not fit. */
internal fun neighbourDetail(context: Context, reason: String?, cellId: Long?, net: NetType?): String? {
    if (reason !in NEIGHBOUR_LIST_REASONS || cellId == null) return null
    val sib = neighbourSibRes(net)?.let { context.getString(it) }
    return if (sib == null) {
        context.getString(R.string.incident_cid, cellId.toString())
    } else {
        context.getString(R.string.incident_neighbour_empty, cellId.toString(), sib)
    }
}

internal fun stepOf(context: Context, step: StepItem, zone: ZoneId): IncidentStep? {
    val time = clockLabel(step.atMs, zone)
    return when (step.kind) {
        StepKind.EVENT, StepKind.FLAGGED -> IncidentStep(
            time = time,
            title = step.text ?: return null,
            detail = neighbourDetail(context, step.reason, step.cellId, step.net)
                ?: step.cellId?.let { context.getString(R.string.incident_step_cell, it.toString()) },
            kind = if (step.kind == StepKind.FLAGGED) IncidentStepKind.Incident else IncidentStepKind.Event,
        )
        StepKind.CHANGE -> IncidentStep(
            time = time,
            title = step.featureName?.let { context.getString(R.string.incident_step_change, it) }
                ?: context.getString(R.string.incident_step_change_unnamed),
            detail = step.revertedMs?.let {
                context.getString(R.string.incident_step_change_restored, time, clockLabel(it, zone))
            } ?: context.getString(R.string.incident_step_change_applied, time),
            kind = IncidentStepKind.Change,
        )
        StepKind.RETURN -> IncidentStep(
            time = time,
            title = context.getString(R.string.incident_step_return, step.net?.toChart()?.label() ?: return null),
            kind = IncidentStepKind.Event,
        )
    }
}

/**
 * The network around the incident. An identity request incident shows the request rate of 7 days.
 * Every other incident shows the network type ladder. With no history the section says so.
 */
@Composable
internal fun NetworkSection(state: IncidentUiState.Ready) {
    val detail = state.detail
    val rate = detail.rate
    if (rate != null) {
        RateSection(detail, rate, state.zone)
        return
    }
    if (detail.network.isEmpty()) {
        NjEmptyLine(text = stringResource(R.string.incident_network_not_visible), icon = "visibility_off")
        return
    }
    LadderSection(state)
}

@Composable
private fun LadderSection(state: IncidentUiState.Ready) {
    val detail = state.detail
    val zone = state.zone
    val level = detail.verdict.markLevel()
    val changeLabel = detail.change?.featureName ?: stringResource(R.string.incident_legend_change)
    val data = remember(detail, zone, changeLabel) {
        val start = minOf(detail.network.minOf { it.startMs }, detail.startMs)
        val end = maxOf(detail.network.maxOf { it.endMs }, detail.endMs, start + 1)
        WindowLadderData(
            startMillis = start,
            endMillis = end,
            zone = zone,
            spans = detail.network.map { span ->
                val type = span.netType.toChart()
                ChartSpan(span.startMs, span.endMs, if (type != null) SpanState.Known(type) else SpanState.Unknown)
            },
            notEncrypted = detail.notEncrypted,
            change = detail.change?.let { WindowChange(it.atMs, changeLabel) },
            mark = level?.let { WindowMark(detail.startMs, it) },
        )
    }
    val colors = NjMastTheme.colors
    val notEncrypted = stringResource(R.string.incident_legend_not_encrypted)
    val change = stringResource(R.string.incident_legend_change)
    val hatched = stringResource(R.string.incident_legend_hatched)
    val incident = stringResource(R.string.incident_legend_incident)
    val mark = level?.let { incidentMarkSwatch(it) }
    val legend = remember(detail, colors, notEncrypted, change, hatched, incident, mark) {
        buildList {
            mark?.let { add(LegendItem(incident, it)) }
            if (detail.notEncrypted.isNotEmpty()) add(LegendItem(notEncrypted, LegendSwatch.Dashes(colors.text2)))
            if (detail.change != null) add(LegendItem(change, LegendSwatch.Tick(colors.primary)))
            if (hasGap(data)) add(LegendItem(hatched, LegendSwatch.Hatched))
        }
    }
    val aside = detail.simIndex?.let {
        stringResource(
            R.string.incident_network_aside_sim,
            it + 1,
            clockLabel(data.startMillis, zone),
            clockLabel(data.endMillis, zone),
        )
    } ?: stringResource(
        R.string.incident_network_aside_device,
        clockLabel(data.startMillis, zone),
        clockLabel(data.endMillis, zone),
    )
    Column(verticalArrangement = Arrangement.spacedBy(NjMastTheme.spacing.s)) {
        NjSectionLabel(title = stringResource(R.string.incident_network), aside = aside)
        WindowLadder(data, Modifier.fillMaxWidth())
        if (legend.isNotEmpty()) ChartLegend(legend)
    }
}

/** True when the spans leave part of the window uncovered. */
private fun hasGap(data: WindowLadderData): Boolean {
    var covered = data.startMillis
    for (span in data.spans.sortedBy { it.startMillis }) {
        if (span.startMillis > covered || span.state is SpanState.Unknown) return true
        covered = maxOf(covered, span.endMillis)
    }
    return covered < data.endMillis
}

@Composable
private fun RateSection(detail: IncidentDetail, rate: RateHistory, zone: ZoneId) {
    val locale = LocalConfiguration.current.locales[0]
    val level = detail.verdict.markLevel()
    val data = remember(rate, level, zone) {
        RateBinsData(
            dayLabels = rate.dayStartsMs.map {
                Instant.ofEpochMilli(it).atZone(zone).dayOfWeek.getDisplayName(TextStyle.SHORT, locale)
            },
            counts = rate.counts,
            usualLow = rate.usualLow,
            usualHigh = rate.usualHigh,
            incidents = rate.counts.indices.map { if (it == rate.incidentBin) level else null },
        )
    }
    val colors = NjMastTheme.colors
    val binLabel = stringResource(R.string.incident_legend_rate_bin)
    val usualLabel = stringResource(R.string.incident_legend_rate_usual)
    val incident = stringResource(R.string.incident_legend_incident)
    val mark = level?.let { incidentMarkSwatch(it) }
    val legend = remember(colors, mark, binLabel, usualLabel, incident) {
        buildList {
            add(LegendItem(binLabel, LegendSwatch.Fill(colors.text2)))
            add(LegendItem(usualLabel, LegendSwatch.Fill(colors.surface3)))
            mark?.let { add(LegendItem(incident, it)) }
        }
    }
    Column(verticalArrangement = Arrangement.spacedBy(NjMastTheme.spacing.s)) {
        NjSectionLabel(
            title = stringResource(R.string.incident_identity_requests),
            aside = detail.simIndex?.let { stringResource(R.string.incident_identity_aside, it + 1) },
        )
        RateBins(data, Modifier.fillMaxWidth())
        ChartLegend(legend)
    }
}

/** The cell of the incident: a map preview, its name with trust and network chips, and "Show on map". */
@Composable
internal fun CellBlock(cell: IncidentCell, untrusted: Boolean, onOpenCell: () -> Unit, onShowOnMap: () -> Unit) {
    val spacing = NjMastTheme.spacing
    val colors = NjMastTheme.colors
    val type = NjMastTheme.type
    val hasPosition = cell.latitude != null && cell.longitude != null
    Column(verticalArrangement = Arrangement.spacedBy(spacing.s)) {
        NjSectionLabel(
            title = stringResource(R.string.incident_cell),
            linkLabel = stringResource(R.string.incident_open_cell),
            onLink = onOpenCell,
        )
        if (hasPosition) {
            val estimate = cell.uncertaintyM?.toDouble()
            val centre = when {
                untrusted -> MiniMapCentre.Untrusted
                cell.trust == TowerTrust.TRUSTED -> MiniMapCentre.Known
                else -> MiniMapCentre.New
            }
            MiniMap(
                MiniMapData(
                    viewWidthMetres = ((estimate ?: DEFAULT_VIEW_M) * VIEW_FACTOR).coerceAtLeast(MIN_VIEW_M),
                    estimateRadiusMetres = estimate,
                    centre = centre,
                    network = cell.netType?.toChart(),
                ),
                Modifier.fillMaxWidth(),
            )
        } else {
            NjEmptyLine(text = stringResource(R.string.incident_cell_position_unknown), icon = "visibility_off")
        }
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(spacing.xs)) {
                Row(horizontalArrangement = Arrangement.spacedBy(spacing.s), verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        stringResource(R.string.incident_cell_name, cell.cellId.toString()),
                        style = type.mono.copy(fontWeight = FontWeight.SemiBold),
                        color = colors.text1,
                    )
                    when {
                        untrusted -> NjTag(stringResource(R.string.incident_cell_untrusted))
                        cell.trust == TowerTrust.NEW -> NjTag(stringResource(R.string.incident_cell_new))
                        cell.trust == TowerTrust.TRUSTED -> NjTag(stringResource(R.string.incident_cell_known))
                    }
                    cell.netType?.toChart()?.let { NjNetTypeChip(it) }
                }
                Text(cellFacts(cell), style = type.rowSub, color = colors.text3)
            }
            if (hasPosition) {
                NjButton(
                    text = stringResource(R.string.incident_show_on_map),
                    onClick = onShowOnMap,
                    style = NjButtonStyle.Secondary,
                    icon = "map",
                    compact = true,
                )
            }
        }
    }
}

@Composable
private fun cellFacts(cell: IncidentCell): String {
    val position = cell.uncertaintyM?.let {
        if (it >= METRES_PER_KM) {
            stringResource(R.string.incident_cell_position_km, String.format(LocalConfiguration.current.locales[0], "%.1f", it / KM_FLOAT))
        } else {
            stringResource(R.string.incident_cell_position_m, it)
        }
    }
    val arfcn = cell.arfcn?.let { stringResource(R.string.incident_cell_arfcn, it) }
    return listOfNotNull(position, arfcn).joinToString(" · ")
}

/**
 * The technical details disclosure: the message sequence, the raw event table and the identifiers
 * of the cell. Messages show types only. A phone with encrypted logs shows no message contents.
 */
@Composable
internal fun TechnicalDetails(state: IncidentUiState.Ready, expanded: Boolean, onExpandedChange: (Boolean) -> Unit) {
    val detail = state.detail
    NjDisclosure(
        summary = stringResource(R.string.incident_technical),
        expanded = expanded,
        onExpandedChange = onExpandedChange,
        lead = { NjRowLead("data_object") },
    ) {
        val technical = detail.technical
        val spacing = NjMastTheme.spacing
        Column(
            Modifier.fillMaxWidth().padding(vertical = spacing.s),
            verticalArrangement = Arrangement.spacedBy(spacing.l),
        ) {
            if (!technical.available) {
                NjEmptyLine(text = stringResource(R.string.incident_events_unavailable), icon = "receipt_long")
            } else if (technical.events.isEmpty()) {
                NjEmptyLine(text = stringResource(R.string.incident_events_none), icon = "receipt_long")
            }
            SequenceBlock(state)
            RawEvents(state)
            detail.cell?.let { CellIdentifiers(it, detail.startMs, state.zone) }
        }
    }
}

@Composable
private fun SequenceBlock(state: IncidentUiState.Ready) {
    val detail = state.detail
    val messages = detail.technical.sequence
    if (messages.isEmpty()) return
    val context = LocalContext.current
    val resources = LocalResources.current
    val zone = state.zone
    val data = remember(messages, detail.cell, detail.simIndex, zone) {
        SequenceChartData(
            phone = SequenceParty(
                resources.getString(R.string.incident_sequence_phone),
                detail.simIndex?.let { resources.getString(R.string.incident_sequence_phone_sim, it + 1) }
                    ?: resources.getString(R.string.incident_sequence_phone_device),
            ),
            cell = SequenceParty(
                resources.getString(R.string.incident_sequence_cell),
                detail.cell?.cellId?.toString() ?: resources.getString(R.string.incident_sequence_cell_unknown),
            ),
            messages = messages.map {
                SequenceEntry(
                    time = clockSeconds(it.atMs, zone),
                    direction = if (it.way == MessageWay.PHONE_TO_CELL) {
                        SequenceDirection.PhoneToCell
                    } else {
                        SequenceDirection.CellToPhone
                    },
                    name = eventLabel(context, it.type),
                    flagged = it.flagged,
                )
            },
        )
    }
    val first = clockSeconds(messages.first().atMs, zone)
    val last = clockSeconds(messages.last().atMs, zone)
    val sim = detail.simIndex?.let { resources.getString(R.string.incident_sequence_phone_sim, it + 1) }
        ?: resources.getString(R.string.incident_sequence_phone_device)
    Column(verticalArrangement = Arrangement.spacedBy(NjMastTheme.spacing.s)) {
        NjSectionLabel(
            title = stringResource(R.string.incident_sequence),
            aside = stringResource(R.string.incident_sequence_aside, sim, first, last),
        )
        MessageSequence(data, Modifier.fillMaxWidth())
        Text(
            listOf(
                stringResource(R.string.incident_sequence_legend_flagged),
                stringResource(R.string.incident_sequence_legend_types),
            ).joinToString(" · "),
            style = NjMastTheme.type.rowSub,
            color = NjMastTheme.colors.text3,
        )
    }
}

@Composable
private fun RawEvents(state: IncidentUiState.Ready) {
    val technical = state.detail.technical
    if (technical.events.isEmpty()) return
    val context = LocalContext.current
    Column(verticalArrangement = Arrangement.spacedBy(NjMastTheme.spacing.s)) {
        NjSectionLabel(
            title = stringResource(R.string.incident_raw_events),
            aside = pluralStringResource(R.plurals.incident_raw_rows, technical.events.size, technical.events.size),
        )
        Column {
            EvidenceHeader()
            technical.events.forEach { row ->
                val source = sourceLabel(context, row.source)
                EvidenceLine(
                    time = clockTenths(row.atMs, state.zone),
                    source = source,
                    directionLabel = source,
                    title = rowTitle(context, row),
                    meta = null,
                    highlighted = row.flagged,
                )
            }
        }
        if (technical.moreRows > 0) {
            Text(
                pluralStringResource(R.plurals.incident_raw_more, technical.moreRows, technical.moreRows),
                style = NjMastTheme.type.rowSub,
                color = NjMastTheme.colors.text3,
            )
        }
        Text(
            stringResource(R.string.incident_raw_legend),
            style = NjMastTheme.type.rowSub,
            color = NjMastTheme.colors.text3,
        )
    }
}

private fun rowTitle(context: Context, row: RawEvent): String {
    val label = eventLabel(context, row.type)
    return row.detail?.let { "$label · $it" } ?: label
}

@Composable
private fun CellIdentifiers(cell: IncidentCell, atMs: Long, zone: ZoneId) {
    val resources = LocalResources.current
    val plmn = if (cell.mcc != null && cell.mnc != null) "${cell.mcc}-${cell.mnc}" else null
    val band = cell.band?.let { band ->
        cell.netType?.toChart()?.let { resources.getString(R.string.incident_band_value, it.label(), band) } ?: band
    }
    Column(verticalArrangement = Arrangement.spacedBy(NjMastTheme.spacing.s)) {
        NjSectionLabel(title = stringResource(R.string.incident_cell_at, clockLabel(atMs, zone)))
        NjKeyValueGroup(
            rows = listOf(
                NjKeyValue(stringResource(R.string.incident_id_plmn), plmn, code = true),
                NjKeyValue(stringResource(R.string.incident_id_area), cell.area?.toString(), code = true),
                NjKeyValue(stringResource(R.string.incident_id_cell), cell.cellId.toString(), code = true),
                NjKeyValue(stringResource(R.string.incident_id_arfcn), cell.arfcn?.toString(), code = true),
                NjKeyValue(stringResource(R.string.incident_id_band), band),
            ),
        )
    }
}

/** The words of an event type. A type with no words shows its key with spaces. */
internal fun eventLabel(context: Context, type: String): String {
    val res = when (type) {
        "identity_requested" -> R.string.incident_event_identity_requested
        "security_mode_observed" -> R.string.incident_event_security_mode_observed
        "reject_received" -> R.string.incident_event_reject_received
        "redirect_observed" -> R.string.incident_event_redirect_observed
        "paging_observed" -> R.string.incident_event_paging_observed
        "location_request" -> R.string.incident_event_location_request
        "system_info_observed" -> R.string.incident_event_system_info_observed
        "network_time_observed" -> R.string.incident_event_network_time_observed
        "registration_state" -> R.string.incident_event_registration_state
        "nas_procedure_observed" -> R.string.incident_event_nas_procedure_observed
        "cell_observed" -> R.string.incident_event_cell_observed
        "net_type_changed" -> R.string.incident_event_net_type_changed
        "enforcement_event" -> R.string.incident_event_enforcement_event
        RawEvent.JOURNAL_APPLIED -> R.string.incident_event_journal_applied
        RawEvent.JOURNAL_REVERTED -> R.string.incident_event_journal_reverted
        else -> null
    }
    return res?.let(context::getString) ?: type.replace('_', ' ').replaceFirstChar { it.uppercaseChar() }
}

/** The source word of a table row. */
internal fun sourceLabel(context: Context, source: EventSource): String = context.getString(
    when (source) {
        EventSource.MODEM -> R.string.incident_source_modem
        EventSource.ANDROID -> R.string.incident_source_android
        EventSource.APP -> R.string.incident_source_app
        EventSource.JOURNAL -> R.string.incident_source_journal
    },
)

private const val DEFAULT_VIEW_M = 500.0
private const val VIEW_FACTOR = 4.0
private const val MIN_VIEW_M = 500.0
private const val METRES_PER_KM = 1_000
private const val KM_FLOAT = 1_000f
