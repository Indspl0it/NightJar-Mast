package dev.nightjar.mast.ui.incident.detail.ui

import android.content.Context
import androidx.annotation.ArrayRes
import androidx.annotation.StringRes
import dev.nightjar.mast.core.api.model.detection.IncidentType
import dev.nightjar.mast.core.api.model.detection.Verdict
import dev.nightjar.mast.ui.design.chart.core.ChartNetworkType
import dev.nightjar.mast.ui.design.component.kit.NjBadgeTone
import dev.nightjar.mast.ui.incident.R
import nightjar.contract.v1.NetType
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.format.TextStyle
import java.util.Locale

/** The badge tone of a verdict: the one severity mark of the screen. A note has no severity. */
fun Verdict.tone(): NjBadgeTone = when (this) {
    Verdict.LIKELY_ATTACK -> NjBadgeTone.Hi
    Verdict.WORTH_A_LOOK -> NjBadgeTone.Mid
    Verdict.INFO -> NjBadgeTone.Neutral
}

/** The Material Symbols name of the header badge of a verdict. */
fun Verdict.icon(): String = when (this) {
    Verdict.LIKELY_ATTACK -> "gpp_maybe"
    Verdict.WORTH_A_LOOK -> "visibility"
    Verdict.INFO -> "info"
}

/** The verdict word. */
@StringRes
fun Verdict.wordRes(): Int = when (this) {
    Verdict.LIKELY_ATTACK -> R.string.incident_verdict_bad
    Verdict.WORTH_A_LOOK -> R.string.incident_verdict_warn
    Verdict.INFO -> R.string.incident_verdict_info
}

/**
 * The second header line: what kind of incident this is. A note about a network type change reads
 * "Network type", because a note about a downgrade is not a forced downgrade.
 */
@StringRes
fun kindRes(type: IncidentType, verdict: Verdict, simSetting: Boolean = false): Int = when {
    simSetting -> R.string.incident_kind_suci_clear
    else -> kindOfType(type, verdict)
}

@StringRes
private fun kindOfType(type: IncidentType, verdict: Verdict): Int = when (type) {
    IncidentType.FORCED_2G ->
        if (verdict == Verdict.INFO) R.string.incident_kind_network_type else R.string.incident_kind_forced_2g
    IncidentType.ENCRYPTION_OFF -> R.string.incident_kind_encryption_off
    IncidentType.SIM_ID_REQUESTED -> R.string.incident_kind_sim_id
    IncidentType.UNTRUSTED_TOWER -> R.string.incident_kind_untrusted_cell
    IncidentType.LOCKED_OUT -> R.string.incident_kind_locked_out
    IncidentType.LOCATION_REQUESTED -> R.string.incident_kind_location
    IncidentType.SIM_COMMAND -> R.string.incident_kind_sim_command
    IncidentType.FORWARDING_CHANGED -> R.string.incident_kind_forwarding
    IncidentType.MODEM_CRASHED -> R.string.incident_kind_modem_crashed
    IncidentType.SERVICE_DROPPED -> R.string.incident_kind_service_dropped
    IncidentType.DEVICE_INTEGRITY -> R.string.incident_kind_integrity
    IncidentType.NETWORK_DOWNGRADED -> R.string.incident_kind_network_type
}

/** The harmless causes of "Can also happen when". Every type has at least one. */
@ArrayRes
fun harmlessRes(type: IncidentType, verdict: Verdict, simSetting: Boolean = false): Int = when {
    simSetting -> R.array.incident_harmless_suci_clear
    else -> harmlessOfType(type, verdict)
}

@ArrayRes
private fun harmlessOfType(type: IncidentType, verdict: Verdict): Int = when (type) {
    IncidentType.FORCED_2G ->
        if (verdict == Verdict.INFO) R.array.incident_harmless_network_type else R.array.incident_harmless_forced_2g
    IncidentType.ENCRYPTION_OFF -> R.array.incident_harmless_encryption_off
    IncidentType.SIM_ID_REQUESTED -> R.array.incident_harmless_sim_id
    IncidentType.UNTRUSTED_TOWER -> R.array.incident_harmless_untrusted_cell
    IncidentType.LOCKED_OUT -> R.array.incident_harmless_locked_out
    IncidentType.LOCATION_REQUESTED -> R.array.incident_harmless_location
    IncidentType.SIM_COMMAND -> R.array.incident_harmless_sim_command
    IncidentType.FORWARDING_CHANGED -> R.array.incident_harmless_forwarding
    IncidentType.MODEM_CRASHED -> R.array.incident_harmless_modem_crashed
    IncidentType.SERVICE_DROPPED -> R.array.incident_harmless_service_dropped
    IncidentType.DEVICE_INTEGRITY -> R.array.incident_harmless_integrity
    IncidentType.NETWORK_DOWNGRADED -> R.array.incident_harmless_network_type
}

/** The network ramp type of a radio, or null for a type without a ramp colour. */
fun NetType.toChart(): ChartNetworkType? = when (this) {
    NetType.NET_TYPE_NR_SA, NetType.NET_TYPE_NR_NSA, NetType.NET_TYPE_NTN_NR -> ChartNetworkType.FiveG
    NetType.NET_TYPE_LTE, NetType.NET_TYPE_NTN_NB_IOT -> ChartNetworkType.FourG
    NetType.NET_TYPE_UMTS -> ChartNetworkType.ThreeG
    NetType.NET_TYPE_GSM -> ChartNetworkType.TwoG
    else -> null
}

/** The short name of a network type: "5G", "4G", "3G" or "2G". */
fun ChartNetworkType.label(): String = when (this) {
    ChartNetworkType.FiveG -> "5G"
    ChartNetworkType.FourG -> "4G"
    ChartNetworkType.ThreeG -> "3G"
    ChartNetworkType.TwoG -> "2G"
}

private val CLOCK = DateTimeFormatter.ofPattern("HH:mm", Locale.ROOT)
private val CLOCK_SECONDS = DateTimeFormatter.ofPattern("HH:mm:ss", Locale.ROOT)
private val CLOCK_TENTHS = DateTimeFormatter.ofPattern("HH:mm:ss.S", Locale.ROOT)

/** A time of day in 24 hour form, "14:01". */
fun clockLabel(ms: Long, zone: ZoneId): String = CLOCK.format(Instant.ofEpochMilli(ms).atZone(zone))

/** A time of day with seconds, "14:01:09". */
fun clockSeconds(ms: Long, zone: ZoneId): String = CLOCK_SECONDS.format(Instant.ofEpochMilli(ms).atZone(zone))

/** A time of day with a tenth of a second, "14:01:09.7". */
fun clockTenths(ms: Long, zone: ZoneId): String = CLOCK_TENTHS.format(Instant.ofEpochMilli(ms).atZone(zone))

/** Days back from today that still show a weekday word. */
private const val WEEKDAY_DAYS = 6L

/** "Today 14:02", "Yesterday 09:10", "Sun 16:30" within a week, or "19 Nov 09:10" earlier. */
fun whenLabel(context: Context, ms: Long, nowMs: Long, zone: ZoneId, locale: Locale = Locale.getDefault()): String {
    val at = Instant.ofEpochMilli(ms).atZone(zone)
    val today = Instant.ofEpochMilli(nowMs).atZone(zone).toLocalDate()
    val day = at.toLocalDate()
    val time = CLOCK.format(at)
    val resources = context.resources
    return when {
        day == today -> resources.getString(R.string.incident_when_today, time)
        day == today.minusDays(1) -> resources.getString(R.string.incident_when_yesterday, time)
        day.isAfter(today.minusDays(WEEKDAY_DAYS)) && day.isBefore(today) -> resources.getString(
            R.string.incident_when_weekday,
            day.dayOfWeek.getDisplayName(TextStyle.SHORT, locale),
            time,
        )
        else -> resources.getString(R.string.incident_when_date, DateTimeFormatter.ofPattern("d MMM", locale).format(at), time)
    }
}

/**
 * The time line of an incident: "Today 14:01–14:05 · Ended", "Today 14:01 · Ongoing" or
 * "Today 09:12 · 40 s". An incident of under a minute shows its length in seconds.
 */
fun rangeLabel(context: Context, startMs: Long, endMs: Long, open: Boolean, nowMs: Long, zone: ZoneId): String {
    val resources = context.resources
    val first = whenLabel(context, startMs, nowMs, zone)
    val seconds = ((endMs - startMs) / MS_PER_SECOND).toInt()
    return when {
        open -> resources.getString(R.string.incident_range_ongoing, first)
        seconds < SECONDS_PER_MINUTE ->
            resources.getString(R.string.incident_range_seconds, first, seconds.coerceAtLeast(1))
        else -> resources.getString(R.string.incident_range_ended, first, clockLabel(endMs, zone))
    }
}

private const val MS_PER_SECOND = 1_000L
private const val SECONDS_PER_MINUTE = 60
