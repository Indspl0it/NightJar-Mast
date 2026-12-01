package dev.nightjar.mast.detection.analyzers.sim_euicc_trust

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream

/**
 * The state of one SIM lane: the last SIM change that a modem crash can still follow, and the
 * reported keys in the order they were reported (oldest first).
 */
internal data class SimEuiccTrustState(
    val lastChangeSeq: Long? = null,
    val lastChangeNs: Long? = null,
    val reported: Set<String> = emptySet(),
) {
    /** This state with [key] reported. When [max] keys are kept, the oldest goes first. */
    fun report(key: String, max: Int): SimEuiccTrustState {
        val kept = (reported - key).toList().takeLast((max - 1).coerceAtLeast(0))
        return copy(reported = LinkedHashSet(kept + key))
    }

    fun encode(): ByteArray {
        val bytes = ByteArrayOutputStream()
        DataOutputStream(bytes).use { out ->
            out.writeByte(FORMAT)
            val seq = lastChangeSeq
            val atNs = lastChangeNs
            out.writeBoolean(seq != null && atNs != null)
            if (seq != null && atNs != null) {
                out.writeLong(seq)
                out.writeLong(atNs)
            }
            out.writeInt(reported.size)
            for (key in reported) out.writeUTF(key)
        }
        return bytes.toByteArray()
    }

    companion object {
        private const val FORMAT = 1

        /** Decodes [bytes]. A state that cannot be read gives the empty state. */
        fun decode(bytes: ByteArray): SimEuiccTrustState = try {
            DataInputStream(ByteArrayInputStream(bytes)).use { input ->
                require(input.readByte().toInt() == FORMAT)
                val hasChange = input.readBoolean()
                val seq = if (hasChange) input.readLong() else null
                val atNs = if (hasChange) input.readLong() else null
                val count = input.readInt()
                require(count in 0..SimEuiccTrustAnalyzer.MAX_REPORTED)
                val reported = LinkedHashSet<String>()
                repeat(count) { reported += input.readUTF() }
                require(input.read() == -1)
                SimEuiccTrustState(seq, atNs, reported)
            }
        } catch (_: Exception) {
            SimEuiccTrustState()
        }
    }
}
