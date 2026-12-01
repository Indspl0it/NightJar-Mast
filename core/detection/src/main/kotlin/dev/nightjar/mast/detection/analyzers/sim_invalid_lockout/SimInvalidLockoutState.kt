package dev.nightjar.mast.detection.analyzers.sim_invalid_lockout

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream

/** One event that the lockout check needs: its sequence number, time and confidence. */
internal data class Seen(val seq: Long, val atNs: Long, val confidence: Int, val value: Int)

/**
 * The serialised memory of the lockout analyzer.
 *
 * @property reject the last reject without integrity protection; [Seen.value] is the cause, or
 *   -1 when the protection is not known.
 * @property rsrp the last serving cell signal; [Seen.value] is the RSRP in dBm.
 * @property exclusionNs the time of the last SIM change, radio power change or NightJar action.
 * @property lockedOut true after a finding, until the SIM registers again or changes.
 * @property rejectSeen true once any reject event reached this SIM, so the modem reject source works.
 */
internal data class SimInvalidLockoutState(
    val reject: Seen? = null,
    val rsrp: Seen? = null,
    val exclusionNs: Long? = null,
    val lockedOut: Boolean = false,
    val rejectSeen: Boolean = false,
) {
    fun encode(): ByteArray {
        val bytes = ByteArrayOutputStream()
        DataOutputStream(bytes).use { out ->
            out.writeByte(FORMAT)
            for (seen in listOf(reject, rsrp)) {
                out.writeBoolean(seen != null)
                if (seen != null) {
                    out.writeLong(seen.seq)
                    out.writeLong(seen.atNs)
                    out.writeInt(seen.confidence)
                    out.writeInt(seen.value)
                }
            }
            out.writeBoolean(exclusionNs != null)
            exclusionNs?.let { out.writeLong(it) }
            out.writeBoolean(lockedOut)
            out.writeBoolean(rejectSeen)
        }
        return bytes.toByteArray()
    }

    companion object {
        private const val FORMAT = 1

        /** The state in [bytes], or an empty state when the bytes do not parse. Never throws. */
        fun decode(bytes: ByteArray): SimInvalidLockoutState = try {
            DataInputStream(ByteArrayInputStream(bytes)).use { input ->
                require(input.readByte().toInt() == FORMAT)
                val seen = List(2) {
                    if (input.readBoolean()) Seen(input.readLong(), input.readLong(), input.readInt(), input.readInt()) else null
                }
                val exclusion = if (input.readBoolean()) input.readLong() else null
                val locked = input.readBoolean()
                val rejectSeen = input.readBoolean()
                require(input.read() == -1)
                SimInvalidLockoutState(seen[0], seen[1], exclusion, locked, rejectSeen)
            }
        } catch (_: Exception) {
            SimInvalidLockoutState()
        }
    }
}
