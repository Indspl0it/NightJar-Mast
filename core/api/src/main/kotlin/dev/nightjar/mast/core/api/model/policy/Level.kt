package dev.nightjar.mast.core.api.model.policy

/**
 * The protection level that the policy engine applies.
 *
 * This is the only definition of the protection level in the codebase. Other modules use this
 * type and do not declare their own.
 *
 * @property key The stable lower-case key that the store writes for this level.
 * @since apiLevel 1
 */
public enum class Level(public val key: String) {
    /** The app watches and alerts. It changes no setting. */
    WATCH("watch"),

    /** The app applies the protective settings that the user chose for this level. */
    GUARD("guard"),

    /** The app applies the strongest protective settings until the lockdown ends. */
    LOCKDOWN("lockdown"),
    ;

    /** @since apiLevel 1 */
    public companion object {
        /**
         * Returns the level for a stored [key], or null if no level has that key.
         *
         * @since apiLevel 1
         */
        public fun fromKey(key: String): Level? = entries.firstOrNull { it.key == key }
    }
}
