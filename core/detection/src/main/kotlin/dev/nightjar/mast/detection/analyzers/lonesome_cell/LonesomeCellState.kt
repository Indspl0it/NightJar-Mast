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
 * A neighbour list block seen for a cell.
 *
 * @property block the block code of the network type of [cell]: the LTE blocks SIB4 and SIB5, or
 *   the 2G blocks SI2, SI2bis and SI2ter. See `LonesomeCellAnalyzer.Companion.blockOf`.
 * @property empty true when the block lists no neighbour. False when it lists at least one, which
 *   shows that the cell is not alone.
 * @property tacs the valid area codes that the block lists for neighbours, in the area code space of
 *   the network type of [cell], at most [LonesomeCellState.MAX_NEIGHBOURS].
 */
internal data class SibSeen(
    val block: Int,
    val cell: CellId,
    val atNs: Long,
    val seq: Long,
    val empty: Boolean,
    val tacs: List<Long> = emptyList(),
)

/**
 * The memory of the analyzer for one SIM.
 *
 * @property firstEventNs the time of the first event, or [NONE]; see the own-change rule.
 * @property lastOwnChangeNs the time of the last change that NightJar made, or [NONE].
 * @property openTxns enforcement transactions that began and did not end.
 * @property activeChanges network-type lock transactions that were committed and not reverted. A
 *   committed lock can hide 2G and 3G neighbours for as long as it holds.
 * @property areaReported the serving cells that the area code check already reported, newest last,
 *   at most [MAX_REPORTED]. A cell that leaves the list can report again.
 * @property sibs the neighbour list blocks of the last minutes, at most [MAX_SIBS].
 * @property resetAtNs the time of the last break of the radio link: a loss of service, a radio or
 *   airplane mode change, a SIM change or a monitoring gap, or [NONE]. A modem that has just
 *   registered again has measured no neighbours yet, so no finding comes in the settle time after it.
 * @property sibReported the cells that the SIB check already reported, newest last, at most
 *   [MAX_REPORTED]. It is separate from [areaReported], so the two checks do not reset each other.
 */
internal data class LonesomeCellState(
    val firstEventNs: Long = NONE,
    val lastOwnChangeNs: Long = NONE,
    val openTxns: List<Long> = emptyList(),
    val activeChanges: List<Long> = emptyList(),
    val areaReported: List<CellId> = emptyList(),
    val sibs: List<SibSeen> = emptyList(),
    val resetAtNs: Long = NONE,
    val sibReported: List<CellId> = emptyList(),
) {
    /**
     * The part of this state that must outlive a lane reset and a restart of the phone: the cells
     * that each check already reported, in the order of the reports. They hold no time, so they stay
     * valid after a restart of the phone and keep the "one finding per serving cell" rule over a gap
     * in the monitoring. The neighbour blocks, the own-change times and the settle time
     * are machine state on the elapsed clock and start again.
     */
    fun historyOnly(): LonesomeCellState = LonesomeCellState(
        areaReported = areaReported.takeLast(MAX_REPORTED),
        sibReported = sibReported.takeLast(MAX_REPORTED),
    )

    fun encode(): ByteArray {
        val bytes = ByteArrayOutputStream()
        DataOutputStream(bytes).use { out ->
            out.writeByte(VERSION)
            out.writeLong(firstEventNs)
            out.writeLong(lastOwnChangeNs)
            longs(out, openTxns)
            longs(out, activeChanges)
            val areaCells = areaReported.takeLast(MAX_REPORTED)
            out.writeInt(areaCells.size)
            areaCells.forEach { cell(out, it) }
            val seen = sibs.takeLast(MAX_SIBS)
            out.writeInt(seen.size)
            for (s in seen) {
                out.writeByte(s.block)
                cell(out, s.cell)
                out.writeLong(s.atNs)
                out.writeLong(s.seq)
                out.writeBoolean(s.empty)
                longs(out, s.tacs)
            }
            out.writeLong(resetAtNs)
            val sibCells = sibReported.takeLast(MAX_REPORTED)
            out.writeInt(sibCells.size)
            sibCells.forEach { cell(out, it) }
        }
        return bytes.toByteArray()
    }

    companion object {
        const val NONE: Long = Long.MIN_VALUE
        const val MAX_TXNS: Int = 16
        const val MAX_NEIGHBOURS: Int = 32
        const val MAX_SIBS: Int = 12
        const val MAX_REPORTED: Int = 8
        private const val MAX_LIST = 64
        private const val MAX_TEXT = 32
        // Version 6 drops the cell poll and keeps the neighbour area codes of each block. A state of
        // an older version starts over with the own-change window.
        private const val VERSION = 6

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
                    val areaCount = input.readInt()
                    require(areaCount in 0..MAX_REPORTED) { "count out of range" }
                    val areaReported = List(areaCount) { readCell(input) }
                    val sibCount = input.readInt()
                    require(sibCount in 0..MAX_SIBS) { "count out of range" }
                    val sibs = List(sibCount) {
                        SibSeen(
                            input.readUnsignedByte(),
                            readCell(input),
                            input.readLong(),
                            input.readLong(),
                            input.readBoolean(),
                            readLongs(input),
                        )
                    }
                    val resetAt = input.readLong()
                    val sibReportedCount = input.readInt()
                    require(sibReportedCount in 0..MAX_REPORTED) { "count out of range" }
                    val sibReported = List(sibReportedCount) { readCell(input) }
                    if (input.available() != 0) return LonesomeCellState()
                    LonesomeCellState(first, own, open, active, areaReported, sibs, resetAt, sibReported)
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

        private fun readCell(input: DataInputStream): CellId = CellId(
            netType = input.readInt(),
            mcc = text(input.readUTF()),
            mnc = text(input.readUTF()),
            tac = input.readLong(),
            cellId = input.readLong(),
            pci = input.readInt(),
            arfcn = input.readInt(),
        )

        private fun text(value: String): String {
            require(value.length <= MAX_TEXT) { "text too long" }
            return value
        }
    }
}
