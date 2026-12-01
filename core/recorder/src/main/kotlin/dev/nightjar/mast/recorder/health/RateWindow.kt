package dev.nightjar.mast.recorder.health

import nightjar.contract.v1.DecoderStats

/** The message counts of the current rate interval. Not thread safe: the recorder holds its lock. */
internal class RateWindow {
    private class Counter(var count: Long = 0L, var bytes: Long = 0L)

    private val counters = LinkedHashMap<String, Counter>()

    /** True when the current interval counted nothing. */
    val isEmpty: Boolean get() = counters.isEmpty()

    /** Counts [frames] encrypted-log messages of [logCode] with [bytes] in all. */
    fun addMeta(logCode: Int, bytes: Long, frames: Long = 1L) {
        val code = logCode.toLong() and UINT32_MASK
        val named = "meta_0x" + code.toString(HEX).padStart(CODE_DIGITS, '0')
        val metaClasses = counters.keys.count { it.startsWith("meta_0x") }
        val key = if (named in counters || metaClasses < ModemHealthRecorder.MAX_META_CLASSES) named else META_OTHER
        add(key, frames, bytes)
    }

    /** Adds the counters of one decoder statistics report. */
    fun addDecoder(stats: DecoderStats) {
        add("f3_total", stats.f3_total.toLong() and UINT32_MASK, 0L)
        add("f3_unmatched", stats.f3_unmatched.toLong() and UINT32_MASK, 0L)
        add("f3_stripped", stats.f3_stripped.toLong() and UINT32_MASK, 0L)
        add("meta_total", stats.meta_total.toLong() and UINT32_MASK, 0L)
    }

    /** The rows of the interval that started at [startMs], and a new empty interval. */
    fun drain(startMs: Long): List<ModemRate> {
        val rows = counters.filterValues { it.count > 0 }.map { (key, counter) ->
            ModemRate(
                tsMs = startMs.coerceAtLeast(0L),
                sim = MODEM_WIDE,
                msgClass = key,
                count = counter.count.coerceAtMost(Int.MAX_VALUE.toLong()).toInt(),
                bytes = counter.bytes,
            )
        }
        counters.clear()
        return rows
    }

    private fun add(key: String, count: Long, bytes: Long) {
        if (count <= 0L) return
        val counter = counters.getOrPut(key) { Counter() }
        counter.count = counter.count.saturatingAdd(count)
        counter.bytes = counter.bytes.saturatingAdd(bytes)
    }

    private fun Long.saturatingAdd(other: Long): Long =
        if (other > 0 && this > Long.MAX_VALUE - other) Long.MAX_VALUE else this + other

    companion object {
        const val MODEM_WIDE: Int = -1
        const val META_OTHER: String = "meta_other"
        private const val HEX = 16
        private const val CODE_DIGITS = 4
        private const val UINT32_MASK: Long = 0xFFFF_FFFFL
    }
}
