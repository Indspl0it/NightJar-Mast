package dev.nightjar.mast.core.api.model.detection

/**
 * The severity that an analyzer gives to one finding, before correlation and gates.
 *
 * Users never see this value. Correlation turns findings into an incident [Verdict]. Storage uses
 * [key], never the entry order.
 *
 * @since apiLevel 1
 */
public enum class RawSeverity(public val key: String) {
    HIGH("high"),
    LOW("low"),
    INFO("info"),
    ;

    public companion object {
        /** Returns the severity with this stored [key], or null when no severity has it. */
        public fun fromKey(key: String): RawSeverity? = entries.firstOrNull { it.key == key }
    }
}
