package dev.nightjar.mast.detection.analyzers.jamming

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream

/**
 * One serving-cell signal sample.
 *
 * @property seq the event sequence number.
 * @property tsNs the event time.
 * @property rsrp the RSRP in dBm, or [JammingState.ABSENT].
 * @property sinr the SINR in dB, or [JammingState.ABSENT].
 * @property nr true for an NR cell (SS-RSRP), false for LTE.
 */
internal data class Sample(val seq: Long, val tsNs: Long, val rsrp: Int, val sinr: Int, val nr: Boolean)

/**
 * One loss of service.
 *
 * @property startNs when the service was lost.
 * @property startSeq the event that reported the loss.
 * @property medianRsrp the median RSRP of the 60 seconds before, or [JammingState.ABSENT].
 * @property good true when that median was good.
 * @property evidence the sample sequence numbers of the history.
 * @property blocked true when the loss started during a change by the user or NightJar.
 * @property reported true after the no-service finding.
 * @property reachReported true after the emergency-reach finding.
 */
internal data class Loss(
    val startNs: Long,
    val startSeq: Long,
    val medianRsrp: Int,
    val good: Boolean,
    val evidence: List<Long>,
    val blocked: Boolean,
    val reported: Boolean = false,
    val reachReported: Boolean = false,
)

/**
 * The memory of the jamming analyzer between steps.
 *
 * @property samples serving-cell samples of the last 60 seconds, oldest first.
 * @property droppedSamples samples dropped because of the sample limit.
 * @property lastCell the last serving cell as encoded contract bytes, or empty.
 * @property loss the open loss of service, or null.
 * @property rlfNs the times of the radio link failures of the last 5 minutes.
 * @property rlfSeqs their sequence numbers.
 * @property lastRlfReportNs the time of the last burst finding, or [NONE].
 * @property sinrSinceNs the start of the low-SINR period, or [NONE].
 * @property sinrSeqs the samples of the low-SINR period, newest last.
 * @property sinrLastNs the last low-SINR sample, or [NONE].
 * @property sinrReported true after the finding for the open low-SINR period.
 * @property radioOff true while airplane mode is on or the radio is off.
 * @property lastRadioChangeNs the last airplane-mode or radio change, or [NONE].
 * @property openTxns the open NightJar enforcement transactions.
 * @property lastJournalNs the last NightJar enforcement event, or [NONE].
 * @property lastEventNs the newest event time, or [NONE].
 * @property lastWallMs the wall-clock time of the newest event, or 0.
 */
internal data class JammingState(
    val samples: List<Sample> = emptyList(),
    val droppedSamples: Long = 0L,
    val lastCell: ByteArray = ByteArray(0),
    val loss: Loss? = null,
    val rlfNs: List<Long> = emptyList(),
    val rlfSeqs: List<Long> = emptyList(),
    val lastRlfReportNs: Long = NONE,
    val sinrSinceNs: Long = NONE,
    val sinrSeqs: List<Long> = emptyList(),
    val sinrLastNs: Long = NONE,
    val sinrReported: Boolean = false,
    val radioOff: Boolean = false,
    val lastRadioChangeNs: Long = NONE,
    val openTxns: List<Long> = emptyList(),
    val lastJournalNs: Long = NONE,
    val lastEventNs: Long = NONE,
    val lastWallMs: Long = 0L,
) {
    override fun equals(other: Any?): Boolean = other is JammingState &&
        samples == other.samples && droppedSamples == other.droppedSamples && lastCell.contentEquals(other.lastCell) &&
        loss == other.loss &&
        rlfNs == other.rlfNs &&
        rlfSeqs == other.rlfSeqs &&
        lastRlfReportNs == other.lastRlfReportNs &&
        sinrSinceNs == other.sinrSinceNs && sinrSeqs == other.sinrSeqs && sinrLastNs == other.sinrLastNs &&
        sinrReported == other.sinrReported &&
        radioOff == other.radioOff &&
        lastRadioChangeNs == other.lastRadioChangeNs &&
        openTxns == other.openTxns && lastJournalNs == other.lastJournalNs && lastEventNs == other.lastEventNs &&
        lastWallMs == other.lastWallMs

    override fun hashCode(): Int = (samples.hashCode() * 31 + lastCell.contentHashCode()) * 31 + lastEventNs.hashCode()

    fun encode(): ByteArray {
        val bytes = ByteArrayOutputStream()
        DataOutputStream(bytes).use { out ->
            out.writeByte(FORMAT)
            out.writeInt(samples.size)
            for (s in samples) {
                out.writeLong(s.seq)
                out.writeLong(s.tsNs)
                out.writeInt(s.rsrp)
                out.writeInt(s.sinr)
                out.writeBoolean(s.nr)
            }
            out.writeLong(droppedSamples)
            out.writeShort(lastCell.size)
            out.write(lastCell)
            out.writeBoolean(loss != null)
            loss?.let { l ->
                out.writeLong(l.startNs)
                out.writeLong(l.startSeq)
                out.writeInt(l.medianRsrp)
                out.writeBoolean(l.good)
                writeLongs(out, l.evidence)
                out.writeBoolean(l.blocked)
                out.writeBoolean(l.reported)
                out.writeBoolean(l.reachReported)
            }
            writeLongs(out, rlfNs)
            writeLongs(out, rlfSeqs)
            out.writeLong(lastRlfReportNs)
            out.writeLong(sinrSinceNs)
            writeLongs(out, sinrSeqs)
            out.writeLong(sinrLastNs)
            out.writeBoolean(sinrReported)
            out.writeBoolean(radioOff)
            out.writeLong(lastRadioChangeNs)
            writeLongs(out, openTxns)
            out.writeLong(lastJournalNs)
            out.writeLong(lastEventNs)
            out.writeLong(lastWallMs)
        }
        return bytes.toByteArray()
    }

    companion object {
        /** The "never" value of the time fields. */
        const val NONE: Long = Long.MIN_VALUE

        /** The "absent" value of a signal value, as in the event contract. */
        const val ABSENT: Int = Int.MIN_VALUE

        private const val FORMAT = 1
        private const val MAX_LIST = 256
        private const val MAX_CELL_BYTES = 256

        private fun writeLongs(out: DataOutputStream, values: List<Long>) {
            out.writeInt(values.size)
            values.forEach { out.writeLong(it) }
        }

        private fun readLongs(input: DataInputStream): List<Long> {
            val size = input.readInt()
            require(size in 0..MAX_LIST)
            return List(size) { input.readLong() }
        }

        /** The state in [bytes], or an empty state when the bytes do not parse. Never throws. */
        fun decode(bytes: ByteArray): JammingState = try {
            DataInputStream(ByteArrayInputStream(bytes)).use { input ->
                require(input.readByte().toInt() == FORMAT)
                val count = input.readInt()
                require(count in 0..JammingAnalyzer.MAX_SAMPLES)
                val samples = List(count) {
                    Sample(input.readLong(), input.readLong(), input.readInt(), input.readInt(), input.readBoolean())
                }
                val dropped = input.readLong()
                val cellSize = input.readUnsignedShort()
                require(cellSize <= MAX_CELL_BYTES)
                val cell = ByteArray(cellSize).also { input.readFully(it) }
                val loss = if (input.readBoolean()) {
                    Loss(
                        startNs = input.readLong(),
                        startSeq = input.readLong(),
                        medianRsrp = input.readInt(),
                        good = input.readBoolean(),
                        evidence = readLongs(input),
                        blocked = input.readBoolean(),
                        reported = input.readBoolean(),
                        reachReported = input.readBoolean(),
                    )
                } else {
                    null
                }
                val state = JammingState(
                    samples = samples,
                    droppedSamples = dropped,
                    lastCell = cell,
                    loss = loss,
                    rlfNs = readLongs(input),
                    rlfSeqs = readLongs(input),
                    lastRlfReportNs = input.readLong(),
                    sinrSinceNs = input.readLong(),
                    sinrSeqs = readLongs(input),
                    sinrLastNs = input.readLong(),
                    sinrReported = input.readBoolean(),
                    radioOff = input.readBoolean(),
                    lastRadioChangeNs = input.readLong(),
                    openTxns = readLongs(input),
                    lastJournalNs = input.readLong(),
                    lastEventNs = input.readLong(),
                    lastWallMs = input.readLong(),
                )
                require(input.read() == -1)
                state
            }
        } catch (_: Exception) {
            JammingState()
        }
    }
}
