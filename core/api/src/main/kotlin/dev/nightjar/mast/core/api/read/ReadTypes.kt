package dev.nightjar.mast.core.api.read

import dev.nightjar.mast.core.api.model.CellKeys
import dev.nightjar.mast.core.api.model.detection.requireKnown
import dev.nightjar.mast.dal.api.plugin.SimSlot
import nightjar.contract.v1.NetType
import java.time.LocalDate
import java.time.temporal.ChronoUnit

/**
 * A span of wall-clock time. The start is included and the end is not.
 *
 * @property startMs The start, in UTC epoch milliseconds. It cannot be negative.
 * @property endMs The end, in UTC epoch milliseconds. It cannot be before [startMs].
 * @since apiLevel 1
 */
public data class TimeSpan(
    public val startMs: Long,
    public val endMs: Long,
) {
    init {
        require(startMs >= 0) { "A time span cannot start before the epoch: $startMs" }
        require(endMs >= startMs) { "A time span cannot end ($endMs) before it starts ($startMs)." }
    }

    /**
     * The length of the span in milliseconds. Both ends are not negative, so this cannot overflow.
     *
     * @since apiLevel 1
     */
    public val durationMs: Long
        get() = endMs - startMs

    /**
     * Returns true when [tsMs] is in this span. An empty span contains no time.
     *
     * @since apiLevel 1
     */
    public operator fun contains(tsMs: Long): Boolean = tsMs >= startMs && tsMs < endMs

    /**
     * Returns true when this span and [other] share some time. An empty span shares no time.
     *
     * @since apiLevel 1
     */
    public fun overlaps(other: TimeSpan): Boolean =
        durationMs > 0 && other.durationMs > 0 && startMs < other.endMs && other.startMs < endMs
}

/**
 * One span of time that a SIM spent on one network type.
 *
 * @property span The time span.
 * @property netType The network type in that span.
 * @since apiLevel 1
 */
public data class NetSegment(
    public val span: TimeSpan,
    public val netType: NetType,
) {
    init {
        requireKnown(netType, "network type")
    }
}

/**
 * How far the phone trusts a tower, from its own history and checks.
 *
 * @since apiLevel 1
 */
public enum class TowerTrust {
    /** The phone used the tower before and the tower passed its checks. */
    TRUSTED,

    /** The phone did not see the tower before. No check failed. */
    NEW,

    /** The tower failed one or more checks. */
    UNTRUSTED,

    /** The phone does not have enough data to decide. */
    UNKNOWN,
}

/**
 * A short reference to one tower, with the names that the screens show for it.
 *
 * @property cellKey The tower, in the canonical cell key text form (see [CellKeys]).
 * @property netType The network type of the tower. It must match the type in [cellKey]. Both 5G
 *   types match `nr`.
 * @property placeName The name of a place that the user saved for this tower, for example "Home".
 *   Null when the tower is not at a saved place.
 * @property localityName The name of the area of the tower from offline map data, or null.
 * @property trust The trust state of the tower.
 * @since apiLevel 1
 */
public data class TowerRef(
    public val cellKey: String,
    public val netType: NetType,
    public val placeName: String? = null,
    public val localityName: String? = null,
    public val trust: TowerTrust,
) {
    init {
        require(CellKeys.isValid(cellKey)) { "A tower needs a canonical cell key: $cellKey" }
        require(CellKeys.netTypeOf(cellKey) == CellKeys.netTypeKey(netType)) {
            "The network type $netType does not match the cell key $cellKey."
        }
        require(placeName == null || placeName.isNotBlank()) { "A place name cannot be blank." }
        require(localityName == null || localityName.isNotBlank()) { "An area name cannot be blank." }
    }
}

/**
 * The state of one SIM, as the status and timeline screens show it.
 *
 * @property sim The SIM slot. It cannot be [SimSlot.DEVICE].
 * @property subId The Android subscription ID of the SIM, or null when not known.
 * @property carrierName The name of the carrier, or null when not known.
 * @property netType The network type that the SIM uses now, or null when not known.
 * @property encrypted True when the connection is encrypted, false when encryption is off, null
 *   when the app cannot see it.
 * @property inService True when the SIM has network service.
 * @since apiLevel 1
 */
public data class SimStatus(
    public val sim: SimSlot,
    public val subId: Int? = null,
    public val carrierName: String? = null,
    public val netType: NetType?,
    public val encrypted: Boolean?,
    public val inService: Boolean,
) {
    init {
        require(!sim.isDevice) { "A SIM status belongs to one SIM." }
        requireKnown(netType, "network type")
        require(carrierName == null || carrierName.isNotBlank()) { "A carrier name cannot be blank." }
    }
}

/**
 * How well the app can see the modem and its other data sources now.
 *
 * @since apiLevel 1
 */
public enum class MonitoringState {
    /** The app starts its data sources. It has no data yet. */
    STARTING,

    /** All required data sources send data. */
    LIVE,

    /** Some data sources send no data. The app can see part of what happens. */
    DEGRADED,

    /** No data source sends data. The app cannot see what happens. */
    BLIND,
}

/**
 * Limits that every read interface applies to its arguments.
 *
 * Implementations and fakes use these functions, so that all read interfaces treat bad arguments
 * in the same way.
 *
 * @since apiLevel 1
 */
public object ReadLimits {
    /**
     * The largest number of items that one list read returns.
     *
     * @since apiLevel 1
     */
    public const val MAX_ITEMS: Int = 500

    /**
     * The largest number of days that one day-range read covers.
     *
     * @since apiLevel 1
     */
    public const val MAX_DAYS: Long = 366

    /**
     * Returns [limit], capped at [MAX_ITEMS].
     *
     * @throws IllegalArgumentException when [limit] is less than 1.
     * @since apiLevel 1
     */
    public fun items(limit: Int): Int {
        require(limit >= 1) { "A list read needs a limit of 1 or more: $limit" }
        return minOf(limit, MAX_ITEMS)
    }

    /**
     * Checks a day range. Both days are included.
     *
     * @throws IllegalArgumentException when [to] is before [from], or when the range covers more
     *   than [MAX_DAYS] days.
     * @since apiLevel 1
     */
    public fun days(from: LocalDate, to: LocalDate) {
        require(!to.isBefore(from)) { "A day range cannot end ($to) before it starts ($from)." }
        val count = ChronoUnit.DAYS.between(from, to) + 1
        require(count <= MAX_DAYS) { "A day range can cover $MAX_DAYS days or less: $count" }
    }

    /**
     * Checks that [sim] is one SIM and not [SimSlot.DEVICE].
     *
     * @throws IllegalArgumentException when [sim] is [SimSlot.DEVICE].
     * @since apiLevel 1
     */
    public fun oneSim(sim: SimSlot) {
        require(!sim.isDevice) { "This read needs one SIM slot, not the device." }
    }
}

/**
 * Checks that [spans] are in time order and do not overlap.
 */
internal fun requireOrdered(spans: List<TimeSpan>, what: String) {
    spans.zipWithNext().forEach { (a, b) ->
        require(b.startMs >= a.endMs) { "$what must be in time order and must not overlap." }
    }
}
