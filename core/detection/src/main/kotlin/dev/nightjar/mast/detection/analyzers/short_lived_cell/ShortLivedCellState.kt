package dev.nightjar.mast.detection.analyzers.short_lived_cell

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
internal data class TowerId(val family: Int, val mcc: String, val mnc: String, val tac: Long, val cellId: Long) {
    /** A stable 64-bit FNV-1a hash of the identity. A collision can only hide a finding. */
    fun hash(): Long {
        var h = FNV_OFFSET
        for (c in "$family|$mcc|$mnc|$tac|$cellId") {
            h = (h xor c.code.toLong()) * FNV_PRIME
        }
        return h
    }

    private companion object {
        const val FNV_OFFSET: Long = -0x340d631b7bdddcdbL
        const val FNV_PRIME: Long = 0x100000001b3L
    }
}

/**
 * A tower first seen at a familiar place, waiting for the next visits to show whether it stays.
 *
 * @property firstVisit the visit number of the place when the tower was first seen.
 */
internal data class Candidate(
    val tower: TowerId,
    val firstNs: Long,
    val firstWallMs: Long,
    val firstSeq: Long,
    val lastNs: Long,
    val lastSeq: Long,
    val firstVisit: Int,
)

/**
 * What this phone learned about one place.
 *
 * @property key the geohash of the place.
 * @property firstWallMs the wall-clock time of the first visit, or [ShortLivedCellState.NONE].
 * @property lastWallMs the wall-clock time of the last position at the place, or [ShortLivedCellState.NONE].
 * @property visits how many visits the place had, at most [ShortLivedCellState.MAX_VISITS].
 * @property lastFixNs the elapsed time of the last position at the place.
 * @property known the hashes of the towers known at the place, least recently seen first.
 * @property candidates the new towers that wait for the next visits.
 * @property networks the networks that served at the place, at most [ShortLivedCellState.MAX_PLMNS].
 *   A network has its own history: the towers of a network that the place knows for less than
 *   [ShortLivedCellAnalyzer.FAMILIAR_VISITS] visits or [ShortLivedCellAnalyzer.FAMILIAR_SPAN_MS]
 *   (a SIM change, a trip abroad) are not new towers of a known network.
 * @property crowdedVisit the visit number in which many new towers served, or 0. Those towers
 *   are a spread over the place, not one tower that appears briefly.
 * @property servedVisit the last visit number in which a usable serving report of this SIM came,
 *   or 0. A visit whose number is not this one had no service and does not count.
 */
internal data class Place(
    val key: String,
    val firstWallMs: Long,
    val lastWallMs: Long,
    val visits: Int,
    val lastFixNs: Long,
    val known: List<Long>,
    val candidates: List<Candidate>,
    val networks: List<PlaceNetwork> = emptyList(),
    val crowdedVisit: Int = 0,
    val servedVisit: Int = 0,
)

/**
 * A network that served at a place.
 *
 * @property code the country code times 1000, plus the network code.
 * @property firstVisit the visit number of the place when the network first served there.
 * @property firstWallMs the wall-clock time of that visit, or [ShortLivedCellState.NONE].
 */
internal data class PlaceNetwork(val code: Int, val firstVisit: Int, val firstWallMs: Long)

/**
 * The memory of the analyzer for one SIM.
 *
 * @property current the key of the place of the visit in progress, or null.
 * @property places the places, least recently visited first, at most [MAX_PLACES].
 */
internal data class ShortLivedCellState(
    val current: String? = null,
    val places: List<Place> = emptyList(),
) {
    fun encode(): ByteArray {
        val bytes = ByteArrayOutputStream()
        DataOutputStream(bytes).use { out ->
            out.writeByte(VERSION)
            out.writeBoolean(current != null)
            current?.let { out.writeUTF(it) }
            out.writeInt(places.size)
            for (p in places) {
                out.writeUTF(p.key)
                out.writeLong(p.firstWallMs)
                out.writeLong(p.lastWallMs)
                out.writeInt(p.visits)
                out.writeLong(p.lastFixNs)
                out.writeInt(p.known.size)
                p.known.forEach { out.writeLong(it) }
                out.writeInt(p.candidates.size)
                for (c in p.candidates) {
                    out.writeInt(c.tower.family)
                    out.writeUTF(c.tower.mcc)
                    out.writeUTF(c.tower.mnc)
                    out.writeLong(c.tower.tac)
                    out.writeLong(c.tower.cellId)
                    out.writeLong(c.firstNs)
                    out.writeLong(c.firstWallMs)
                    out.writeLong(c.firstSeq)
                    out.writeLong(c.lastNs)
                    out.writeLong(c.lastSeq)
                    out.writeInt(c.firstVisit)
                }
                out.writeInt(p.networks.size)
                for (n in p.networks) {
                    out.writeInt(n.code)
                    out.writeInt(n.firstVisit)
                    out.writeLong(n.firstWallMs)
                }
                out.writeInt(p.crowdedVisit)
                out.writeInt(p.servedVisit)
            }
        }
        return bytes.toByteArray()
    }

    /**
     * The part of this state that must outlive a restart of the phone: the places, with their
     * visits, wall-clock times, known towers and networks. The visit in progress, the waiting new
     * towers and the elapsed-clock time of the last position are machine state: the first position
     * after a restart starts a new visit. The elapsed times of the places are set to 0, which keeps
     * the order of the places (least recently visited first) and cannot be later than a new position.
     */
    fun historyOnly(): ShortLivedCellState = ShortLivedCellState(
        current = null,
        places = places.map { it.copy(candidates = emptyList(), lastFixNs = 0L) },
    )

    companion object {
        const val NONE: Long = Long.MIN_VALUE

        /** The most places kept. The place visited least recently goes first. */
        const val MAX_PLACES: Int = 32

        /** The most known towers per place. The tower seen least recently goes first. */
        const val MAX_KNOWN: Int = 64

        /** The most new towers that wait per place. The oldest goes first. */
        const val MAX_CANDIDATES: Int = 8

        /** The visit counter stops here. */
        const val MAX_VISITS: Int = 1_000_000

        /** The most networks kept per place. The one that first served least recently goes first. */
        const val MAX_PLMNS: Int = 8

        private const val VERSION = 4

        /** The version with a served visit and a call memory. It still decodes; the call memory is skipped. */
        private const val VERSION_WITH_CALLS = 3

        /** The version before the served visit. It still decodes. */
        private const val VERSION_WITHOUT_SERVED = 2

        /** The most open calls a [VERSION_WITH_CALLS] state held. */
        private const val MAX_OLD_CALLS = 8
        private const val MAX_KEY = 12
        private const val MAX_CODE = 3

        /**
         * The state in [bytes], or a new state when [bytes] is empty, from an unknown version or
         * broken. An older state keeps its places. In a [VERSION_WITHOUT_SERVED] state the visit in
         * progress counts as served, as it did then. The call memory of a [VERSION_WITH_CALLS] state
         * is read past and dropped: the call state now comes from the SIM context.
         */
        fun decode(bytes: ByteArray): ShortLivedCellState {
            if (bytes.isEmpty()) return ShortLivedCellState()
            return try {
                DataInputStream(ByteArrayInputStream(bytes)).use { input ->
                    val version = input.readUnsignedByte()
                    if (version != VERSION && version != VERSION_WITH_CALLS && version != VERSION_WITHOUT_SERVED) {
                        return ShortLivedCellState()
                    }
                    val current = if (input.readBoolean()) text(input.readUTF(), MAX_KEY) else null
                    val placeCount = input.readInt()
                    require(placeCount in 0..MAX_PLACES) { "count out of range" }
                    val places = List(placeCount) { readPlace(input, withServedVisit = version != VERSION_WITHOUT_SERVED) }
                    if (version == VERSION_WITH_CALLS) skipOldCalls(input)
                    if (input.available() != 0) return ShortLivedCellState()
                    ShortLivedCellState(current, places)
                }
            } catch (_: IOException) {
                ShortLivedCellState()
            } catch (_: IllegalArgumentException) {
                ShortLivedCellState()
            }
        }

        /** Reads past the call memory of a [VERSION_WITH_CALLS] state: a count, the call keys, a flag and a time. */
        private fun skipOldCalls(input: DataInputStream) {
            val count = input.readInt()
            require(count in 0..MAX_OLD_CALLS) { "count out of range" }
            repeat(count) { input.readLong() }
            input.readBoolean()
            input.readLong()
        }

        private fun readPlace(input: DataInputStream, withServedVisit: Boolean): Place {
            val key = text(input.readUTF(), MAX_KEY)
            val firstWall = input.readLong()
            val lastWall = input.readLong()
            val visits = input.readInt()
            require(visits in 0..MAX_VISITS) { "visits out of range" }
            val lastFix = input.readLong()
            val knownCount = input.readInt()
            require(knownCount in 0..MAX_KNOWN) { "count out of range" }
            val known = List(knownCount) { input.readLong() }
            val candidateCount = input.readInt()
            require(candidateCount in 0..MAX_CANDIDATES) { "count out of range" }
            val candidates = List(candidateCount) {
                Candidate(
                    tower = TowerId(
                        input.readInt(),
                        text(input.readUTF(), MAX_CODE),
                        text(input.readUTF(), MAX_CODE),
                        input.readLong(),
                        input.readLong(),
                    ),
                    firstNs = input.readLong(),
                    firstWallMs = input.readLong(),
                    firstSeq = input.readLong(),
                    lastNs = input.readLong(),
                    lastSeq = input.readLong(),
                    firstVisit = input.readInt(),
                )
            }
            val networkCount = input.readInt()
            require(networkCount in 0..MAX_PLMNS) { "count out of range" }
            val networks = List(networkCount) { PlaceNetwork(input.readInt(), input.readInt(), input.readLong()) }
            val crowdedVisit = input.readInt()
            require(crowdedVisit in 0..MAX_VISITS) { "visits out of range" }
            // An older state has no served visit: its visit in progress counts as served, as it did then.
            val servedVisit = if (withServedVisit) input.readInt() else visits
            require(servedVisit in 0..MAX_VISITS) { "visits out of range" }
            return Place(key, firstWall, lastWall, visits, lastFix, known, candidates, networks, crowdedVisit, servedVisit)
        }

        private fun text(value: String, max: Int): String {
            require(value.length <= max) { "text too long" }
            return value
        }
    }
}
