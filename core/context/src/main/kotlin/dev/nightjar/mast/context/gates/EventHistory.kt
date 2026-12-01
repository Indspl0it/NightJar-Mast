package dev.nightjar.mast.context.gates

import dev.nightjar.mast.core.api.event.EventType
import dev.nightjar.mast.dal.api.plugin.SimSlot
import nightjar.contract.v1.MonitoringGap
import nightjar.contract.v1.NormalizedEvent

/**
 * A bounded history of the normalized events of one SIM. It answers the DSL functions
 * `seen(Type, window)` and `count(Type, window)`.
 *
 * An empty history, or one that is not filled yet, gives a known answer: false and 0. A null
 * answer would make `!seen(...)` unknown, and an analyzer that leaves out NightJar's own actions
 * with `!seen(EnforcementEvent, 60s)` would then never fire. Only a history that was lost reads
 * as unknown (null):
 * - a monitoring gap overlaps the window,
 * - the window starts before [markLost] (for example a restart before the history filled again),
 * - the window reaches back to events that were dropped to keep the history bounded.
 *
 * An event inside the window always gives a known answer for `seen`, also when part of the window
 * was lost. `count` is unknown when any part of the window was lost, because it would only be a
 * lower bound.
 *
 * It is safe to call from several threads.
 */
class EventHistory(
    private val maxPerType: Int = GateTiming.MAX_EVENTS_PER_TYPE,
    private val maxAgeNs: Long = GateTiming.HISTORY_MAX_AGE_NS,
    private val maxGaps: Int = GateTiming.MAX_GAPS,
) {
    init {
        require(maxPerType > 0) { "The history keeps at least one event per type: $maxPerType" }
        require(maxAgeNs > 0) { "The history keeps events for some time: $maxAgeNs" }
        require(maxGaps > 0) { "The history keeps at least one gap: $maxGaps" }
    }

    private class Entry(val atNs: Long, val seq: Long)

    private class TypeLog {
        val entries = ArrayDeque<Entry>()

        /** Windows that start at or before this time miss dropped events of this type. */
        var truncatedUntilNs: Long = Long.MIN_VALUE
    }

    private class Gap(val startNs: Long, val endNs: Long)

    private val lock = Any()
    private val logs = HashMap<EventType, TypeLog>()
    private val gaps = ArrayDeque<Gap>()
    private var lostUntilNs: Long = Long.MIN_VALUE
    private var newestNs: Long = Long.MIN_VALUE

    /**
     * Adds [event]. An event without a known body type changes nothing. The same event (same
     * sequence number and time) added again is kept once. A monitoring gap is kept as lost time.
     */
    fun record(event: NormalizedEvent) {
        val type = EventType.of(event) ?: return
        val at = event.ts_elapsed_ns
        synchronized(lock) {
            event.monitoring_gap?.let { addGap(it, at) }
            val log = logs.getOrPut(type) { TypeLog() }
            if (!isDuplicate(log, at, event.seq)) insert(log, Entry(at, event.seq))
            if (at > newestNs) {
                newestNs = at
                prune(at)
            }
        }
    }

    /**
     * Marks every window that starts before [untilNs] as lost. The app calls it when the process
     * starts again and the history of the run before is gone.
     */
    fun markLost(untilNs: Long) {
        synchronized(lock) {
            if (untilNs > lostUntilNs) lostUntilNs = untilNs
        }
    }

    /**
     * True when an event of [type] occurred within [windowNs] before [nowNs], or at any time when
     * [windowNs] is null. Null when no such event is kept and part of the window was lost, or when
     * [windowNs] is negative.
     *
     * @param excludeSeq the sequence number of the event being checked. That event and the events
     *   with the same time and a higher sequence number do not count.
     */
    fun seen(type: EventType, windowNs: Long?, nowNs: Long, excludeSeq: Long? = null): Boolean? {
        if (windowNs != null && windowNs < 0) return null
        val start = windowStart(nowNs, windowNs)
        synchronized(lock) {
            val log = logs[type]
            val found = log?.entries?.any { counts(it, start, nowNs, excludeSeq) } == true
            return when {
                found -> true
                lost(log, start, nowNs) -> null
                else -> false
            }
        }
    }

    /**
     * The number of events of [type] within [windowNs] before [nowNs]. Null when part of the
     * window was lost, or when [windowNs] is negative.
     *
     * @param excludeSeq as for [seen].
     */
    fun count(type: EventType, windowNs: Long, nowNs: Long, excludeSeq: Long? = null): Long? {
        if (windowNs < 0) return null
        val start = windowStart(nowNs, windowNs)
        synchronized(lock) {
            val log = logs[type]
            if (lost(log, start, nowNs)) return null
            return log?.entries?.count { counts(it, start, nowNs, excludeSeq) }?.toLong() ?: 0L
        }
    }

    private fun counts(entry: Entry, start: Long, nowNs: Long, excludeSeq: Long?): Boolean {
        if (entry.atNs < start || entry.atNs > nowNs) return false
        if (excludeSeq == null) return true
        // The checked event and the events after it at the same time are not history yet.
        return !(entry.atNs == nowNs && entry.seq >= excludeSeq)
    }

    private fun lost(log: TypeLog?, start: Long, nowNs: Long): Boolean {
        if (start < lostUntilNs) return true
        if (log != null && start <= log.truncatedUntilNs) return true
        return gaps.any { it.endNs >= start && it.startNs <= nowNs }
    }

    private fun addGap(gap: MonitoringGap, at: Long) {
        val start = gap.start_elapsed_ns
        val end = gap.end_elapsed_ns
        if (start <= 0L && end <= 0L) {
            // A gap without times: nothing before this event is known to be complete.
            markLostLocked(at)
            return
        }
        val from = minOf(start, end).coerceAtLeast(0L)
        val to = if (end <= 0L) at else maxOf(start, end)
        gaps.addLast(Gap(from, to))
        while (gaps.size > maxGaps) {
            val dropped = gaps.removeFirst()
            // A dropped gap still means its time was lost.
            markLostLocked(dropped.endNs)
        }
    }

    private fun markLostLocked(untilNs: Long) {
        if (untilNs > lostUntilNs) lostUntilNs = untilNs
    }

    private fun isDuplicate(log: TypeLog, at: Long, seq: Long): Boolean {
        if (seq == 0L) return false
        val iterator = log.entries.asReversed().iterator()
        while (iterator.hasNext()) {
            val entry = iterator.next()
            if (entry.atNs < at) return false
            if (entry.atNs == at && entry.seq == seq) return true
        }
        return false
    }

    /** Inserts in time order. Events arrive almost in order, so the scan from the end is short. */
    private fun insert(log: TypeLog, entry: Entry) {
        val entries = log.entries
        var index = entries.size
        while (index > 0 && entries[index - 1].atNs > entry.atNs) index--
        entries.add(index, entry)
        while (entries.size > maxPerType) {
            val dropped = entries.removeFirst()
            if (dropped.atNs > log.truncatedUntilNs) log.truncatedUntilNs = dropped.atNs
        }
    }

    private fun prune(nowNs: Long) {
        if (nowNs < Long.MIN_VALUE + maxAgeNs) return
        val cutoff = nowNs - maxAgeNs
        for (log in logs.values) {
            while (log.entries.isNotEmpty() && log.entries.first().atNs < cutoff) {
                val dropped = log.entries.removeFirst()
                if (dropped.atNs > log.truncatedUntilNs) log.truncatedUntilNs = dropped.atNs
            }
        }
        while (gaps.isNotEmpty() && gaps.first().endNs < cutoff) {
            markLostLocked(gaps.removeFirst().endNs)
        }
    }

    private fun windowStart(nowNs: Long, windowNs: Long?): Long = when {
        windowNs == null -> Long.MIN_VALUE
        nowNs < Long.MIN_VALUE + windowNs -> Long.MIN_VALUE
        else -> nowNs - windowNs
    }
}

/**
 * The event histories of all SIMs. A device-wide event (SIM -1) goes into every history.
 *
 * @param slots the SIM slots of the phone, never the device slot.
 */
class EventHistories(
    slots: Collection<SimSlot>,
    factory: () -> EventHistory = { EventHistory() },
) {
    private val histories: Map<SimSlot, EventHistory>

    init {
        require(slots.none { it.isDevice }) { "The device slot is not a SIM slot." }
        histories = slots.distinct().associateWith { factory() }
    }

    /** The history of [sim], or null when the phone has no such slot. */
    fun of(sim: SimSlot): EventHistory? = histories[sim]

    /** Adds [event] to the history of its SIM, or to every history for a device-wide event. */
    fun record(event: NormalizedEvent) {
        if (event.sim == DEVICE_SIM) {
            histories.values.forEach { it.record(event) }
        } else {
            // Looked up by index, so a malformed SIM index never builds an invalid slot.
            histories.entries.firstOrNull { it.key.index == event.sim }?.value?.record(event)
        }
    }

    /** Marks every history as lost before [untilNs]. See [EventHistory.markLost]. */
    fun markLost(untilNs: Long) {
        histories.values.forEach { it.markLost(untilNs) }
    }

    private companion object {
        const val DEVICE_SIM: Int = -1
    }
}
