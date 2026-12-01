package dev.nightjar.mast.ui.map.ui

import android.content.Context
import android.text.format.DateUtils
import androidx.compose.runtime.Composable
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import dev.nightjar.mast.core.api.model.detection.IncidentType
import dev.nightjar.mast.core.api.model.detection.Verdict
import dev.nightjar.mast.core.api.model.policy.Level
import dev.nightjar.mast.core.api.read.CheckKind
import dev.nightjar.mast.core.api.read.TowerTrust
import dev.nightjar.mast.ui.design.chart.core.ChartNetworkType
import dev.nightjar.mast.ui.map.R
import dev.nightjar.mast.ui.map.vm.MapCell
import dev.nightjar.mast.ui.map.vm.MapIncident
import nightjar.contract.v1.NetType
import java.util.Locale

/*
 * Words for the map screens. Every helper reads a string resource, so the text stays in the string
 * files. The helpers that need a Context also have a plain overload for tests of the text.
 */

private const val MILLIS_PER_MINUTE = 60_000L
private const val MINUTES_PER_HOUR = 60L
private const val METRES_PER_KILOMETRE = 1_000
private const val ONE_DECIMAL = 10

@Composable
internal fun verdictWord(verdict: Verdict): String = stringResource(
    when (verdict) {
        Verdict.LIKELY_ATTACK -> R.string.mapscreen_verdict_likely_attack
        Verdict.WORTH_A_LOOK -> R.string.mapscreen_verdict_worth_a_look
        Verdict.INFO -> R.string.mapscreen_verdict_info
    },
)

@Composable
internal fun incidentTitle(type: IncidentType?): String = stringResource(incidentTitleRes(type))

internal fun incidentTitleRes(type: IncidentType?): Int = when (type) {
    IncidentType.FORCED_2G -> R.string.mapscreen_type_forced_2g
    IncidentType.ENCRYPTION_OFF -> R.string.mapscreen_type_encryption_off
    IncidentType.SIM_ID_REQUESTED -> R.string.mapscreen_type_sim_id
    IncidentType.UNTRUSTED_TOWER -> R.string.mapscreen_type_untrusted_cell
    IncidentType.LOCKED_OUT -> R.string.mapscreen_type_locked_out
    IncidentType.LOCATION_REQUESTED -> R.string.mapscreen_type_location
    IncidentType.SIM_COMMAND -> R.string.mapscreen_type_sim_command
    IncidentType.FORWARDING_CHANGED -> R.string.mapscreen_type_forwarding
    IncidentType.MODEM_CRASHED -> R.string.mapscreen_type_modem_crashed
    IncidentType.SERVICE_DROPPED -> R.string.mapscreen_type_service_dropped
    IncidentType.DEVICE_INTEGRITY -> R.string.mapscreen_type_integrity
    IncidentType.INFO_ONLY, null -> R.string.mapscreen_type_info
}

@Composable
internal fun incidentMarkDescription(incident: MapIncident): String =
    stringResource(R.string.mapscreen_row_incident_sub, incidentTitle(incident.type), verdictWord(incident.verdict))

@Composable
internal fun checkTitle(kind: CheckKind): String = stringResource(
    when (kind) {
        CheckKind.ENCRYPTION -> R.string.mapscreen_check_encryption
        CheckKind.NETWORK_TYPE -> R.string.mapscreen_check_network
        CheckKind.IDENTITY_REQUESTS -> R.string.mapscreen_check_identity
        CheckKind.LOCATION_REQUESTS -> R.string.mapscreen_check_location
        CheckKind.CELL_IDENTITY -> R.string.mapscreen_check_cell
        CheckKind.SERVICE -> R.string.mapscreen_check_service
        CheckKind.SIM -> R.string.mapscreen_check_sim
        CheckKind.CALL_FORWARDING -> R.string.mapscreen_check_forwarding
        CheckKind.MODEM -> R.string.mapscreen_check_modem
    },
)

@Composable
internal fun trustWord(trust: TowerTrust): String = stringResource(trustWordRes(trust))

internal fun trustWordRes(trust: TowerTrust): Int = when (trust) {
    TowerTrust.TRUSTED -> R.string.mapscreen_trust_known
    TowerTrust.NEW -> R.string.mapscreen_trust_new
    TowerTrust.UNTRUSTED -> R.string.mapscreen_trust_untrusted
    TowerTrust.UNKNOWN -> R.string.mapscreen_trust_unknown
}

@Composable
internal fun netLabel(type: NetType?): String = stringResource(netLabelRes(type))

/** The network ramp type of a radio, or null for a type without a ramp colour. */
internal fun NetType.toChart(): ChartNetworkType? = when (this) {
    NetType.NET_TYPE_NR_SA, NetType.NET_TYPE_NR_NSA, NetType.NET_TYPE_NTN_NR -> ChartNetworkType.FiveG
    NetType.NET_TYPE_LTE, NetType.NET_TYPE_NTN_NB_IOT -> ChartNetworkType.FourG
    NetType.NET_TYPE_UMTS -> ChartNetworkType.ThreeG
    NetType.NET_TYPE_GSM -> ChartNetworkType.TwoG
    else -> null
}

internal fun netLabelRes(type: NetType?): Int = when (type?.toChart()) {
    ChartNetworkType.FiveG -> R.string.mapscreen_net_5g
    ChartNetworkType.FourG -> R.string.mapscreen_net_4g
    ChartNetworkType.ThreeG -> R.string.mapscreen_net_3g
    ChartNetworkType.TwoG -> R.string.mapscreen_net_2g
    null -> R.string.mapscreen_net_unknown
}

@Composable
internal fun cellTitle(cell: MapCell): String = cell.cellId
    ?.let { stringResource(R.string.mapscreen_row_cell, it.toString()) }
    ?: stringResource(R.string.mapscreen_row_cell_unknown_id)

@Composable
internal fun levelWord(level: Level): String = stringResource(
    when (level) {
        Level.WATCH -> R.string.mapscreen_place_level_watch
        Level.GUARD -> R.string.mapscreen_place_level_guard
        Level.LOCKDOWN -> R.string.mapscreen_place_level_lockdown
    },
)

@Composable
internal fun levelLine(level: Level): String = stringResource(
    when (level) {
        Level.WATCH -> R.string.mapscreen_place_level_watch_line
        Level.GUARD -> R.string.mapscreen_place_level_guard_line
        Level.LOCKDOWN -> R.string.mapscreen_place_level_lockdown_line
    },
)

/** A length such as "340 m" or "1.2 km". */
@Composable
internal fun distanceText(metres: Int): String = distanceText(LocalContext.current, metres)

internal fun distanceText(context: Context, metres: Int): String =
    if (metres < METRES_PER_KILOMETRE) {
        context.getString(R.string.mapscreen_distance_m, metres)
    } else {
        val tenths = (metres * ONE_DECIMAL + METRES_PER_KILOMETRE / 2) / METRES_PER_KILOMETRE
        val text = String.format(Locale.getDefault(), "%d.%d", tenths / ONE_DECIMAL, tenths % ONE_DECIMAL)
        context.getString(R.string.mapscreen_distance_km, text)
    }

/** A duration such as "4 min" or "2 h 5 min". */
@Composable
internal fun durationText(ms: Long): String = durationText(LocalContext.current, ms)

internal fun durationText(context: Context, ms: Long): String {
    val minutes = (ms / MILLIS_PER_MINUTE).coerceAtLeast(if (ms > 0) 1 else 0)
    val hours = minutes / MINUTES_PER_HOUR
    return if (hours == 0L) {
        context.getString(R.string.mapscreen_duration_minutes, minutes.toInt())
    } else {
        context.getString(R.string.mapscreen_duration_hours, hours.toInt(), (minutes % MINUTES_PER_HOUR).toInt())
    }
}

/** The weekday and time of [ms] in the phone's own time format, for example "Mon 14:01". */
@Composable
internal fun dayTimeText(ms: Long): String = dayTimeText(LocalContext.current, ms)

internal fun dayTimeText(context: Context, ms: Long): String = DateUtils.formatDateTime(
    context,
    ms,
    DateUtils.FORMAT_SHOW_TIME or DateUtils.FORMAT_SHOW_WEEKDAY or DateUtils.FORMAT_ABBREV_WEEKDAY,
)
