package dev.nightjar.mast.core.api.model.policy

import dev.nightjar.mast.dal.api.plugin.SimSlot

/**
 * The stored policy for one SIM, or for all SIMs.
 *
 * @property sim The SIM slot. [SimSlot.DEVICE] means the policy applies to all SIMs.
 * @property level The protection level that the user chose.
 * @property lockdown The active lockdown, or null when no lockdown is active.
 * @property updatedMs When the policy last changed, in UTC epoch milliseconds.
 * @since apiLevel 1
 */
public data class PolicyState(
    public val sim: SimSlot,
    public val level: Level,
    public val lockdown: ActiveLockdown? = null,
    public val updatedMs: Long,
) {
    /**
     * The level that the policy engine applies now: [Level.LOCKDOWN] while a lockdown is active,
     * otherwise [level].
     *
     * @since apiLevel 1
     */
    public val effectiveLevel: Level
        get() = if (lockdown != null) Level.LOCKDOWN else level
}

/**
 * One active lockdown.
 *
 * @property end The condition that ends the lockdown.
 * @property startedMs When the lockdown started, in UTC epoch milliseconds.
 * @property untilMs When a [LockdownEnd.ONE_HOUR] lockdown ends, in UTC epoch milliseconds.
 *   Null for the other end conditions.
 * @property placeKey The place where a [LockdownEnd.HERE] lockdown started. Null for the other end
 *   conditions.
 * @since apiLevel 1
 */
public data class ActiveLockdown(
    public val end: LockdownEnd,
    public val startedMs: Long,
    public val untilMs: Long? = null,
    public val placeKey: String? = null,
) {
    init {
        when (end) {
            LockdownEnd.ONE_HOUR -> {
                requireNotNull(untilMs) { "A one-hour lockdown needs an end time." }
                require(untilMs >= startedMs) { "A lockdown cannot end before it starts." }
                require(placeKey == null) { "A one-hour lockdown has no place." }
            }
            LockdownEnd.HERE -> {
                require(!placeKey.isNullOrEmpty()) { "A lockdown for this place needs a place key." }
                require(untilMs == null) { "A lockdown for this place has no end time." }
            }
            LockdownEnd.UNTIL_STOPPED -> {
                require(untilMs == null && placeKey == null) {
                    "A lockdown until the user stops it has no end time and no place."
                }
            }
        }
    }

    /** @since apiLevel 1 */
    public companion object {
        /**
         * Returns a one-hour lockdown that starts at [startedMs].
         *
         * @since apiLevel 1
         */
        public fun oneHour(startedMs: Long): ActiveLockdown =
            ActiveLockdown(LockdownEnd.ONE_HOUR, startedMs, untilMs = startedMs + LockdownEnd.ONE_HOUR_MS)
    }
}
