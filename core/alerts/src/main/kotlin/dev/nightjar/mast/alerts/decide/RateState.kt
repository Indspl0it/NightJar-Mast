package dev.nightjar.mast.alerts.decide

import dev.nightjar.mast.core.api.model.detection.IncidentId
import dev.nightjar.mast.core.api.model.detection.Verdict
import dev.nightjar.mast.dal.api.plugin.SimSlot

/** What the engine did with the alert of one open incident. [key] is the stored value. */
enum class Delivery(val key: String) {
    /** No notification. The incident was a muted signal or had no alert. */
    NONE("none"),

    /** A notification is in the shade (heads-up, silent or updated). */
    POSTED("posted"),

    /** The alert waits for the morning summary. */
    HELD_DIGEST("held_digest"),

    ;

    companion object {
        /** The stored value of an alert that an older version held for another reason. It reads as no alert. */
        private const val RETIRED_HELD_KEY = "held_emergency"

        fun fromKey(key: String): Delivery? =
            if (key == RETIRED_HELD_KEY) NONE else entries.firstOrNull { it.key == key }
    }
}

/**
 * The memory of the engine for one open incident. The engine uses it to find repeated events,
 * to update or replace the notification, and to know what a close must do.
 *
 * @property highestVerdict the highest verdict that the engine decided for this incident.
 * @property channel the channel of the posted notification, or null when nothing is posted.
 * @property foldCount the last fold count that the engine handled.
 * @property touchedMs the wall-clock time of the last decision for this incident.
 */
data class IncidentRecord(
    val id: IncidentId,
    val highestVerdict: Verdict,
    val delivery: Delivery,
    val channel: String?,
    val foldCount: Int,
    val touchedMs: Long,
) {
    init {
        require(foldCount >= 1) { "A fold count is 1 or more: $foldCount" }
        require(touchedMs >= 0) { "A record time cannot be before the epoch: $touchedMs" }
        require((delivery == Delivery.POSTED) == (channel != null)) {
            "Only a posted notification has a channel."
        }
        require(channel == null || (channel.isNotEmpty() && channel.all { it.isLetterOrDigit() || it == '_' })) {
            "A channel ID holds only letters, digits and underscores: $channel"
        }
    }
}

/**
 * The rate limit and repeat state of the engine. The value is immutable and bounded.
 *
 * - [lastHeadsUpMs] holds the time of the last heads-up per SIM slot. Entries older than the
 *   longest rate limit window go away, and the map holds at most [MAX_SIM_WINDOWS] entries.
 * - [incidents] holds one record per open incident, at most [MAX_INCIDENTS]. A close removes the
 *   record. When the map is full, the record touched least recently goes first, and
 *   [droppedRecords] counts it.
 *
 * Durability: the pipeline stores [RateStateCodec.encode] after each decision in an atomic file
 * store. A stored state survives a process kill and a power loss. A decision made after the last
 * store is lost on a crash. Then at most one extra heads-up can come, and a close of that
 * incident posts no back to normal notification.
 *
 * The pipeline must make decisions one at a time, because each decision uses the state of the
 * one before it.
 */
data class RateState(
    val lastHeadsUpMs: Map<SimSlot, Long> = emptyMap(),
    val incidents: Map<IncidentId, IncidentRecord> = emptyMap(),
    val droppedRecords: Long = 0,
) {
    init {
        require(lastHeadsUpMs.size <= MAX_SIM_WINDOWS) { "Too many SIM windows: ${lastHeadsUpMs.size}" }
        require(incidents.size <= MAX_INCIDENTS) { "Too many incident records: ${incidents.size}" }
        require(lastHeadsUpMs.values.all { it >= 0 }) { "A heads-up time cannot be before the epoch." }
        require(incidents.all { (id, record) -> id == record.id }) { "A record is keyed by its own ID." }
        require(droppedRecords >= 0) { "A drop count cannot be negative: $droppedRecords" }
    }

    /** Returns this state with [record] stored, and the oldest record dropped when it is full. */
    internal fun withRecord(record: IncidentRecord): RateState {
        if (record.id in incidents || incidents.size < MAX_INCIDENTS) {
            return copy(incidents = incidents + (record.id to record))
        }
        val oldest = incidents.values.minWith(compareBy<IncidentRecord> { it.touchedMs }.thenBy { it.id.value })
        return copy(
            incidents = incidents - oldest.id + (record.id to record),
            droppedRecords = droppedRecords.saturatingInc(),
        )
    }

    internal fun withoutRecord(id: IncidentId): RateState = copy(incidents = incidents - id)

    /** Returns this state with a heads-up at [nowMs] recorded for each of [sims]. */
    internal fun withHeadsUp(sims: Set<SimSlot>, nowMs: Long): RateState {
        val merged = lastHeadsUpMs + sims.associateWith { nowMs }
        // Keep the newest entries when a broken input gives more slots than the cap.
        val bounded = if (merged.size <= MAX_SIM_WINDOWS) {
            merged
        } else {
            merged.entries.sortedByDescending { it.value }.take(MAX_SIM_WINDOWS).associate { it.toPair() }
        }
        return copy(lastHeadsUpMs = bounded)
    }

    /** Returns this state without the windows that no frequency setting can still use at [nowMs]. */
    internal fun pruned(nowMs: Long): RateState {
        val kept = lastHeadsUpMs.filterValues { distance(nowMs, it) < MAX_WINDOW_MS }
        return if (kept.size == lastHeadsUpMs.size) this else copy(lastHeadsUpMs = kept)
    }

    companion object {
        const val MAX_INCIDENTS: Int = 256
        const val MAX_SIM_WINDOWS: Int = 8

        /** The longest rate limit window of all frequency settings (Fewer: 60 minutes). */
        const val MAX_WINDOW_MS: Long = 60L * 60 * 1000

        val EMPTY: RateState = RateState()

        /**
         * The distance between two wall-clock times. The wall clock can move back, so the
         * distance has no sign. Both times are 0 or more, so the subtraction cannot overflow.
         */
        internal fun distance(a: Long, b: Long): Long = if (a >= b) a - b else b - a

        private fun Long.saturatingInc(): Long = if (this == Long.MAX_VALUE) this else this + 1
    }
}

/**
 * Stores a [RateState] as text, one entry per line.
 *
 * ```
 * v1
 * s|<slot>|<last heads-up ms>
 * i|<incident>|<verdict code>|<delivery>|<fold count>|<touched ms>|<channel or empty>
 * d|<dropped records>
 * ```
 */
object RateStateCodec {
    private const val VERSION = "v1"
    private const val SEP = "|"
    private const val MAX_LINES = 1024
    private const val MAX_TEXT_CHARS = 256 * 1024

    /** The result of [decode]. [badLines] counts the lines that the decoder skipped. */
    data class Decoded(val state: RateState, val badLines: Int, val unreadable: Boolean)

    fun encode(state: RateState): String = buildString {
        append(VERSION).append('\n')
        state.lastHeadsUpMs.entries.sortedBy { it.key.index }.forEach { (slot, ms) ->
            append("s").append(SEP).append(slot.index).append(SEP).append(ms).append('\n')
        }
        state.incidents.values.sortedBy { it.id.value }.forEach { r ->
            append("i").append(SEP).append(r.id.value)
                .append(SEP).append(r.highestVerdict.code)
                .append(SEP).append(r.delivery.key)
                .append(SEP).append(r.foldCount)
                .append(SEP).append(r.touchedMs)
                .append(SEP).append(r.channel.orEmpty())
                .append('\n')
        }
        append("d").append(SEP).append(state.droppedRecords).append('\n')
    }

    /**
     * Reads a stored state. It never throws. A missing, empty or unknown-version text gives an
     * empty state with [Decoded.unreadable] set. A bad line is skipped and counted. Entries past
     * the caps are dropped: the newest heads-up times and the records touched last stay.
     *
     * An empty state is safe: it can allow one more heads-up, and it never hides an alert.
     */
    fun decode(text: String?): Decoded {
        if (text == null || text.length > MAX_TEXT_CHARS) return Decoded(RateState.EMPTY, 0, unreadable = true)
        val lines = text.lines().filter { it.isNotBlank() }
        if (lines.firstOrNull() != VERSION) return Decoded(RateState.EMPTY, 0, unreadable = true)
        var bad = 0
        val slots = HashMap<SimSlot, Long>()
        val records = HashMap<IncidentId, IncidentRecord>()
        var dropped = 0L
        val body = lines.drop(1)
        // A good file has far fewer lines. Lines past the budget are skipped and counted.
        bad += (body.size - MAX_LINES).coerceAtLeast(0)
        for (line in body.take(MAX_LINES)) {
            val parts = line.split(SEP)
            when (parts.firstOrNull()) {
                "s" -> {
                    val slot = parseSlot(parts)
                    if (slot == null) {
                        bad++
                    } else {
                        val previous = slots[slot.first]
                        slots[slot.first] = if (previous == null) slot.second else maxOf(previous, slot.second)
                    }
                }
                "i" -> {
                    val record = parseRecord(parts)
                    if (record == null) {
                        bad++
                    } else {
                        val previous = records[record.id]
                        if (previous == null || record.touchedMs >= previous.touchedMs) records[record.id] = record
                    }
                }
                "d" -> {
                    val count = if (parts.size == 2) parts[1].toLongOrNull()?.takeIf { it >= 0 } else null
                    if (count == null) bad++ else dropped = count
                }
                else -> bad++
            }
        }
        val keptSlots = slots.entries.sortedByDescending { it.value }.take(RateState.MAX_SIM_WINDOWS)
            .associate { it.toPair() }
        val keptRecords = records.values
            .sortedWith(compareByDescending<IncidentRecord> { it.touchedMs }.thenByDescending { it.id.value })
            .take(RateState.MAX_INCIDENTS)
        val extra = (records.size - keptRecords.size).toLong()
        val totalDropped = if (dropped > Long.MAX_VALUE - extra) Long.MAX_VALUE else dropped + extra
        val state = RateState(keptSlots, keptRecords.associateBy { it.id }, totalDropped)
        return Decoded(state, bad, unreadable = false)
    }

    private fun parseSlot(parts: List<String>): Pair<SimSlot, Long>? {
        if (parts.size != 3) return null
        val index = parts[1].toIntOrNull()?.takeIf { it >= -1 } ?: return null
        val ms = parts[2].toLongOrNull()?.takeIf { it >= 0 } ?: return null
        return SimSlot(index) to ms
    }

    private fun parseRecord(parts: List<String>): IncidentRecord? {
        if (parts.size != 7) return null
        val id = parts[1].toLongOrNull() ?: return null
        val verdict = parts[2].toIntOrNull()?.let { Verdict.fromCode(it) } ?: return null
        val delivery = Delivery.fromKey(parts[3]) ?: return null
        val folds = parts[4].toIntOrNull()?.takeIf { it >= 1 } ?: return null
        val touched = parts[5].toLongOrNull()?.takeIf { it >= 0 } ?: return null
        val channel = parts[6].ifEmpty { null }
        // The record constructor checks the rest (for example the channel characters). A record
        // that fails the checks is a bad line, never an exception.
        return try {
            IncidentRecord(IncidentId(id), verdict, delivery, channel, folds, touched)
        } catch (_: IllegalArgumentException) {
            null
        }
    }
}
