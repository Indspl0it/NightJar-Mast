package dev.nightjar.mast.core.api.fakes.plugin

import dev.nightjar.mast.core.api.trigger.PolicyOverlay
import dev.nightjar.mast.core.api.trigger.Trigger
import dev.nightjar.mast.core.api.trigger.TriggerKind
import dev.nightjar.mast.core.api.trigger.TriggerState
import dev.nightjar.mast.dal.api.plugin.PluginMeta
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * A [Trigger] whose state a test sets by hand.
 *
 * [states] is backed by a [MutableStateFlow]: a collector receives the current state first and then
 * each change. Setting a state equal to the current state emits nothing, because nothing changed.
 * [TriggerState] checks its own rules, so an inactive state with an overlay cannot be made.
 *
 * @param kind The kind of condition that the trigger watches.
 * @param initial The first state. The default is inactive with the reason key [INACTIVE_REASON].
 */
public class FakeTrigger(
    override val kind: TriggerKind = TriggerKind.MANUAL,
    initial: TriggerState = TriggerState.inactive(INACTIVE_REASON),
    override val meta: PluginMeta = pluginFakeMeta("fake_trigger"),
) : Trigger {
    private val mutableState = MutableStateFlow(initial)

    /** The calls on this fake: `states`, and `set` for each state change that a test made. */
    public val callLog: PluginCallLog = PluginCallLog()

    /** The current state. */
    public val state: StateFlow<TriggerState> = mutableState.asStateFlow()

    override fun states(): Flow<TriggerState> {
        callLog.record("states")
        return mutableState.asStateFlow()
    }

    /** Sets the state to [value]. */
    public fun set(value: TriggerState) {
        callLog.record("set", value)
        mutableState.value = value
    }

    /**
     * Makes the trigger active with [overlay] until [untilWallMs] (UTC epoch milliseconds, or null
     * when the end is not known).
     *
     * @throws IllegalArgumentException when [reasonKey] is blank or [untilWallMs] is negative.
     */
    public fun activate(overlay: PolicyOverlay?, reasonKey: String = ACTIVE_REASON, untilWallMs: Long? = null) {
        set(TriggerState(active = true, overlay = overlay, reasonKey = reasonKey, untilWallMs = untilWallMs))
    }

    /**
     * Makes the trigger inactive with the reason [reasonKey].
     *
     * @throws IllegalArgumentException when [reasonKey] is blank.
     */
    public fun deactivate(reasonKey: String = INACTIVE_REASON) {
        set(TriggerState.inactive(reasonKey))
    }

    /** Default reason keys of the fake trigger. */
    public companion object {
        /** The reason key of the default inactive state. */
        public const val INACTIVE_REASON: String = "trigger_fake_inactive"

        /** The reason key of [activate] when a test gives none. */
        public const val ACTIVE_REASON: String = "trigger_fake_active"
    }
}
