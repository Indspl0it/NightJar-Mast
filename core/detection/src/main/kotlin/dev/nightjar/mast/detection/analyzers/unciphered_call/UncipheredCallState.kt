package dev.nightjar.mast.detection.analyzers.unciphered_call

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream

/**
 * The open call of one SIM.
 *
 * @property hash the call hash bytes of the call events, so the events of one call stay together.
 * @property outgoing true for a call that the phone placed.
 * @property startNs the time of the first event of the call, elapsed nanoseconds since boot.
 * @property firstSeq the sequence number of the first event of the call.
 * @property connected true after the call reached the active state.
 * @property onGsm true when the call ran on GSM at some point.
 * @property onUmts true when the call ran on UMTS at some point.
 * @property ciphered true when a circuit-switched ciphering fact came for the call.
 * @property emergency true when an event of the call marked it as an emergency call.
 * @property ims true when an event of the call marked it as an IMS (VoLTE, VoNR, Wi-Fi) call.
 */
internal data class OpenCall(
    val hash: ByteArray,
    val outgoing: Boolean,
    val startNs: Long,
    val firstSeq: Long,
    val connected: Boolean = false,
    val onGsm: Boolean = false,
    val onUmts: Boolean = false,
    val ciphered: Boolean = false,
    val emergency: Boolean = false,
    val ims: Boolean = false,
) {
    override fun equals(other: Any?): Boolean = other is OpenCall &&
        hash.contentEquals(other.hash) && outgoing == other.outgoing && startNs == other.startNs &&
        firstSeq == other.firstSeq && connected == other.connected && onGsm == other.onGsm &&
        onUmts == other.onUmts && ciphered == other.ciphered && emergency == other.emergency && ims == other.ims

    override fun hashCode(): Int = hash.contentHashCode() * 31 + startNs.hashCode()
}

/**
 * The serialised memory of the unciphered call analyzer for one SIM.
 *
 * @property gsmProven true after a GSM circuit-switched ciphering fact came on this SIM: the
 *   source reports GSM call ciphering, so a GSM call without such a fact means something.
 * @property umtsProven the same for UMTS.
 * @property lastGsmOnNs the time of the last GSM circuit-switched ciphering fact, or null.
 * @property lastUmtsOnNs the same for UMTS.
 * @property call the open call, or null.
 */
internal data class UncipheredCallState(
    val gsmProven: Boolean = false,
    val umtsProven: Boolean = false,
    val lastGsmOnNs: Long? = null,
    val lastUmtsOnNs: Long? = null,
    val call: OpenCall? = null,
) {
    fun encode(): ByteArray {
        val bytes = ByteArrayOutputStream()
        DataOutputStream(bytes).use { out ->
            out.writeByte(FORMAT)
            out.writeBoolean(gsmProven)
            out.writeBoolean(umtsProven)
            for (time in listOf(lastGsmOnNs, lastUmtsOnNs)) {
                out.writeBoolean(time != null)
                time?.let { out.writeLong(it) }
            }
            out.writeBoolean(call != null)
            call?.let { c ->
                out.writeInt(c.hash.size)
                out.write(c.hash)
                out.writeBoolean(c.outgoing)
                out.writeLong(c.startNs)
                out.writeLong(c.firstSeq)
                for (flag in listOf(c.connected, c.onGsm, c.onUmts, c.ciphered, c.emergency, c.ims)) {
                    out.writeBoolean(flag)
                }
            }
        }
        return bytes.toByteArray()
    }

    companion object {
        private const val FORMAT = 1
        private const val MAX_HASH_BYTES = 64

        /** The state in [bytes], or an empty state when the bytes do not parse. Never throws. */
        fun decode(bytes: ByteArray): UncipheredCallState = try {
            DataInputStream(ByteArrayInputStream(bytes)).use { input ->
                require(input.readByte().toInt() == FORMAT)
                val gsm = input.readBoolean()
                val umts = input.readBoolean()
                val lastGsm = if (input.readBoolean()) input.readLong() else null
                val lastUmts = if (input.readBoolean()) input.readLong() else null
                val call = if (input.readBoolean()) {
                    val size = input.readInt()
                    require(size in 0..MAX_HASH_BYTES)
                    val hash = ByteArray(size).also { input.readFully(it) }
                    val outgoing = input.readBoolean()
                    val start = input.readLong()
                    val first = input.readLong()
                    val f = List(6) { input.readBoolean() }
                    OpenCall(hash, outgoing, start, first, f[0], f[1], f[2], f[3], f[4], f[5])
                } else {
                    null
                }
                require(input.read() == -1)
                UncipheredCallState(gsm, umts, lastGsm, lastUmts, call)
            }
        } catch (_: Exception) {
            UncipheredCallState()
        }
    }
}
