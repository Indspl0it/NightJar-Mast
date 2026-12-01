package dev.nightjar.mast.detection.analyzers.lonesome_cell

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.IOException

/**
 * The identity of a serving cell, as the analyzer keeps it.
 *
 * @property netType the proto value of the network type.
 * @property pci the physical cell ID, or -1 when not known.
 * @property arfcn the channel number, or -1 when not known.
 */
internal data class CellId(
    val netType: Int,
    val mcc: String,
    val mnc: String,
    val tac: Long,
    val cellId: Long,
    val pci: Int,
    val arfcn: Int,
)

/**
 * One poll of the cell list: the records of this SIM within the poll window.
 *
 * @property startNs the time of the first record of the poll.
 * @property serving the registered serving cell of the poll, or null when the poll has none.
 * @property servingSeq the sequence number of the serving record, or -1.
 * @property servingWallMs the wall-clock time of the serving record.
 * @property reportedCount the neighbour count that the serving record reports.
 * @property neighbourSeqs the sequence numbers of the neighbour records, at most [LonesomeCellState.MAX_NEIGHBOURS].
 * @property neighbourTacs the valid area codes that the neighbour records report, each tagged with
 *   its network type family in the high bits.
 * @property neighbourRecords how many neighbour records the poll had.
 * @property lowestRank the lowest confidence rank of the records of the poll.
 */
internal data class Poll(
    val startNs: Long,
    val serving: CellId?,
    val servingSeq: Long,
    val servingWallMs: Long,
    val reportedCount: Int,
    val neighbourSeqs: List<Long>,
    val neighbourTacs: List<Long>,
    val neighbourRecords: Int,
    val lowestRank: Int,
)

/**
 * An empty neighbour list block seen for a cell.
 *
 * @property sib 4 or 5.
 */
internal data class EmptySib(val sib: Int, val cell: CellId, val atNs: Long, val seq: Long)

/**
 * The memory of the analyzer for one SIM.
 *
 * @property firstEventNs the time of the first event, or [NONE]; see the own-change rule.
 * @property lastOwnChangeNs the time of the last change that NightJar made, or [NONE].
 * @property openTxns enforcement transactions that began and did not end.
 * @property activeChanges network-type lock transactions that were committed and not reverted. A
 *   committed lock can hide 2G and 3G neighbours for as long as it holds.
 * @property poll the poll that is still open, or null.
 * @property emptyCell the cell of the run of empty polls, or null.
 * @property emptySeqs the serving sequence numbers of the run of empty polls, newest last.
 * @property reported the reasons already reported for [reportedCell].
 * @property reportedCell the serving cell that [reported] is about, or null.
 * @property sibs the empty neighbour list blocks of the last minutes.
 * @property resetAtNs the time of the last break of the radio link: a loss of service, a radio or
 *   airplane mode change, a SIM change or a monitoring gap, or [NONE]. A modem that has just
 *   registered again has measured no neighbours yet, so no finding comes in the settle time after it.
 * @property sibReported the cells that the SIB check already reported, newest last, at most
 *   [MAX_SIBS]. It is separate from [reported], so the two checks do not reset each other.
 */
internal data class LonesomeCellState(
    val firstEventNs: Long = NONE,
    val lastOwnChangeNs: Long = NONE,
    val openTxns: List<Long> = emptyList(),
    val activeChanges: List<Long> = emptyList(),
    val poll: Poll? = null,
    val emptyCell: CellId? = null,
    val emptySeqs: List<Long> = emptyList(),
    val reported: Set<String> = emptySet(),
    val reportedCell: CellId? = null,
    val sibs: List<EmptySib> = emptyList(),
    val resetAtNs: Long = NONE,
    val sibReported: List<CellId> = emptyList(),
) {
    fun encode(): ByteArray {
        val bytes = ByteArrayOutputStream()
        DataOutputStream(bytes).use { out ->
            out.writeByte(VERSION)
            out.writeLong(firstEventNs)
            out.writeLong(lastOwnChangeNs)
            longs(out, openTxns)
            longs(out, activeChanges)
            out.writeBoolean(poll != null)
            poll?.let { p ->
                out.writeLong(p.startNs)
                optionalCell(out, p.serving)
                out.writeLong(p.servingSeq)
                out.writeLong(p.servingWallMs)
                out.writeInt(p.reportedCount)
                longs(out, p.neighbourSeqs)
                longs(out, p.neighbourTacs)
                out.writeInt(p.neighbourRecords)
                out.writeInt(p.lowestRank)
            }
            optionalCell(out, emptyCell)
            longs(out, emptySeqs)
            out.writeInt(reported.size)
            reported.sorted().forEach { out.writeUTF(it) }
            optionalCell(out, reportedCell)
            out.writeInt(sibs.size)
            for (s in sibs) {
                out.writeByte(s.sib)
                cell(out, s.cell)
                out.writeLong(s.atNs)
                out.writeLong(s.seq)
            }
            out.writeLong(resetAtNs)
            val sibCells = sibReported.takeLast(MAX_SIBS)
            out.writeInt(sibCells.size)
            sibCells.forEach { cell(out, it) }
        }
        return bytes.toByteArray()
    }

    companion object {
        const val NONE: Long = Long.MIN_VALUE
        const val MAX_TXNS: Int = 16
        const val MAX_NEIGHBOURS: Int = 32
        const val MAX_SIBS: Int = 8
        private const val MAX_LIST = 64
        private const val MAX_TEXT = 32
        // Version 4 adds the SIB reported cells and keeps only network-type locks in activeChanges.
        // A version 3 state starts over with the own-change window, so an old lasting change of
        // another feature does not stay.
        private const val VERSION = 4

        /** The state in [bytes], or a new state when [bytes] is empty, from another version or broken. */
        fun decode(bytes: ByteArray): LonesomeCellState {
            if (bytes.isEmpty()) return LonesomeCellState()
            return try {
                DataInputStream(ByteArrayInputStream(bytes)).use { input ->
                    if (input.readUnsignedByte() != VERSION) return LonesomeCellState()
                    val first = input.readLong()
                    val own = input.readLong()
                    val open = readLongs(input)
                    val active = readLongs(input)
                    val poll = if (input.readBoolean()) {
                        Poll(
                            startNs = input.readLong(),
                            serving = readOptionalCell(input),
                            servingSeq = input.readLong(),
                            servingWallMs = input.readLong(),
                            reportedCount = input.readInt(),
                            neighbourSeqs = readLongs(input),
                            neighbourTacs = readLongs(input),
                            neighbourRecords = input.readInt(),
                            lowestRank = input.readInt(),
                        )
                    } else {
                        null
                    }
                    val emptyCell = readOptionalCell(input)
                    val emptySeqs = readLongs(input)
                    val reportedCount = input.readInt()
                    require(reportedCount in 0..MAX_LIST) { "count out of range" }
                    val reported = List(reportedCount) { text(input.readUTF()) }.toSet()
                    val reportedCell = readOptionalCell(input)
                    val sibCount = input.readInt()
                    require(sibCount in 0..MAX_SIBS) { "count out of range" }
                    val sibs = List(sibCount) { EmptySib(input.readUnsignedByte(), readCell(input), input.readLong(), input.readLong()) }
                    val resetAt = input.readLong()
                    val sibReportedCount = input.readInt()
                    require(sibReportedCount in 0..MAX_SIBS) { "count out of range" }
                    val sibReported = List(sibReportedCount) { readCell(input) }
                    if (input.available() != 0) return LonesomeCellState()
                    LonesomeCellState(first, own, open, active, poll, emptyCell, emptySeqs, reported, reportedCell, sibs, resetAt, sibReported)
                }
            } catch (_: IOException) {
                LonesomeCellState()
            } catch (_: IllegalArgumentException) {
                LonesomeCellState()
            }
        }

        private fun longs(out: DataOutputStream, values: List<Long>) {
            out.writeInt(values.size)
            values.forEach { out.writeLong(it) }
        }

        private fun readLongs(input: DataInputStream): List<Long> {
            val count = input.readInt()
            require(count in 0..MAX_LIST) { "count out of range" }
            return List(count) { input.readLong() }
        }

        private fun cell(out: DataOutputStream, c: CellId) {
            out.writeInt(c.netType)
            out.writeUTF(c.mcc)
            out.writeUTF(c.mnc)
            out.writeLong(c.tac)
            out.writeLong(c.cellId)
            out.writeInt(c.pci)
            out.writeInt(c.arfcn)
        }

        private fun optionalCell(out: DataOutputStream, c: CellId?) {
            out.writeBoolean(c != null)
            c?.let { cell(out, it) }
        }

        private fun readCell(input: DataInputStream): CellId = CellId(
            netType = input.readInt(),
            mcc = text(input.readUTF()),
            mnc = text(input.readUTF()),
            tac = input.readLong(),
            cellId = input.readLong(),
            pci = input.readInt(),
            arfcn = input.readInt(),
        )

        private fun readOptionalCell(input: DataInputStream): CellId? = if (input.readBoolean()) readCell(input) else null

        private fun text(value: String): String {
            require(value.length <= MAX_TEXT) { "text too long" }
            return value
        }
    }
}
