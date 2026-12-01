package dev.nightjar.mast.detection.analyzers.cloned_cell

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
 */
internal data class ClonedCellState(val sightings: List<Sighting> = emptyList()) {

    fun encode(): ByteArray {
        val bytes = ByteArrayOutputStream()
        DataOutputStream(bytes).use { out ->
            out.writeByte(VERSION)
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

        private const val VERSION = 1
        private const val MAX_CODE_CHARS = 3

        /** The state in [bytes], or an empty state when [bytes] is empty, from another version or broken. */
        fun decode(bytes: ByteArray): ClonedCellState {
            if (bytes.isEmpty()) return ClonedCellState()
            return try {
                DataInputStream(ByteArrayInputStream(bytes)).use { input ->
                    if (input.readUnsignedByte() != VERSION) return ClonedCellState()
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
                    ClonedCellState(list)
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
