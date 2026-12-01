package dev.nightjar.mast.detection.analyzers.imsi_exposure_ratio

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream

/**
 * The counts of one hour of elapsed time.
 *
 * @property hour the hour index: elapsed nanoseconds since boot divided by one hour.
 * @property rrcSetups the radio connection setups from the radio-resource lines.
 * @property metaSetups the radio connection setups from the modem log headers.
 * @property exposures the connections with an identity exposure (at most one for each connection).
 * @property exposureSeqs the sequence numbers of the counted exposures, oldest first, at most
 *   [ImsiExposureRatioAnalyzer.MAX_SEQS_PER_HOUR].
 * @property allHigh true while every counted event of this hour had HIGH confidence.
 */
internal data class HourCounts(
    val hour: Long,
    val rrcSetups: Int = 0,
    val metaSetups: Int = 0,
    val exposures: Int = 0,
    val exposureSeqs: List<Long> = emptyList(),
    val allHigh: Boolean = true,
) {
    /**
     * The connections of this hour. Both sources count the same connections, so the larger count
     * is used and a connection is never counted twice.
     */
    val connections: Int get() = maxOf(rrcSetups, metaSetups)
}

/**
 * The serialised memory of the identity exposure ratio analyzer between steps.
 *
 * @property plmn the operator (`<mcc>-<mnc>`) that the counts belong to, or null before the first
 *   counted event.
 * @property hours the counts of the last hours, oldest first, at most
 *   [ImsiExposureRatioAnalyzer.MAX_HOURS].
 * @property exposedSinceSetup true when an exposure was counted after the last connection setup,
 *   so a second exposure in the same connection is not counted.
 * @property lastEventNs the time of the newest event seen, or [NONE].
 * @property lastWallMs the wall-clock time of the newest event seen, or 0.
 * @property lastEvalHour the hour of the last evaluation, or [NONE].
 * @property lastEmitHour the hour of the last finding, or [NONE].
 * @property gapEndNs the end of the newest monitoring gap, or [NONE].
 */
internal data class ImsiExposureRatioState(
    val plmn: String? = null,
    val hours: List<HourCounts> = emptyList(),
    val exposedSinceSetup: Boolean = false,
    val lastEventNs: Long = NONE,
    val lastWallMs: Long = 0L,
    val lastEvalHour: Long = NONE,
    val lastEmitHour: Long = NONE,
    val gapEndNs: Long = NONE,
) {
    fun encode(): ByteArray {
        val bytes = ByteArrayOutputStream()
        DataOutputStream(bytes).use { out ->
            out.writeByte(FORMAT)
            out.writeBoolean(plmn != null)
            plmn?.let { out.writeUTF(it) }
            out.writeInt(hours.size)
            for (h in hours) {
                out.writeLong(h.hour)
                out.writeInt(h.rrcSetups)
                out.writeInt(h.metaSetups)
                out.writeInt(h.exposures)
                out.writeBoolean(h.allHigh)
                out.writeInt(h.exposureSeqs.size)
                for (seq in h.exposureSeqs) out.writeLong(seq)
            }
            out.writeBoolean(exposedSinceSetup)
            out.writeLong(lastEventNs)
            out.writeLong(lastWallMs)
            out.writeLong(lastEvalHour)
            out.writeLong(lastEmitHour)
            out.writeLong(gapEndNs)
        }
        return bytes.toByteArray()
    }

    companion object {
        /** The "never" value of the time fields. */
        const val NONE: Long = Long.MIN_VALUE

        private const val FORMAT = 1
        private const val MAX_PLMN_CHARS = 7

        /** The state in [bytes], or an empty state when the bytes do not parse. Never throws. */
        fun decode(bytes: ByteArray): ImsiExposureRatioState = try {
            DataInputStream(ByteArrayInputStream(bytes)).use { input ->
                require(input.readByte().toInt() == FORMAT)
                val plmn = if (input.readBoolean()) input.readUTF() else null
                require(plmn == null || plmn.length <= MAX_PLMN_CHARS)
                val count = input.readInt()
                require(count in 0..ImsiExposureRatioAnalyzer.MAX_HOURS)
                val hours = List(count) {
                    val hour = input.readLong()
                    val rrc = input.readInt()
                    val meta = input.readInt()
                    val exposures = input.readInt()
                    val allHigh = input.readBoolean()
                    val seqCount = input.readInt()
                    require(rrc >= 0 && meta >= 0 && exposures >= 0)
                    require(seqCount in 0..ImsiExposureRatioAnalyzer.MAX_SEQS_PER_HOUR)
                    HourCounts(hour, rrc, meta, exposures, List(seqCount) { input.readLong() }, allHigh)
                }
                require(hours.zipWithNext().all { (a, b) -> a.hour < b.hour })
                val state = ImsiExposureRatioState(
                    plmn = plmn,
                    hours = hours,
                    exposedSinceSetup = input.readBoolean(),
                    lastEventNs = input.readLong(),
                    lastWallMs = input.readLong(),
                    lastEvalHour = input.readLong(),
                    lastEmitHour = input.readLong(),
                    gapEndNs = input.readLong(),
                )
                require(input.read() == -1)
                state
            }
        } catch (_: Exception) {
            ImsiExposureRatioState()
        }
    }
}
