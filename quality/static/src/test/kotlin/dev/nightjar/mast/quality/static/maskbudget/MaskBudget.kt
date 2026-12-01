package dev.nightjar.mast.quality.static.maskbudget

/** Inclusive SSID interval. */
internal data class SsidSpan(val first: Int, val last: Int) {
    val size: Int get() = last - first + 1

    override fun toString(): String = if (first == last) "$first" else "$first-$last"
}

/**
 * The mask budget rule: a profile's `standard` mask set may turn on every MSG level only for the
 * SSIDs in its budget. More all-level SSIDs flood the DIAG stream and the log store, as an
 * earlier broad research capture did.
 *
 * Works on intervals, never on expanded SSID lists, so a full-range entry (0 to 65535) costs no
 * more than a single SSID.
 */
internal object MaskBudget {

    /** The SSIDs that the mask set turns on at every level, merged into sorted spans. */
    fun allLevelSpans(ranges: List<SsidRange>): List<SsidSpan> =
        merge(ranges.filter { it.allLevels }.map { SsidSpan(it.first, it.last) })

    /** The all-level SSIDs outside the budget. Empty means the mask set is within budget. */
    fun overBudget(ranges: List<SsidRange>, budget: List<SsidSpan>): List<SsidSpan> =
        subtract(allLevelSpans(ranges), merge(budget))

    /** Sorts spans and joins overlapping or touching ones. */
    fun merge(spans: List<SsidSpan>): List<SsidSpan> {
        val sorted = spans.sortedWith(compareBy({ it.first }, { it.last }))
        val out = mutableListOf<SsidSpan>()
        for (span in sorted) {
            val previous = out.lastOrNull()
            if (previous != null && span.first <= previous.last + 1) {
                out[out.size - 1] = SsidSpan(previous.first, maxOf(previous.last, span.last))
            } else {
                out += span
            }
        }
        return out
    }

    /** Parts of [spans] that are not in [remove]. Both lists must be merged. */
    fun subtract(spans: List<SsidSpan>, remove: List<SsidSpan>): List<SsidSpan> {
        val out = mutableListOf<SsidSpan>()
        for (span in spans) {
            var start = span.first
            for (cut in remove) {
                if (cut.last < start) continue
                if (cut.first > span.last) break
                if (cut.first > start) out += SsidSpan(start, cut.first - 1)
                start = maxOf(start, cut.last + 1)
                if (start > span.last) break
            }
            if (start <= span.last) out += SsidSpan(start, span.last)
        }
        return out
    }

    /** "n SSIDs: a, b-c, ..." with the first ten spans, then a count of the rest. */
    fun describe(spans: List<SsidSpan>): String {
        val count = spans.sumOf { it.size.toLong() }
        val shown = spans.take(SHOWN_SPANS).joinToString(", ")
        val rest = spans.size - SHOWN_SPANS
        return "$count SSID(s): $shown" + if (rest > 0) ", and $rest more span(s)" else ""
    }

    private const val SHOWN_SPANS = 10
}
