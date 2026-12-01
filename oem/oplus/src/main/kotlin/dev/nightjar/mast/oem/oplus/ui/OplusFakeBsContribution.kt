package dev.nightjar.mast.oem.oplus.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.nightjar.mast.core.api.security.NjLog
import dev.nightjar.mast.core.api.ui.UiContribution
import dev.nightjar.mast.core.api.ui.UiContributionSlot
import dev.nightjar.mast.core.api.ui.UiContributionState
import dev.nightjar.mast.dal.api.plugin.CORE_API_LEVEL
import dev.nightjar.mast.dal.api.plugin.PluginMeta
import dev.nightjar.mast.oem.oplus.R
import dev.nightjar.mast.oem.oplus.ext.OplusExtension
import dev.nightjar.mast.oem.oplus.fakebs.FAKE_BS_FIRST_ROWS
import dev.nightjar.mast.oem.oplus.fakebs.FAKE_BS_WINDOW_DAYS
import dev.nightjar.mast.oem.oplus.fakebs.FakeBsCardModel
import dev.nightjar.mast.oem.oplus.fakebs.FakeBsListFeed
import dev.nightjar.mast.oem.oplus.fakebs.FakeBsListState
import dev.nightjar.mast.oem.oplus.fakebs.FakeBsReportLine
import dev.nightjar.mast.oem.oplus.fakebs.LiveEntries
import dev.nightjar.mast.oem.oplus.fakebs.toCardModel
import dev.nightjar.mast.ui.design.chart.core.ChartNetworkType
import dev.nightjar.mast.ui.design.chart.time.CountBars
import dev.nightjar.mast.ui.design.chart.time.CountBarsData
import dev.nightjar.mast.ui.design.chart.time.CountBarsLook
import dev.nightjar.mast.ui.design.component.kit.NjButton
import dev.nightjar.mast.ui.design.component.kit.NjButtonStyle
import dev.nightjar.mast.ui.design.component.kit.NjDisclosure
import dev.nightjar.mast.ui.design.component.kit.NjNetTypeChip
import dev.nightjar.mast.ui.design.component.kit.NjRowLead
import dev.nightjar.mast.ui.design.theme.NjMastTheme
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.temporal.ChronoUnit
import java.util.Locale
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.map
import nightjar.contract.v1.NetType

/**
 * The Health card "Fake cells": the reports of the OEM modem that it blocked a fake cell, from the
 * events that NightJar stored. The card shows a count, a chart of reports per day and the report
 * lines, and opens in place. It draws nothing while the OPLUS extension is not active (another
 * device profile) or the app binds no [FakeBsListFeed].
 */
class OplusFakeBsContribution(
    private val extension: OplusExtension,
    private val feed: FakeBsListFeed?,
) : UiContribution {
    override val meta: PluginMeta = PluginMeta(
        id = CONTRIBUTION_ID,
        version = 1,
        apiLevels = CORE_API_LEVEL..CORE_API_LEVEL,
        requires = emptySet(),
        provides = emptySet(),
    )

    override val slot: UiContributionSlot = UiContributionSlot.HEALTH_BELOW_SIM

    override val order: Int = ORDER

    @Composable
    override fun Content(state: UiContributionState) {
        val active by extension.active.collectAsStateWithLifecycle()
        val source = feed
        if (active == null || source == null) return
        FakeBsCardHost(source)
    }

    companion object {
        /** The ID of this contribution. */
        const val CONTRIBUTION_ID: String = "oem.oplus.fake_bs"

        /** After the LSPosed card (100) and before the OPLUS extras card (200). */
        const val ORDER: Int = 150
    }
}

/** What the card shows. */
@Immutable
sealed interface FakeBsCardUi {
    /** The first read has not finished. */
    data object Loading : FakeBsCardUi

    /** The store read failed. The card offers to read again. */
    data object Failed : FakeBsCardUi

    /**
     * The list is read.
     *
     * @property model the numbers and lines.
     * @property nowMs the clock of the read, in UTC epoch milliseconds. Report days count back from it.
     * @property zone the time zone of the read.
     */
    data class Ready(val model: FakeBsCardModel, val nowMs: Long, val zone: ZoneId) : FakeBsCardUi
}

private const val LOG_TAG: String = "NightJarOplus"

/** Reads the feed while the card is on screen and keeps the open state of the card. */
@Composable
internal fun FakeBsCardHost(feed: FakeBsListFeed) {
    // A tap on "Read again" makes a new collection. No timer or retry loop runs.
    var attempt by remember { mutableIntStateOf(0) }
    var expanded by rememberSaveable { mutableStateOf(false) }
    var showAll by rememberSaveable { mutableStateOf(false) }
    val ui by remember(feed, attempt) { feed.states().toCardUi(System::currentTimeMillis) }
        .collectAsStateWithLifecycle(initialValue = FakeBsCardUi.Loading)
    FakeBsCard(
        ui = ui,
        expanded = expanded,
        onExpandedChange = { expanded = it },
        showAll = showAll,
        onShowAllChange = { showAll = it },
        onReadAgain = { attempt += 1 },
    )
}

/** The card states of this feed. A failed read is logged once and shown as [FakeBsCardUi.Failed]. */
internal fun Flow<FakeBsListState>.toCardUi(clock: () -> Long): Flow<FakeBsCardUi> =
    map<FakeBsListState, FakeBsCardUi> { state ->
        val now = clock()
        val zone = ZoneId.systemDefault()
        FakeBsCardUi.Ready(state.toCardModel(now, zone), now, zone)
    }.catch { error ->
        if (error is CancellationException) throw error
        NjLog.w(LOG_TAG, "The fake cell report read failed (${error.javaClass.simpleName}).", error)
        emit(FakeBsCardUi.Failed)
    }

/**
 * The stateless card. The summary row opens it. Inside: the source, the chart, the report lines and
 * the limit. Colour carries no meaning: every part is neutral.
 */
@Composable
fun FakeBsCard(
    ui: FakeBsCardUi,
    expanded: Boolean,
    onExpandedChange: (Boolean) -> Unit,
    showAll: Boolean,
    onShowAllChange: (Boolean) -> Unit,
    onReadAgain: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val summary = when (ui) {
        FakeBsCardUi.Loading -> stringResource(R.string.oplus_fake_bs_summary_loading)
        FakeBsCardUi.Failed -> stringResource(R.string.oplus_fake_bs_summary_failed)
        is FakeBsCardUi.Ready ->
            stringResource(R.string.oplus_fake_bs_summary, ui.model.countInWindow, FAKE_BS_WINDOW_DAYS)
    }
    NjDisclosure(
        summary = summary,
        expanded = expanded,
        onExpandedChange = onExpandedChange,
        modifier = modifier,
        lead = { NjRowLead("cell_tower") },
    ) {
        when (ui) {
            FakeBsCardUi.Loading -> SubText(stringResource(R.string.oplus_fake_bs_sub))
            FakeBsCardUi.Failed -> {
                BodyText(stringResource(R.string.oplus_fake_bs_failed))
                NjButton(
                    text = stringResource(R.string.oplus_fake_bs_read_again),
                    onClick = onReadAgain,
                    style = NjButtonStyle.Tonal,
                    compact = true,
                )
            }
            is FakeBsCardUi.Ready -> ReadyDetail(ui, showAll, onShowAllChange)
        }
    }
}

@Composable
private fun ColumnScope.ReadyDetail(ui: FakeBsCardUi.Ready, showAll: Boolean, onShowAllChange: (Boolean) -> Unit) {
    val model = ui.model
    val spacing = NjMastTheme.spacing
    val latest = model.latestMs
    SubText(
        if (latest == null) {
            stringResource(R.string.oplus_fake_bs_sub)
        } else {
            stringResource(R.string.oplus_fake_bs_sub_latest, reportTime(latest, ui.nowMs, ui.zone))
        },
    )
    if (model.isEmpty) {
        BodyText(stringResource(R.string.oplus_fake_bs_empty))
    } else {
        Chart(model)
        SectionText(stringResource(R.string.oplus_fake_bs_reports_label))
        val shown = if (showAll) model.drawnLines else model.drawnLines.take(FAKE_BS_FIRST_ROWS)
        shown.forEach { line -> ReportLine(line, ui.nowMs, ui.zone) }
        if (model.lines.size > FAKE_BS_FIRST_ROWS) {
            NjButton(
                text = if (showAll) {
                    stringResource(R.string.oplus_fake_bs_show_fewer)
                } else {
                    stringResource(R.string.oplus_fake_bs_show_all, model.lines.size)
                },
                onClick = { onShowAllChange(!showAll) },
                style = NjButtonStyle.Text,
                compact = true,
                modifier = Modifier.padding(top = spacing.xs),
            )
        }
        if (showAll && model.notDrawn > 0) NoteText(stringResource(R.string.oplus_fake_bs_not_drawn, model.notDrawn))
        if (model.truncated) NoteText(stringResource(R.string.oplus_fake_bs_truncated))
    }
    if (model.unreadable > 0) {
        NoteText(pluralStringResource(R.plurals.oplus_fake_bs_unreadable, model.unreadable, model.unreadable))
    }
    when (model.live) {
        LiveEntries.AVAILABLE -> Unit
        LiveEntries.NEEDS_LSPOSED -> NoteText(stringResource(R.string.oplus_fake_bs_needs_lsposed))
        LiveEntries.UNKNOWN -> NoteText(stringResource(R.string.oplus_fake_bs_live_unknown))
    }
    NoteText(stringResource(R.string.oplus_fake_bs_source))
}

@Composable
private fun Chart(model: FakeBsCardModel) {
    val spacing = NjMastTheme.spacing
    val type = NjMastTheme.type
    val colors = NjMastTheme.colors
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(top = spacing.m, bottom = spacing.s),
        horizontalArrangement = Arrangement.SpaceBetween,
    ) {
        Text(text = stringResource(R.string.oplus_fake_bs_chart_title), style = type.sub, color = colors.text2)
        Text(
            text = stringResource(R.string.oplus_fake_bs_chart_total, model.countInWindow, FAKE_BS_WINDOW_DAYS),
            style = type.sub,
            color = colors.text1,
        )
    }
    val today = stringResource(R.string.oplus_fake_bs_today)
    val labels = remember(model.firstDay, model.lastDay, today) {
        val middle = model.firstDay.plusDays((FAKE_BS_WINDOW_DAYS / 2).toLong())
        listOf(CHART_DATE.format(model.firstDay), CHART_DATE.format(middle), today)
    }
    CountBars(
        data = CountBarsData(counts = model.perDay, axisLabels = labels),
        look = CountBarsLook.PerDay,
        height = CHART_HEIGHT,
    )
}

@Composable
private fun ReportLine(line: FakeBsReportLine, nowMs: Long, zone: ZoneId) {
    val spacing = NjMastTheme.spacing
    val type = NjMastTheme.type
    val colors = NjMastTheme.colors
    val title = line.cellId?.let { stringResource(R.string.oplus_fake_bs_row_cell, it.toString()) }
        ?: stringResource(R.string.oplus_fake_bs_row_cell_unknown)
    val parts = buildList {
        line.simNumber?.let { add(stringResource(R.string.oplus_fake_bs_sim, it)) }
        line.arfcn?.let { add(stringResource(R.string.oplus_fake_bs_arfcn, it)) }
        line.pci?.let { add(stringResource(R.string.oplus_fake_bs_pci, it)) }
        line.bsic?.let { add(stringResource(R.string.oplus_fake_bs_bsic, it)) }
    }
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(top = spacing.m),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(spacing.m),
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(spacing.s)) {
                Text(text = title, style = type.rowTitle, color = colors.text1)
                chartNetwork(line.netType)?.let { NjNetTypeChip(it) }
            }
            if (parts.isNotEmpty()) {
                Text(text = parts.joinToString(SEPARATOR), style = type.rowSub, color = colors.text2)
            }
        }
        Text(
            text = reportTime(line.atMs, nowMs, zone),
            style = type.rowSub,
            color = colors.text2,
            textAlign = TextAlign.End,
        )
    }
}

@Composable
private fun SubText(text: String) {
    Text(text = text, style = NjMastTheme.type.rowSub, color = NjMastTheme.colors.text2)
}

@Composable
private fun BodyText(text: String) {
    Text(
        text = text,
        style = NjMastTheme.type.body,
        color = NjMastTheme.colors.text2,
        modifier = Modifier.padding(vertical = NjMastTheme.spacing.s),
    )
}

@Composable
private fun SectionText(text: String) {
    Text(
        text = text,
        style = NjMastTheme.type.section,
        color = NjMastTheme.colors.text2,
        modifier = Modifier.padding(top = NjMastTheme.spacing.l),
    )
}

@Composable
private fun NoteText(text: String) {
    Text(
        text = text,
        style = NjMastTheme.type.sub,
        color = NjMastTheme.colors.text3,
        modifier = Modifier.padding(top = NjMastTheme.spacing.m),
    )
}

/** The network ramp type of a contract network type, or null for a type with no 2G to 5G digit. */
internal fun chartNetwork(type: NetType?): ChartNetworkType? = when (type) {
    NetType.NET_TYPE_GSM -> ChartNetworkType.TwoG
    NetType.NET_TYPE_UMTS -> ChartNetworkType.ThreeG
    NetType.NET_TYPE_LTE -> ChartNetworkType.FourG
    NetType.NET_TYPE_NR_NSA, NetType.NET_TYPE_NR_SA -> ChartNetworkType.FiveG
    else -> null
}

/**
 * The day and the 24-hour time of a report: "Today 14:00", a weekday for the last six days before
 * today ("Thu 14:00"), then the date ("8 Nov 19:20"). A report from after [nowMs] reads as today.
 */
@Composable
internal fun reportTime(atMs: Long, nowMs: Long, zone: ZoneId): String {
    val at = Instant.ofEpochMilli(atMs).atZone(zone)
    val today: LocalDate = Instant.ofEpochMilli(nowMs).atZone(zone).toLocalDate()
    val daysAgo = ChronoUnit.DAYS.between(at.toLocalDate(), today)
    val day = when {
        daysAgo <= 0 -> stringResource(R.string.oplus_fake_bs_today)
        daysAgo < WEEKDAY_DAYS -> WEEKDAY.format(at)
        else -> CHART_DATE.format(at)
    }
    return day + SEPARATOR_TIME + TIME.format(at)
}

private const val WEEKDAY_DAYS: Long = 7
private const val SEPARATOR: String = " · "
private const val SEPARATOR_TIME: String = " "
private val CHART_HEIGHT: Dp = 56.dp
private val CHART_DATE: DateTimeFormatter = DateTimeFormatter.ofPattern("d MMM", Locale.ENGLISH)
private val WEEKDAY: DateTimeFormatter = DateTimeFormatter.ofPattern("EEE", Locale.ENGLISH)
private val TIME: DateTimeFormatter = DateTimeFormatter.ofPattern("HH:mm", Locale.ENGLISH)
