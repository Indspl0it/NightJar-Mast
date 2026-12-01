package dev.nightjar.mast.detection.analyzers.lower_layer_loop

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream

/**
 * One radio event on a cell.
 *
 * @property seq the event sequence number.
 * @property tsNs the event time.
 * @property cell the cluster key of the serving cell at that time.
 */
internal data class CellEvent(val seq: Long, val tsNs: Long, val cell: String)

/**
 * One serving-cell signal sample.
 *
 * @property seq the event sequence number.
 * @property tsNs the event time.
 * @property cell the cluster key of the cell.
 * @property rsrp the RSRP in dBm.
 * @property nr true for an NR cell (SS-RSRP), false for LTE.
 */
internal data class RsrpSample(val seq: Long, val tsNs: Long, val cell: String, val rsrp: Int, val nr: Boolean)

/**
 * The last timing advance of the serving cell.
 *
 * @property seq the event sequence number.
 * @property tsNs the event time.
 * @property cell the cluster key of the cell.
 * @property ta the timing advance in steps of the network type.
 */
internal data class TaSample(val seq: Long, val tsNs: Long, val cell: String, val ta: Int)

/**
 * One satellite (GNSS) fix, for the motion state.
 *
 * @property tsNs the event time.
 * @property latE7 the latitude in degrees times 10^7.
 * @property lonE7 the longitude in degrees times 10^7.
 */
internal data class Fix(val tsNs: Long, val latE7: Int, val lonE7: Int)

/**
 * The system information re-acquisitions of one cell on one day.
 *
 * @property day the wall-clock day (milliseconds since the epoch / one day).
 * @property count the re-acquisitions on that day.
 * @property servingNs how long the cell was the serving cell on that day.
 */
internal data class SiDay(val day: Long, val count: Int, val servingNs: Long)

/**
 * The memory of the lower-layer loop analyzer between steps.
 *
 * @property cell the cluster key of the serving cell, or empty.
 * @property cellBytes the serving cell as encoded contract bytes, or empty.
 * @property cellNr true when the serving cell is NR.
 * @property cellTaCapable true when the network type of the serving cell reports a timing advance.
 * @property servingSinceNs when the serving cell became the serving cell (for the serving time), or [NONE].
 * @property rsrp serving-cell samples of the last 5 minutes, oldest first.
 * @property rach random access failures of the last 5 minutes.
 * @property rlf radio link failures of the last 5 minutes.
 * @property si system information re-acquisitions of the last 5 minutes.
 * @property siDays per cell, the daily re-acquisition counts of the last 7 days.
 * @property ta the last timing advance, or null.
 * @property fixes satellite fixes of the last 60 s, oldest first.
 * @property lastLoopReportNs the last random access or radio link failure finding, or [NONE].
 * @property lastSiReportNs the last re-acquisition finding, or [NONE].
 * @property lastTaReportNs the last timing advance finding, or [NONE].
 * @property radioOff true while airplane mode is on or the radio is off.
 * @property lastRadioChangeNs the last airplane-mode or radio change, or [NONE].
 * @property openTxns the open NightJar enforcement transactions.
 * @property lastJournalNs the last NightJar enforcement event, or [NONE].
 * @property lastEventNs the newest event time, or [NONE].
 * @property lastWallMs the wall-clock time of the newest event, or 0.
 */
internal data class LowerLayerLoopState(
    val cell: String = "",
    val cellBytes: ByteArray = ByteArray(0),
    val cellNr: Boolean = false,
    val cellTaCapable: Boolean = false,
    val servingSinceNs: Long = NONE,
    val rsrp: List<RsrpSample> = emptyList(),
    val rach: List<CellEvent> = emptyList(),
    val rlf: List<CellEvent> = emptyList(),
    val si: List<CellEvent> = emptyList(),
    val siDays: Map<String, List<SiDay>> = emptyMap(),
    val ta: TaSample? = null,
    val fixes: List<Fix> = emptyList(),
    val lastLoopReportNs: Long = NONE,
    val lastSiReportNs: Long = NONE,
    val lastTaReportNs: Long = NONE,
    val radioOff: Boolean = false,
    val lastRadioChangeNs: Long = NONE,
    val openTxns: List<Long> = emptyList(),
    val lastJournalNs: Long = NONE,
    val lastEventNs: Long = NONE,
    val lastWallMs: Long = 0L,
) {
    override fun equals(other: Any?): Boolean = other is LowerLayerLoopState &&
        cell == other.cell &&
        cellBytes.contentEquals(other.cellBytes) &&
        cellNr == other.cellNr &&
        cellTaCapable == other.cellTaCapable &&
        servingSinceNs == other.servingSinceNs &&
        rsrp == other.rsrp &&
        rach == other.rach &&
        rlf == other.rlf &&
        si == other.si &&
        siDays == other.siDays &&
        ta == other.ta &&
        fixes == other.fixes &&
        lastLoopReportNs == other.lastLoopReportNs &&
        lastSiReportNs == other.lastSiReportNs &&
        lastTaReportNs == other.lastTaReportNs &&
        radioOff == other.radioOff &&
        lastRadioChangeNs == other.lastRadioChangeNs &&
        openTxns == other.openTxns &&
        lastJournalNs == other.lastJournalNs &&
        lastEventNs == other.lastEventNs &&
        lastWallMs == other.lastWallMs

    override fun hashCode(): Int = (cell.hashCode() * 31 + cellBytes.contentHashCode()) * 31 + lastEventNs.hashCode()

    /**
     * The part of this state that must outlive a restart of the phone: the daily re-acquisition
     * counts of each cell. A day is a wall-clock day, so these counts stay valid. Every window,
     * the serving cell, the timing advance, the fixes and the report times are machine state on the
     * elapsed clock: a restart starts them again, as an elapsed clock that goes back does.
     */
    fun historyOnly(): LowerLayerLoopState = LowerLayerLoopState(siDays = siDays)

    fun encode(): ByteArray {
        val bytes = ByteArrayOutputStream()
        DataOutputStream(bytes).use { out ->
            out.writeByte(FORMAT)
            out.writeUTF(cell)
            out.writeShort(cellBytes.size)
            out.write(cellBytes)
            out.writeBoolean(cellNr)
            out.writeBoolean(cellTaCapable)
            out.writeLong(servingSinceNs)
            out.writeShort(rsrp.size)
            for (s in rsrp) {
                out.writeLong(s.seq)
                out.writeLong(s.tsNs)
                out.writeUTF(s.cell)
                out.writeInt(s.rsrp)
                out.writeBoolean(s.nr)
            }
            for (list in listOf(rach, rlf, si)) writeEvents(out, list)
            out.writeShort(siDays.size)
            for ((key, days) in siDays) {
                out.writeUTF(key)
                out.writeShort(days.size)
                for (d in days) {
                    out.writeLong(d.day)
                    out.writeInt(d.count)
                    out.writeLong(d.servingNs)
                }
            }
            out.writeBoolean(ta != null)
            ta?.let {
                out.writeLong(it.seq)
                out.writeLong(it.tsNs)
                out.writeUTF(it.cell)
                out.writeInt(it.ta)
            }
            out.writeShort(fixes.size)
            for (f in fixes) {
                out.writeLong(f.tsNs)
                out.writeInt(f.latE7)
                out.writeInt(f.lonE7)
            }
            out.writeLong(lastLoopReportNs)
            out.writeLong(lastSiReportNs)
            out.writeLong(lastTaReportNs)
            out.writeBoolean(radioOff)
            out.writeLong(lastRadioChangeNs)
            out.writeShort(openTxns.size)
            for (t in openTxns) out.writeLong(t)
            out.writeLong(lastJournalNs)
            out.writeLong(lastEventNs)
            out.writeLong(lastWallMs)
        }
        return bytes.toByteArray()
    }

    companion object {
        /** No time. */
        const val NONE: Long = Long.MIN_VALUE

        /** The most entries of one list, and the most cells with a re-acquisition history. */
        const val MAX_LIST: Int = 64
        const val MAX_CELLS: Int = 32
        const val MAX_DAYS: Int = 8
        private const val MAX_CELL_BYTES = 256
        private const val FORMAT = 2

        /** The first format also held the lists of the removed LTM reason. */
        private const val FORMAT_WITH_LTM = 1

        /** The state in [bytes], or an empty state when the bytes do not parse. Never throws. */
        fun decode(bytes: ByteArray): LowerLayerLoopState = try {
            DataInputStream(ByteArrayInputStream(bytes)).use { input ->
                val format = input.readByte().toInt()
                require(format == FORMAT || format == FORMAT_WITH_LTM)
                val cell = input.readUTF()
                val cellBytes = ByteArray(bounded(input.readUnsignedShort(), MAX_CELL_BYTES)).also { input.readFully(it) }
                val cellNr = input.readBoolean()
                val taCapable = input.readBoolean()
                val since = input.readLong()
                val rsrp = List(bounded(input.readUnsignedShort(), MAX_LIST)) {
                    RsrpSample(input.readLong(), input.readLong(), input.readUTF(), input.readInt(), input.readBoolean())
                }
                val lists = List(if (format == FORMAT_WITH_LTM) LISTS_WITH_LTM else EVENT_LISTS) { readEvents(input) }
                val siDays = LinkedHashMap<String, List<SiDay>>()
                repeat(bounded(input.readUnsignedShort(), MAX_CELLS)) {
                    val key = input.readUTF()
                    siDays[key] = List(bounded(input.readUnsignedShort(), MAX_DAYS)) {
                        SiDay(input.readLong(), input.readInt(), input.readLong())
                    }
                }
                val ta = if (input.readBoolean()) TaSample(input.readLong(), input.readLong(), input.readUTF(), input.readInt()) else null
                val fixes = List(bounded(input.readUnsignedShort(), MAX_LIST)) { Fix(input.readLong(), input.readInt(), input.readInt()) }
                val loop = input.readLong()
                if (format == FORMAT_WITH_LTM) input.readLong()
                val siReport = input.readLong()
                val taReport = input.readLong()
                val radioOff = input.readBoolean()
                val radioChange = input.readLong()
                val txns = List(bounded(input.readUnsignedShort(), MAX_LIST)) { input.readLong() }
                val journal = input.readLong()
                val lastEvent = input.readLong()
                val wall = input.readLong()
                require(input.read() == -1)
                LowerLayerLoopState(
                    cell = cell,
                    cellBytes = cellBytes,
                    cellNr = cellNr,
                    cellTaCapable = taCapable,
                    servingSinceNs = since,
                    rsrp = rsrp,
                    rach = lists[0],
                    rlf = lists[1],
                    si = lists[lists.size - 1],
                    siDays = siDays,
                    ta = ta,
                    fixes = fixes,
                    lastLoopReportNs = loop,
                    lastSiReportNs = siReport,
                    lastTaReportNs = taReport,
                    radioOff = radioOff,
                    lastRadioChangeNs = radioChange,
                    openTxns = txns,
                    lastJournalNs = journal,
                    lastEventNs = lastEvent,
                    lastWallMs = wall,
                )
            }
        } catch (_: Exception) {
            LowerLayerLoopState()
        }

        private const val EVENT_LISTS = 3
        private const val LISTS_WITH_LTM = 5

        private fun bounded(size: Int, max: Int): Int {
            require(size in 0..max)
            return size
        }

        private fun writeEvents(out: DataOutputStream, list: List<CellEvent>) {
            out.writeShort(list.size)
            for (e in list) {
                out.writeLong(e.seq)
                out.writeLong(e.tsNs)
                out.writeUTF(e.cell)
            }
        }

        private fun readEvents(input: DataInputStream): List<CellEvent> =
            List(bounded(input.readUnsignedShort(), MAX_LIST)) { CellEvent(input.readLong(), input.readLong(), input.readUTF()) }
    }
}
