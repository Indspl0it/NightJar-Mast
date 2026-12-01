package dev.nightjar.mast.detection.analyzers.invalid_identity

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.IOException

/**
 * The cells that the analyzer reported lately, so that a cell that the phone sees every few
 * seconds gives one finding per [REPORT_INTERVAL_NS], not one per observation.
 *
 * It holds at most [MAX_ENTRIES] entries. A new entry over the limit removes the oldest one, so
 * the state stays small; a removed cell is only reported again sooner.
 *
 * @property entries the reported cells, oldest first.
 */
internal data class ReportedCells(val entries: List<Entry>) {
    /**
     * One reported cell.
     *
     * @property cell the canonical cell key text.
     * @property reason the reason it was reported for.
     * @property atNs the time of the report.
     */
    data class Entry(val cell: String, val reason: InvalidReason, val atNs: Long)

    /**
     * True when [cell] was reported for [reason] less than [REPORT_INTERVAL_NS] before [nowNs]. A
     * report with a time after [nowNs] counts as recent, so a clock step back never repeats it.
     */
    fun recentlyReported(cell: String, reason: InvalidReason, nowNs: Long): Boolean =
        entries.any { it.cell == cell && it.reason == reason && nowNs - it.atNs < REPORT_INTERVAL_NS }

    /** These entries plus a report of [cell] for [reason] at [nowNs], replacing an older one. */
    fun with(cell: String, reason: InvalidReason, nowNs: Long): ReportedCells {
        val kept = entries.filterNot { it.cell == cell && it.reason == reason }
        return ReportedCells((kept + Entry(cell, reason, nowNs)).takeLast(MAX_ENTRIES))
    }

    /** The serialised state. */
    fun encode(): ByteArray {
        val bytes = ByteArrayOutputStream()
        DataOutputStream(bytes).use { out ->
            out.writeByte(FORMAT)
            out.writeByte(entries.size)
            for (entry in entries) {
                out.writeLong(entry.atNs)
                out.writeByte(entry.reason.ordinal)
                out.writeUTF(entry.cell)
            }
        }
        return bytes.toByteArray()
    }

    companion object {
        /** A cell is reported again for the same reason after this time: 10 minutes. */
        const val REPORT_INTERVAL_NS: Long = 600_000_000_000L

        /** The most entries the state holds. */
        const val MAX_ENTRIES: Int = 32

        /** The most characters of a stored cell key. A longer key is never stored. */
        const val MAX_CELL_CHARS: Int = 128

        private const val FORMAT = 1

        val EMPTY: ReportedCells = ReportedCells(emptyList())

        /**
         * Reads a state that [encode] wrote. A state that does not parse (another format, a wrong
         * count, a cut-off entry, an unknown reason, a negative time, a too long key, extra bytes)
         * gives [EMPTY]: the analyzer then only reports a cell again sooner. It never throws.
         */
        fun decode(state: ByteArray): ReportedCells {
            if (state.isEmpty()) return EMPTY
            return try {
                DataInputStream(ByteArrayInputStream(state)).use { input ->
                    if (input.readUnsignedByte() != FORMAT) return EMPTY
                    val count = input.readUnsignedByte()
                    if (count > MAX_ENTRIES) return EMPTY
                    val entries = ArrayList<Entry>(count)
                    repeat(count) {
                        val atNs = input.readLong()
                        val reason = InvalidReason.entries.getOrNull(input.readUnsignedByte()) ?: return EMPTY
                        val cell = input.readUTF()
                        if (atNs < 0 || cell.isEmpty() || cell.length > MAX_CELL_CHARS) return EMPTY
                        entries += Entry(cell, reason, atNs)
                    }
                    if (input.read() != -1) return EMPTY
                    ReportedCells(entries)
                }
            } catch (_: IOException) {
                EMPTY
            }
        }
    }
}
