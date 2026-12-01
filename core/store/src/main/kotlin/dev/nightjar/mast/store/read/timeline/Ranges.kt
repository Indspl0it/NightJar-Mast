package dev.nightjar.mast.store.read.timeline

/** Pure helpers on half-open time ranges. */
internal object Ranges {

    /** [startMs] to [endMs] clipped to [within], or null when nothing is left. */
    fun clip(startMs: Long, endMs: Long, within: TimeRange): TimeRange? {
        val start = maxOf(startMs, within.startMs)
        val end = minOf(endMs, within.endMs)
        return if (end > start) TimeRange(start, end) else null
    }

    /** The union of [ranges], in time order, with no overlap. Touching ranges become one. */
    fun merge(ranges: Iterable<TimeRange>): List<TimeRange> {
        val sorted = ranges.filter { it.durationMs > 0 }.sortedBy { it.startMs }
        val out = ArrayList<TimeRange>(sorted.size)
        for (range in sorted) {
            val last = out.lastOrNull()
            if (last != null && range.startMs <= last.endMs) {
                if (range.endMs > last.endMs) out[out.lastIndex] = TimeRange(last.startMs, range.endMs)
            } else {
                out += range
            }
        }
        return out
    }

    /** [ranges] (merged, in order) without [cuts] (merged, in order). */
    fun subtract(ranges: List<TimeRange>, cuts: List<TimeRange>): List<TimeRange> {
        val out = ArrayList<TimeRange>()
        var c = 0
        for (range in ranges) {
            var start = range.startMs
            while (c < cuts.size && cuts[c].endMs <= start) c++
            var k = c
            while (k < cuts.size && cuts[k].startMs < range.endMs) {
                if (cuts[k].startMs > start) out += TimeRange(start, cuts[k].startMs)
                start = maxOf(start, cuts[k].endMs)
                k++
            }
            if (range.endMs > start) out += TimeRange(start, range.endMs)
        }
        return out
    }

    /** The total length of [merged] ranges in milliseconds. */
    fun totalMs(merged: List<TimeRange>): Long = merged.sumOf { it.durationMs }
}
