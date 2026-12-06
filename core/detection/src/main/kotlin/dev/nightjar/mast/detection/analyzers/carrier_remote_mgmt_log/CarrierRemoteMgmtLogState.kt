package dev.nightjar.mast.detection.analyzers.carrier_remote_mgmt_log

import dev.nightjar.mast.detection.analyzers.common.AnalyzerSupport.saturatingSub
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream

/**
 * One recent row, for the de-duplication of repeated rows.
 *
 * @property key the de-duplication key of the row: its reason, and for a configuration push its changes.
 * @property atNs the time of the row, in nanoseconds of elapsed real time.
 */
internal data class RecentRow(val key: String, val atNs: Long)

/**
 * The serialised memory of the carrier remote-management log.
 *
 * @property recent the recent rows, oldest first, at most [MAX_RECENT] and one per key.
 * @property unfamiliarWifi true when IMS runs over a Wi-Fi network that is not familiar, false when
 *   it runs over a familiar one, null when IMS is not known to run over Wi-Fi.
 * @property lastNs the time of the last event, to see a time jump backwards.
 * @property ageBased true for a state that is only history (see [historyOnly]). Then the time of a
 *   row is an age, not a time: how long before the last event the row was, in nanoseconds.
 *   [rebasedAt] turns the ages into times on the elapsed clock of the run that reads them. A state
 *   in use is never age based.
 */
internal data class CarrierRemoteMgmtLogState(
    val recent: List<RecentRow> = emptyList(),
    val unfamiliarWifi: Boolean? = null,
    val lastNs: Long = Long.MIN_VALUE,
    val ageBased: Boolean = false,
) {
    /** The time of the last row with [key], or null when there is none. */
    fun lastRow(key: String): Long? = recent.firstOrNull { it.key == key }?.atNs

    /**
     * The part of this state that must outlive a lane reset and a restart of the phone: the rows
     * that still hold back a repeat, each with the age of the row. It keeps the de-duplication over
     * a gap in the monitoring. A row that is older than its window holds back nothing and is
     * dropped. The Wi-Fi state is machine state: the phone can change its network during a gap. The
     * ages hold no time of the elapsed clock, so they stay valid after a restart of the phone.
     *
     * A state that is already history is returned as it is, so a second call gives the same bytes.
     */
    fun historyOnly(): CarrierRemoteMgmtLogState {
        if (ageBased) return CarrierRemoteMgmtLogState(recent, ageBased = true)
        if (lastNs == Long.MIN_VALUE) return CarrierRemoteMgmtLogState()
        val kept = recent.mapNotNull { row ->
            val age = saturatingSub(lastNs, row.atNs)
            if (age in 0 until CarrierRemoteMgmtLogAnalyzer.windowOf(row.key)) RecentRow(row.key, age) else null
        }
        return CarrierRemoteMgmtLogState(kept, ageBased = true)
    }

    /**
     * This state with its ages turned into times on the elapsed clock, where [atNs] is the time of
     * the first event after the history was read. The time of the gap is not counted: a window goes
     * on from where it stopped. A state that is not age based is returned as it is.
     */
    fun rebasedAt(atNs: Long): CarrierRemoteMgmtLogState {
        if (!ageBased) return this
        return CarrierRemoteMgmtLogState(recent.map { RecentRow(it.key, saturatingSub(atNs, it.atNs)) })
    }

    /** The state with [row] as the newest row. The oldest rows go above [MAX_RECENT]. */
    fun withRow(row: RecentRow): CarrierRemoteMgmtLogState =
        copy(recent = (recent.filterNot { it.key == row.key } + row).takeLast(MAX_RECENT))

    fun encode(): ByteArray {
        val bytes = ByteArrayOutputStream()
        DataOutputStream(bytes).use { out ->
            out.writeByte(FORMAT)
            out.writeBoolean(ageBased)
            out.writeInt(recent.size)
            for (r in recent) {
                out.writeUTF(r.key)
                out.writeLong(r.atNs)
            }
            out.writeByte(
                when (unfamiliarWifi) {
                    null -> WIFI_UNKNOWN
                    true -> WIFI_UNFAMILIAR
                    false -> WIFI_FAMILIAR
                },
            )
            out.writeLong(lastNs)
        }
        return bytes.toByteArray()
    }

    companion object {
        // Format 3 adds the age flag after the format byte. Format 2 has no flag and holds times.
        private const val FORMAT = 3
        private const val FORMAT_TIMES_ONLY = 2
        private const val WIFI_UNKNOWN = 0
        private const val WIFI_UNFAMILIAR = 1
        private const val WIFI_FAMILIAR = 2

        /** The most recent rows that the state keeps. */
        const val MAX_RECENT: Int = 32

        /** The longest key that the state keeps, in characters. */
        const val MAX_TEXT_CHARS: Int = 512

        /** The state in [bytes], or an empty state when the bytes do not parse. Never throws. */
        fun decode(bytes: ByteArray): CarrierRemoteMgmtLogState = try {
            DataInputStream(ByteArrayInputStream(bytes)).use { input ->
                val format = input.readByte().toInt()
                require(format == FORMAT || format == FORMAT_TIMES_ONLY)
                val ageBased = format == FORMAT && input.readBoolean()
                val rows = input.readInt()
                require(rows in 0..MAX_RECENT)
                val recent = List(rows) {
                    val key = input.readUTF()
                    require(key.isNotEmpty() && key.length <= MAX_TEXT_CHARS)
                    RecentRow(key, input.readLong())
                }
                val wifi = when (input.readByte().toInt()) {
                    WIFI_UNKNOWN -> null
                    WIFI_UNFAMILIAR -> true
                    WIFI_FAMILIAR -> false
                    else -> throw IllegalArgumentException("bad Wi-Fi state")
                }
                val last = input.readLong()
                require(input.read() == -1)
                require(recent.map { it.key }.toSet().size == recent.size)
                // An age is never negative and always shorter than the window of its row.
                if (ageBased) require(recent.all { it.atNs in 0 until CarrierRemoteMgmtLogAnalyzer.windowOf(it.key) })
                CarrierRemoteMgmtLogState(recent, wifi, last, ageBased)
            }
        } catch (_: Exception) {
            CarrierRemoteMgmtLogState()
        }
    }
}
