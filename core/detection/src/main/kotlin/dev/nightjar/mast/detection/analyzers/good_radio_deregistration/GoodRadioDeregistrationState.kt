package dev.nightjar.mast.detection.analyzers.good_radio_deregistration

import nightjar.contract.v1.CellKey
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream

/**
 * One serving-cell signal reading.
 *
 * @property rsrp the RSRP in dBm.
 * @property atNs the event time.
 * @property seq the sequence number of the event.
 */
internal data class Reading(val rsrp: Int, val atNs: Long, val seq: Long)

/**
 * A loss of service that qualified for a finding but has not lasted the minimum duration yet. The
 * next event of the SIM decides by event time.
 *
 * @property atNs the time of the loss event.
 * @property evidenceSeqs the signal readings and the loss event, oldest first, at most [MAX_EVIDENCE].
 * @property cell the serving cell before the loss, or null when it is not known.
 * @property cause the valid detach cause of the loss event, or null.
 * @property high true when the loss event had HIGH confidence.
 * @property wallMs the wall time of the loss event.
 */
internal data class PendingLoss(
    val atNs: Long,
    val evidenceSeqs: List<Long>,
    val cell: CellKey?,
    val cause: Int?,
    val high: Boolean,
    val wallMs: Long,
) {
    companion object {
        /** The most evidence sequence numbers kept. */
        const val MAX_EVIDENCE: Int = 16
    }
}

/**
 * The serialised memory of the deregistration-with-good-radio analyzer. Every list is bounded.
 * Every time is [NONE] when the event did not come yet.
 *
 * @property startNs the time of the first event this memory saw. Suppression needs a full minute
 *   of history, so no finding comes in the first minute.
 * @property readings the serving-cell readings of the last minute, oldest first.
 * @property lastCell the last serving cell, or null.
 * @property rejectNs the last reject that is not a network detach or deregistration.
 * @property detachNs the last network detach or deregistration (a reject with that procedure).
 * @property detachCause the cause of that detach, or null when it had no cause (0).
 * @property powerNs the last radio power change (airplane mode).
 * @property simNs the last SIM change.
 * @property radioOff true while airplane mode is on or the radio is off. No loss qualifies then.
 * @property enforcementNs the last NightJar action from the journal.
 * @property openTxns the open NightJar enforcement transactions, oldest first, at most
 *   [MAX_OPEN_TXNS]. An open transaction is a change in progress: no loss qualifies while one is
 *   open, until the journal is silent for the maximum age of an open transaction.
 * @property ownNetTypeNs the last network type change made by the user or by NightJar.
 * @property lastNs the time of the last event, to see a time jump backwards.
 * @property pending the loss that waits for its minimum duration, or null.
 */
internal data class GoodRadioDeregistrationState(
    val startNs: Long = NONE,
    val readings: List<Reading> = emptyList(),
    val lastCell: CellKey? = null,
    val rejectNs: Long = NONE,
    val detachNs: Long = NONE,
    val detachCause: Int? = null,
    val powerNs: Long = NONE,
    val simNs: Long = NONE,
    val radioOff: Boolean = false,
    val enforcementNs: Long = NONE,
    val openTxns: List<Long> = emptyList(),
    val ownNetTypeNs: Long = NONE,
    val lastNs: Long = NONE,
    val pending: PendingLoss? = null,
) {
    fun encode(): ByteArray {
        val bytes = ByteArrayOutputStream()
        DataOutputStream(bytes).use { out ->
            out.writeByte(FORMAT)
            out.writeLong(startNs)
            val kept = readings.takeLast(MAX_READINGS)
            out.writeInt(kept.size)
            for (r in kept) {
                out.writeInt(r.rsrp)
                out.writeLong(r.atNs)
                out.writeLong(r.seq)
            }
            writeCell(out, lastCell)
            out.writeLong(rejectNs)
            out.writeLong(detachNs)
            out.writeInt(detachCause ?: -1)
            out.writeLong(powerNs)
            out.writeLong(simNs)
            out.writeBoolean(radioOff)
            out.writeLong(enforcementNs)
            val txns = openTxns.takeLast(MAX_OPEN_TXNS)
            out.writeInt(txns.size)
            for (txn in txns) out.writeLong(txn)
            out.writeLong(ownNetTypeNs)
            out.writeLong(lastNs)
            out.writeBoolean(pending != null)
            if (pending != null) {
                out.writeLong(pending.atNs)
                val seqs = pending.evidenceSeqs.takeLast(PendingLoss.MAX_EVIDENCE)
                out.writeInt(seqs.size)
                for (s in seqs) out.writeLong(s)
                writeCell(out, pending.cell)
                out.writeInt(pending.cause ?: -1)
                out.writeBoolean(pending.high)
                out.writeLong(pending.wallMs)
            }
        }
        return bytes.toByteArray()
    }

    companion object {
        // Format 3 adds the radio-off flag and the open transactions. An older state does not parse
        // and starts over, with the first-minute rule, so no finding comes from a half-known state.
        private const val FORMAT = 3

        /** The most open transactions kept. */
        const val MAX_OPEN_TXNS: Int = 16

        /** The "never" value of the times. */
        const val NONE: Long = Long.MIN_VALUE

        /** The most readings kept. */
        const val MAX_READINGS: Int = 32

        /** The largest encoded cell kept. A larger one is dropped (unknown). */
        const val MAX_CELL_BYTES: Int = 256

        private fun writeCell(out: DataOutputStream, cell: CellKey?) {
            val raw = cell?.let { CellKey.ADAPTER.encode(it) }?.takeIf { it.size <= MAX_CELL_BYTES }
            out.writeInt(raw?.size ?: -1)
            if (raw != null) out.write(raw)
        }

        private fun readCell(input: DataInputStream): CellKey? {
            val size = input.readInt()
            require(size in -1..MAX_CELL_BYTES)
            if (size < 0) return null
            val raw = ByteArray(size)
            input.readFully(raw)
            return CellKey.ADAPTER.decode(raw)
        }

        private fun readTxns(input: DataInputStream): List<Long> {
            val count = input.readInt()
            require(count in 0..MAX_OPEN_TXNS)
            return List(count) { input.readLong() }
        }

        private fun readPending(input: DataInputStream): PendingLoss? {
            if (!input.readBoolean()) return null
            val atNs = input.readLong()
            val count = input.readInt()
            require(count in 0..PendingLoss.MAX_EVIDENCE)
            val seqs = List(count) { input.readLong() }
            return PendingLoss(
                atNs = atNs,
                evidenceSeqs = seqs,
                cell = readCell(input),
                cause = input.readInt().takeIf { it > 0 },
                high = input.readBoolean(),
                wallMs = input.readLong(),
            )
        }

        /** The state in [bytes], or an empty state when the bytes do not parse. Never throws. */
        fun decode(bytes: ByteArray): GoodRadioDeregistrationState = try {
            DataInputStream(ByteArrayInputStream(bytes)).use { input ->
                require(input.readByte().toInt() == FORMAT)
                val startNs = input.readLong()
                val size = input.readInt()
                require(size in 0..MAX_READINGS)
                val readings = List(size) { Reading(input.readInt(), input.readLong(), input.readLong()) }
                val cell = readCell(input)
                val state = GoodRadioDeregistrationState(
                    startNs = startNs,
                    readings = readings,
                    lastCell = cell,
                    rejectNs = input.readLong(),
                    detachNs = input.readLong(),
                    detachCause = input.readInt().takeIf { it > 0 },
                    powerNs = input.readLong(),
                    simNs = input.readLong(),
                    radioOff = input.readBoolean(),
                    enforcementNs = input.readLong(),
                    openTxns = readTxns(input),
                    ownNetTypeNs = input.readLong(),
                    lastNs = input.readLong(),
                    pending = readPending(input),
                )
                require(input.read() == -1)
                state
            }
        } catch (_: Exception) {
            GoodRadioDeregistrationState()
        }
    }
}
