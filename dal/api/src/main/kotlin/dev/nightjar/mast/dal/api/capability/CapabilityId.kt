package dev.nightjar.mast.dal.api.capability

/**
 * The name of one capability, for example `obs.cell.serving`.
 *
 * An ID is a kind prefix ([CapabilityKind.prefix]) followed by one or more dot-separated segments
 * of lower-case letters, digits and underscores. Features name the capabilities they need, backends
 * name the capabilities they offer, and both use this type.
 *
 * @since apiLevel 1
 */
@JvmInline
public value class CapabilityId(public val value: String) {
    init {
        require(PATTERN.matches(value)) { "Not a capability ID: \"$value\"" }
    }

    /**
     * The kind that the ID prefix names.
     *
     * @since apiLevel 1
     */
    public val kind: CapabilityKind
        get() = CapabilityKind.fromPrefix(value.substringBefore('.'))

    override fun toString(): String = value

    /** @since apiLevel 1 */
    public companion object {
        /**
         * The ID pattern. Every catalog entry and every vendor-declared ID matches it.
         *
         * @since apiLevel 1
         */
        public val PATTERN: Regex = Regex("^(sys|obs|ctl|ctx|oem|data|future)(\\.[a-z0-9_]+)+$")

        /**
         * Returns the ID for [value], or null when [value] does not match [PATTERN].
         *
         * @since apiLevel 1
         */
        public fun parseOrNull(value: String): CapabilityId? = if (PATTERN.matches(value)) CapabilityId(value) else null
    }
}
