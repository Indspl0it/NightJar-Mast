package dev.nightjar.mast.recorder.location

import dev.nightjar.mast.recorder.runtime.RowPriority

/**
 * One `location_fixes` row.
 *
 * @property tsMs the fix time, wall-clock milliseconds.
 * @property accM the horizontal accuracy in metres, or null when not known.
 * @property speedMps the ground speed in metres per second, or null when not known.
 * @property provider "gps" for a fix of the GPS request, "passive" for a GPS fix that came
 *   through the passive request.
 * @property moving true when the phone moved at the fix.
 */
data class LocationFix(
    val tsMs: Long,
    val lat: Double,
    val lon: Double,
    val accM: Double?,
    val speedMps: Double?,
    val provider: String,
    val moving: Boolean,
)

/**
 * Where the location sampler writes. The app binds it to the batching writer with [PRIORITY].
 * The rows stay on the phone.
 */
interface LocationFixWriter {
    /** Queues one `location_fixes` row without suspending. Returns false when the row was dropped. */
    fun offer(fix: LocationFix): Boolean

    companion object {
        /** The queue priority of every location row. */
        val PRIORITY: RowPriority = RowPriority.LOCATION
    }
}
