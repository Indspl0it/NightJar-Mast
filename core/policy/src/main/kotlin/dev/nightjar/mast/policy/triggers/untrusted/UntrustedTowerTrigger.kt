package dev.nightjar.mast.policy.triggers.untrusted

import dev.nightjar.mast.core.api.feature.PresetValue
import dev.nightjar.mast.core.api.trigger.PolicyOverlay
import dev.nightjar.mast.core.api.trigger.Trigger
import dev.nightjar.mast.core.api.trigger.TriggerKind
import dev.nightjar.mast.core.api.trigger.TriggerState
import dev.nightjar.mast.dal.api.plugin.CORE_API_LEVEL
import dev.nightjar.mast.dal.api.plugin.PluginMeta
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map

/**
 * The `untrusted_tower` trigger: active while the user keeps at least one tower marked as
 * untrusted, or while the automatic block of the app holds a tower (see the auto-block coordinator).
 * While it is active it sets "avoid suspect cell" to on for every SIM. The cell avoid
 * action reads the marked tower from the same marks, and ends the avoidance when the last mark or
 * block is removed, because this trigger then ends and the feature falls back to its preset.
 *
 * The user's own marks and the automatic block start and end it. No incident, level or timer does.
 *
 * @param marked Emits true while at least one untrusted mark or automatic block exists.
 */
class UntrustedTowerTrigger(private val marked: Flow<Boolean>) : Trigger {
    override val meta: PluginMeta = PluginMeta(
        id = ID,
        version = 1,
        apiLevels = CORE_API_LEVEL..CORE_API_LEVEL,
        requires = emptySet(),
        provides = emptySet(),
    )

    override val kind: TriggerKind = TriggerKind.MANUAL

    override fun states(): Flow<TriggerState> = marked.map { stateOf(it) }.distinctUntilChanged()

    companion object {
        /** The trigger and overlay ID. */
        const val ID: String = "untrusted_tower"

        /** The feature that the trigger sets to on. */
        const val FEATURE: String = "avoid_suspect_cell"

        /** The reason string key while a tower is marked. */
        const val REASON: String = "policy_untrusted_tower_reason"

        /** The reason string key while no tower is marked. */
        const val REASON_INACTIVE: String = "policy_untrusted_tower_inactive"

        /** The state for [marked]: active while a mark exists, with no end time. */
        fun stateOf(marked: Boolean): TriggerState = if (marked) {
            TriggerState(
                active = true,
                overlay = PolicyOverlay(mapOf(FEATURE to PresetValue.On)),
                reasonKey = REASON,
                untilWallMs = null,
            )
        } else {
            TriggerState.inactive(REASON_INACTIVE)
        }
    }
}
