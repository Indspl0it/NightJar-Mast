package dev.nightjar.mast.detection.bus

import nightjar.contract.v1.NormalizedEvent

/**
 * The delivery order of events inside one SIM lane: elapsed time first, then the source number,
 * then the sequence number. The sequence number is unsigned in the contract, so the comparison is
 * unsigned. Events with equal keys compare as equal; the reorder buffer keeps their arrival order.
 */
internal object EventOrder : Comparator<NormalizedEvent> {
    override fun compare(a: NormalizedEvent, b: NormalizedEvent): Int {
        val time = a.ts_elapsed_ns.compareTo(b.ts_elapsed_ns)
        if (time != 0) return time
        val source = a.source.value.compareTo(b.source.value)
        if (source != 0) return source
        return java.lang.Long.compareUnsigned(a.seq, b.seq)
    }
}

/** [a] + [b], held at [Long.MIN_VALUE] or [Long.MAX_VALUE] instead of overflowing. */
internal fun saturatingAdd(a: Long, b: Long): Long {
    val sum = a + b
    val overflow = ((a xor sum) and (b xor sum)) < 0
    return when {
        !overflow -> sum
        a < 0 -> Long.MIN_VALUE
        else -> Long.MAX_VALUE
    }
}

/** [a] - [b], held at [Long.MIN_VALUE] or [Long.MAX_VALUE] instead of overflowing. */
internal fun saturatingSub(a: Long, b: Long): Long {
    val difference = a - b
    val overflow = ((a xor b) and (a xor difference)) < 0
    return when {
        !overflow -> difference
        a < 0 -> Long.MIN_VALUE
        else -> Long.MAX_VALUE
    }
}

/** This value plus one, held at [Long.MAX_VALUE]. */
internal fun Long.saturatingInc(): Long = if (this == Long.MAX_VALUE) this else this + 1
