package dev.nightjar.mast.core.api.model.policy

/**
 * The condition that ends a lockdown.
 *
 * This is the only definition of the lockdown end condition in the codebase.
 *
 * @property key The stable lower-case key that the store writes for this condition.
 * @since apiLevel 1
 */
public enum class LockdownEnd(public val key: String) {
    /** The lockdown ends one hour after it starts. */
    ONE_HOUR("one_hour"),

    /** The lockdown ends when the phone leaves the place where the lockdown started. */
    HERE("here"),

    /** The lockdown ends only when the user stops it. */
    UNTIL_STOPPED("until_stop"),
    ;

    /** @since apiLevel 1 */
    public companion object {
        /**
         * The length of a [ONE_HOUR] lockdown, in milliseconds.
         *
         * @since apiLevel 1
         */
        public const val ONE_HOUR_MS: Long = 60L * 60L * 1_000L

        /**
         * Returns the end condition for a stored [key], or null if no condition has that key.
         *
         * @since apiLevel 1
         */
        public fun fromKey(key: String): LockdownEnd? = entries.firstOrNull { it.key == key }
    }
}
