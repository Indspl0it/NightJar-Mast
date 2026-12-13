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
 * @property block the block code of the network type of [cell]. See
 *   `LonesomeCellAnalyzer.Companion.blockOf`.
 * @property empty true when the block lists no neighbour. False when it lists at least one, which
 *   shows that the cell is not alone.
 */
internal data class SibSeen(
    val block: Int,
    val cell: CellId,
    val atNs: Long,
    val seq: Long,
    val empty: Boolean,
)

/**
 * The memory of the analyzer for one SIM.
 *
 * @property firstEventNs the time of the first event, or [NONE]; see the own-change rule.
 * @property lastOwnChangeNs the time of the last change that NightJar made, or [NONE].
 * @property openTxns enforcement transactions that began and did not end.
 * @property sibs the neighbour list blocks of the last minutes, at most [MAX_SIBS].
 * @property resetAtNs the time of the last break of the radio link: a loss of service, a radio or
 *   airplane mode change, a SIM change or a monitoring gap, or [NONE]. A modem that has just
 *   registered again has measured no neighbours yet, so no finding comes in the settle time after it.
 * @property sibReported the cells that the check already reported, newest last, at most
 *   [MAX_REPORTED].
 */
internal data class LonesomeCellState(
    val firstEventNs: Long = NONE,
    val lastOwnChangeNs: Long = NONE,
    val openTxns: List<Long> = emptyList(),
    val sibs: List<SibSeen> = emptyList(),
    val resetAtNs: Long = NONE,
    val sibReported: List<CellId> = emptyList(),
) {
    /**
     * The part of this state that must outlive a lane reset and a restart of the phone: the cells
     * that the check already reported, in the order of the reports. They hold no time, so they stay
     * valid after a restart of the phone and keep the "one finding per serving cell" rule over a gap
     * in the monitoring. The neighbour blocks, the own-change times and the settle time
     * are machine state on the elapsed clock and start again.
     */
    fun historyOnly(): LonesomeCellState = LonesomeCellState(sibReported = sibReported.takeLast(MAX_REPORTED))

    fun encode(): ByteArray {
        val bytes = ByteArrayOutputStream()
        DataOutputStream(bytes).use { out ->
            out.writeByte(VERSION)
            out.writeLong(firstEventNs)
            out.writeLong(lastOwnChangeNs)
            longs(out, openTxns)
            val seen = sibs.takeLast(MAX_SIBS)
            out.writeInt(seen.size)
            for (s in seen) {
                out.writeByte(s.block)
                cell(out, s.cell)
                out.writeLong(s.atNs)
                out.writeLong(s.seq)
                out.writeBoolean(s.empty)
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

        /**
         * The most neighbour blocks that the state keeps. One cell has up to five blocks on LTE and
         * four on 2G, and the phone passes over several cells in ten minutes.
         */
        const val MAX_SIBS: Int = 24
        const val MAX_REPORTED: Int = 8
        private const val MAX_LIST = 64
        private const val MAX_TEXT = 32

        // Version 7 drops the area code check: no reported area cells, no area codes per block, no
        // list of lasting network-type locks. Version 6 is still read, so the reported cells of the
        // SIB check stay over an update. A state of another version starts over.
        private const val VERSION = 7
        private const val VERSION_WITH_AREA_CHECK = 6

        // The version 6 limit of the blocks. It was lower than [MAX_SIBS].
        private const val MAX_SIBS_V6 = 12

        /** The state in [bytes], or a new state when [bytes] is empty, from another version or broken. */
        fun decode(bytes: ByteArray): LonesomeCellState {
            if (bytes.isEmpty()) return LonesomeCellState()
            return try {
                DataInputStream(ByteArrayInputStream(bytes)).use { input ->
                    when (input.readUnsignedByte()) {
                        VERSION -> readCurrent(input)
                        VERSION_WITH_AREA_CHECK -> readWithAreaCheck(input)
                        else -> LonesomeCellState()
                    }
                }
            } catch (_: IOException) {
                LonesomeCellState()
            } catch (_: IllegalArgumentException) {
                LonesomeCellState()
            }
        }

        private fun readCurrent(input: DataInputStream): LonesomeCellState {
            val first = input.readLong()
            val own = input.readLong()
            val open = readLongs(input)
            val sibCount = input.readInt()
            require(sibCount in 0..MAX_SIBS) { "count out of range" }
            val sibs = List(sibCount) {
                SibSeen(input.readUnsignedByte(), readCell(input), input.readLong(), input.readLong(), input.readBoolean())
            }
            val resetAt = input.readLong()
            val sibReportedCount = input.readInt()
            require(sibReportedCount in 0..MAX_REPORTED) { "count out of range" }
            val sibReported = List(sibReportedCount) { readCell(input) }
            if (input.available() != 0) return LonesomeCellState()
            return LonesomeCellState(first, own, open, sibs, resetAt, sibReported)
        }

        /** Reads the version 6 layout and keeps what the current check uses. */
        private fun readWithAreaCheck(input: DataInputStream): LonesomeCellState {
            val first = input.readLong()
            val own = input.readLong()
            val open = readLongs(input)
            readLongs(input) // the lasting network-type locks, no longer used
            val areaCount = input.readInt()
            require(areaCount in 0..MAX_REPORTED) { "count out of range" }
            repeat(areaCount) { readCell(input) } // the cells that the area code check reported
            val sibCount = input.readInt()
            require(sibCount in 0..MAX_SIBS_V6) { "count out of range" }
            val sibs = List(sibCount) {
                val block = input.readUnsignedByte()
                val cell = readCell(input)
                val atNs = input.readLong()
                val seq = input.readLong()
                val empty = input.readBoolean()
                readLongs(input) // the area codes of the block, no longer used
                SibSeen(block, cell, atNs, seq, empty)
            }
            val resetAt = input.readLong()
            val sibReportedCount = input.readInt()
            require(sibReportedCount in 0..MAX_REPORTED) { "count out of range" }
            val sibReported = List(sibReportedCount) { readCell(input) }
            if (input.available() != 0) return LonesomeCellState()
            return LonesomeCellState(first, own, open, sibs, resetAt, sibReported)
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
