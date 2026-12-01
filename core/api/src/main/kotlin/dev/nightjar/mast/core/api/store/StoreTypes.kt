package dev.nightjar.mast.core.api.store

import dev.nightjar.mast.core.api.event.EventType
import dev.nightjar.mast.dal.api.plugin.SimSlot

/**
 * A geographic box in degrees. A box that crosses the antimeridian has [west] greater than [east].
 *
 * @property west The west edge longitude, from -180 to 180.
 * @property south The south edge latitude, from -90 to 90.
 * @property east The east edge longitude, from -180 to 180.
 * @property north The north edge latitude, from -90 to 90. It is not less than [south].
 * @since apiLevel 1
 */
public data class GeoBox(
    public val west: Double,
    public val south: Double,
    public val east: Double,
    public val north: Double,
) {
    init {
        require(west in -180.0..180.0 && east in -180.0..180.0) { "A longitude must be from -180 to 180." }
        require(south in -90.0..90.0 && north in -90.0..90.0) { "A latitude must be from -90 to 90." }
        require(south <= north) { "The south edge cannot be north of the north edge." }
    }

    /** True when the point [lat], [lon] is in the box. The edges are inside. */
    public fun contains(lat: Double, lon: Double): Boolean {
        if (lat < south || lat > north) return false
        return if (west <= east) lon in west..east else lon >= west || lon <= east
    }
}

/**
 * A query of stored events. All conditions must match.
 *
 * @property fromWallMs The start of the time window, in wall-clock milliseconds, inclusive.
 * @property toWallMs The end of the time window, in wall-clock milliseconds, inclusive.
 * @property sims The SIM slots. An empty set means all SIM slots.
 * @property types The event types. An empty set means all types.
 * @property afterSeq Only events with a sequence number greater than this. Use the last sequence
 *   number of a page to read the next page.
 * @property limit The largest number of events to return, from 1 to [MAX_LIMIT].
 * @since apiLevel 1
 */
public data class EventQuery(
    public val fromWallMs: Long,
    public val toWallMs: Long,
    public val sims: Set<SimSlot> = emptySet(),
    public val types: Set<EventType> = emptySet(),
    public val afterSeq: Long = -1,
    public val limit: Int = DEFAULT_LIMIT,
) {
    init {
        require(fromWallMs <= toWallMs) { "The time window cannot end before it starts." }
        require(limit in 1..MAX_LIMIT) { "The limit must be from 1 to $MAX_LIMIT." }
    }

    public companion object {
        /** The default page size. */
        public const val DEFAULT_LIMIT: Int = 1_000

        /** The largest page size. */
        public const val MAX_LIMIT: Int = 10_000
    }
}

/**
 * The saved state of one analyzer for one SIM.
 *
 * A checkpoint belongs to one analyzer version. A store never returns the checkpoint of another
 * version, so a changed analyzer starts again from its first state.
 *
 * @property analyzerId The analyzer ID.
 * @property analyzerVersion The analyzer version that wrote the state.
 * @property sim The SIM slot.
 * @property state The serialized state. The analyzer defines its form.
 * @property lastSeq The sequence number of the last event that the state includes.
 * @property savedMs When the state was saved, in wall-clock milliseconds.
 * @since apiLevel 1
 */
public class AnalyzerCheckpoint(
    public val analyzerId: String,
    public val analyzerVersion: Int,
    public val sim: SimSlot,
    state: ByteArray,
    public val lastSeq: Long,
    public val savedMs: Long,
) {
    private val bytes: ByteArray = state.copyOf()

    /** A copy of the serialized state. */
    public val state: ByteArray
        get() = bytes.copyOf()

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is AnalyzerCheckpoint) return false
        return analyzerId == other.analyzerId && analyzerVersion == other.analyzerVersion &&
            sim == other.sim && bytes.contentEquals(other.bytes) && lastSeq == other.lastSeq &&
            savedMs == other.savedMs
    }

    override fun hashCode(): Int {
        var result = analyzerId.hashCode()
        result = 31 * result + analyzerVersion
        result = 31 * result + sim.hashCode()
        result = 31 * result + bytes.contentHashCode()
        result = 31 * result + lastSeq.hashCode()
        return 31 * result + savedMs.hashCode()
    }

    override fun toString(): String =
        "AnalyzerCheckpoint(analyzerId=$analyzerId, analyzerVersion=$analyzerVersion, sim=$sim, " +
            "state=${bytes.size} bytes, lastSeq=$lastSeq, savedMs=$savedMs)"
}

/**
 * The cell samples of one time bucket.
 *
 * @property sim The SIM slot.
 * @property bucketStartMs The start of the bucket, in wall-clock milliseconds.
 * @property samples The number of samples in the bucket.
 * @property msByNetType The time on each network type in the bucket, in milliseconds. A network type
 *   key is the lower-case name of the protobuf value without its prefix, for example `lte`.
 * @property medianRsrp The median signal strength in dBm, or null when no sample has one.
 * @since apiLevel 1
 */
public data class SampleRollup(
    public val sim: SimSlot,
    public val bucketStartMs: Long,
    public val samples: Int,
    public val msByNetType: Map<String, Long>,
    public val medianRsrp: Double?,
)
