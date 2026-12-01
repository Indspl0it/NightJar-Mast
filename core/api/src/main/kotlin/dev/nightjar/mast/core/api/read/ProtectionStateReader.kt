package dev.nightjar.mast.core.api.read

import dev.nightjar.mast.core.api.model.policy.Level
import dev.nightjar.mast.core.api.model.policy.PolicyState
import dev.nightjar.mast.dal.api.plugin.SimSlot
import kotlinx.coroutines.flow.Flow
import java.time.LocalDate

/**
 * The protection state for the protect screen, the quick settings tile and the widget.
 *
 * @since apiLevel 1
 */
public interface ProtectionStateReader {
    /**
     * Emits the current protection state, then a new value each time it changes. The first value
     * comes without delay.
     *
     * @since apiLevel 1
     */
    public fun state(): Flow<ProtectionState>
}

/**
 * The state of one shield (one protective feature).
 *
 * @property featureId The ID of the feature.
 * @property sim The SIM that the shield is for, or null when it is for all SIMs.
 * @property enabled True when the user set the shield to on.
 * @property available True when the device can apply the shield. A shield can be on and not
 *   available, for example after the device lost root. The screen then states that the shield
 *   does not work.
 * @property blockedThisWeek The number of times the shield acted in the last 7 days.
 * @since apiLevel 1
 */
public data class ShieldState(
    public val featureId: String,
    public val sim: SimSlot? = null,
    public val enabled: Boolean,
    public val available: Boolean,
    public val blockedThisWeek: Int = 0,
) {
    init {
        require(featureId.isNotBlank()) { "A shield needs a feature ID." }
        require(sim == null || !sim.isDevice) { "Use a null SIM for a shield for all SIMs." }
        require(blockedThisWeek >= 0) { "A count cannot be negative: $blockedThisWeek" }
    }

    /**
     * True when the shield is on and the device can apply it.
     *
     * @since apiLevel 1
     */
    public val active: Boolean
        get() = enabled && available
}

/**
 * A count for one day.
 *
 * @property day The day.
 * @property count The count.
 * @since apiLevel 1
 */
public data class DayCount(
    public val day: LocalDate,
    public val count: Int,
) {
    init {
        require(count >= 0) { "A count cannot be negative: $count" }
    }
}

/**
 * The protection state.
 *
 * @property policies The stored policy of each SIM and of the device, each slot at most once.
 * @property shields The state of each shield, each feature and SIM pair at most once.
 * @property blockedPerDay The number of protective actions on each of the last 7 days, in day order.
 * @property placesCount The number of saved places.
 * @property modemSettingsLocked The number of locked modem settings.
 * @property updatedMs When the state last changed, in UTC epoch milliseconds.
 * @since apiLevel 1
 */
public data class ProtectionState(
    public val policies: List<PolicyState>,
    public val shields: List<ShieldState>,
    public val blockedPerDay: List<DayCount> = emptyList(),
    public val placesCount: Int = 0,
    public val modemSettingsLocked: Int = 0,
    public val updatedMs: Long,
) {
    init {
        require(policies.map { it.sim }.toSet().size == policies.size) { "Each slot has one policy." }
        require(shields.map { it.featureId to it.sim }.toSet().size == shields.size) {
            "Each shield appears once for each SIM."
        }
        blockedPerDay.zipWithNext().forEach { (a, b) ->
            require(b.day.isAfter(a.day)) { "Day counts must be in day order, each day once." }
        }
        require(placesCount >= 0 && modemSettingsLocked >= 0) { "Counts cannot be negative." }
        require(updatedMs >= 0) { "An update time cannot be negative: $updatedMs" }
    }

    /**
     * The level that applies now to [sim], in this order:
     * 1. [Level.LOCKDOWN] when the device policy has an active lockdown. A device-wide lockdown
     *    applies to every SIM, whatever the SIM policy says.
     * 2. The effective level of the policy of [sim], when one is stored.
     * 3. The effective level of the device policy, when one is stored.
     * 4. Null when no policy is stored.
     *
     * @since apiLevel 1
     */
    public fun effectiveLevel(sim: SimSlot): Level? {
        val devicePolicy = policies.firstOrNull { it.sim.isDevice }
        if (devicePolicy?.lockdown != null) return Level.LOCKDOWN
        val simPolicy = policies.firstOrNull { it.sim == sim }
        return (simPolicy ?: devicePolicy)?.effectiveLevel
    }

    /**
     * The number of shields that are on and that the device can apply.
     *
     * @since apiLevel 1
     */
    public val activeShields: Int
        get() = shields.count { it.active }

    /**
     * The number of protective actions in [blockedPerDay].
     *
     * @since apiLevel 1
     */
    public val blockedThisWeek: Long
        get() = blockedPerDay.sumOf { it.count.toLong() }
}
