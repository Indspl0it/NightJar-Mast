package dev.nightjar.mast.app.nav

import androidx.compose.runtime.saveable.Saver
import dev.nightjar.mast.core.api.nav.Route
import dev.nightjar.mast.core.api.nav.SheetRoute
import dev.nightjar.mast.core.api.read.CheckKind

/**
 * Keeps the open sheet across a configuration change and process death.
 *
 * A sheet is not on the navigation back stack, so the shell saves it itself. The saved form is a
 * list of plain values. [decode] checks every value, because saved state can come from an older
 * app version. Anything it cannot read restores as "no sheet open".
 */
internal object SheetRouteCodec {
    private const val KIND_SHIELD = "shield"
    private const val KIND_LOCKDOWN = "lockdown"
    private const val KIND_EXPORT = "export"
    private const val KIND_RESTORE = "restore"
    private const val KIND_MUTE = "mute"
    private const val KIND_PLACE = "place"

    fun encode(sheet: SheetRoute): ArrayList<Any?> = when (sheet) {
        is Route.ShieldSheet -> arrayListOf(KIND_SHIELD, sheet.featureId, sheet.simSlot)
        is Route.LockdownSheet -> arrayListOf(KIND_LOCKDOWN, sheet.simSlot)
        is Route.ExportSheet -> arrayListOf(KIND_EXPORT, sheet.incidentId, sheet.range?.fromMs, sheet.range?.toMs)
        Route.RestoreSheet -> arrayListOf(KIND_RESTORE)
        is Route.MuteSheet -> arrayListOf(KIND_MUTE, sheet.checkId)
        is Route.PlaceSheet -> arrayListOf(KIND_PLACE, sheet.lat, sheet.lon)
    }

    fun decode(saved: Any?): SheetRoute? {
        val values = saved as? List<*> ?: return null
        return when (values.firstOrNull()) {
            KIND_SHIELD -> {
                if (values.size != 3) return null
                val featureId = values[1] as? String ?: return null
                val simSlot = values[2].toSimSlotOrInvalid() ?: return null
                Route.ShieldSheet(featureId, simSlot.value)
            }
            KIND_LOCKDOWN -> {
                if (values.size != 2) return null
                val simSlot = values[1].toSimSlotOrInvalid() ?: return null
                Route.LockdownSheet(simSlot.value)
            }
            KIND_EXPORT -> {
                // An older version saved only the incident; the range came later.
                if (values.size != 2 && values.size != EXPORT_VALUES) return null
                val incidentId = when (val id = values[1]) {
                    null -> null
                    is Long -> id
                    else -> return null
                }
                val range = if (values.size == EXPORT_VALUES) {
                    val from = values[2]
                    val to = values[3]
                    when {
                        from == null && to == null -> null
                        from is Long && to is Long && from >= 0L && to > from -> Route.ExportRange(from, to)
                        else -> return null
                    }
                } else {
                    null
                }
                Route.ExportSheet(incidentId, range)
            }
            KIND_RESTORE -> Route.RestoreSheet.takeIf { values.size == 1 }
            KIND_MUTE -> {
                if (values.size != 2) return null
                val checkId = values[1] as? String ?: return null
                CheckKind.fromKey(checkId)?.let { Route.MuteSheet(it) }
            }
            KIND_PLACE -> {
                if (values.size != 3) return null
                val lat = values[1] as? Double ?: return null
                val lon = values[2] as? Double ?: return null
                if (!lat.isFinite() || !lon.isFinite() || lat !in LAT_RANGE || lon !in LON_RANGE) return null
                Route.PlaceSheet(lat, lon)
            }
            else -> null
        }
    }

    /** An export sheet saves its kind, the incident and the two ends of the range. */
    private const val EXPORT_VALUES = 4

    private val LAT_RANGE = -90.0..90.0
    private val LON_RANGE = -180.0..180.0

    /** A decoded SIM slot. [value] null means all SIMs. */
    private class SimSlotValue(val value: Int?)

    /** Null input means all SIMs. A negative or non-integer input is invalid and returns null. */
    private fun Any?.toSimSlotOrInvalid(): SimSlotValue? = when (this) {
        null -> SimSlotValue(null)
        is Int -> if (this >= 0) SimSlotValue(this) else null
        else -> null
    }
}

/** The state saver for the open sheet. */
internal val SheetRouteSaver: Saver<SheetRoute?, Any> = Saver(
    save = { sheet -> sheet?.let(SheetRouteCodec::encode) },
    restore = { saved -> SheetRouteCodec.decode(saved) },
)
