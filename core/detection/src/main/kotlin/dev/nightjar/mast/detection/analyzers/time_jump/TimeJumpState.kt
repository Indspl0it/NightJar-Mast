package dev.nightjar.mast.detection.analyzers.time_jump

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream

/**
 * A time anomaly that was reported, so that the same anomaly is not reported again for a while.
 *
 * @property key what was found.
 * @property atNs when it was reported.
 */
internal data class TimeReport(val key: String, val atNs: Long)

/**
 * The serialised memory of the time-jump analyzer. Every list is bounded.
 *
 * @property servingMcc the country code of the last serving cell with a valid network code, or empty.
 * @property gnssNs the time of the last usable satellite fix, or [NONE].
 * @property reported the recent findings, oldest first, at most [MAX_REPORTED].
 * @property lastNs the time of the last event, to see a time jump backwards, or [NONE].
 */
internal data class TimeJumpState(
    val servingMcc: String = "",
    val gnssNs: Long = NONE,
    val reported: List<TimeReport> = emptyList(),
    val lastNs: Long = NONE,
) {
    fun encode(): ByteArray {
        val bytes = ByteArrayOutputStream()
        DataOutputStream(bytes).use { out ->
            out.writeByte(FORMAT)
            out.writeUTF(servingMcc.take(MAX_TEXT_CHARS))
            out.writeLong(gnssNs)
            val kept = reported.takeLast(MAX_REPORTED)
            out.writeInt(kept.size)
            for (r in kept) {
                out.writeUTF(r.key.take(MAX_TEXT_CHARS))
                out.writeLong(r.atNs)
            }
            out.writeLong(lastNs)
        }
        return bytes.toByteArray()
    }

    companion object {
        private const val FORMAT = 1

        /** The "never" value of the times. */
        const val NONE: Long = Long.MIN_VALUE

        /** The most recent findings kept. */
        const val MAX_REPORTED: Int = 16

        /** The longest text kept in one field, in characters. */
        const val MAX_TEXT_CHARS: Int = 160

        /** The state in [bytes], or an empty state when the bytes do not parse. Never throws. */
        fun decode(bytes: ByteArray): TimeJumpState = try {
            DataInputStream(ByteArrayInputStream(bytes)).use { input ->
                require(input.readByte().toInt() == FORMAT)
                val mcc = text(input)
                val gnssNs = input.readLong()
                val reported = List(count(input)) { TimeReport(text(input), input.readLong()) }
                val lastNs = input.readLong()
                require(input.read() == -1)
                TimeJumpState(mcc, gnssNs, reported, lastNs)
            }
        } catch (_: Exception) {
            TimeJumpState()
        }

        private fun count(input: DataInputStream): Int = input.readInt().also { require(it in 0..MAX_REPORTED) }

        private fun text(input: DataInputStream): String = input.readUTF().also { require(it.length <= MAX_TEXT_CHARS) }
    }
}
