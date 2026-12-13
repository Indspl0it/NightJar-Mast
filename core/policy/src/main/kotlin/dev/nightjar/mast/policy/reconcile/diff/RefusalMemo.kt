package dev.nightjar.mast.policy.reconcile.diff

import dev.nightjar.mast.dal.api.plugin.RefuseReason
import dev.nightjar.mast.dal.api.plugin.SimSlot
import dev.nightjar.mast.policy.reconcile.schedule.TriggerCause
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update

/**
 * Why a change did not run, as a type. The enforcement runtime sets it at each refusal (the same
 * names as its own `RefusalCause`, mapped by name in the app, and a test keeps the two lists
 * equal). The reconciler decides from this value and never from the text of the reason.
 *
 * @property clearedBy the events that can clear the cause. A standing cause is tried again only on
 *   one of these (or when the wanted value changes). An empty set means the cause is not standing:
 *   the next pass tries the change again. Nothing here uses a timer.
 */
enum class RefusalCause(val clearedBy: Set<TriggerCause>) {
    /** A hook in the phone or system process is not linked, or does not report ready. */
    HOOK_NOT_LINKED(
        setOf(TriggerCause.HOOK_READY, TriggerCause.CAPABILITY_CHANGED, TriggerCause.BOOT, TriggerCause.USER),
    ),

    /** The quiet loop guard of the automatic changes. Only a new decision or a new start clears it. */
    LOOP_GUARD(
        setOf(
            TriggerCause.USER,
            TriggerCause.BOOT,
            TriggerCause.MODEM_RESTART,
            TriggerCause.SIM_CHANGED,
            TriggerCause.OTA,
        ),
    ),

    /** The phone or the profile cannot do this change now. */
    CAPABILITY_MISSING(AVAILABILITY_EVENTS),

    /** The device or backend does not support the change. */
    UNSUPPORTED(AVAILABILITY_EVENTS),

    /** The item is not on the allow list, or it is never touched. */
    NOT_PERMITTED(
        setOf(TriggerCause.CAPABILITY_CHANGED, TriggerCause.BOOT, TriggerCause.OTA, TriggerCause.USER),
    ),

    /** The value moved between the plan and the apply. The next pass tries again. */
    VALUE_MOVED(emptySet()),

    /**
     * The write was tried and did not give the wanted value. The failure is reported, not retried:
     * the change waits for the user, a restart of the app or a SIM change. A new wanted value also
     * tries again.
     */
    APPLY_FAILED(setOf(TriggerCause.USER, TriggerCause.BOOT, TriggerCause.SIM_CHANGED)),

    /** A part that every change needs is not ready (journal, bridge link). The next pass tries again. */
    NOT_READY(emptySet()),

    /** A check failed, did not answer, or threw. The next pass tries again. */
    CHECK_ERROR(emptySet()),

    /**
     * The modem put its own value back at its start, and the change takes effect only at a modem start:
     * a write can never hold. The failure is reported, not repaired: only the user (a tap on On) or a
     * phone update tries again.
     */
    MODEM_RESTORES_VALUE(setOf(TriggerCause.USER, TriggerCause.OTA)),
    ;

    /** True when the cause stays until an event clears it. */
    val standing: Boolean get() = clearedBy.isNotEmpty()

    companion object {
        /**
         * The cause of a refusal of the action's own preflight in the reconciler. [hookDependent]
         * tells that the action needs a hook: its "not available" answer then waits for the hook.
         */
        fun of(reason: RefuseReason, hookDependent: Boolean = false): RefusalCause = when (reason) {
            RefuseReason.NOT_ALLOW_LISTED, RefuseReason.NEVER_TOUCH -> NOT_PERMITTED
            RefuseReason.PREV_MISMATCH -> VALUE_MOVED
            RefuseReason.RATE_LIMITED -> LOOP_GUARD
            RefuseReason.NO_TXN -> CHECK_ERROR
            RefuseReason.NOT_AVAILABLE -> if (hookDependent) HOOK_NOT_LINKED else CAPABILITY_MISSING
        }
    }
}

private val AVAILABILITY_EVENTS: Set<TriggerCause> = setOf(
    TriggerCause.CAPABILITY_CHANGED,
    TriggerCause.HOOK_READY,
    TriggerCause.BOOT,
    TriggerCause.SIM_CHANGED,
    TriggerCause.MODEM_RESTART,
    TriggerCause.OTA,
    TriggerCause.RADIO_ON,
    TriggerCause.PHONE_READY,
    TriggerCause.USER,
)

/**
 * The refusals that the reconciler remembers, one per feature and SIM. A feature with a remembered
 * refusal is not planned again until an event that can clear the cause arrives (see
 * [RefusalCause.clearedBy]) or the wanted value changes. Without this, every trigger of every SIM
 * would ask the runtime again and get the same refusal.
 */
class RefusalMemo {
    /** One remembered refusal. [reason] is the text for display. */
    data class Entry(
        val desired: String,
        val cause: RefusalCause,
        val reason: String,
        val skip: SkipReason,
    )

    private val state = MutableStateFlow<Map<Pair<String, SimSlot>, Entry>>(emptyMap())

    /**
     * The causes that hold now, by feature ID: one entry per feature, the newest cause when more than
     * one SIM holds the feature. It emits at each change, so a screen follows it with no timer.
     */
    val held: Flow<Map<String, RefusalCause>> =
        state.map { map -> map.entries.associate { (key, entry) -> key.first to entry.cause } }.distinctUntilChanged()

    /** Remembers the refusal of [feature] on [sim] for the wanted value [desired]. A cause that is not standing is not kept. */
    fun remember(feature: String, sim: SimSlot, desired: String, cause: RefusalCause, reason: String, skip: SkipReason) {
        val key = feature to sim
        if (!cause.standing) {
            forget(feature, sim)
            return
        }
        state.update { it + (key to Entry(desired, cause, reason, skip)) }
    }

    /** Every remembered refusal now, by feature and SIM. */
    fun snapshot(): Map<Pair<String, SimSlot>, Entry> = state.value

    /** The text of the remembered refusal of [feature] on [sim], or null. */
    fun reasonOf(feature: String, sim: SimSlot): String? = state.value[feature to sim]?.reason

    /** Forgets the refusal of [feature] on [sim]. */
    fun forget(feature: String, sim: SimSlot) {
        val key = feature to sim
        if (key in state.value) state.update { it - key }
    }

    /**
     * The remembered refusal that still stops [feature] on [sim], or null when the change may be
     * tried: nothing is remembered, the wanted value changed, or one of [causes] clears the cause.
     * A refusal that is cleared is forgotten here.
     */
    fun blocking(feature: String, sim: SimSlot, desired: String, causes: Set<TriggerCause>): Entry? {
        val key = feature to sim
        val entry = state.value[key] ?: return null
        if (entry.desired != desired || causes.any { it in entry.cause.clearedBy }) {
            state.update { if (it[key] == entry) it - key else it }
            return null
        }
        return entry
    }
}
