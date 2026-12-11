package dev.nightjar.mast.ui.status.radio.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.nightjar.mast.core.api.model.detection.Verdict
import dev.nightjar.mast.core.api.model.tower.TowerState
import dev.nightjar.mast.core.api.nav.Route
import dev.nightjar.mast.core.api.ui.FeatureNavigator
import dev.nightjar.mast.ui.design.chart.core.ChartLegend
import dev.nightjar.mast.ui.design.chart.core.ChartMarkLevel
import dev.nightjar.mast.ui.design.chart.core.ChartNetworkType
import dev.nightjar.mast.ui.design.chart.core.ChartSpan
import dev.nightjar.mast.ui.design.chart.core.LegendItem
import dev.nightjar.mast.ui.design.chart.core.LegendSwatch
import dev.nightjar.mast.ui.design.chart.core.SpanState
import dev.nightjar.mast.ui.design.chart.core.networkRampLegend
import dev.nightjar.mast.ui.design.chart.radio.Carrier
import dev.nightjar.mast.ui.design.chart.radio.CarrierBar
import dev.nightjar.mast.ui.design.chart.radio.NeighbourRow
import dev.nightjar.mast.ui.design.chart.radio.NeighbourRows
import dev.nightjar.mast.ui.design.chart.radio.NeighbourRowsData
import dev.nightjar.mast.ui.design.chart.radio.SignalHistory
import dev.nightjar.mast.ui.design.chart.radio.SignalHistoryData
import dev.nightjar.mast.ui.design.chart.radio.SignalMetric
import dev.nightjar.mast.ui.design.chart.radio.SignalMetricSeries
import dev.nightjar.mast.ui.design.chart.time.DayLadder
import dev.nightjar.mast.ui.design.chart.time.DayLadderData
import dev.nightjar.mast.ui.design.chart.time.LadderMark
import dev.nightjar.mast.ui.design.chart.time.LadderSim
import dev.nightjar.mast.ui.design.component.kit.NjDisclosure
import dev.nightjar.mast.ui.design.component.kit.NjKeyValue
import dev.nightjar.mast.ui.design.component.kit.NjKeyValueGroup
import dev.nightjar.mast.ui.design.component.kit.NjNetTypeChip
import dev.nightjar.mast.ui.design.component.kit.NjSectionLabel
import dev.nightjar.mast.ui.design.component.kit.NjTag
import dev.nightjar.mast.ui.design.component.kit.NjTopBar
import dev.nightjar.mast.ui.design.component.kit.NjTopBarAction
import dev.nightjar.mast.ui.design.icon.NjSymbol
import dev.nightjar.mast.ui.design.theme.NjMastTheme
import dev.nightjar.mast.ui.status.R
import dev.nightjar.mast.ui.status.radio.vm.CarrierLine
import dev.nightjar.mast.ui.status.radio.vm.IdentifierKind
import dev.nightjar.mast.ui.status.radio.vm.LadderLine
import dev.nightjar.mast.ui.status.radio.vm.RadioModel
import dev.nightjar.mast.ui.status.radio.vm.RadioUiState
import dev.nightjar.mast.ui.status.radio.vm.RadioViewModel
import dev.nightjar.mast.ui.status.radio.vm.SignalMinutes
import dev.nightjar.mast.ui.status.ui.netName
import java.time.ZoneId
import java.util.Locale

/** The SIM detail destination. */
@Composable
fun RadioScreen(
    simSlot: Int,
    navigator: FeatureNavigator,
    modifier: Modifier = Modifier,
    viewModel: RadioViewModel = hiltViewModel(),
) {
    LaunchedEffect(viewModel, simSlot) { viewModel.show(simSlot) }
    val state by viewModel.uiState.collectAsStateWithLifecycle()
    RadioContent(
        state = state,
        simNumber = simSlot.coerceAtLeast(0) + 1,
        navigator = navigator,
        modifier = modifier,
    )
}

/**
 * The SIM detail: the link facts, the serving cell, the signal of the last hour, the bandwidth, the
 * neighbour cells, today's network ladder and the identifiers.
 */
@Composable
fun RadioContent(
    state: RadioUiState,
    simNumber: Int,
    navigator: FeatureNavigator,
    modifier: Modifier = Modifier,
    zone: ZoneId = ZoneId.systemDefault(),
) {
    val spacing = NjMastTheme.spacing
    val radio = (state as? RadioUiState.Live)?.radio
    Column(
        modifier = modifier
            .fillMaxSize()
            .background(NjMastTheme.colors.bg)
            .statusBarsPadding()
            .navigationBarsPadding(),
    ) {
        NjTopBar(
            title = radio?.carrier?.let { stringResource(R.string.radio_title, simNumber, it) }
                ?: stringResource(R.string.radio_title_no_carrier, simNumber),
            onBack = { navigator.back() },
            actions = listOf(
                NjTopBarAction("view_timeline", stringResource(R.string.radio_timeline)) {
                    navigator.navigate(Route.Timeline(simSlot = simNumber - 1))
                },
            ),
        )
        Box(modifier = Modifier.weight(1f).fillMaxWidth(), contentAlignment = Alignment.TopCenter) {
            Column(
                modifier = Modifier
                    .widthIn(max = CONTENT_MAX_WIDTH)
                    .fillMaxWidth()
                    .verticalScroll(rememberScrollState())
                    .padding(horizontal = spacing.screenSide, vertical = spacing.s),
                verticalArrangement = Arrangement.spacedBy(spacing.screenGap),
            ) {
                when (state) {
                    RadioUiState.Loading -> Message(stringResource(R.string.radio_loading))
                    is RadioUiState.Unavailable -> Message(stringResource(R.string.radio_unavailable))
                    is RadioUiState.NoSim -> Message(stringResource(R.string.radio_no_sim, state.simNumber))
                    is RadioUiState.NoData -> Message(stringResource(R.string.radio_no_data, state.simNumber))
                    is RadioUiState.Live -> LiveRadio(state.radio, simNumber, navigator, zone)
                }
            }
        }
    }
}

@Composable
private fun Message(text: String) {
    Text(text = text, style = NjMastTheme.type.body, color = NjMastTheme.colors.text2)
}

@Composable
private fun LiveRadio(radio: RadioModel, simNumber: Int, navigator: FeatureNavigator, zone: ZoneId) {
    val spacing = NjMastTheme.spacing
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(spacing.s)) {
        NjNetTypeChip(type = radio.netType)
        NjTag(text = stringResource(if (radio.stale) R.string.radio_stale else R.string.radio_live))
    }
    LinkFacts(radio, navigator)
    SignalSection(radio, zone)
    TodayLadder(radio, simNumber, zone)
    ServingCellGroup(radio)
    Bandwidth(radio)
    Neighbours(radio)
    SimServicesGroup(radio)
    Identifiers(radio)
}

/** What the carrier could change remotely on this SIM. A value the app cannot see reads "Not seen", never a fault. */
@Composable
private fun SimServicesGroup(radio: RadioModel) {
    val services = radio.services ?: return
    val notSeen = stringResource(R.string.radio_services_not_seen)
    val changedText = stringResource(R.string.radio_services_changed)
    val unchangedText = stringResource(R.string.radio_services_unchanged)
    fun changed(value: Boolean?) = when (value) {
        true -> changedText
        false -> unchangedText
        null -> notSeen
    }
    val forwarding = when (services.callForwarding) {
        true -> stringResource(R.string.radio_services_forwarding_on)
        false -> stringResource(R.string.radio_services_forwarding_off)
        null -> notSeen
    }
    Column(verticalArrangement = Arrangement.spacedBy(NjMastTheme.spacing.s)) {
        NjSectionLabel(
            title = stringResource(R.string.radio_services_title),
        )
        NjKeyValueGroup(
            rows = listOf(
                NjKeyValue(stringResource(R.string.radio_services_forwarding), forwarding),
                NjKeyValue(stringResource(R.string.radio_services_apps), changed(services.simAppsChanged)),
                NjKeyValue(stringResource(R.string.radio_services_voicemail), changed(services.voicemailChanged)),
            ),
        )
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun LinkFacts(radio: RadioModel, navigator: FeatureNavigator) {
    val colors = NjMastTheme.colors
    val type = NjMastTheme.type
    val tower = radio.tower
    val (icon, encryption) = when (tower.encrypted) {
        false -> "lock_open" to stringResource(R.string.radio_not_encrypted)
        else -> "lock" to stringResource(R.string.radio_encrypted)
    }
    val cell = radio.serving.cellId?.toString()
    val key = tower.cellKey
    FlowRow(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(12.dp),
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
            NjSymbol(name = icon, contentDescription = null, color = colors.text2, size = 16.dp)
            Text(text = encryption, style = type.rowSub, color = colors.text2)
        }
        if (cell != null) {
            val open = stringResource(R.string.radio_open_cell, cell)
            Text(
                text = stringResource(R.string.radio_cell, cell),
                style = type.rowSub,
                color = colors.primary,
                modifier = if (key != null) {
                    Modifier.clickable(onClickLabel = open) { navigator.navigate(Route.Cell(key)) }
                } else {
                    Modifier
                },
            )
        }
        stateWord(tower.state)?.let { Text(text = it, style = type.rowSub, color = colors.text2) }
        radio.rsrp?.let {
            Text(
                text = stringResource(R.string.radio_dbm, signed(it)),
                style = type.mono,
                color = colors.text2,
            )
        }
    }
}

@Composable
private fun stateWord(state: TowerState?): String? = when (state) {
    TowerState.KNOWN -> stringResource(R.string.radio_trust_known)
    TowerState.NEW -> stringResource(R.string.radio_trust_new)
    TowerState.SUSPECT -> stringResource(R.string.radio_trust_suspect)
    TowerState.UNTRUSTED -> stringResource(R.string.radio_trust_untrusted)
    null -> null
}

@Composable
private fun ServingCellGroup(radio: RadioModel) {
    val serving = radio.serving
    val tower = radio.tower
    val operator = listOfNotNull(radio.carrier, serving.plmn).let {
        when (it.size) {
            2 -> stringResource(R.string.radio_value_joined, it[0], it[1])
            1 -> it[0]
            else -> null
        }
    }
    val cellPci = listOfNotNull(serving.cellId?.toString(), serving.pci?.toString()).joinToString(" · ")
    val tacBand = listOfNotNull(serving.tac?.toString(), serving.band).joinToString(" · ")
    val encryption = when (tower.encrypted) {
        false -> stringResource(R.string.radio_encryption_off)
        else -> stringResource(R.string.radio_encryption_on)
    }
    val distance = when {
        radio.distance.notMeasuredOn5G -> stringResource(R.string.radio_distance_not_5g)
        radio.distance.metres != null -> stringResource(R.string.radio_distance_metres, radio.distance.metres)
        else -> null
    }
    val rows = listOfNotNull(
        operator?.let { NjKeyValue(stringResource(R.string.radio_key_operator), it) },
        cellPci.takeIf { it.isNotEmpty() }?.let { NjKeyValue(stringResource(R.string.radio_key_cell_pci), it, code = true) },
        tacBand.takeIf { it.isNotEmpty() }?.let { NjKeyValue(stringResource(R.string.radio_key_tac_band), it, code = true) },
        stateWord(tower.state)?.let { NjKeyValue(stringResource(R.string.radio_key_trust), it) },
        NjKeyValue(stringResource(R.string.radio_key_encryption), encryption),
        distance?.let { NjKeyValue(stringResource(R.string.radio_key_distance), it) },
    )
    Column(verticalArrangement = Arrangement.spacedBy(NjMastTheme.spacing.s)) {
        NjSectionLabel(title = stringResource(R.string.radio_serving_title))
        NjKeyValueGroup(rows = rows)
    }
}

@Composable
private fun SignalSection(radio: RadioModel, zone: ZoneId) {
    val history = radio.history
    Column(verticalArrangement = Arrangement.spacedBy(NjMastTheme.spacing.s)) {
        NjSectionLabel(
            title = stringResource(R.string.radio_signal_title),
            aside = stringResource(R.string.radio_signal_window),
        )
        if (!history.hasData) {
            Message(stringResource(R.string.radio_no_signal))
            return@Column
        }
        val good = stringResource(R.string.radio_quality_good)
        val fair = stringResource(R.string.radio_quality_fair)
        val poor = stringResource(R.string.radio_quality_poor)
        fun word(level: Quality?): String? = when (level) {
            Quality.GOOD -> good
            Quality.FAIR -> fair
            Quality.POOR -> poor
            null -> null
        }
        val series = listOf(
            SignalMetricSeries(SignalMetric.Rsrp, history.rsrp, word(qualityOf(history.rsrp.lastOrNull(), RSRP_GOOD, RSRP_FAIR))),
            SignalMetricSeries(SignalMetric.Rsrq, history.rsrq, word(qualityOf(history.rsrq.lastOrNull(), RSRQ_GOOD, RSRQ_FAIR))),
            SignalMetricSeries(SignalMetric.Sinr, history.sinr, word(qualityOf(history.sinr.lastOrNull(), SINR_GOOD, SINR_FAIR))),
        ).filter { s -> s.values.any { it != null } }
        SignalHistory(
            data = SignalHistoryData(
                series = series,
                networks = history.networks,
                cellChangeIndexes = history.cellChanges,
                startMillis = history.startMs,
                endMillis = history.endMs,
                zone = zone,
            ),
        )
        SignalLegend(history)
    }
}

@Composable
private fun SignalLegend(history: SignalMinutes) {
    val types = history.networks.filterNotNull().toSet()
    val labels = ChartNetworkType.entries.associateWith { netName(it) }
    val ramp = networkRampLegend(ChartNetworkType.entries.filter { it in types }) { labels.getValue(it) }
    val change = if (history.cellChanges.isNotEmpty()) {
        listOf(
            LegendItem(
                stringResource(R.string.radio_legend_cell_change),
                LegendSwatch.Tick(NjMastTheme.colors.text3),
            ),
        )
    } else {
        emptyList()
    }
    val items = ramp + change
    if (items.isNotEmpty()) ChartLegend(items = items)
}

/** The quality of a value: good from [good], fair from [fair], else poor. */
internal enum class Quality { GOOD, FAIR, POOR }

internal fun qualityOf(value: Int?, good: Int, fair: Int): Quality? = when {
    value == null -> null
    value >= good -> Quality.GOOD
    value >= fair -> Quality.FAIR
    else -> Quality.POOR
}

@Composable
private fun Bandwidth(radio: RadioModel) {
    if (radio.carriers.isEmpty()) return
    val known = radio.carriers.filter { it.bandwidthMhz != null }
    val total = known.sumOf { it.bandwidthMhz ?: 0 }
    Column(verticalArrangement = Arrangement.spacedBy(NjMastTheme.spacing.s)) {
        NjSectionLabel(
            title = stringResource(R.string.radio_bandwidth_title),
            aside = if (known.isEmpty()) {
                stringResource(R.string.radio_bandwidth_not_reported)
            } else {
                stringResource(R.string.radio_mhz, total)
            },
        )
        if (known.isNotEmpty()) {
            CarrierBar(
                carriers = known.map { Carrier(band = it.band, mhz = it.bandwidthMhz ?: 0, primary = it.primary, network = it.netType) },
                modifier = Modifier.fillMaxWidth(),
            )
            Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                known.forEach { carrier -> Text(text = carrierCaption(carrier), style = NjMastTheme.type.rowSub, color = NjMastTheme.colors.text2) }
            }
        }
    }
}

@Composable
private fun carrierCaption(carrier: CarrierLine): String = stringResource(
    if (carrier.primary) R.string.radio_carrier_primary else R.string.radio_carrier,
    carrier.band,
    carrier.bandwidthMhz ?: 0,
)

@Composable
private fun Neighbours(radio: RadioModel) {
    Column(verticalArrangement = Arrangement.spacedBy(NjMastTheme.spacing.s)) {
        NjSectionLabel(
            title = stringResource(R.string.radio_neighbours_title),
            aside = stringResource(R.string.radio_neighbours_aside).takeIf { !radio.neighbours.isNullOrEmpty() },
        )
        val neighbours = radio.neighbours
        when {
            neighbours == null -> Message(stringResource(R.string.radio_neighbours_not_visible))
            // The cell report counts the neighbours; a neighbour whose values do not change is listed once
            // only, so the count shows when the list is empty.
            neighbours.isEmpty() -> {
                val count = radio.neighbourCount ?: 0
                Message(pluralStringResource(R.plurals.radio_neighbours_count, count, count))
            }
            else -> {
                val serving = radio.serving.pci?.let { stringResource(R.string.radio_serving_name, it) }
                val rows = buildList {
                    if (serving != null) {
                        add(NeighbourRow(name = serving, dbm = radio.rsrp?.let { Math.round(it).toInt() }, network = radio.netType, serving = true))
                    }
                    neighbours.forEach { add(NeighbourRow(name = it.name, dbm = it.dbm, network = it.netType)) }
                }
                NeighbourRows(NeighbourRowsData(rows = rows, note = ""))
            }
        }
    }
}

@Composable
private fun TodayLadder(radio: RadioModel, simNumber: Int, zone: ZoneId) {
    val today = radio.today ?: return
    Column(verticalArrangement = Arrangement.spacedBy(NjMastTheme.spacing.s)) {
        NjSectionLabel(title = stringResource(R.string.radio_today_title))
        val title = radio.carrier?.let { stringResource(R.string.radio_title, simNumber, it) }
            ?: stringResource(R.string.radio_title_no_carrier, simNumber)
        DayLadder(data = ladderData(today, title, zone))
    }
}

internal fun ladderData(line: LadderLine, title: String, zone: ZoneId): DayLadderData = DayLadderData(
    date = line.date,
    zone = zone,
    nowMillis = line.nowMs,
    sims = listOf(
        LadderSim(
            title = title,
            spans = line.spans.map { span ->
                ChartSpan(
                    startMillis = span.startMs,
                    endMillis = span.endMs,
                    state = span.netType?.let { SpanState.Known(it) } ?: SpanState.Unknown,
                )
            },
            marks = line.incidents.map {
                LadderMark(
                    atMillis = it.atMs,
                    level = if (it.verdict == Verdict.LIKELY_ATTACK) ChartMarkLevel.Bad else ChartMarkLevel.Warn,
                )
            },
            cellChanges = line.cellChanges,
            nightJarChanges = line.nightJarChanges,
        ),
    ),
)

@Composable
private fun Identifiers(radio: RadioModel) {
    if (radio.identifiers.isEmpty()) return
    var expanded by rememberSaveable { mutableStateOf(false) }
    val rows = radio.identifiers.map { (kind, value) ->
        NjKeyValue(
            key = stringResource(
                when (kind) {
                    IdentifierKind.CELL_KEY -> R.string.radio_id_cell_key
                    IdentifierKind.ARFCN -> R.string.radio_id_arfcn
                    IdentifierKind.PCI -> R.string.radio_id_pci
                    IdentifierKind.TAC -> R.string.radio_id_tac
                    IdentifierKind.RSRP -> R.string.radio_id_rsrp
                    IdentifierKind.TA -> R.string.radio_id_ta
                },
            ),
            value = if (kind == IdentifierKind.RSRP) stringResource(R.string.radio_id_rsrp_value, value) else value,
            code = true,
        )
    }
    NjDisclosure(
        summary = stringResource(R.string.radio_identifiers),
        expanded = expanded,
        onExpandedChange = { expanded = it },
    ) {
        NjKeyValueGroup(rows = rows)
    }
}

private fun signed(value: Double): String = String.format(Locale.getDefault(), "%.0f", value).replace('-', '−')

private val CONTENT_MAX_WIDTH = 640.dp
private const val RSRP_GOOD = -90
private const val RSRP_FAIR = -105
private const val RSRQ_GOOD = -10
private const val RSRQ_FAIR = -15
private const val SINR_GOOD = 13
private const val SINR_FAIR = 5
