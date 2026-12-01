package dev.nightjar.mast.detection.analyzers.crash_correlator

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream

/** The kind of a ring-buffer event, for the "last event of each kind" evidence. */
internal enum class EventKind {
    CELL,
    RRC_NAS,
    CALL_SIP,
    SIM,
    CRASH,
    OTHER,
}

/**
 * One event in the ring buffer.
 *
 * @property seq the event sequence number.
 * @property tsNs the event time on the elapsed clock.
 * @property kind the kind of the event.
 * @property modemLog true when the event came from the modem log (F3, packet metadata or
 *   over-the-air signalling).
 */
internal data class RingEntry(val seq: Long, val tsNs: Long, val kind: EventKind, val modemLog: Boolean)

/**
 * A restart that waits for the modem build after the restart, to find an update.
 *
 * @property crashId the crash ID.
 * @property atNs the time of the crash.
 * @property wallMs the wall-clock time of the crash, or 0.
 * @property confidence the rank of the crash confidence: 2 medium, 3 high.
 * @property matchKey the same-cell key of the last serving cell, or "" when not known.
 * @property cluster the cluster key of the last serving cell, or the no-cluster value.
 * @property cell the last serving cell as encoded contract bytes, or empty.
 * @property tags the evidence tags, frozen at the time of the crash.
 * @property evidence the evidence sequence numbers, frozen at the time of the crash.
 * @property basebandBefore the modem build before the crash, or "" when not known.
 */
internal data class PendingRestart(
    val crashId: Long,
    val atNs: Long,
    val wallMs: Long,
    val confidence: Int,
    val matchKey: String,
    val cluster: String,
    val cell: ByteArray,
    val tags: List<String>,
    val evidence: List<Long>,
    val basebandBefore: String,
) {
    override fun equals(other: Any?): Boolean = other is PendingRestart &&
        crashId == other.crashId && atNs == other.atNs && wallMs == other.wallMs && confidence == other.confidence &&
        matchKey == other.matchKey && cluster == other.cluster && cell.contentEquals(other.cell) &&
        tags == other.tags &&
        evidence == other.evidence && basebandBefore == other.basebandBefore

    override fun hashCode(): Int = (crashId.hashCode() * 31 + atNs.hashCode()) * 31 + cell.contentHashCode()
}

/**
 * A raised restart, kept for 24 hours for the repeat and rate checks.
 *
 * @property matchKey the same-cell key, or "" when the cell was not known.
 * @property atNs the time of the restart.
 */
internal data class PastRestart(val matchKey: String, val atNs: Long)

/**
 * The checkpointed memory of the crash correlator between steps. The runtime stores it, so the
 * ring buffer survives an app restart.
 *
 * @property ring the ring buffer, oldest first.
 * @property ringOverflow how many events left the ring buffer because of the event limit (not age).
 * @property lastCell the last serving cell as encoded contract bytes, or empty.
 * @property baseband the last known modem build, or "".
 * @property openTxns the open NightJar enforcement transactions.
 * @property lastJournalNs the time of the last NightJar enforcement event, or [NONE].
 * @property pending the restart that waits for the modem build, or null.
 * @property lastCrashId the crash ID of the last restart, or 0.
 * @property lastCrashNs the time of the last restart, or [NONE].
 * @property history raised restarts of the last 24 hours, oldest first.
 * @property lastRateNs the time of the last rate finding, or [NONE].
 * @property lastAppCrash the name of the last telephony app crash, or "".
 * @property lastAppCrashNs the time of the last telephony app crash, or [NONE].
 * @property lastEventNs the time of the newest event, or [NONE].
 * @property restartTxns the open NightJar restart actions (start marker seen, end marker not yet).
 * @property lastRestartMarkNs the time of the last start or end marker of a NightJar restart
 *   action, or [NONE].
 */
internal data class CrashCorrelatorState(
    val ring: List<RingEntry> = emptyList(),
    val ringOverflow: Long = 0L,
    val lastCell: ByteArray = ByteArray(0),
    val baseband: String = "",
    val openTxns: List<Long> = emptyList(),
    val lastJournalNs: Long = NONE,
    val pending: PendingRestart? = null,
    val lastCrashId: Long = 0L,
    val lastCrashNs: Long = NONE,
    val history: List<PastRestart> = emptyList(),
    val lastRateNs: Long = NONE,
    val lastAppCrash: String = "",
    val lastAppCrashNs: Long = NONE,
    val lastEventNs: Long = NONE,
    val restartTxns: List<Long> = emptyList(),
    val lastRestartMarkNs: Long = NONE,
) {
    override fun equals(other: Any?): Boolean = other is CrashCorrelatorState &&
        ring == other.ring && ringOverflow == other.ringOverflow && lastCell.contentEquals(other.lastCell) &&
        baseband == other.baseband && openTxns == other.openTxns && lastJournalNs == other.lastJournalNs &&
        pending == other.pending && lastCrashId == other.lastCrashId && lastCrashNs == other.lastCrashNs &&
        history == other.history && lastRateNs == other.lastRateNs && lastAppCrash == other.lastAppCrash &&
        lastAppCrashNs == other.lastAppCrashNs && lastEventNs == other.lastEventNs &&
        restartTxns == other.restartTxns && lastRestartMarkNs == other.lastRestartMarkNs

    override fun hashCode(): Int = (ring.hashCode() * 31 + lastCell.contentHashCode()) * 31 + lastEventNs.hashCode()

    /**
     * The part of this state that must outlive a restart of the phone: the modem build, so an update
     * that came with the restart is still seen. The ring buffer, the waiting restart, the history of
     * restarts and every other field hold times on the elapsed clock, so a restart of the phone
     * drops them.
     */
    fun historyOnly(): CrashCorrelatorState = CrashCorrelatorState(baseband = baseband)

    fun encode(): ByteArray {
        val bytes = ByteArrayOutputStream()
        DataOutputStream(bytes).use { out ->
            out.writeByte(FORMAT)
            out.writeInt(ring.size)
            for (e in ring) {
                out.writeLong(e.seq)
                out.writeLong(e.tsNs)
                out.writeByte(e.kind.ordinal or (if (e.modemLog) MODEM_LOG_BIT else 0))
            }
            out.writeLong(ringOverflow)
            writeBytes(out, lastCell)
            out.writeUTF(baseband)
            out.writeInt(openTxns.size)
            openTxns.forEach { out.writeLong(it) }
            out.writeLong(lastJournalNs)
            out.writeBoolean(pending != null)
            pending?.let { p ->
                out.writeLong(p.crashId)
                out.writeLong(p.atNs)
                out.writeLong(p.wallMs)
                out.writeInt(p.confidence)
                out.writeUTF(p.matchKey)
                out.writeUTF(p.cluster)
                writeBytes(out, p.cell)
                out.writeInt(p.tags.size)
                p.tags.forEach { out.writeUTF(it) }
                out.writeInt(p.evidence.size)
                p.evidence.forEach { out.writeLong(it) }
                out.writeUTF(p.basebandBefore)
            }
            out.writeLong(lastCrashId)
            out.writeLong(lastCrashNs)
            out.writeInt(history.size)
            for (h in history) {
                out.writeUTF(h.matchKey)
                out.writeLong(h.atNs)
            }
            out.writeLong(lastRateNs)
            out.writeUTF(lastAppCrash)
            out.writeLong(lastAppCrashNs)
            out.writeLong(lastEventNs)
            out.writeInt(restartTxns.size)
            restartTxns.forEach { out.writeLong(it) }
            out.writeLong(lastRestartMarkNs)
        }
        return bytes.toByteArray()
    }

    companion object {
        /** The "never" value of the time fields. */
        const val NONE: Long = Long.MIN_VALUE

        /** Format 2 adds the restart markers at the end. A format 1 state reads with none. */
        private const val FORMAT = 2
        private const val FORMAT_1 = 1
        private const val MODEM_LOG_BIT = 0x80
        private const val MAX_BYTES = 256
        private const val MAX_TAGS = 32

        private fun writeBytes(out: DataOutputStream, value: ByteArray) {
            out.writeShort(value.size)
            out.write(value)
        }

        private fun readBytes(input: DataInputStream): ByteArray {
            val size = input.readUnsignedShort()
            require(size <= MAX_BYTES)
            return ByteArray(size).also { input.readFully(it) }
        }

        private fun count(input: DataInputStream, max: Int): Int = input.readInt().also { require(it in 0..max) }

        /** The state in [bytes], or an empty state when the bytes do not parse. Never throws. */
        fun decode(bytes: ByteArray): CrashCorrelatorState = try {
            DataInputStream(ByteArrayInputStream(bytes)).use { input ->
                val format = input.readByte().toInt()
                require(format == FORMAT || format == FORMAT_1)
                val ring = List(count(input, CrashCorrelatorAnalyzer.RING_MAX_EVENTS)) {
                    val seq = input.readLong()
                    val ts = input.readLong()
                    val flags = input.readUnsignedByte()
                    RingEntry(seq, ts, EventKind.entries[flags and MODEM_LOG_BIT.inv()], flags and MODEM_LOG_BIT != 0)
                }
                val overflow = input.readLong()
                val lastCell = readBytes(input)
                val baseband = input.readUTF()
                val open = List(count(input, CrashCorrelatorAnalyzer.MAX_OPEN_TXNS)) { input.readLong() }
                val lastJournal = input.readLong()
                val pending = if (input.readBoolean()) {
                    PendingRestart(
                        crashId = input.readLong(),
                        atNs = input.readLong(),
                        wallMs = input.readLong(),
                        confidence = input.readInt(),
                        matchKey = input.readUTF(),
                        cluster = input.readUTF(),
                        cell = readBytes(input),
                        tags = List(count(input, MAX_TAGS)) { input.readUTF() },
                        evidence = List(count(input, CrashCorrelatorAnalyzer.RING_MAX_EVENTS + 1)) { input.readLong() },
                        basebandBefore = input.readUTF(),
                    )
                } else {
                    null
                }
                val lastCrashId = input.readLong()
                val lastCrashNs = input.readLong()
                val history = List(
                    count(input, CrashCorrelatorAnalyzer.MAX_HISTORY),
                ) { PastRestart(input.readUTF(), input.readLong()) }
                val state = CrashCorrelatorState(
                    ring, overflow, lastCell, baseband, open, lastJournal, pending, lastCrashId, lastCrashNs, history,
                    lastRateNs = input.readLong(),
                    lastAppCrash = input.readUTF(),
                    lastAppCrashNs = input.readLong(),
                    lastEventNs = input.readLong(),
                )
                val withMarkers = if (format == FORMAT) {
                    state.copy(
                        restartTxns = List(count(input, CrashCorrelatorAnalyzer.MAX_OPEN_TXNS)) { input.readLong() },
                        lastRestartMarkNs = input.readLong(),
                    )
                } else {
                    state
                }
                require(input.read() == -1)
                withMarkers
            }
        } catch (_: Exception) {
            CrashCorrelatorState()
        }
    }
}
