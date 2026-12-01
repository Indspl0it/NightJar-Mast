package dev.nightjar.mast.baseline.place

import java.time.DateTimeException
import java.time.ZoneId
import java.util.concurrent.atomic.AtomicLong

/**
 * The local time zone of the phone, for the baseline bins.
 *
 * Pass [zone] to the baseline statistics as their zone. After a time-zone change (for example
 * after a flight) the next sample and the next query use the new local time, so 09:00 in the new
 * place is the 09:00 bin. The weekly bins describe the user's day, not the clock of a fixed zone.
 *
 * A zone ID that is not valid never replaces the current zone; it is counted in [rejectedChanges].
 *
 * Thread-safe.
 *
 * @param initial the zone at start, normally the system default.
 */
class LocalZone(initial: ZoneId) {
    @Volatile private var current: ZoneId = initial
    private val rejected = AtomicLong()
    private val changes = AtomicLong()

    /** The local zone now. */
    fun zone(): ZoneId = current

    /** The number of zone IDs that were not valid. */
    val rejectedChanges: Long
        get() = rejected.get()

    /** The number of real zone changes. */
    val changeCount: Long
        get() = changes.get()

    /**
     * Sets the zone from the system time-zone ID [zoneId], for example `Asia/Dubai`. Returns true
     * when the zone changed.
     */
    fun onZoneChanged(zoneId: String): Boolean {
        val zone = try {
            ZoneId.of(zoneId.trim())
        } catch (_: DateTimeException) {
            rejected.incrementAndGet()
            return false
        }
        return onZoneChanged(zone)
    }

    /** Sets the zone to [zone]. Returns true when the zone changed. */
    fun onZoneChanged(zone: ZoneId): Boolean = synchronized(this) {
        if (zone == current) return@synchronized false
        current = zone
        changes.incrementAndGet()
        true
    }
}
