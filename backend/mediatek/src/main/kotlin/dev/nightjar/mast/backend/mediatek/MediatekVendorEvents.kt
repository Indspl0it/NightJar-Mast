package dev.nightjar.mast.backend.mediatek

import dev.nightjar.mast.dal.api.profile.BackendIds
import nightjar.contract.v1.Confidence
import nightjar.contract.v1.GenericEvent
import nightjar.contract.v1.NormalizedEvent
import nightjar.contract.v1.Source

/**
 * Builds the events for MediaTek data that the contract has no schema for yet. Every such event
 * is a `GenericEvent`, never a guessed typed event.
 */
public object MediatekVendorEvents {
    /** Every generic type starts with this vendor namespace. */
    public const val TYPE_PREFIX: String = "mediatek."

    /** The schema minor version of the events. */
    public const val SCHEMA_MINOR: Int = 1

    /** The SIM value for an event that belongs to no SIM. */
    public const val DEVICE_SIM: Int = -1

    /** The most fields in one event. */
    public const val MAX_FIELDS: Int = 32

    /** The longest field name, in characters. */
    public const val MAX_KEY_CHARS: Int = 64

    /** The longest field value, in characters. */
    public const val MAX_VALUE_CHARS: Int = 256

    private val TYPE_PATTERN = Regex("mediatek(\\.[a-z0-9_]+)+")
    private val KEY_PATTERN = Regex("[a-z0-9_]+")

    /**
     * A `GenericEvent` from the MediaTek backend.
     *
     * [type] is `mediatek.` and then dot-separated lower-case words, for example
     * `mediatek.elt.unknown_trace`. Field names are lower-case words. Fields, names and values
     * are bounded. The confidence is low: the meaning of vendor data is not proven.
     */
    public fun generic(
        type: String,
        fields: Map<String, String>,
        seq: Long,
        tsElapsedNs: Long,
        tsWallMs: Long,
        source: Source,
        sim: Int = DEVICE_SIM,
    ): NormalizedEvent {
        require(TYPE_PATTERN.matches(type)) { "A MediaTek generic event type must be mediatek.<words>: $type" }
        require(fields.size <= MAX_FIELDS) { "A generic event has at most $MAX_FIELDS fields: ${fields.size}" }
        for ((key, value) in fields) {
            require(key.length <= MAX_KEY_CHARS && KEY_PATTERN.matches(key)) { "Field name is not valid: $key" }
            require(value.length <= MAX_VALUE_CHARS) { "Field $key is longer than $MAX_VALUE_CHARS characters" }
        }
        require(seq >= 0) { "The sequence number must not be negative: $seq" }
        require(tsElapsedNs >= 0) { "The elapsed time must not be negative: $tsElapsedNs" }
        require(sim >= DEVICE_SIM) { "The SIM must be $DEVICE_SIM or a slot index: $sim" }
        return NormalizedEvent(
            seq = seq,
            ts_elapsed_ns = tsElapsedNs,
            sim = sim,
            source = source,
            confidence = Confidence.CONFIDENCE_LOW,
            backend = BackendIds.MEDIATEK,
            ts_wall_ms = tsWallMs,
            schema_minor = SCHEMA_MINOR,
            generic_event = GenericEvent(type = type, fields = fields.toSortedMap()),
        )
    }
}
