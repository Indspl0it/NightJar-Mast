package dev.nightjar.mast.store.export.collect

import dev.nightjar.mast.store.api.IncidentRow
import dev.nightjar.mast.store.api.PinRow

/**
 * A time window whose events go into the export. [fromMs] is inclusive and [toMs] is exclusive.
 * A null [simId] covers every SIM and events with no SIM. A SIM id covers only that SIM.
 */
internal data class Window(val fromMs: Long, val toMs: Long, val simId: Long?) {
    init {
        require(fromMs < toMs) { "A window needs fromMs before toMs" }
    }

    fun covers(tsMs: Long, eventSimId: Long?): Boolean =
        tsMs >= fromMs && tsMs < toMs && (simId == null || simId == eventSimId)

    companion object {
        /**
         * The window of a pin. A pin includes its end time, so the window ends one millisecond later.
         * A pin that ends before it starts is damaged and gives null.
         */
        fun ofPin(pin: PinRow): Window? {
            if (pin.toMs < pin.fromMs || pin.fromMs == Long.MAX_VALUE) return null
            return Window(pin.fromMs, exclusiveEnd(pin.toMs, pin.fromMs), pin.simId)
        }

        /**
         * The windows that cover the incident from open to its last activity or close, one for each
         * linked SIM, or one for all SIMs when no SIM is linked. An incident that opens at the last
         * representable millisecond has no window.
         */
        fun ofIncident(incident: IncidentRow, simIds: List<Long>): List<Window> {
            if (incident.openedMs == Long.MAX_VALUE) return emptyList()
            val end = maxOf(incident.lastMs, incident.closedMs ?: incident.lastMs, incident.openedMs)
            val to = exclusiveEnd(end, incident.openedMs)
            if (simIds.isEmpty()) return listOf(Window(incident.openedMs, to, null))
            return simIds.distinct().sorted().map { Window(incident.openedMs, to, it) }
        }

        /** One past [inclusiveEnd], saturated so the window never ends at or before [fromMs]. */
        private fun exclusiveEnd(inclusiveEnd: Long, fromMs: Long): Long {
            val end = if (inclusiveEnd == Long.MAX_VALUE) Long.MAX_VALUE else inclusiveEnd + 1
            return if (end > fromMs) end else fromMs + 1
        }
    }
}

/**
 * A stretch of time that one or more windows cover, merged without regard to SIM. The collector reads
 * the events of each span once, in time order, and keeps the ones that a window of the span covers.
 */
internal class Span(val fromMs: Long, val toMs: Long, val windows: List<Window>) {
    fun covers(tsMs: Long, eventSimId: Long?): Boolean = windows.any { it.covers(tsMs, eventSimId) }
}

/** Sorted, non-overlapping spans built from windows, with a fast coverage check. */
internal class SpanIndex private constructor(val spans: List<Span>) {

    /** True when a window covers an event at [tsMs] of [eventSimId]. */
    fun covers(tsMs: Long, eventSimId: Long?): Boolean = spanAt(tsMs)?.covers(tsMs, eventSimId) ?: false

    /**
     * True when [tsMs] is inside a span, whatever the SIM. Windows that overlap or touch share a span,
     * so every time inside a span is inside one of its windows.
     */
    fun containsTime(tsMs: Long): Boolean = spanAt(tsMs) != null

    private fun spanAt(tsMs: Long): Span? {
        var low = 0
        var high = spans.size - 1
        while (low <= high) {
            val mid = (low + high) ushr 1
            val span = spans[mid]
            when {
                tsMs < span.fromMs -> high = mid - 1
                tsMs >= span.toMs -> low = mid + 1
                else -> return span
            }
        }
        return null
    }

    /** Start of the first span, or null when there is no span. */
    val fromMs: Long? get() = spans.firstOrNull()?.fromMs

    companion object {
        /**
         * Merges windows into spans. Windows that overlap or touch share one span. Duplicate windows
         * are kept once.
         */
        fun of(windows: Collection<Window>): SpanIndex {
            val sorted = windows.distinct().sortedWith(compareBy<Window>({ it.fromMs }, { it.toMs }, { it.simId ?: -1L }))
            val spans = ArrayList<Span>()
            var from = 0L
            var to = 0L
            var members = ArrayList<Window>()
            for (window in sorted) {
                if (members.isNotEmpty() && window.fromMs <= to) {
                    members.add(window)
                    if (window.toMs > to) to = window.toMs
                } else {
                    if (members.isNotEmpty()) spans.add(Span(from, to, members))
                    from = window.fromMs
                    to = window.toMs
                    members = arrayListOf(window)
                }
            }
            if (members.isNotEmpty()) spans.add(Span(from, to, members))
            return SpanIndex(spans)
        }
    }
}
