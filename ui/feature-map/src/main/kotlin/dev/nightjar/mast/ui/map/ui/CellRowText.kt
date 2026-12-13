package dev.nightjar.mast.ui.map.ui

import android.content.Context
import android.text.format.DateUtils
import dev.nightjar.mast.core.api.model.detection.IncidentType
import dev.nightjar.mast.core.api.read.MapPosition
import dev.nightjar.mast.core.api.read.TrustReason
import dev.nightjar.mast.ui.map.R
import dev.nightjar.mast.ui.map.cell.PlmnNames
import dev.nightjar.mast.ui.map.vm.MapCell
import java.time.Instant
import java.time.ZoneId
import kotlin.math.asin
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sqrt

/** The great-circle distance between two positions in metres. */
internal fun distanceBetweenM(a: MapPosition, b: MapPosition): Double {
    val p1 = Math.toRadians(a.lat)
    val p2 = Math.toRadians(b.lat)
    val dp = p2 - p1
    val dl = Math.toRadians(b.lon - a.lon)
    val h = sin(dp / 2).let { it * it } + cos(p1) * cos(p2) * sin(dl / 2).let { it * it }
    return 2 * EARTH_RADIUS_M * asin(sqrt(h.coerceIn(0.0, 1.0)))
}

/** The initial bearing from [from] to [to] in degrees, 0 (north) up to 360, clockwise. */
internal fun bearingBetweenDeg(from: MapPosition, to: MapPosition): Double {
    val p1 = Math.toRadians(from.lat)
    val p2 = Math.toRadians(to.lat)
    val dl = Math.toRadians(to.lon - from.lon)
    val y = sin(dl) * cos(p2)
    val x = cos(p1) * sin(p2) - sin(p1) * cos(p2) * cos(dl)
    return (Math.toDegrees(atan2(y, x)) + 360.0) % 360.0
}

/** The compass sector of [bearingDeg]: 0 north, 1 north-east, ... 7 north-west. */
internal fun compassSector(bearingDeg: Double): Int = (((bearingDeg % 360.0) + 360.0) % 360.0 / 45.0).roundToInt() % 8

private val DIRECTION_RES = intArrayOf(
    R.string.mapscreen_dir_n,
    R.string.mapscreen_dir_ne,
    R.string.mapscreen_dir_e,
    R.string.mapscreen_dir_se,
    R.string.mapscreen_dir_s,
    R.string.mapscreen_dir_sw,
    R.string.mapscreen_dir_w,
    R.string.mapscreen_dir_nw,
)

/** "1.2 km west" from [user] to the cell, or null when the cell or the user has no position. */
internal fun distanceDirectionText(context: Context, user: MapPosition?, cell: MapCell): String? =
    distanceDirectionText(context, user, cell.position)

/** "1.2 km west" from [user] to [to], or null when either has no position. */
internal fun distanceDirectionText(context: Context, user: MapPosition?, to: MapPosition?): String? {
    val target = to ?: return null
    val from = user ?: return null
    val metres = distanceBetweenM(from, target).roundToInt()
    val direction = context.getString(DIRECTION_RES[compassSector(bearingBetweenDeg(from, target))])
    return context.getString(R.string.mapscreen_row_where, distanceText(context, metres), direction)
}

/** "1.2 km" from [user] to [to] with no direction, or null when either has no position. */
internal fun distanceOnlyText(context: Context, user: MapPosition?, to: MapPosition?): String? {
    val target = to ?: return null
    val from = user ?: return null
    return distanceText(context, distanceBetweenM(from, target).roundToInt())
}

/**
 * The time the phone used the cell: "14:01–14:03", "since 13:40", or a single time. A range that ends on
 * a later day names the day at both ends ("Fri, 15:39–Sat, 14:11"), also when it ends today: an end with
 * no day reads as the same day as the start. Null when not known.
 */
internal fun seenText(context: Context, fromMs: Long?, toMs: Long?): String? {
    if (fromMs == null) return null
    val start = timeLabel(context, fromMs)
    if (toMs == null) return context.getString(R.string.mapscreen_row_since, start)
    if (toMs - fromMs < MIN_SPAN_MS) return start
    val zone = ZoneId.systemDefault()
    val sameDay = Instant.ofEpochMilli(fromMs).atZone(zone).toLocalDate() == Instant.ofEpochMilli(toMs).atZone(zone).toLocalDate()
    return if (sameDay) {
        context.getString(R.string.mapscreen_row_range, start, DateUtils.formatDateTime(context, toMs, DateUtils.FORMAT_SHOW_TIME))
    } else {
        context.getString(R.string.mapscreen_row_range, dayTimeText(context, fromMs), dayTimeText(context, toMs))
    }
}

private fun timeLabel(context: Context, ms: Long): String =
    if (DateUtils.isToday(ms)) {
        DateUtils.formatDateTime(context, ms, DateUtils.FORMAT_SHOW_TIME)
    } else {
        dayTimeText(context, ms)
    }

/** The carrier name of the cell from its PLMN, else the PLMN, else null. */
internal fun carrierText(context: Context, cell: MapCell): String? =
    PlmnNames.bundled(context).nameOf(cell.plmn) ?: cell.plmn

/** True when the reason line reads strong: a failed check or a choice of the user, not routine. */
internal fun MapCell.reasonIsStrong(): Boolean =
    trustReason == TrustReason.LINKED_INCIDENT || trustReason == TrustReason.USER_UNTRUSTED ||
        trustReason == TrustReason.APP_UNTRUSTED || trustReason == TrustReason.SUSPECT_EVIDENCE

/** The reason that the cell has its trust, in a short phrase. Null when the reader gave none. */
internal fun reasonText(context: Context, cell: MapCell): String? {
    val res = when (cell.trustReason) {
        TrustReason.USER_TRUSTED -> R.string.mapscreen_reason_user_trusted
        TrustReason.USER_UNTRUSTED -> R.string.mapscreen_reason_user_untrusted
        TrustReason.LINKED_INCIDENT -> incidentReason(cell.incidentType)
        TrustReason.SUSPECT_EVIDENCE -> R.string.mapscreen_reason_suspect
        TrustReason.APP_UNTRUSTED -> R.string.mapscreen_reason_app_untrusted
        TrustReason.FAMILIAR -> R.string.mapscreen_reason_familiar
        TrustReason.NEW_CELL -> R.string.mapscreen_reason_new
        TrustReason.NOT_SEEN -> R.string.mapscreen_reason_not_seen
        null -> return null
    }
    return context.getString(res)
}

private fun incidentReason(type: IncidentType?): Int = when (type) {
    IncidentType.ENCRYPTION_OFF -> R.string.mapscreen_reason_encryption
    IncidentType.FORCED_2G -> R.string.mapscreen_reason_forced_2g
    IncidentType.UNTRUSTED_TOWER -> R.string.mapscreen_reason_identity
    IncidentType.SIM_ID_REQUESTED -> R.string.mapscreen_reason_sim_id
    IncidentType.LOCATION_REQUESTED -> R.string.mapscreen_reason_location
    IncidentType.SERVICE_DROPPED -> R.string.mapscreen_reason_service
    IncidentType.LOCKED_OUT -> R.string.mapscreen_reason_locked_out
    IncidentType.SIM_COMMAND -> R.string.mapscreen_reason_sim_command
    IncidentType.FORWARDING_CHANGED -> R.string.mapscreen_reason_forwarding
    IncidentType.MODEM_CRASHED -> R.string.mapscreen_reason_modem
    IncidentType.NETWORK_DOWNGRADED -> R.string.mapscreen_reason_network_downgraded
    IncidentType.DEVICE_INTEGRITY, null -> R.string.mapscreen_reason_incident
}

private const val EARTH_RADIUS_M = 6_371_008.8
private const val MIN_SPAN_MS = 60_000L
