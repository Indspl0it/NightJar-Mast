package dev.nightjar.mast.core.api.model.entity

/**
 * A reference to one raw modem frame that a normalized event came from.
 *
 * The raw bytes stay in the raw-evidence store. This reference lets an incident point at them
 * without a copy.
 *
 * @property bootId The ID of the boot in which the bridge captured the frame.
 * @property rawRef The number of the frame inside that boot.
 * @since apiLevel 1
 */
public data class RawEventRef(
    public val bootId: String,
    public val rawRef: Long,
) {
    init {
        require(bootId.isNotEmpty()) { "A raw event reference needs a boot ID." }
        require(rawRef >= 0) { "A raw frame number cannot be negative: $rawRef" }
    }
}
