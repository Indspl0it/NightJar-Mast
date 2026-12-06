package dev.nightjar.mast.detection.analyzers.location_inconsistent_cell

import dev.nightjar.mast.detection.analyzers.common.AnalyzerSupport.saturatingSub
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.IOException

/**
 * The identity of a tower: network type family, network code, area code and cell ID.
 *
 * @property family the proto value of the network type, with 5G non-standalone folded into 5G.
 */
internal data class TowerId(val family: Int, val mcc: String, val mnc: String, val tac: Long, val cellId: Long)

/**
 * What this phone learned about one tower: the mean of the positions where it served this phone.
 *
 * @property latE7 the mean latitude in degrees times 10^7.
 * @property lonE7 the mean longitude in degrees times 10^7.
 * @property fixes how many positions made the mean, at most [LocationInconsistentCellState.MAX_WEIGHT].
 * @property lastSeenNs when the tower last served this phone.
 * @property reportedNs when the tower last gave a far_from_prior finding, or [LocationInconsistentCellState.NONE].
 */
internal data class TowerPlace(
    val tower: TowerId,
    val latE7: Int,
    val lonE7: Int,
    val fixes: Int,
    val lastSeenNs: Long,
    val reportedNs: Long,
)

/** A serving tower in the chain of serving changes, with its place from the history. */
internal data class Hop(val tower: TowerId, val latE7: Int, val lonE7: Int, val atNs: Long, val seq: Long)

/** The last valid position. */
internal data class Fix(val latE7: Int, val lonE7: Int, val accuracyM: Long, val atNs: Long, val seq: Long)

/**
 * The memory of the analyzer for one SIM.
 *
 * @property firstEventNs the time of the first event, or [NONE]. The flight context is known only
 *   after the analyzer watched for the flight window.
 * @property lastFlightNs the last time the radio was off or airplane mode was on, or [NONE].
 * @property flightNow true while airplane mode is on or the radio is off.
 * @property serving the current serving tower, or null.
 * @property servingSeq the event of the current serving tower.
 * @property servingAtNs when the current serving tower was last reported.
 * @property fix the last valid position, or null.
 * @property hops the last serving towers that have a place in the history, oldest first.
 * @property noPrior the last serving tower that had no record on this phone, or null.
 * @property places the history, at most [MAX_TOWERS] towers.
 * @property ageBased true for a state that is only history (see [historyOnly]). Then the time of the
 *   last report of a place is an age, not a time: how long before the newest event the report was,
 *   in nanoseconds. [rebasedAt] turns the ages into times on the elapsed clock of the run that reads
 *   them. A state in use is never age based.
 */
internal data class LocationInconsistentCellState(
    val firstEventNs: Long = NONE,
    val lastFlightNs: Long = NONE,
    val flightNow: Boolean = false,
    val serving: TowerId? = null,
    val servingSeq: Long = -1L,
    val servingAtNs: Long = NONE,
    val fix: Fix? = null,
    val hops: List<Hop> = emptyList(),
    val noPrior: TowerId? = null,
    val places: List<TowerPlace> = emptyList(),
    val ageBased: Boolean = false,
) {
    fun encode(): ByteArray {
        val bytes = ByteArrayOutputStream()
        DataOutputStream(bytes).use { out ->
            out.writeByte(VERSION)
            out.writeBoolean(ageBased)
            out.writeLong(firstEventNs)
            out.writeLong(lastFlightNs)
            out.writeBoolean(flightNow)
            optionalTower(out, serving)
            out.writeLong(servingSeq)
            out.writeLong(servingAtNs)
            out.writeBoolean(fix != null)
            fix?.let {
                out.writeInt(it.latE7)
                out.writeInt(it.lonE7)
                out.writeLong(it.accuracyM)
                out.writeLong(it.atNs)
                out.writeLong(it.seq)
            }
            out.writeInt(hops.size)
            for (h in hops) {
                tower(out, h.tower)
                out.writeInt(h.latE7)
                out.writeInt(h.lonE7)
                out.writeLong(h.atNs)
                out.writeLong(h.seq)
            }
            optionalTower(out, noPrior)
            out.writeInt(places.size)
            for (p in places) {
                tower(out, p.tower)
                out.writeInt(p.latE7)
                out.writeInt(p.lonE7)
                out.writeInt(p.fixes)
                out.writeLong(p.lastSeenNs)
                out.writeLong(p.reportedNs)
            }
        }
        return bytes.toByteArray()
    }

    /**
     * The part of this state that must outlive a lane reset and a restart of the phone: the places
     * of the towers, with the mean position and the number of fixes, and the age of the last report
     * of each place. The serving tower, the chain of hops, the last fix and the flight window are
     * machine state on the elapsed clock and start again.
     *
     * The places keep their order, which is the order of the last time that each was seen: the place
     * seen least recently goes first when the list is full. The time of that sighting is replaced by
     * the place in the order. The time of a report is replaced by its age, measured from the newest
     * event of this state, and rounded down to whole [AGE_UNIT_NS], so an unchanged history gives the
     * same bytes and is not written again. A report that is older than the report interval holds
     * back nothing and is dropped. The ages hold no time of the elapsed clock, so they stay valid
     * after a restart of the phone, and a lane reset in the same run keeps the report interval.
     *
     * A state that is already history is returned as it is, so a second call gives the same bytes.
     */
    fun historyOnly(): LocationInconsistentCellState {
        if (ageBased) return LocationInconsistentCellState(places = places, ageBased = true)
        val newest = newestNs()
        val ordered = places.sortedBy { it.lastSeenNs }
        return LocationInconsistentCellState(
            places = ordered.mapIndexed { index, place ->
                place.copy(lastSeenNs = index.toLong(), reportedNs = reportAge(place.reportedNs, newest))
            },
            ageBased = true,
        )
    }

    /**
     * This state with its ages turned into times on the elapsed clock, where [atNs] is the time of
     * the first event or tick after the history was read. The time of the gap is not counted: the
     * report interval goes on from where it stopped. The places get a time of sighting that is
     * before [atNs] and keeps their order. A state that is not age based is returned as it is.
     */
    fun rebasedAt(atNs: Long): LocationInconsistentCellState {
        if (!ageBased) return this
        val count = places.size
        return copy(
            places = places.mapIndexed { index, place ->
                place.copy(
                    lastSeenNs = saturatingSub(atNs, (count - index).toLong()),
                    reportedNs = if (place.reportedNs == NONE) NONE else saturatingSub(atNs, place.reportedNs),
                )
            },
            ageBased = false,
        )
    }

    // The newest time that this state knows, or NONE when it knows none.
    private fun newestNs(): Long {
        var newest = NONE
        val times = listOf(servingAtNs, fix?.atNs ?: NONE, lastFlightNs) + places.map { it.lastSeenNs } + hops.map { it.atNs }
        for (time in times) {
            if (time != NONE && time > newest) newest = time
        }
        return newest
    }

    // The age of a report, or NONE when there is no report or it no longer holds back a repeat.
    private fun reportAge(reportedNs: Long, newestNs: Long): Long {
        if (reportedNs == NONE || newestNs == NONE) return NONE
        val age = saturatingSub(newestNs, reportedNs)
        if (age !in 0..LocationInconsistentCellAnalyzer.REPORT_INTERVAL_NS) return NONE
        return age - age % AGE_UNIT_NS
    }

    companion object {
        const val NONE: Long = Long.MIN_VALUE

        /** The most towers in the history. The tower seen least recently goes first. */
        const val MAX_TOWERS: Int = 512

        /** The most serving towers kept in the chain. */
        const val MAX_HOPS: Int = 3

        /** The mean moves by at least 1 / MAX_WEIGHT of the distance to each new position. */
        const val MAX_WEIGHT: Int = 50

        // Version 2 adds the age flag after the version byte. Version 1 has no flag and holds times.
        private const val VERSION = 2
        private const val VERSION_TIMES_ONLY = 1
        private const val MAX_CODE = 3

        /** The unit of the ages of a history: 5 minutes. */
        private const val AGE_UNIT_NS: Long = 5L * 60L * 1_000_000_000L

        /** The state in [bytes], or a new state when [bytes] is empty, from another version or broken. */
        fun decode(bytes: ByteArray): LocationInconsistentCellState {
            if (bytes.isEmpty()) return LocationInconsistentCellState()
            return try {
                DataInputStream(ByteArrayInputStream(bytes)).use { input ->
                    val version = input.readUnsignedByte()
                    if (version != VERSION && version != VERSION_TIMES_ONLY) return LocationInconsistentCellState()
                    val ageBased = version == VERSION && input.readBoolean()
                    val first = input.readLong()
                    val lastFlight = input.readLong()
                    val flightNow = input.readBoolean()
                    val serving = readOptionalTower(input)
                    val servingSeq = input.readLong()
                    val servingAt = input.readLong()
                    val fix = if (input.readBoolean()) {
                        Fix(input.readInt(), input.readInt(), input.readLong(), input.readLong(), input.readLong())
                    } else {
                        null
                    }
                    val hopCount = input.readInt()
                    require(hopCount in 0..MAX_HOPS) { "count out of range" }
                    val hops = List(hopCount) { Hop(readTower(input), input.readInt(), input.readInt(), input.readLong(), input.readLong()) }
                    val noPrior = readOptionalTower(input)
                    val placeCount = input.readInt()
                    require(placeCount in 0..MAX_TOWERS) { "count out of range" }
                    val places = List(placeCount) {
                        val place = TowerPlace(readTower(input), input.readInt(), input.readInt(), input.readInt(), input.readLong(), input.readLong())
                        require(place.fixes in 1..MAX_WEIGHT) { "fixes out of range" }
                        place
                    }
                    if (input.available() != 0) return LocationInconsistentCellState()
                    if (ageBased) {
                        // The age of a report is never negative and never longer than the report interval.
                        for (place in places) {
                            require(place.lastSeenNs >= 0L) { "order out of range" }
                            require(place.reportedNs == NONE || place.reportedNs in 0..LocationInconsistentCellAnalyzer.REPORT_INTERVAL_NS) { "age out of range" }
                        }
                    }
                    LocationInconsistentCellState(first, lastFlight, flightNow, serving, servingSeq, servingAt, fix, hops, noPrior, places, ageBased)
                }
            } catch (_: IOException) {
                LocationInconsistentCellState()
            } catch (_: IllegalArgumentException) {
                LocationInconsistentCellState()
            }
        }

        private fun tower(out: DataOutputStream, t: TowerId) {
            out.writeInt(t.family)
            out.writeUTF(t.mcc)
            out.writeUTF(t.mnc)
            out.writeLong(t.tac)
            out.writeLong(t.cellId)
        }

        private fun optionalTower(out: DataOutputStream, t: TowerId?) {
            out.writeBoolean(t != null)
            t?.let { tower(out, it) }
        }

        private fun readTower(input: DataInputStream): TowerId =
            TowerId(input.readInt(), code(input.readUTF()), code(input.readUTF()), input.readLong(), input.readLong())

        private fun readOptionalTower(input: DataInputStream): TowerId? = if (input.readBoolean()) readTower(input) else null

        private fun code(value: String): String {
            require(value.length <= MAX_CODE) { "code too long" }
            return value
        }
    }
}
