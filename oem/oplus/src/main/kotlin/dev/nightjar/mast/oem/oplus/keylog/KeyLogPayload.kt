package dev.nightjar.mast.oem.oplus.keylog

import nightjar.contract.v1.NormalizedEvent
import nightjar.contract.v1.Source

/**
 * One raw OPLUS key-log message as the LSPosed hook delivers it: a generic event of type
 * [EVENT_TYPE] from the key-log source, with the integer extras of the message as text fields.
 *
 * @property type The key-log type number.
 * @property errcode The errcode extra. For a blocked fake base station it is the ARFCN.
 * @property packedSlotAndNetworkType The packed SIM slot and modem network-type code, or null.
 * @property isMessage The is-message extra, or null.
 * @property sim The SIM of the hook event, -1 for the whole device.
 * @property seq The sequence number of the hook event.
 * @property elapsedNanos The elapsed-realtime time of the hook event.
 * @property wallMillis The wall-clock time of the hook event.
 */
data class KeyLogPayload(
    val type: Int,
    val errcode: Int,
    val packedSlotAndNetworkType: Int?,
    val isMessage: Int?,
    val sim: Int,
    val seq: Long,
    val elapsedNanos: Long,
    val wallMillis: Long,
) {
    companion object {
        /** Generic event type of a raw key-log message. */
        const val EVENT_TYPE: String = "oplus_keylog"

        /** Field with the key-log type number. A raw message without it is not a payload. */
        const val FIELD_TYPE: String = "type"

        /** Field with the errcode extra. */
        const val FIELD_ERRCODE: String = "errcode"

        /** Field with the packed SIM slot and modem network-type code. */
        const val FIELD_PACKED: String = "packed_slot_and_network_type"

        /** Field with the is-message extra. */
        const val FIELD_IS_MESSAGE: String = "is_message"

        /** Highest SIM slot index the payload accepts. A higher index reads as the whole device. */
        const val MAX_SIM: Int = 7

        /**
         * The payload of [event], or null when [event] is not a raw key-log message: another
         * source, another body, another generic type, or a missing or unreadable type or errcode
         * field. The optional fields read as null when they are absent or unreadable.
         */
        fun fromEvent(event: NormalizedEvent): KeyLogPayload? {
            if (event.source != Source.SOURCE_OKL) return null
            val generic = event.generic_event ?: return null
            if (generic.type != EVENT_TYPE) return null
            val fields = generic.fields
            val type = fields[FIELD_TYPE]?.trim()?.toIntOrNull() ?: return null
            val errcode = fields[FIELD_ERRCODE]?.trim()?.toIntOrNull() ?: return null
            return KeyLogPayload(
                type = type,
                errcode = errcode,
                packedSlotAndNetworkType = fields[FIELD_PACKED]?.trim()?.toIntOrNull(),
                isMessage = fields[FIELD_IS_MESSAGE]?.trim()?.toIntOrNull(),
                sim = if (event.sim in 0..MAX_SIM) event.sim else -1,
                seq = event.seq,
                elapsedNanos = event.ts_elapsed_ns,
                wallMillis = event.ts_wall_ms,
            )
        }
    }
}
