package dev.nightjar.mast.detection.analyzers.sim_swap

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream

/**
 * What the analyzer knows about one SIM slot. Only hashes, never identifiers.
 *
 * @property iccidHash the last known SIM serial hash (hex), or null.
 * @property imsiHash the last known subscriber identity hash (hex), or null.
 * @property outageStartNs the start of the current outage with a SIM present, or null.
 * @property longOutageEndNs the end of the last outage of 300 seconds or more, or null.
 * @property changeSeq kept for the stored format of earlier versions. Nothing reads it, and it is always null now.
 * @property changeAtNs kept for the same reason.
 * @property lastNs the time of the last event of this slot, to see a time jump backwards.
 */
internal data class SlotRecord(
    val slot: Int,
    val iccidHash: String? = null,
    val imsiHash: String? = null,
    val outageStartNs: Long? = null,
    val longOutageEndNs: Long? = null,
    val changeSeq: Long? = null,
    val changeAtNs: Long = 0L,
    val lastNs: Long = Long.MIN_VALUE,
)

/** The serialised memory of the SIM swap analyzer: one record per slot, at most [SimSwapAnalyzer.MAX_SLOTS]. */
internal data class SimSwapState(val slots: List<SlotRecord> = emptyList()) {
    fun slot(index: Int): SlotRecord = slots.firstOrNull { it.slot == index } ?: SlotRecord(index)

    fun with(record: SlotRecord): SimSwapState = SimSwapState((slots.filter { it.slot != record.slot } + record).sortedBy { it.slot })

    /**
     * The part of this state that must outlive a restart of the phone: the hashes of each slot. A
     * SIM that is swapped while the phone is off shows as a different hash at the next start. The
     * outage times and the last event time are on the elapsed clock and start again.
     */
    fun historyOnly(): SimSwapState = SimSwapState(
        slots.filter { it.iccidHash != null || it.imsiHash != null }
            .map { SlotRecord(slot = it.slot, iccidHash = it.iccidHash, imsiHash = it.imsiHash) },
    )

    fun encode(): ByteArray {
        val bytes = ByteArrayOutputStream()
        DataOutputStream(bytes).use { out ->
            out.writeByte(FORMAT)
            out.writeInt(slots.size)
            for (s in slots) {
                out.writeInt(s.slot)
                writeText(out, s.iccidHash)
                writeText(out, s.imsiHash)
                writeLong(out, s.outageStartNs)
                writeLong(out, s.longOutageEndNs)
                writeLong(out, s.changeSeq)
                out.writeLong(s.changeAtNs)
                out.writeLong(s.lastNs)
            }
        }
        return bytes.toByteArray()
    }

    companion object {
        private const val FORMAT = 1

        /** The state in [bytes], or an empty state when the bytes do not parse. Never throws. */
        fun decode(bytes: ByteArray): SimSwapState = try {
            DataInputStream(ByteArrayInputStream(bytes)).use { input ->
                require(input.readByte().toInt() == FORMAT)
                val count = input.readInt()
                require(count in 0..SimSwapAnalyzer.MAX_SLOTS)
                val slots = List(count) {
                    val slot = input.readInt()
                    require(slot in 0 until SimSwapAnalyzer.MAX_SLOTS)
                    SlotRecord(
                        slot = slot,
                        iccidHash = readText(input),
                        imsiHash = readText(input),
                        outageStartNs = readLong(input),
                        longOutageEndNs = readLong(input),
                        changeSeq = readLong(input),
                        changeAtNs = input.readLong(),
                        lastNs = input.readLong(),
                    )
                }
                require(input.read() == -1)
                require(slots.map { it.slot }.toSet().size == slots.size)
                SimSwapState(slots)
            }
        } catch (_: Exception) {
            SimSwapState()
        }

        private fun writeText(out: DataOutputStream, value: String?) {
            out.writeBoolean(value != null)
            value?.let { out.writeUTF(it) }
        }

        private fun readText(input: DataInputStream): String? = if (input.readBoolean()) input.readUTF() else null

        private fun writeLong(out: DataOutputStream, value: Long?) {
            out.writeBoolean(value != null)
            value?.let { out.writeLong(it) }
        }

        private fun readLong(input: DataInputStream): Long? = if (input.readBoolean()) input.readLong() else null
    }
}
