package dev.nightjar.mast.detection.analyzers.network_name_anomaly

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream

/**
 * A finding that was made, so that the same anomaly is not reported again for a while.
 *
 * @property key what was found.
 * @property atNs when it was reported.
 */
internal data class Reported(val key: String, val atNs: Long)

/**
 * The serialised memory of the network name analyzer. Every list is bounded.
 *
 * @property reported the recent findings, oldest first.
 * @property lastNs the time of the last event, to see a time jump backwards.
 */
internal data class NetworkNameAnomalyState(
    val reported: List<Reported> = emptyList(),
    val lastNs: Long = NONE,
) {
    fun encode(): ByteArray {
        val bytes = ByteArrayOutputStream()
        DataOutputStream(bytes).use { out ->
            out.writeByte(FORMAT)
            val keptReported = reported.takeLast(MAX_REPORTED)
            out.writeInt(keptReported.size)
            for (r in keptReported) {
                out.writeUTF(r.key)
                out.writeLong(r.atNs)
            }
            out.writeLong(lastNs)
        }
        return bytes.toByteArray()
    }

    companion object {
        private const val FORMAT = 3

        /** The first format also held the names that the removed new name reason learned. */
        private const val FORMAT_WITH_NAMES = 1

        /**
         * The second format also held the serving country and the last satellite fix of the odd
         * network time reason, which moved to the time-jump analyzer.
         */
        private const val FORMAT_WITH_TIME = 2

        /** The report key prefix of the moved odd network time reason in the older formats. */
        private const val OLD_TIME_KEY_PREFIX = "nitz:"

        /** The "never" value of the times. */
        const val NONE: Long = Long.MIN_VALUE

        /** The most names an earlier format held, over all networks. */
        private const val MAX_NAMES: Int = 64

        /** The most recent findings kept. */
        const val MAX_REPORTED: Int = 16

        /** The longest text kept in one field, in characters. */
        const val MAX_TEXT_CHARS: Int = 160

        /**
         * The state in [bytes], or an empty state when the bytes do not parse. Never throws. A state
         * of an older format keeps only its name reports and its last event time.
         */
        fun decode(bytes: ByteArray): NetworkNameAnomalyState = try {
            DataInputStream(ByteArrayInputStream(bytes)).use { input ->
                val format = input.readByte().toInt()
                require(format == FORMAT || format == FORMAT_WITH_TIME || format == FORMAT_WITH_NAMES)
                if (format != FORMAT) {
                    text(input) // the serving country
                    input.readLong() // the last satellite fix
                }
                if (format == FORMAT_WITH_NAMES) repeat(count(input, MAX_NAMES)) { text(input); text(input); input.readLong() }
                val reported = List(count(input, MAX_REPORTED)) { Reported(text(input), input.readLong()) }
                    .filterNot { it.key.startsWith(OLD_TIME_KEY_PREFIX) }
                val lastNs = input.readLong()
                require(input.read() == -1)
                NetworkNameAnomalyState(reported, lastNs)
            }
        } catch (_: Exception) {
            NetworkNameAnomalyState()
        }

        private fun count(input: DataInputStream, max: Int): Int = input.readInt().also { require(it in 0..max) }

        private fun text(input: DataInputStream): String = input.readUTF().also { require(it.length <= MAX_TEXT_CHARS) }
    }
}
