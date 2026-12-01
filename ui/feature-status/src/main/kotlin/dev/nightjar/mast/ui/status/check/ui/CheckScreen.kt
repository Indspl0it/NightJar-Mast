package dev.nightjar.mast.ui.status.check.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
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
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.nightjar.mast.core.api.model.detection.Verdict
import dev.nightjar.mast.core.api.nav.Route
import dev.nightjar.mast.core.api.read.CheckKind
import dev.nightjar.mast.core.api.ui.FeatureNavigator
import dev.nightjar.mast.ui.design.chart.time.RateBins
import dev.nightjar.mast.ui.design.chart.time.RateBinsData
import dev.nightjar.mast.ui.design.component.kit.NjBadgeTone
import dev.nightjar.mast.ui.design.component.kit.NjButton
import dev.nightjar.mast.ui.design.component.kit.NjButtonStyle
import dev.nightjar.mast.ui.design.component.kit.NjCard
import dev.nightjar.mast.ui.design.component.kit.NjEmptyLine
import dev.nightjar.mast.ui.design.component.kit.NjGroupedList
import dev.nightjar.mast.ui.design.component.kit.NjHeaderCard
import dev.nightjar.mast.ui.design.component.kit.NjRow
import dev.nightjar.mast.ui.design.component.kit.NjRowAction
import dev.nightjar.mast.ui.design.component.kit.NjRowLead
import dev.nightjar.mast.ui.design.component.kit.NjSectionLabel
import dev.nightjar.mast.ui.design.component.kit.NjTopBar
import dev.nightjar.mast.ui.design.component.kit.NjTopBarAction
import dev.nightjar.mast.ui.design.theme.NjMastTheme
import dev.nightjar.mast.core.api.read.DetectorSource
import dev.nightjar.mast.core.api.read.UnavailableReason
import dev.nightjar.mast.ui.status.R
import dev.nightjar.mast.ui.status.check.vm.CheckHero
import dev.nightjar.mast.ui.status.check.vm.CheckModel
import dev.nightjar.mast.ui.status.check.vm.CheckScreenState
import dev.nightjar.mast.ui.status.check.vm.CheckUiState
import dev.nightjar.mast.ui.status.check.vm.CheckViewModel
import dev.nightjar.mast.ui.status.check.vm.DetectorLine
import dev.nightjar.mast.ui.status.check.vm.IncidentLine
import dev.nightjar.mast.ui.status.check.vm.MuteState
import dev.nightjar.mast.ui.status.check.vm.RateModel
import dev.nightjar.mast.ui.status.check.vm.RelatedLine
import dev.nightjar.mast.ui.status.ui.checkTitle
import dev.nightjar.mast.ui.status.ui.clockTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter

/** The Check destination for one check family. */
@Composable
fun CheckScreen(
    checkId: String,
    navigator: FeatureNavigator,
    modifier: Modifier = Modifier,
    viewModel: CheckViewModel = hiltViewModel(),
) {
    LaunchedEffect(viewModel, checkId) { viewModel.show(checkId) }
    val state by viewModel.uiState.collectAsStateWithLifecycle()
    val kind = CheckKind.fromKey(checkId)
    if (kind == null) {
        // The route holds only known keys. Anything else shows the empty state and a way back.
        CheckContent(CheckScreenState(CheckUiState.Loading, false), CheckKind.ENCRYPTION, navigator, modifier)
    } else {
        CheckContent(state, kind, navigator, modifier, onUnmute = viewModel::unmute)
    }
}

/**
 * The Check page: the state and what the check watches, the usual rate (identity requests), its
 * detectors in three groups, the incidents of 30 days, the related protections and the mute row.
 */
@Composable
fun CheckContent(
    screen: CheckScreenState,
    kind: CheckKind,
    navigator: FeatureNavigator,
    modifier: Modifier = Modifier,
    zone: ZoneId = ZoneId.systemDefault(),
    onUnmute: () -> Unit = {},
) {
    val spacing = NjMastTheme.spacing
    Column(
        modifier = modifier
            .fillMaxSize()
            .background(NjMastTheme.colors.bg)
            .statusBarsPadding()
            .navigationBarsPadding(),
    ) {
        NjTopBar(
            title = stringResource(checkTitle(kind)),
            onBack = { navigator.back() },
            actions = listOf(
                NjTopBarAction("view_timeline", stringResource(R.string.check_timeline)) {
                    navigator.navigate(Route.Timeline(checkId = kind.key))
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
                when (val ui = screen.ui) {
                    CheckUiState.Loading -> Message(stringResource(R.string.check_loading))
                    is CheckUiState.Unavailable -> Message(stringResource(R.string.check_unavailable))
                    is CheckUiState.Ready -> Ready(ui.model, navigator, zone, screen.unmuteFailed, onUnmute)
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
private fun Ready(
    model: CheckModel,
    navigator: FeatureNavigator,
    zone: ZoneId,
    unmuteFailed: Boolean,
    onUnmute: () -> Unit,
) {
    Hero(model)
    Watches(model.kind)
    Rates(model)
    Detectors(model, navigator)
    Incidents(model, navigator, zone)
    Related(model, navigator)
    MuteRow(model, navigator, zone, unmuteFailed, onUnmute)
}

@Composable
private fun Hero(model: CheckModel) {
    val detectors = pluralStringResource(
        R.plurals.check_hero_detectors,
        model.totalCount,
        model.runningCount,
        model.totalCount,
    )
    when (model.hero) {
        CheckHero.CLEAR -> NjHeaderCard(
            title = stringResource(R.string.check_hero_clear),
            icon = checkIcon(model.kind),
            tone = NjBadgeTone.Ok,
            subLines = listOf(detectors),
        )
        CheckHero.FLAGGED -> NjHeaderCard(
            title = stringResource(
                if (model.verdict == Verdict.LIKELY_ATTACK) R.string.check_hero_attack else R.string.check_hero_look,
            ),
            icon = checkIcon(model.kind),
            tone = if (model.verdict == Verdict.LIKELY_ATTACK) NjBadgeTone.Hi else NjBadgeTone.Mid,
            subLines = listOf(detectors),
        )
        CheckHero.NOT_VISIBLE -> NjHeaderCard(
            title = stringResource(R.string.check_hero_not_visible),
            icon = "visibility_off",
            tone = NjBadgeTone.Neutral,
            subLines = listOf(stringResource(R.string.check_hero_not_visible_sub)),
        )
        CheckHero.OFF -> NjHeaderCard(
            title = stringResource(R.string.check_hero_off),
            icon = "do_not_disturb_on",
            tone = NjBadgeTone.Neutral,
            subLines = listOf(stringResource(R.string.check_hero_off_sub)),
        )
    }
}

@Composable
private fun Watches(kind: CheckKind) {
    Column(verticalArrangement = Arrangement.spacedBy(NjMastTheme.spacing.s)) {
        NjSectionLabel(title = stringResource(R.string.check_watches_title))
        Text(
            text = stringResource(watchesFirst(kind)),
            style = NjMastTheme.type.body,
            color = NjMastTheme.colors.text2,
        )
        watchesSecond(kind)?.let {
            Text(text = stringResource(it), style = NjMastTheme.type.body, color = NjMastTheme.colors.text2)
        }
    }
}

@Composable
private fun Rates(model: CheckModel) {
    if (model.rates.isEmpty() && model.learning.isEmpty()) return
    val format = DateTimeFormatter.ofPattern("EEE", LocalConfiguration.current.locales[0])
    Column(verticalArrangement = Arrangement.spacedBy(NjMastTheme.spacing.s)) {
        NjSectionLabel(
            title = stringResource(R.string.check_rate_title),
            aside = stringResource(R.string.check_rate_window),
        )
        model.rates.forEach { rate -> RateChart(rate, format, showSim = model.rates.size + model.learning.size > 1) }
        model.learning.forEach { item ->
            Message(stringResource(R.string.check_rate_learning, item.sim, item.days))
        }
    }
}

@Composable
private fun RateChart(rate: RateModel, format: DateTimeFormatter, showSim: Boolean) {
    if (showSim) {
        Text(
            text = stringResource(R.string.check_rate_sim, rate.sim),
            style = NjMastTheme.type.rowSub,
            color = NjMastTheme.colors.text2,
        )
    }
    RateBins(
        data = RateBinsData(
            dayLabels = rate.dates.map { format.format(it) },
            counts = rate.counts,
            usualLow = rate.usualLow,
            usualHigh = rate.usualHigh,
        ),
        modifier = Modifier.fillMaxWidth(),
    )
    Text(
        text = stringResource(R.string.check_rate_note),
        style = NjMastTheme.type.rowSub,
        color = NjMastTheme.colors.text3,
    )
}

@Composable
private fun Detectors(model: CheckModel, navigator: FeatureNavigator) {
    DetectorGroup(R.string.check_group_running, model.running, "check_circle", showState = true)
    DetectorGroup(R.string.check_group_off, model.off, "toggle_off", showState = false)
    DetectorGroup(R.string.check_group_unavailable, model.unavailable, "radio_button_unchecked", showState = false)
    if (model.lsposedEnables > 0) {
        val enabled = pluralStringResource(
            R.plurals.check_enable_title,
            model.unavailable.size,
            model.lsposedEnables,
            model.unavailable.size,
        )
        NjCard {
            Column(
                modifier = Modifier.padding(NjMastTheme.spacing.m),
                verticalArrangement = Arrangement.spacedBy(NjMastTheme.spacing.s),
            ) {
                Text(text = enabled, style = NjMastTheme.type.cardTitle, color = NjMastTheme.colors.text1)
                Text(
                    text = stringResource(R.string.check_enable_body),
                    style = NjMastTheme.type.rowSub,
                    color = NjMastTheme.colors.text2,
                )
                NjButton(
                    text = stringResource(R.string.check_enable_action),
                    onClick = { navigator.navigate(Route.Monitoring) },
                    style = NjButtonStyle.Tonal,
                    compact = true,
                )
            }
        }
    }
}

@Composable
private fun DetectorGroup(titleRes: Int, rows: List<DetectorLine>, icon: String, showState: Boolean) {
    if (rows.isEmpty()) return
    val context = LocalContext.current
    Column(verticalArrangement = Arrangement.spacedBy(NjMastTheme.spacing.s)) {
        NjSectionLabel(title = stringResource(titleRes), aside = rows.size.toString())
        NjGroupedList(items = rows) { row ->
            NjRow(
                title = context.detectorTitle(row.id),
                sub = detectorSub(row.source, row.reason),
                lead = { NjRowLead(icon = icon) },
                end = stringResource(R.string.check_state_running).takeIf { showState },
            )
        }
    }
}

@Composable
private fun detectorSub(source: DetectorSource, reason: UnavailableReason?): String {
    val word = stringResource(sourceWord(source))
    return if (reason == null) word else stringResource(R.string.check_joined, word, stringResource(reasonWord(reason)))
}

@Composable
private fun Incidents(model: CheckModel, navigator: FeatureNavigator, zone: ZoneId) {
    Column(verticalArrangement = Arrangement.spacedBy(NjMastTheme.spacing.s)) {
        NjSectionLabel(
            title = stringResource(R.string.check_incidents_title),
            aside = stringResource(R.string.check_incidents_window),
        )
        if (model.incidents.isEmpty()) {
            NjEmptyLine(text = stringResource(R.string.check_incidents_none))
        } else {
            val context = LocalContext.current
            val day = DateTimeFormatter.ofPattern("EEE", LocalConfiguration.current.locales[0])
            NjGroupedList(items = model.incidents) { line ->
                IncidentRow(line, day.format(java.time.Instant.ofEpochMilli(line.atMs).atZone(zone)), clockTime(context, line.atMs, zone)) {
                    navigator.navigate(Route.Incident(line.id))
                }
            }
        }
    }
}

@Composable
private fun IncidentRow(line: IncidentLine, day: String, time: String, onClick: () -> Unit) {
    val verdict = stringResource(
        when (line.verdict) {
            Verdict.LIKELY_ATTACK -> R.string.check_hero_attack
            Verdict.WORTH_A_LOOK -> R.string.check_hero_look
            Verdict.INFO -> R.string.check_verdict_info
        },
    )
    val sub = line.sim?.let { stringResource(R.string.check_joined, verdict, stringResource(R.string.check_sim, it)) }
        ?: verdict
    NjRow(
        title = stringResource(incidentTitle(line.type)),
        sub = sub,
        lead = {
            Column(horizontalAlignment = Alignment.Start) {
                Text(text = day, style = NjMastTheme.type.rowSub, color = NjMastTheme.colors.text2)
                Text(text = time, style = NjMastTheme.type.mono, color = NjMastTheme.colors.text2)
            }
        },
        showChevron = true,
        onClick = onClick,
    )
}

@Composable
private fun Related(model: CheckModel, navigator: FeatureNavigator) {
    if (model.related.isEmpty()) return
    val context = LocalContext.current
    Column(verticalArrangement = Arrangement.spacedBy(NjMastTheme.spacing.s)) {
        NjSectionLabel(title = stringResource(R.string.check_related_title))
        NjGroupedList(items = model.related) { line -> RelatedRow(line, context, navigator) }
    }
}

@Composable
private fun RelatedRow(line: RelatedLine, context: android.content.Context, navigator: FeatureNavigator) {
    NjRow(
        title = context.relatedTitle(line.title),
        sub = context.resolveRef(line.summary),
        lead = { NjRowLead(icon = "shield") },
        end = line.state?.let { stringResource(relatedWord(it)) },
        showChevron = true,
        onClick = { navigator.navigate(Route.ShieldSheet(line.featureId)) },
    )
}

@Composable
private fun MuteRow(
    model: CheckModel,
    navigator: FeatureNavigator,
    zone: ZoneId,
    unmuteFailed: Boolean,
    onUnmute: () -> Unit,
) {
    if (!model.canMute) return
    val context = LocalContext.current
    val mute = model.mute
    val title = when (mute) {
        MuteState.Off -> stringResource(R.string.check_mute_title)
        is MuteState.Until -> stringResource(R.string.check_muted_until, clockTime(context, mute.untilMs, zone))
        MuteState.UntilUnmuted -> stringResource(R.string.check_muted_until_unmuted)
    }
    val sub = when {
        unmuteFailed -> stringResource(R.string.check_unmute_failed)
        mute == MuteState.Off -> stringResource(R.string.check_mute_sub)
        else -> stringResource(R.string.check_mute_change)
    }
    NjGroupedList(items = listOf(model.kind)) { kind ->
        NjRow(
            title = title,
            sub = sub,
            lead = { NjRowLead(icon = "notifications_off") },
            showChevron = mute == MuteState.Off,
            onClick = { navigator.navigate(Route.MuteSheet(kind.key)) },
            actions = if (mute == MuteState.Off) {
                emptyList()
            } else {
                listOf(NjRowAction(label = stringResource(R.string.check_unmute), onClick = onUnmute))
            },
        )
    }
}

private val CONTENT_MAX_WIDTH = 640.dp
