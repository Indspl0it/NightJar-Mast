package dev.nightjar.mast.detection.analyzers.location_inconsistent_cell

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
) {
    fun encode(): ByteArray {
        val bytes = ByteArrayOutputStream()
        DataOutputStream(bytes).use { out ->
            out.writeByte(VERSION)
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
     * The part of this state that must outlive a restart of the phone: the places of the towers,
     * with the mean position and the number of fixes. The serving tower, the chain of hops, the last
     * fix and the flight window are machine state on the elapsed clock and start again. The elapsed
     * times of a place are set to 0 (not seen yet in this run, and the last report just now), which
     * keeps the order of the places and keeps a repeat finding quiet for the report interval after
     * the restart.
     */
    fun historyOnly(): LocationInconsistentCellState = LocationInconsistentCellState(
        places = places.map {
            it.copy(lastSeenNs = 0L, reportedNs = if (it.reportedNs == NONE) NONE else 0L)
        },
    )

    companion object {
        const val NONE: Long = Long.MIN_VALUE

        /** The most towers in the history. The tower seen least recently goes first. */
        const val MAX_TOWERS: Int = 512

        /** The most serving towers kept in the chain. */
        const val MAX_HOPS: Int = 3

        /** The mean moves by at least 1 / MAX_WEIGHT of the distance to each new position. */
        const val MAX_WEIGHT: Int = 50

        private const val VERSION = 1
        private const val MAX_CODE = 3

        /** The state in [bytes], or a new state when [bytes] is empty, from another version or broken. */
        fun decode(bytes: ByteArray): LocationInconsistentCellState {
            if (bytes.isEmpty()) return LocationInconsistentCellState()
            return try {
                DataInputStream(ByteArrayInputStream(bytes)).use { input ->
                    if (input.readUnsignedByte() != VERSION) return LocationInconsistentCellState()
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
                    LocationInconsistentCellState(first, lastFlight, flightNow, serving, servingSeq, servingAt, fix, hops, noPrior, places)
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
