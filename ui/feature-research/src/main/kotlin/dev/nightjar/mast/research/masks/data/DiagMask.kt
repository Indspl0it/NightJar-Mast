package dev.nightjar.mast.research.masks.data

/**
 * A range of DIAG log codes of one equipment ID. A log code is the equipment ID in the top 4 bits
 * and the item in the low 12 bits, for example `0xB0C0` is equipment 0xB, item 0x0C0.
 */
data class LogCodeRange(val first: Int, val last: Int) {
    init {
        require(first in 0..MAX_CODE && last in 0..MAX_CODE) { "A log code is 0x0000 to 0xFFFF." }
        require(first <= last) { "A range starts at or before its end." }
        require(equipment(first) == equipment(last)) { "A range stays in one equipment ID." }
    }

    val equipmentId: Int get() = equipment(first)
    val count: Int get() = last - first + 1

    operator fun contains(code: Int): Boolean = code in first..last

    companion object {
        const val MAX_CODE: Int = 0xFFFF
        const val ITEM_BITS: Int = 12
        const val MAX_ITEM: Int = 0xFFF

        fun equipment(code: Int): Int = code ushr ITEM_BITS

        fun single(code: Int): LogCodeRange = LogCodeRange(code, code)
    }
}

/**
 * A range of F3 subsystem IDs with the message levels to collect. [levels] is the runtime mask:
 * bit 0 low, bit 1 medium, bit 2 high, bit 3 error, bit 4 fatal.
 */
data class SsidRange(val first: Int, val last: Int, val levels: Int) {
    init {
        require(first in 0..MAX_SSID && last in 0..MAX_SSID) { "An SSID is 0 to 65535." }
        require(first <= last) { "A range starts at or before its end." }
        require(last - first < MAX_SPAN) { "An SSID range has at most $MAX_SPAN IDs." }
        require(levels and ALL_LEVELS.inv() == 0) { "Only the 5 level bits can be set." }
    }

    val count: Int get() = last - first + 1

    companion object {
        const val MAX_SSID: Int = 0xFFFF
        const val MAX_SPAN: Int = 4_096
        const val LOW: Int = 1
        const val MEDIUM: Int = 2
        const val HIGH: Int = 4
        const val ERROR: Int = 8
        const val FATAL: Int = 16
        const val ALL_LEVELS: Int = LOW or MEDIUM or HIGH or ERROR or FATAL
    }
}

/** A range of DIAG event IDs. */
data class EventRange(val first: Int, val last: Int) {
    init {
        require(first in 0..MAX_EVENT && last in 0..MAX_EVENT) { "An event ID is 0 to 4095." }
        require(first <= last) { "A range starts at or before its end." }
    }

    val count: Int get() = last - first + 1

    companion object {
        const val MAX_EVENT: Int = 0xFFF
    }
}

/**
 * A DIAG log mask: what the modem logs. A mask changes only the logs, never radio behaviour.
 *
 * The ranges are kept sorted and merged; see [normalized].
 */
data class DiagMask(
    val name: String,
    val logCodes: List<LogCodeRange> = emptyList(),
    val ssids: List<SsidRange> = emptyList(),
    val events: List<EventRange> = emptyList(),
) {
    val logCodeCount: Int get() = logCodes.sumOf { it.count }
    val ssidCount: Int get() = ssids.sumOf { it.count }
    val eventCount: Int get() = events.sumOf { it.count }
    val isEmpty: Boolean get() = logCodes.isEmpty() && ssids.isEmpty() && events.isEmpty()

    fun hasLogCode(code: Int): Boolean = logCodes.any { code in it }

    /** This mask with sorted, merged ranges. SSID ranges merge only when their levels are equal. */
    fun normalized(): DiagMask = copy(
        logCodes = mergeLog(logCodes),
        ssids = mergeSsid(ssids),
        events = mergeEvents(events),
    )

    /** Both masks together, normalized. */
    operator fun plus(other: DiagMask): DiagMask =
        DiagMask(name, logCodes + other.logCodes, ssids + other.ssids, events + other.events).normalized()

    private companion object {
        fun mergeLog(ranges: List<LogCodeRange>): List<LogCodeRange> {
            val out = ArrayList<LogCodeRange>()
            ranges.sortedBy { it.first }.forEach { range ->
                val last = out.lastOrNull()
                if (last != null && last.equipmentId == range.equipmentId && range.first <= last.last + 1) {
                    out[out.lastIndex] = LogCodeRange(last.first, maxOf(last.last, range.last))
                } else {
                    out += range
                }
            }
            return out
        }

        fun mergeSsid(ranges: List<SsidRange>): List<SsidRange> {
            val out = ArrayList<SsidRange>()
            ranges.sortedWith(compareBy({ it.first }, { it.levels })).forEach { range ->
                val last = out.lastOrNull()
                if (last != null && last.levels == range.levels && range.first <= last.last + 1 &&
                    maxOf(last.last, range.last) - last.first < SsidRange.MAX_SPAN
                ) {
                    out[out.lastIndex] = SsidRange(last.first, maxOf(last.last, range.last), last.levels)
                } else {
                    out += range
                }
            }
            return out
        }

        fun mergeEvents(ranges: List<EventRange>): List<EventRange> {
            val out = ArrayList<EventRange>()
            ranges.sortedBy { it.first }.forEach { range ->
                val last = out.lastOrNull()
                if (last != null && range.first <= last.last + 1) {
                    out[out.lastIndex] = EventRange(last.first, maxOf(last.last, range.last))
                } else {
                    out += range
                }
            }
            return out
        }
    }
}

/**
 * The estimated rate of a mask from the last observed rates per log code.
 *
 * @property framesPerSecond The sum of the known rates.
 * @property unknownCodes The log codes in the mask with no observed rate. Their rate is not in the sum.
 */
data class RateEstimate(val framesPerSecond: Double, val unknownCodes: Int) {
    /** True when the known rate alone is above the bridge flood guard. */
    val overFloodGuard: Boolean get() = framesPerSecond > FLOOD_FRAMES_PER_SECOND

    companion object {
        /** The bridge flood guard limit. */
        const val FLOOD_FRAMES_PER_SECOND: Double = 1_500.0

        /** Estimates [mask] from [observed] frames per second per log code. */
        fun of(mask: DiagMask, observed: Map<Int, Double>): RateEstimate {
            var known = 0.0
            var unknown = 0
            mask.logCodes.forEach { range ->
                for (code in range.first..range.last) {
                    val rate = observed[code]?.takeIf { it.isFinite() && it >= 0 }
                    if (rate == null) unknown++ else known += rate
                }
            }
            return RateEstimate(known, unknown)
        }
    }
}
