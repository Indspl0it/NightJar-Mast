package dev.nightjar.mast.core.api.model.policy

/**
 * The state of one enforcement journal transaction.
 *
 * @property key The stable lower-case key that the store writes for this state.
 * @since apiLevel 1
 */
public enum class JournalState(public val key: String) {
    /** The transaction started. The backup and the expected previous value are recorded. */
    BEGUN("begun"),

    /** The change is applied and the read-back matches the new value. */
    COMMITTED("committed"),

    /** The transaction stopped before it changed anything. */
    ABORTED("aborted"),

    /** The change did not apply, or the read-back did not match. */
    FAILED("failed"),

    /** A later transaction put back the previous value. */
    REVERTED("reverted"),
    ;

    /** @since apiLevel 1 */
    public companion object {
        /**
         * Returns the state for a stored [key], or null if no state has that key.
         *
         * @since apiLevel 1
         */
        public fun fromKey(key: String): JournalState? = entries.firstOrNull { it.key == key }
    }
}
