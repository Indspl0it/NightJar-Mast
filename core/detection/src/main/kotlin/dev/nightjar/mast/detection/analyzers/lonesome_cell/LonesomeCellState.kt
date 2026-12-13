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
 * @property cell the cell of the block. A 2G block of the serving cell has the cell
 *   `LonesomeCellAnalyzer.Companion.SERVING_2G`: its identity comes from the serving cell.
 * @property empty true when the block lists no neighbour. False when it lists at least one, which
 *   shows that the cell is not alone.
 * @property complete false when the 2G block says that its list is only a part of the BA list.
 *   An LTE block of unknown content is not kept, so an LTE block is always complete.
 * @property high true when the record came with high confidence.
 */
internal data class SibSeen(
    val block: Int,
    val cell: CellId,
    val atNs: Long,
    val seq: Long,
    val empty: Boolean,
    val complete: Boolean = true,
    val high: Boolean = false,
)

/**
 * A 2G type 3 message (SI3) of a serving cell or of a neighbour.
 *
 * @property announcesMore true when the message announces SI2ter or SI2quater, so the SI2 lists
 *   are not all the neighbour lists of that cell.
 * @property high true when the record came with high confidence.
 */
internal data class Si3Seen(
    val cell: CellId,
    val atNs: Long,
    val seq: Long,
    val announcesMore: Boolean,
    val high: Boolean,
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
 * @property si3s the 2G type 3 messages of the last minutes, at most [MAX_SI3S].
 * @property servingTrail the serving cells that the framework reported since the last 2G SI2, in
 *   order, at most [MAX_TRAIL]. The first one is the serving cell at the time of the SI2, when it
 *   was known.
 */
internal data class LonesomeCellState(
    val firstEventNs: Long = NONE,
    val lastOwnChangeNs: Long = NONE,
    val openTxns: List<Long> = emptyList(),
    val sibs: List<SibSeen> = emptyList(),
    val resetAtNs: Long = NONE,
    val sibReported: List<CellId> = emptyList(),
    val si3s: List<Si3Seen> = emptyList(),
    val servingTrail: List<CellId> = emptyList(),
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
                out.writeBoolean(s.complete)
                out.writeBoolean(s.high)
            }
            out.writeLong(resetAtNs)
            val sibCells = sibReported.takeLast(MAX_REPORTED)
            out.writeInt(sibCells.size)
            sibCells.forEach { cell(out, it) }
            val types3 = si3s.takeLast(MAX_SI3S)
            out.writeInt(types3.size)
            for (s in types3) {
                cell(out, s.cell)
                out.writeLong(s.atNs)
                out.writeLong(s.seq)
                out.writeBoolean(s.announcesMore)
                out.writeBoolean(s.high)
            }
            val trail = servingTrail.take(MAX_TRAIL)
            out.writeInt(trail.size)
            trail.forEach { cell(out, it) }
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

        /** The most 2G type 3 messages that the state keeps: the serving cell and its neighbours. */
        const val MAX_SI3S: Int = 16

        /**
         * The most serving cells in the trail. Two are enough: the cell at the time of the SI2 and
         * the cell that the framework reports after it. A third one makes the owner of the SI2 unclear.
         */
        const val MAX_TRAIL: Int = 3
        private const val MAX_LIST = 64
        private const val MAX_TEXT = 32

        // Version 8 adds the 2G type 3 messages, the serving cell trail and two flags per block.
        // Version 7 drops the area code check: no reported area cells, no area codes per block, no
        // list of lasting network-type locks. Versions 7 and 6 are still read, so the reported cells
        // of the SIB check stay over an update. A state of another version starts over.
        private const val VERSION = 8
        private const val VERSION_WITHOUT_SERVING_CHECK = 7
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
                        VERSION_WITHOUT_SERVING_CHECK -> readWithoutServingCheck(input)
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
                SibSeen(
                    block = input.readUnsignedByte(),
                    cell = readCell(input),
                    atNs = input.readLong(),
                    seq = input.readLong(),
                    empty = input.readBoolean(),
                    complete = input.readBoolean(),
                    high = input.readBoolean(),
                )
            }
            val resetAt = input.readLong()
            val sibReportedCount = input.readInt()
            require(sibReportedCount in 0..MAX_REPORTED) { "count out of range" }
            val sibReported = List(sibReportedCount) { readCell(input) }
            val si3Count = input.readInt()
            require(si3Count in 0..MAX_SI3S) { "count out of range" }
            val si3s = List(si3Count) {
                Si3Seen(readCell(input), input.readLong(), input.readLong(), input.readBoolean(), input.readBoolean())
            }
            val trailCount = input.readInt()
            require(trailCount in 0..MAX_TRAIL) { "count out of range" }
            val trail = List(trailCount) { readCell(input) }
            if (input.available() != 0) return LonesomeCellState()
            return LonesomeCellState(first, own, open, sibs, resetAt, sibReported, si3s, trail)
        }

        /** Reads the version 7 layout. Its blocks have no flags; the 2G type 3 messages start empty. */
        private fun readWithoutServingCheck(input: DataInputStream): LonesomeCellState {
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
