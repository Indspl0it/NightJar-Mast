package dev.nightjar.mast.detection.analyzers.positioning_disagreement

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream

/**
 * One position fix that the analyzer keeps.
 *
 * @property latE7 the latitude in degrees times 10^7.
 * @property lonE7 the longitude in degrees times 10^7.
 * @property accuracyM the accuracy radius in metres, above 0.
 * @property atNs the event time.
 * @property seq the sequence number of the event.
 * @property medium true when the event confidence was MEDIUM (not HIGH).
 */
internal data class Fix(
    val latE7: Int,
    val lonE7: Int,
    val accuracyM: Int,
    val atNs: Long,
    val seq: Long,
    val medium: Boolean,
)

/**
 * The serialised memory of the positioning disagreement analyzer. It has a fixed size.
 *
 * @property gnss the last usable satellite fix, or null.
 * @property wifi the last usable Wi-Fi fix, or null.
 * @property network the last usable network (cell) fix, or null.
 * @property networkPaired true when [network] was used in a pair already. A network fix is used
 *   in one pair only, so one network fix never makes two consecutive pairs.
 * @property farNs the time of the last pair that disagreed, or [NONE] after a pair that agreed.
 * @property farSeqs the evidence of that pair (network fix and reference fix).
 * @property openSeqs the evidence of the open disagreement (both pairs), empty when none is open.
 * @property openLastFarNs the time of the last disagreeing pair of the open disagreement.
 * @property contextSent true when the open disagreement already has its location delivery context.
 * @property skipped the number of fixes skipped as not usable, saturating.
 * @property lastNs the time of the last event, to see a time jump backwards.
 */
internal data class PositioningDisagreementState(
    val gnss: Fix? = null,
    val wifi: Fix? = null,
    val network: Fix? = null,
    val networkPaired: Boolean = false,
    val farNs: Long = NONE,
    val farSeqs: List<Long> = emptyList(),
    val openSeqs: List<Long> = emptyList(),
    val openLastFarNs: Long = NONE,
    val contextSent: Boolean = false,
    val skipped: Long = 0L,
    val lastNs: Long = NONE,
) {
    /** True while a disagreement is open. */
    val isOpen: Boolean get() = openSeqs.isNotEmpty()

    fun encode(): ByteArray {
        val bytes = ByteArrayOutputStream()
        DataOutputStream(bytes).use { out ->
            out.writeByte(FORMAT)
            writeFix(out, gnss)
            writeFix(out, wifi)
            writeFix(out, network)
            out.writeBoolean(networkPaired)
            out.writeLong(farNs)
            writeSeqs(out, farSeqs)
            writeSeqs(out, openSeqs)
            out.writeLong(openLastFarNs)
            out.writeBoolean(contextSent)
            out.writeLong(skipped)
            out.writeLong(lastNs)
        }
        return bytes.toByteArray()
    }

    companion object {
        private const val FORMAT = 1

        /** The "never" value of the times. */
        const val NONE: Long = Long.MIN_VALUE

        /** The most evidence sequence numbers kept in one list. */
        const val MAX_SEQS: Int = 8

        /** The state in [bytes], or an empty state when the bytes do not parse. Never throws. */
        fun decode(bytes: ByteArray): PositioningDisagreementState = try {
            DataInputStream(ByteArrayInputStream(bytes)).use { input ->
                require(input.readByte().toInt() == FORMAT)
                val state = PositioningDisagreementState(
                    gnss = readFix(input),
                    wifi = readFix(input),
                    network = readFix(input),
                    networkPaired = input.readBoolean(),
                    farNs = input.readLong(),
                    farSeqs = readSeqs(input),
                    openSeqs = readSeqs(input),
                    openLastFarNs = input.readLong(),
                    contextSent = input.readBoolean(),
                    skipped = input.readLong(),
                    lastNs = input.readLong(),
                )
                require(input.read() == -1)
                require(state.skipped >= 0)
                state
            }
        } catch (_: Exception) {
            PositioningDisagreementState()
        }

        private fun writeFix(out: DataOutputStream, fix: Fix?) {
            out.writeBoolean(fix != null)
            if (fix == null) return
            out.writeInt(fix.latE7)
            out.writeInt(fix.lonE7)
            out.writeInt(fix.accuracyM)
            out.writeLong(fix.atNs)
            out.writeLong(fix.seq)
            out.writeBoolean(fix.medium)
        }

        private fun readFix(input: DataInputStream): Fix? {
            if (!input.readBoolean()) return null
            val fix = Fix(input.readInt(), input.readInt(), input.readInt(), input.readLong(), input.readLong(), input.readBoolean())
            require(PositioningDisagreementAnalyzer.validPosition(fix.latE7, fix.lonE7))
            require(fix.accuracyM > 0)
            return fix
        }

        private fun writeSeqs(out: DataOutputStream, seqs: List<Long>) {
            val kept = seqs.takeLast(MAX_SEQS)
            out.writeInt(kept.size)
            for (s in kept) out.writeLong(s)
        }

        private fun readSeqs(input: DataInputStream): List<Long> {
            val size = input.readInt()
            require(size in 0..MAX_SEQS)
            return List(size) { input.readLong() }
        }
    }
}
