package dev.nightjar.mast.detection.analyzers.support

import dev.nightjar.mast.core.api.analyzer.descriptor.EventTypeNames
import dev.nightjar.mast.core.api.event.EventType
import nightjar.contract.v1.NormalizedEvent
import kotlin.time.Duration

/**
 * The event history of one replay. It answers the DSL functions `seen(Type, window)` and
 * `count(Type, window)` with the rules of the app event history:
 * - Every recorded event counts, of every type, also events that the analyzer does not consume
 *   or that are below its confidence minimum.
 * - The event being checked, and the events at the same time with a higher sequence number,
 *   never count. So a replay can record an event before or after the analyzers see it.
 * - The window includes its start: an event exactly `window` before now counts.
 * - An empty history gives a known answer (false and 0). With [known] false, both functions are
 *   unknown (null), as after a monitoring gap or a restart.
 */
internal class ReplayHistory {
    var known: Boolean = true

    private class Past(val type: String, val atNs: Long, val seq: Long)

    private val events = ArrayList<Past>()

    /** Adds [event]. An event without a known body type changes nothing. */
    fun record(event: NormalizedEvent) {
        val type = EventType.of(event)?.let(EventTypeNames::nameOf) ?: return
        events += Past(type, event.ts_elapsed_ns, event.seq)
    }

    /** `seen(Type, window)` at [nowNs]. [excludeSeq] is the sequence number of the checked event. */
    fun seen(type: String, window: Duration?, nowNs: Long, excludeSeq: Long?): Boolean? =
        count(type, window, nowNs, excludeSeq)?.let { it > 0 }

    /** `count(Type, window)` at [nowNs]. A null [window] counts the whole history. */
    fun count(type: String, window: Duration?, nowNs: Long, excludeSeq: Long?): Long? {
        if (!known) return null
        val windowNs = window?.inWholeNanoseconds
        if (windowNs != null && windowNs < 0) return null
        return events.count { past ->
            past.type == type &&
                past.atNs <= nowNs &&
                (windowNs == null || nowNs - past.atNs <= windowNs) &&
                !(excludeSeq != null && past.atNs == nowNs && past.seq >= excludeSeq)
        }.toLong()
    }
}
