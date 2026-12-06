package dev.nightjar.mast.detection.analyzers.cloned_cell

import dev.nightjar.mast.detection.analyzers.common.AnalyzerSupport.saturatingSub
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.IOException

/**
 * The last sighting of one tower ID.
 *
 * @property family [FAMILY_LTE] or [FAMILY_NR]: the ID space of the cell ID.
 * @property mcc the mobile country code.
 * @property mnc the mobile network code.
 * @property cellId the LTE ECI or the NR NCI.
 * @property arfcn the channel number of the last sighting.
 * @property pci the physical cell ID of the last sighting.
 * @property tac the tracking area code of the last sighting.
 * @property atNs the time of the last sighting, in elapsed nanoseconds.
 * @property seq the sequence number of the event of the last sighting.
 * @property reportedAtNs the time of the last finding for this tower ID, or [ClonedCellState.NONE].
 */
internal data class Sighting(
    val family: Int,
    val mcc: String,
    val mnc: String,
    val cellId: Long,
    val arfcn: Int,
    val pci: Int,
    val tac: Long,
    val atNs: Long,
    val seq: Long,
    val reportedAtNs: Long,
) {
    fun sameTower(other: Sighting): Boolean =
        family == other.family && cellId == other.cellId && mcc == other.mcc && mnc == other.mnc

    companion object {
        const val FAMILY_LTE: Int = 1
        const val FAMILY_NR: Int = 2
    }
}

/**
 * The sliding map of the analyzer for one SIM: the last sighting of each tower ID seen within the
 * clone window, at most [MAX_TOWERS] of them.
 *
 * @property ageBased true for a state that is only history (see [historyOnly]). Then the time of a
 *   sighting and the time of its finding are ages, not times: how long before the newest sighting
 *   they were, in nanoseconds. [rebasedAt] turns the ages into times on the elapsed clock of the
 *   run that reads them. A state in use is never age based.
 */
internal data class ClonedCellState(val sightings: List<Sighting> = emptyList(), val ageBased: Boolean = false) {

    /**
     * The part of this state that must outlive a lane reset and a restart of the phone: the towers
     * that gave a finding within the clone window, each with the age of that finding. It keeps the
     * "one finding per tower per window" rule over a gap in the monitoring. Sightings that gave no
     * finding are machine state and are dropped: a sighting from before a gap must not pair with a
     * sighting from after it. The ages hold no time of the elapsed clock, so they stay valid after
     * a restart of the phone. They are rounded down to whole minutes, so an unchanged history gives
     * the same bytes and is not written again. The event numbers are dropped: they belong to a run
     * that may not exist any more.
     *
     * A state that is already history is returned as it is, with the towers that have no finding
     * removed, so a second call gives the same bytes.
     */
    fun historyOnly(): ClonedCellState {
        if (ageBased) return ClonedCellState(sightings.filter { it.reportedAtNs != NONE }, ageBased = true)
        val newest = sightings.maxOfOrNull { it.atNs } ?: return ClonedCellState()
        val kept = sightings.mapNotNull { sighting ->
            if (sighting.reportedAtNs == NONE) return@mapNotNull null
            val reportAge = saturatingSub(newest, sighting.reportedAtNs)
            val seenAge = saturatingSub(newest, sighting.atNs)
            if (reportAge !in 0..ClonedCellAnalyzer.CLONE_WINDOW_NS || seenAge !in 0..ClonedCellAnalyzer.CLONE_WINDOW_NS) {
                return@mapNotNull null
            }
            sighting.copy(atNs = roundDown(seenAge), reportedAtNs = roundDown(reportAge), seq = NO_SEQ)
        }
        return ClonedCellState(kept, ageBased = true)
    }

    /**
     * This state with its ages turned into times on the elapsed clock, where [atNs] is the time of
     * the first event or tick after the history was read. The time of the gap is not counted: the
     * window of a finding goes on from where it stopped. A state that is not age based is returned
     * as it is.
     */
    fun rebasedAt(atNs: Long): ClonedCellState {
        if (!ageBased) return this
        return ClonedCellState(
            sightings.map {
                it.copy(
                    atNs = saturatingSub(atNs, it.atNs),
                    reportedAtNs = if (it.reportedAtNs == NONE) NONE else saturatingSub(atNs, it.reportedAtNs),
                )
            },
        )
    }

    fun encode(): ByteArray {
        val bytes = ByteArrayOutputStream()
        DataOutputStream(bytes).use { out ->
            out.writeByte(VERSION)
            out.writeBoolean(ageBased)
            out.writeInt(sightings.size)
            for (s in sightings) {
                out.writeByte(s.family)
                out.writeUTF(s.mcc)
                out.writeUTF(s.mnc)
                out.writeLong(s.cellId)
                out.writeInt(s.arfcn)
                out.writeInt(s.pci)
                out.writeLong(s.tac)
                out.writeLong(s.atNs)
                out.writeLong(s.seq)
                out.writeLong(s.reportedAtNs)
            }
        }
        return bytes.toByteArray()
    }

    companion object {
        /** No time. */
        const val NONE: Long = Long.MIN_VALUE

        /** The most tower IDs kept. The oldest sighting goes first. */
        const val MAX_TOWERS: Int = 256

        /** The event number of a sighting that came from history: no event of this run. */
        const val NO_SEQ: Long = -1L

        // Version 2 adds the age flag after the version byte. Version 1 has no flag and holds times.
        private const val VERSION = 2
        private const val VERSION_TIMES_ONLY = 1
        private const val MAX_CODE_CHARS = 3

        /** The unit of the ages in a history: one minute. */
        private const val AGE_UNIT_NS: Long = 60L * 1_000_000_000L

        private fun roundDown(ageNs: Long): Long = ageNs - ageNs % AGE_UNIT_NS

        /** The state in [bytes], or an empty state when [bytes] is empty, from another version or broken. */
        fun decode(bytes: ByteArray): ClonedCellState {
            if (bytes.isEmpty()) return ClonedCellState()
            return try {
                DataInputStream(ByteArrayInputStream(bytes)).use { input ->
                    val version = input.readUnsignedByte()
                    if (version != VERSION && version != VERSION_TIMES_ONLY) return ClonedCellState()
                    val ageBased = version == VERSION && input.readBoolean()
                    val count = input.readInt()
                    require(count in 0..MAX_TOWERS) { "count out of range: $count" }
                    val list = List(count) {
                        Sighting(
                            family = input.readUnsignedByte(),
                            mcc = code(input.readUTF()),
                            mnc = code(input.readUTF()),
                            cellId = input.readLong(),
                            arfcn = input.readInt(),
                            pci = input.readInt(),
                            tac = input.readLong(),
                            atNs = input.readLong(),
                            seq = input.readLong(),
                            reportedAtNs = input.readLong(),
                        )
                    }
                    if (input.available() != 0) return ClonedCellState()
                    if (ageBased) {
                        // An age is never negative and never longer than the clone window.
                        for (s in list) {
                            require(s.atNs in 0..ClonedCellAnalyzer.CLONE_WINDOW_NS) { "age out of range" }
                            require(s.reportedAtNs == NONE || s.reportedAtNs in 0..ClonedCellAnalyzer.CLONE_WINDOW_NS) { "age out of range" }
                        }
                    }
                    ClonedCellState(list, ageBased)
                }
            } catch (_: IOException) {
                ClonedCellState()
            } catch (_: IllegalArgumentException) {
                ClonedCellState()
            }
        }

        private fun code(value: String): String {
            require(value.length <= MAX_CODE_CHARS) { "code too long" }
            return value
        }
    }
}
