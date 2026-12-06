package dev.nightjar.mast.ui.map.cell

import android.content.ActivityNotFoundException
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.text.format.DateFormat
import android.text.format.DateUtils
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.nightjar.mast.core.api.nav.Route
import dev.nightjar.mast.core.api.read.MapPosition
import dev.nightjar.mast.core.api.read.CheckResult
import dev.nightjar.mast.core.api.read.PositionSource
import dev.nightjar.mast.core.api.read.TrustCheckKind
import dev.nightjar.mast.core.api.ui.FeatureNavigator
import dev.nightjar.mast.ui.design.chart.core.ChartNetworkType
import dev.nightjar.mast.ui.design.component.kit.NjButton
import dev.nightjar.mast.ui.design.component.kit.NjButtonStyle
import dev.nightjar.mast.ui.design.component.kit.NjEmptyLine
import dev.nightjar.mast.ui.design.component.kit.NjKeyValue
import dev.nightjar.mast.ui.design.component.kit.NjKeyValueGroup
import dev.nightjar.mast.ui.design.component.kit.NjRow
import dev.nightjar.mast.ui.design.component.kit.NjRowLead
import dev.nightjar.mast.ui.design.component.kit.NjSectionLabel
import dev.nightjar.mast.ui.design.component.kit.NjTopBar
import dev.nightjar.mast.ui.design.component.kit.NjTopBarAction
import dev.nightjar.mast.ui.design.component.protect.CellPin
import dev.nightjar.mast.ui.design.component.protect.CellPinShape
import dev.nightjar.mast.ui.design.icon.NjSymbol
import dev.nightjar.mast.ui.design.theme.NjMastTheme
import dev.nightjar.mast.ui.map.R
import dev.nightjar.mast.ui.map.location.LocationUiState
import dev.nightjar.mast.ui.map.location.LocationViewModel
import dev.nightjar.mast.ui.map.tower.LinkedIncident
import dev.nightjar.mast.ui.map.tower.TowerUiState
import dev.nightjar.mast.ui.map.tower.TowerVerdict
import dev.nightjar.mast.core.api.model.tower.TowerState
import dev.nightjar.mast.core.api.model.tower.TowerStateSetter
import dev.nightjar.mast.ui.map.tower.TowerViewModel
import dev.nightjar.mast.ui.map.tower.TrustRow
import dev.nightjar.mast.ui.map.tower.TrustSave
import dev.nightjar.mast.ui.map.ui.dayTimeText
import dev.nightjar.mast.ui.map.ui.distanceDirectionText
import dev.nightjar.mast.ui.map.ui.distanceOnlyText
import dev.nightjar.mast.ui.map.ui.seenText
import dev.nightjar.mast.ui.map.ui.distanceText
import dev.nightjar.mast.ui.map.ui.durationText
import dev.nightjar.mast.ui.map.ui.incidentTitle
import dev.nightjar.mast.ui.map.ui.toChart
import dev.nightjar.mast.ui.map.ui.verdictWord
import java.time.LocalDate
import java.time.ZoneId
import java.util.Date
import nightjar.contract.v1.NetType

/** What the user does on the cell screen. */
internal class CellActions(
    val onBack: () -> Unit,
    val onTimeline: () -> Unit,
    val onShare: (TowerUiState.Ready) -> Unit,
    val onIncident: (Long) -> Unit,
    val onShowOnMap: () -> Unit,
    val onMarkTrusted: () -> Unit,
    val onClearTrusted: () -> Unit,
    val onMarkUntrusted: () -> Unit,
    val onClearUntrusted: () -> Unit,
    val onDismissAppMark: () -> Unit,
)

private val SIDE = 16.dp
private val SECTION_GAP = 20.dp
private val POSITION_HEIGHT = 140.dp
private val USE_HEIGHT = 56.dp

/** The cell screen, wired to its view model. */
@Composable
fun CellRoute(cellKey: String, navigator: FeatureNavigator) {
    val vm: TowerViewModel = hiltViewModel()
    LaunchedEffect(cellKey) { vm.load(cellKey) }
    val state by vm.uiState.collectAsStateWithLifecycle()
    val location: LocationViewModel = hiltViewModel()
    val locationState by location.uiState.collectAsStateWithLifecycle()
    // The user can allow location in the Android settings and come back: read it again each time.
    LifecycleResumeEffect(location) {
        location.refreshPermission()
        onPauseOrDispose { }
    }
    val fix = (locationState as? LocationUiState.Fixed)?.fix
    val context = LocalContext.current
    CellScreen(
        user = fix?.let { MapPosition(it.latitude, it.longitude) },
        state = state,
        actions = CellActions(
            onBack = navigator::back,
            onTimeline = { navigator.navigate(Route.Timeline(cellKey = cellKey)) },
            onShare = { ready -> shareCell(context, ready) },
            onIncident = { navigator.navigate(Route.Incident(it)) },
            onShowOnMap = { navigator.navigate(Route.Map(focusCellKey = cellKey)) },
            onMarkTrusted = vm::markTrusted,
            onClearTrusted = vm::clearTrusted,
            onMarkUntrusted = vm::markUntrusted,
            onClearUntrusted = vm::clearUntrusted,
            onDismissAppMark = vm::dismissAppMark,
        ),
    )
}

/**
 * The cell screen: the verdict header, the trust check, the linked incident, the position, the use of
 * the last 14 days, the actions and the identifiers. A cell is rated from this phone's own history.
 */
@Composable
internal fun CellScreen(
    state: TowerUiState,
    actions: CellActions,
    modifier: Modifier = Modifier,
    zone: ZoneId = ZoneId.systemDefault(),
    user: MapPosition? = null,
) {
    val colors = NjMastTheme.colors
    val ready = state as? TowerUiState.Ready
    Column(modifier.fillMaxSize().background(colors.bg)) {
        NjTopBar(
            title = ready?.identifiers?.cellId?.let { stringResource(R.string.cellscreen_title, it.toString()) }
                ?: stringResource(R.string.cellscreen_title_unknown_id),
            onBack = actions.onBack,
            actions = if (ready != null) {
                listOf(NjTopBarAction("view_timeline", stringResource(R.string.cellscreen_timeline), actions.onTimeline))
            } else {
                emptyList()
            },
        )
        when (state) {
            TowerUiState.Loading -> Notice(R.string.cellscreen_loading, "hourglass_top")
            TowerUiState.Unavailable -> Notice(R.string.cellscreen_unavailable, "cloud_off")
            TowerUiState.NotFound -> Notice(R.string.cellscreen_not_found, "help")
            is TowerUiState.Ready -> ReadyBody(state, actions, zone, user)
        }
    }
}

@Composable
private fun Notice(text: Int, icon: String) {
    Column(Modifier.fillMaxWidth().padding(SIDE)) {
        NjEmptyLine(stringResource(text), icon = icon)
    }
}

@Composable
private fun ReadyBody(state: TowerUiState.Ready, actions: CellActions, zone: ZoneId, user: MapPosition?) {
    Column(
        Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(horizontal = SIDE).padding(bottom = 24.dp),
        verticalArrangement = Arrangement.spacedBy(SECTION_GAP),
    ) {
        Header(state, zone, user)
        ChecksSection(state)
        NightJarDidCard(state)
        state.linkedIncident?.let { id -> IncidentSection(id, state.incident, actions.onIncident) }
        ButtonsRow(state, actions)
        PositionSection(state, actions.onShowOnMap)
        UseSection(state, zone)
        TechnicalSection(state, actions)
    }
}

// ----- Header.

/**
 * The header: the pin, "<carrier> <network> cell", the SIM, the distance and direction from the
 * phone and the time of use, and the verdict.
 */
@Composable
private fun Header(state: TowerUiState.Ready, zone: ZoneId, user: MapPosition?) {
    val colors = NjMastTheme.colors
    val context = LocalContext.current
    val kind = state.header()
    val verdict = stringResource(
        when (kind) {
            CellHeader.KNOWN -> R.string.cellscreen_verdict_known
            CellHeader.NEW -> R.string.cellscreen_verdict_new
            CellHeader.UNTRUSTED -> R.string.cellscreen_verdict_untrusted
            CellHeader.SUSPECT -> R.string.cellscreen_verdict_suspect
            CellHeader.NOT_CHECKED -> R.string.cellscreen_verdict_not_checked
        },
    )
    val stateFacts = stateFactsOf(state)
    val carrier = PlmnNames.bundled(context).nameOf(state.identifiers.plmn) ?: state.identifiers.plmn
    val net = netLabel(context, state.identifiers.netType)
    val title = when {
        carrier == null -> stringResource(R.string.cellscreen_head_title_no_carrier, net)
        else -> stringResource(R.string.cellscreen_head_title, carrier, net)
    }
    val sim = (state.servingSims?.firstOrNull() ?: state.uses.maxByOrNull { it.endMs }?.simIndex)
        ?.let { stringResource(R.string.cellscreen_sim, it + 1) }
    // The direction of an estimated position is invented, so an estimate gets a distance only.
    val estimated = state.positionSource != null && state.positionSource != PositionSource.DATABASE
    val where = if (estimated) {
        distanceOnlyText(context, user, state.position)?.let { stringResource(R.string.cellscreen_head_about, it) }
    } else {
        distanceDirectionText(context, user, state.position)
    }
    val last = state.uses.maxByOrNull { it.endMs }
    val time = last?.let {
        val text = seenText(context, it.startMs, if (state.seenNow()) null else it.endMs)
        val span = it.endMs - it.startMs
        if (text != null && !state.seenNow() && span >= MS_PER_MINUTE) {
            stringResource(R.string.cellscreen_head_time_span, text, durationText(span))
        } else {
            text
        }
    }
    val sub = listOfNotNull(sim, where, time).joinToString(SEPARATOR)
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Row(horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.CenterVertically) {
            CellPin(pinOf(state))
            Text(title, style = NjMastTheme.type.headline, color = colors.text1)
        }
        if (sub.isNotEmpty()) Text(sub, style = NjMastTheme.type.rowSub, color = colors.text2)
        Text(
            verdict,
            style = NjMastTheme.type.rowTitle.copy(fontWeight = FontWeight.Medium),
            color = colors.text1,
        )
        if (stateFacts.isNotEmpty()) {
            Text(stateFacts.joinToString(SEPARATOR), style = NjMastTheme.type.rowSub, color = colors.text2)
        }
    }
}

/**
 * The lines under the verdict: the calendar days on which the phone saw the tower, who set an
 * untrusted or trusted state, and the area of the app's untrusted mark. A fact that is not known
 * has no line.
 */
@Composable
private fun stateFactsOf(state: TowerUiState.Ready): List<String> = buildList {
    state.seenDays?.takeIf { it > 0 }?.let {
        add(pluralStringResource(R.plurals.cellscreen_seen_days, it, it))
    }
    val marked = state.state == TowerState.UNTRUSTED || state.userTrusted
    if (marked && state.stateSetBy == TowerStateSetter.USER) {
        add(stringResource(R.string.cellscreen_state_set_by_user))
    } else if (marked && state.stateSetBy == TowerStateSetter.APP) {
        add(stringResource(R.string.cellscreen_state_set_by_app))
    }
    // The area shows as a place or a tracking area, never as the raw key text. A key without a readable form has no line.
    when (val area = state.stateArea?.label()) {
        is AreaLabel.Gps -> add(stringResource(R.string.cellscreen_state_area_gps, area.latitude, area.longitude))
        is AreaLabel.Tower -> add(stringResource(R.string.cellscreen_state_area_tower, area.plmn, area.tac))
        null -> Unit
    }
}

// ----- Checks: one card per check.

@Composable
private fun ChecksSection(state: TowerUiState.Ready) {
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        NjSectionLabel(title = stringResource(R.string.cellscreen_trust_label))
        state.checks.forEach { row -> CheckCard(row, state) }
    }
}

@Composable
private fun CheckCard(row: TrustRow, state: TowerUiState.Ready) {
    val colors = NjMastTheme.colors
    val (icon, tint) = when (row.result) {
        CheckResult.PASS -> "check_circle" to colors.text2
        CheckResult.FAIL -> "cancel" to colors.text1
        CheckResult.NOT_CHECKED, CheckResult.UNAVAILABLE -> "circle" to colors.text4
        CheckResult.FIRST_SEEN_TODAY -> "circle" to colors.text2
    }
    val count = row.neighbourCount
    val detail = when {
        row.result == CheckResult.FAIL -> failDetail(row, state)
        // The neighbour row shows the measured count, also 0, as a plain fact.
        row.kind == TrustCheckKind.NEIGHBOURS && count != null ->
            pluralStringResource(R.plurals.cellscreen_check_neighbours_count, count, count)
        row.kind == TrustCheckKind.NEIGHBOURS && row.result == CheckResult.NOT_CHECKED ->
            stringResource(R.string.cellscreen_check_neighbours_unknown)
        row.modemLogsEncrypted -> stringResource(R.string.cellscreen_check_modem_logs_encrypted)
        else -> when (row.result) {
            CheckResult.FAIL -> failDetail(row, state)
            CheckResult.PASS -> passDetail(row)
            CheckResult.NOT_CHECKED -> stringResource(
                if (row.notMeasuredOn5g) R.string.cellscreen_note_not_measured_5g else R.string.cellscreen_result_not_measured,
            )
            CheckResult.UNAVAILABLE -> stringResource(R.string.cellscreen_result_unavailable)
            CheckResult.FIRST_SEEN_TODAY -> stringResource(R.string.cellscreen_check_seen_today)
        }
    }
    val result = stringResource(
        when (row.result) {
            CheckResult.PASS -> R.string.cellscreen_result_pass
            CheckResult.FAIL -> R.string.cellscreen_result_fail
            CheckResult.NOT_CHECKED -> R.string.cellscreen_result_not_measured
            CheckResult.UNAVAILABLE -> R.string.cellscreen_result_unavailable
            CheckResult.FIRST_SEEN_TODAY -> R.string.cellscreen_check_seen_today
        },
    )
    val muted = row.result == CheckResult.NOT_CHECKED || row.result == CheckResult.UNAVAILABLE
    val label = stageLabel(row.kind)
    Row(
        Modifier
            .fillMaxWidth()
            .background(colors.surface2, NjMastTheme.shapes.tile)
            .padding(horizontal = 14.dp, vertical = 12.dp)
            .semantics(mergeDescendants = true) { contentDescription = "$label, $result. $detail" },
        horizontalArrangement = Arrangement.spacedBy(14.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        NjSymbol(icon, contentDescription = null, size = 22.dp, color = tint)
        Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(label, style = NjMastTheme.type.rowTitle.copy(fontWeight = FontWeight.Medium), color = colors.text1)
            Text(detail, style = NjMastTheme.type.rowSub, color = if (muted) colors.text3 else colors.text2)
        }
    }
}

@Composable
private fun passDetail(row: TrustRow): String = stringResource(
    when (row.kind) {
        TrustCheckKind.SEEN_BEFORE -> R.string.cellscreen_check_seen_pass
        TrustCheckKind.DISTANCE -> R.string.cellscreen_check_distance_pass
        TrustCheckKind.BAND -> R.string.cellscreen_check_band_pass
        TrustCheckKind.NEIGHBOURS -> R.string.cellscreen_check_neighbours_pass
        TrustCheckKind.ENCRYPTION -> R.string.cellscreen_check_encryption_pass
    },
)

/**
 * What NightJar did for this cell. Only what is known shows: NightJar avoids a cell only while the user
 * has it marked untrusted, and never avoids a cell that the user marked trusted.
 */
@Composable
private fun NightJarDidCard(state: TowerUiState.Ready) {
    val colors = NjMastTheme.colors
    val (icon, text) = when {
        state.userUntrusted -> "block" to R.string.cellscreen_did_avoided
        state.userTrusted -> "verified" to R.string.cellscreen_did_trusted
        else -> return
    }
    Row(
        Modifier.fillMaxWidth().background(colors.surface2, NjMastTheme.shapes.tile).padding(horizontal = 14.dp, vertical = 12.dp),
        horizontalArrangement = Arrangement.spacedBy(14.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        NjSymbol(icon, contentDescription = null, size = 22.dp, color = colors.primary)
        Text(stringResource(text), style = NjMastTheme.type.rowSub, color = colors.text1)
    }
}

/** The two main actions: change the mark of the cell, and open the timeline of the cell. */
@Composable
private fun ButtonsRow(state: TowerUiState.Ready, actions: CellActions) {
    val idle = state.trustSave != TrustSave.SAVING
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Row(horizontalArrangement = Arrangement.spacedBy(12.dp), modifier = Modifier.fillMaxWidth()) {
            val (label, onClick) = when {
                state.userUntrusted -> R.string.cellscreen_remove_untrusted to actions.onClearUntrusted
                state.userTrusted -> R.string.cellscreen_remove_trusted to actions.onClearTrusted
                else -> R.string.cellscreen_mark_trusted to actions.onMarkTrusted
            }
            NjButton(
                text = stringResource(label),
                onClick = onClick,
                modifier = Modifier.weight(1f),
                style = NjButtonStyle.Tonal,
                enabled = idle,
            )
            NjButton(
                text = stringResource(R.string.cellscreen_show_timeline),
                onClick = actions.onTimeline,
                modifier = Modifier.weight(1f),
                style = NjButtonStyle.Tonal,
            )
        }
        if (!state.userUntrusted && !state.userTrusted) {
            // The mark that NightJar made from evidence stays until the user takes it off here.
            if (state.appUntrusted) {
                NjButton(
                    text = stringResource(R.string.cellscreen_remove_app_mark),
                    onClick = actions.onDismissAppMark,
                    modifier = Modifier.fillMaxWidth(),
                    style = NjButtonStyle.Tonal,
                    enabled = idle,
                )
            }
            NjButton(
                text = stringResource(R.string.cellscreen_mark_untrusted),
                onClick = actions.onMarkUntrusted,
                modifier = Modifier.fillMaxWidth(),
                style = NjButtonStyle.Text,
                icon = "block",
                enabled = idle,
            )
        }
        if (state.trustSave == TrustSave.FAILED) Cons(R.string.cellscreen_choice_failed)
    }
}

// ----- Trust check.

@Composable
private fun stageLabel(kind: TrustCheckKind): String = stringResource(
    when (kind) {
        TrustCheckKind.SEEN_BEFORE -> R.string.cellscreen_stage_seen
        TrustCheckKind.DISTANCE -> R.string.cellscreen_stage_distance
        TrustCheckKind.BAND -> R.string.cellscreen_stage_band
        TrustCheckKind.NEIGHBOURS -> R.string.cellscreen_stage_neighbours
        TrustCheckKind.ENCRYPTION -> R.string.cellscreen_stage_encryption
    },
)

@Composable
private fun failDetail(row: TrustRow, state: TowerUiState.Ready): String = when (row.kind) {
    TrustCheckKind.SEEN_BEFORE -> stringResource(R.string.cellscreen_check_seen_fail)
    TrustCheckKind.DISTANCE -> {
        val measured = state.measuredMetres
        val claimed = state.claimedMetres
        if (measured != null && claimed != null) {
            stringResource(R.string.cellscreen_check_distance_fail_values, distanceText(measured), distanceText(claimed))
        } else {
            stringResource(R.string.cellscreen_check_distance_fail)
        }
    }
    TrustCheckKind.BAND -> stringResource(R.string.cellscreen_check_band_fail)
    TrustCheckKind.NEIGHBOURS -> stringResource(R.string.cellscreen_check_neighbours_fail)
    TrustCheckKind.ENCRYPTION -> stringResource(R.string.cellscreen_check_encryption_fail)
}

// ----- Incident.

/**
 * The newest incident that names the cell: its type, verdict, SIMs and time. While the incident
 * loads, or when it cannot be read, the row still opens it by ID.
 */
@Composable
private fun IncidentSection(incidentId: Long, incident: LinkedIncident?, onOpen: (Long) -> Unit) {
    val context = LocalContext.current
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        NjSectionLabel(title = stringResource(R.string.cellscreen_incident_label))
        if (incident == null) {
            NjRow(
                title = stringResource(R.string.cellscreen_incident_row),
                lead = { NjRowLead("error") },
                showChevron = true,
                onClick = { onOpen(incidentId) },
            )
        } else {
            val parts = buildList {
                add(verdictWord(incident.verdict))
                incident.sims.forEach { add(stringResource(R.string.cellscreen_sim, it + 1)) }
                add(
                    incident.endMs?.let { stringResource(R.string.cellscreen_incident_ended, timeText(context, it)) }
                        ?: stringResource(R.string.cellscreen_incident_open),
                )
            }
            NjRow(
                title = incidentTitle(incident.type),
                sub = parts.joinToString(SEPARATOR),
                lead = { NjRowLead("error") },
                end = dayTimeText(incident.startMs),
                showChevron = true,
                onClick = { onOpen(incident.id) },
            )
        }
    }
}

private const val SEPARATOR = " · "

// ----- Position.

@Composable
private fun PositionSection(state: TowerUiState.Ready, onShowOnMap: () -> Unit) {
    val colors = NjMastTheme.colors
    val position = state.position
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        NjSectionLabel(
            title = stringResource(R.string.cellscreen_position_label),
            aside = state.uncertaintyM?.takeIf { position != null }
                ?.let { stringResource(R.string.cellscreen_position_aside, distanceText(it)) },
        )
        if (position == null) {
            NjEmptyLine(stringResource(R.string.cellscreen_position_none), icon = "location_on")
            return@Column
        }
        val description = stringResource(R.string.cellscreen_position_cd)
        Box(
            Modifier
                .fillMaxWidth()
                .height(POSITION_HEIGHT)
                .clip(NjMastTheme.shapes.tile)
                .background(colors.surface2)
                .semantics { contentDescription = description },
            contentAlignment = Alignment.Center,
        ) {
            Canvas(Modifier.fillMaxSize()) {
                val step = 32.dp.toPx()
                var x = step
                while (x < size.width) {
                    drawLine(colors.surface3, Offset(x, 0f), Offset(x, size.height), 1.dp.toPx())
                    x += step
                }
                var y = step
                while (y < size.height) {
                    drawLine(colors.surface3, Offset(0f, y), Offset(size.width, y), 1.dp.toPx())
                    y += step
                }
                val radius = size.minDimension * UNCERTAINTY_FRACTION
                drawCircle(
                    colors.text2.copy(alpha = 0.10f),
                    radius = radius,
                    center = center,
                )
                drawCircle(
                    colors.text2,
                    radius = radius,
                    center = center,
                    style = Stroke(width = 1.5.dp.toPx(), pathEffect = PathEffect.dashPathEffect(floatArrayOf(6.dp.toPx(), 5.dp.toPx()))),
                )
            }
            CellPin(shape = pinOf(state))
        }
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
            Spacer(Modifier.weight(1f))
            NjButton(
                text = stringResource(R.string.cellscreen_position_show),
                onClick = onShowOnMap,
                style = NjButtonStyle.Tonal,
                icon = "map",
                compact = true,
            )
        }
    }
}

private const val UNCERTAINTY_FRACTION = 0.34f

private fun pinOf(state: TowerUiState.Ready): CellPinShape = when (state.verdict) {
    TowerVerdict.UNTRUSTED -> CellPinShape.Untrusted
    TowerVerdict.SUSPECT -> CellPinShape.Incident
    TowerVerdict.NEW -> CellPinShape.New
    TowerVerdict.TRUSTED, TowerVerdict.NOT_CHECKED -> CellPinShape.Known
}

// ----- Use.

@Composable
private fun UseSection(state: TowerUiState.Ready, zone: ZoneId) {
    val colors = NjMastTheme.colors
    val context = LocalContext.current
    val cu = cellUse(state, zone)
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        NjSectionLabel(title = stringResource(R.string.cellscreen_use_label), aside = stringResource(R.string.cellscreen_use_aside, USE_DAYS))
        if (cu.isEmpty) {
            NjEmptyLine(stringResource(R.string.cellscreen_use_none, USE_DAYS), icon = "history")
        } else {
            UseBars(cu)
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                val small = NjMastTheme.type.tag
                Text(dayText(context, cu.firstDay, zone), style = small, color = colors.text3)
                if (cu.useCount == 1) {
                    Text(
                        stringResource(R.string.cellscreen_use_once, durationText(cu.totalMs)),
                        style = small,
                        color = colors.text3,
                    )
                }
                Text(dayText(context, cu.lastDay, zone), style = small, color = colors.text3)
            }
            Stats(state, cu)
        }
    }
}

@Composable
private fun UseBars(cu: CellUse) {
    val colors = NjMastTheme.colors
    val description = stringResource(R.string.cellscreen_use_cd, USE_DAYS)
    Row(
        Modifier.fillMaxWidth().height(USE_HEIGHT).semantics { contentDescription = description },
        horizontalArrangement = Arrangement.spacedBy(3.dp),
        verticalAlignment = Alignment.Bottom,
    ) {
        cu.perDayMs.forEach { ms ->
            val fraction = if (cu.maxMs > 0) ms.toFloat() / cu.maxMs.toFloat() else 0f
            val bar = if (ms > 0L) (USE_HEIGHT * fraction).coerceAtLeast(4.dp) else 2.dp
            Box(
                Modifier
                    .weight(1f)
                    .height(bar)
                    .background(if (ms > 0L) colors.primary else colors.text4, RoundedCornerShape(topStart = 3.dp, topEnd = 3.dp)),
            )
        }
    }
}

@Composable
private fun Stats(state: TowerUiState.Ready, cu: CellUse) {
    val context = LocalContext.current
    val first = state.firstSeen()
    val now = state.seenNow()
    val last = state.lastSeen()
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Stat(hoursText(cu.totalMs), stringResource(R.string.cellscreen_stat_hours), Modifier.weight(1f))
        Stat(first?.let { dateText(context, it) } ?: stringResource(R.string.cellscreen_not_known), stringResource(R.string.cellscreen_stat_first), Modifier.weight(1f))
        Stat(
            if (now) stringResource(R.string.cellscreen_stat_now) else last?.let { dateText(context, it) } ?: stringResource(R.string.cellscreen_not_known),
            stringResource(R.string.cellscreen_stat_last),
            Modifier.weight(1f),
        )
    }
}

@Composable
private fun Stat(value: String, label: String, modifier: Modifier) {
    val colors = NjMastTheme.colors
    Column(
        modifier.background(colors.surface2, NjMastTheme.shapes.tile).padding(12.dp),
        verticalArrangement = Arrangement.spacedBy(2.dp),
    ) {
        Text(value, style = NjMastTheme.type.cardTitle, color = colors.text1, maxLines = 1)
        Text(label, style = NjMastTheme.type.sub, color = colors.text3)
    }
}

@Composable
private fun Cons(text: Int) {
    Text(stringResource(text), style = NjMastTheme.type.sub, color = NjMastTheme.colors.text3)
}

// ----- Technical.

@Composable
private fun TechnicalSection(state: TowerUiState.Ready, actions: CellActions) {
    val context = LocalContext.current
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        NjSectionLabel(title = stringResource(R.string.cellscreen_ids_label))
        NjKeyValueGroup(identifierRows(context, state).map { NjKeyValue(it.first, it.second, code = true) })
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            NjButton(
                text = stringResource(R.string.cellscreen_ids_copy),
                onClick = { copyIdentifiers(context, state) },
                style = NjButtonStyle.Text,
                icon = "content_copy",
                compact = true,
            )
            NjButton(
                text = stringResource(R.string.cellscreen_ids_share),
                onClick = { actions.onShare(state) },
                style = NjButtonStyle.Text,
                icon = "share",
                compact = true,
            )
        }
    }
}

/** Copies the identifiers as plain text to the clipboard. No position goes into the text. */
private fun copyIdentifiers(context: Context, state: TowerUiState.Ready) {
    val text = identifierRows(context, state).joinToString("\n") { "${it.first}: ${it.second}" }
    val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager ?: return
    clipboard.setPrimaryClip(ClipData.newPlainText(context.getString(R.string.cellscreen_ids_share_title), text))
}

/**
 * The identifier rows as label and value: cell ID, PLMN, TAC or LAC, ARFCN, PCI or BSIC, the band
 * when the radio gave one, the timing advance and the first time seen. A value that is not known
 * reads "Not known".
 */
internal fun identifierRows(context: Context, state: TowerUiState.Ready): List<Pair<String, String>> {
    val ids = state.identifiers
    val unknown = context.getString(R.string.cellscreen_not_known)
    val cell = ids.cellId?.let { context.getString(R.string.cellscreen_id_cell_value, it.toString(), hexOf(it)) } ?: unknown
    val ta = ids.timingAdvanceMetres?.let { distanceText(context, it) } ?: unknown
    val first = ids.firstSeenMs?.let { dateText(context, it) } ?: unknown
    val twoOrThreeG = ids.netType == NetType.NET_TYPE_GSM || ids.netType == NetType.NET_TYPE_UMTS
    val area = context.getString(if (twoOrThreeG) R.string.cellscreen_id_area_lac else R.string.cellscreen_id_area_tac)
    val pci = context.getString(if (ids.netType == NetType.NET_TYPE_GSM) R.string.cellscreen_id_bsic else R.string.cellscreen_id_pci)
    return buildList {
        add(context.getString(R.string.cellscreen_id_cell) to cell)
        add(context.getString(R.string.cellscreen_id_plmn) to (ids.plmn ?: unknown))
        add(area to (ids.area?.toString() ?: unknown))
        add(context.getString(R.string.cellscreen_id_arfcn) to (ids.arfcn?.toString() ?: unknown))
        add(pci to (ids.pci?.toString() ?: unknown))
        state.band?.let { add(context.getString(R.string.cellscreen_id_band) to it) }
        add(context.getString(R.string.cellscreen_id_ta) to ta)
        add(context.getString(R.string.cellscreen_id_first_seen) to first)
    }
}

/** Shares the identifiers as plain text. No position goes into the text. */
private fun shareCell(context: Context, state: TowerUiState.Ready) {
    val text = identifierRows(context, state).joinToString("\n") { "${it.first}: ${it.second}" }
    val send = Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT, text)
    try {
        context.startActivity(
            Intent.createChooser(send, context.getString(R.string.cellscreen_ids_share_title))
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
        )
    } catch (_: ActivityNotFoundException) {
        // No app can share text. Nothing else to do.
    }
}

// ----- Text.

@Composable
private fun netLabel(type: NetType): String = netLabel(LocalContext.current, type)

internal fun netLabel(context: Context, type: NetType): String = context.getString(
    when (type.toChart()) {
        ChartNetworkType.TwoG -> R.string.cellscreen_net_2g
        ChartNetworkType.ThreeG -> R.string.cellscreen_net_3g
        ChartNetworkType.FourG -> R.string.cellscreen_net_4g
        ChartNetworkType.FiveG -> R.string.cellscreen_net_5g
        null -> R.string.cellscreen_not_known
    },
)

private fun dateText(context: Context, ms: Long): String = DateFormat.getMediumDateFormat(context).format(Date(ms))

private fun timeText(context: Context, ms: Long): String = DateUtils.formatDateTime(context, ms, DateUtils.FORMAT_SHOW_TIME)

private fun dayText(context: Context, day: LocalDate, zone: ZoneId): String =
    DateUtils.formatDateTime(
        context,
        day.atStartOfDay(zone).toInstant().toEpochMilli(),
        DateUtils.FORMAT_SHOW_DATE or DateUtils.FORMAT_NO_YEAR or DateUtils.FORMAT_ABBREV_MONTH,
    )

/** Whole hours for a long time and minutes for a short one. */
@Composable
private fun hoursText(ms: Long): String {
    val hours = ms / MS_PER_HOUR
    return if (hours >= 1) stringResource(R.string.cellscreen_hours, hours.toInt()) else durationText(ms)
}

private const val MS_PER_HOUR = 3_600_000L
private const val MS_PER_MINUTE = 60_000L
