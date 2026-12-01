package dev.nightjar.mast.core.api.model.detection

/**
 * The one verdict that an incident shows to the user.
 *
 * Entries go from the most serious to the least serious. Storage uses [code], never the entry
 * order: 0 info, 1 suspicious, 2 threat. A higher code is a more serious verdict.
 *
 * @since apiLevel 1
 */
public enum class Verdict(public val code: Int) {
    LIKELY_ATTACK(2),
    WORTH_A_LOOK(1),
    INFO(0),
    ;

    public companion object {
        /** Returns the verdict with this stored [code], or null when no verdict has it. */
        public fun fromCode(code: Int): Verdict? = entries.firstOrNull { it.code == code }
    }
}
