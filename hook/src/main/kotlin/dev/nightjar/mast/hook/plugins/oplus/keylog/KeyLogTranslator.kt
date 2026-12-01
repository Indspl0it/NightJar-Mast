package dev.nightjar.mast.hook.plugins.oplus.keylog

import dev.nightjar.mast.hook.plugins.oplus.OplusScope
import nightjar.contract.v1.Confidence
import nightjar.contract.v1.GenericEvent
import nightjar.contract.v1.NormalizedEvent
import nightjar.contract.v1.Source
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong

/**
 * One OPLUS key-log message as the phone process hands it to its key-log handler: the four
 * integer extras of the message bundle, copied on the hooked thread.
 *
 * [packedSlotAndNetworkType] packs the SIM slot and the modem network type:
 * `(packedSlotAndNetworkType & 31) / 10` is the slot and `(packedSlotAndNetworkType & 31) % 10`
 * the modem network-type code. The meaning of that code is not known, so this plug-in does not
 * map it to a network type.
 */
data class KeyLogRecord(val type: Int, val packedSlotAndNetworkType: Int, val errcode: Int, val isMessage: Int) {
    /** The SIM slot that the modem packed into [packedSlotAndNetworkType]. */
    val packedSlot: Int get() = (packedSlotAndNetworkType and SLOT_MASK) / 10

    private companion object {
        const val SLOT_MASK = 31
    }
}

/**
 * Turns key-log records into raw key-log events. Pure: tests drive it without Android.
 *
 * The hook does not know what a type number means. The device profile of the app names the
 * types (`oem.oplus.keylog_types`), and the app turns a raw event into a fake-base-station or a
 * paging event. So the hook sends each record as it is: a generic event of type [RAW_EVENT_TYPE]
 * with the four integers as text fields. The field names are the names that the app's key-log
 * payload reader expects.
 *
 * Privacy: the event carries only the four integers of the message and the SIM slot. No
 * identifier, number or text of the key log leaves the phone process.
 */
object KeyLogTranslator {
    /** Generic event type of a raw key-log message. */
    const val RAW_EVENT_TYPE: String = "oplus_keylog"

    /** Field with the key-log type number. */
    const val FIELD_TYPE: String = "type"

    /** Field with the errcode extra. For a blocked fake base station the modem puts the ARFCN here. */
    const val FIELD_ERRCODE: String = "errcode"

    /** Field with the packed SIM slot and modem network-type code. */
    const val FIELD_PACKED: String = "packed_slot_and_network_type"

    /** Field with the is-message extra. */
    const val FIELD_IS_MESSAGE: String = "is_message"

    private const val BACKEND = OplusScope.BACKEND
    private const val MAX_SLOT = 7

    /**
     * The SIM of a record: the phone id of the handler when it is known and valid, else the slot
     * packed into the record, else -1 (device scope).
     */
    fun simOf(record: KeyLogRecord, phoneId: Int?): Int = when {
        phoneId != null && phoneId in 0..MAX_SLOT -> phoneId
        record.packedSlot in 0..MAX_SLOT -> record.packedSlot
        else -> -1
    }

    /**
     * The raw event of one record, for every type. [elapsedNanos] and [wallMillis] are the time
     * the hook saw the message; [elapsedNanos] is also the seq of the event.
     */
    fun toRawEvent(record: KeyLogRecord, phoneId: Int?, elapsedNanos: Long, wallMillis: Long): NormalizedEvent =
        NormalizedEvent(
            seq = elapsedNanos,
            ts_elapsed_ns = elapsedNanos,
            sim = simOf(record, phoneId),
            source = Source.SOURCE_OKL,
            confidence = Confidence.CONFIDENCE_HIGH,
            backend = BACKEND,
            ts_wall_ms = wallMillis,
            generic_event = GenericEvent(
                type = RAW_EVENT_TYPE,
                fields = mapOf(
                    FIELD_TYPE to record.type.toString(),
                    FIELD_ERRCODE to record.errcode.toString(),
                    FIELD_PACKED to record.packedSlotAndNetworkType.toString(),
                    FIELD_IS_MESSAGE to record.isMessage.toString(),
                ),
            ),
        )
}

/**
 * Counts key-log messages per type. Thread safe. At most [MAX_TYPES] distinct types are kept;
 * later new types go to the overflow count, so a modem that sends random types cannot grow memory.
 */
class KeyLogCounter {
    private val counts = ConcurrentHashMap<Int, AtomicLong>()
    private val overflow = AtomicLong()

    /**
     * Counts one message of [type]. Returns true when the type is one of the kept types, false
     * when the message went to the overflow count.
     */
    fun count(type: Int): Boolean {
        val existing = counts[type]
        if (existing != null) {
            existing.incrementAndGet()
            return true
        }
        if (counts.size >= MAX_TYPES) {
            overflow.incrementAndGet()
            return false
        }
        counts.computeIfAbsent(type) { AtomicLong() }.incrementAndGet()
        return true
    }

    /** Messages of [type] counted so far. */
    fun countOf(type: Int): Long = counts[type]?.get() ?: 0L

    /** Messages of types beyond the first [MAX_TYPES]. */
    val overflowCount: Long get() = overflow.get()

    /** Distinct types counted. */
    val typeCount: Int get() = counts.size

    companion object {
        const val MAX_TYPES: Int = 128
    }
}
