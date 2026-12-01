package dev.nightjar.mast.core.api.model.detection

/**
 * How much one finding counts towards an incident verdict.
 *
 * - [STRONG]: protocol proof. One strong signal alone can make a threat.
 * - [MEDIUM]: a clear anomaly that has innocent causes. Alone it makes "suspicious".
 * - [WEAK]: a hint. It counts only together with other signals.
 * - [CORROBORATION]: context that supports other signals. It never raises a verdict alone.
 *
 * Storage (the finding strength column) uses [key], never the entry order.
 *
 * @since apiLevel 1
 */
public enum class SignalClass(public val key: String) {
    STRONG("strong"),
    MEDIUM("medium"),
    WEAK("weak"),
    CORROBORATION("corroboration"),
    ;

    public companion object {
        /** Returns the signal class with this stored [key], or null when no class has it. */
        public fun fromKey(key: String): SignalClass? = entries.firstOrNull { it.key == key }
    }
}

/**
 * The signal class that a finding gets when its analyzer descriptor gives only a severity.
 *
 * A descriptor that sets a signal class explicitly overrides this default.
 * [SignalClass.CORROBORATION] is never a default: an analyzer must ask for it.
 *
 * @since apiLevel 1
 */
public fun defaultSignalClass(severity: RawSeverity): SignalClass = when (severity) {
    RawSeverity.HIGH -> SignalClass.STRONG
    RawSeverity.LOW -> SignalClass.MEDIUM
    RawSeverity.INFO -> SignalClass.WEAK
}
