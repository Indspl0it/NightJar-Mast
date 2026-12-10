package dev.nightjar.mast.policy.reconcile.diff

import dev.nightjar.mast.core.api.action.ActionPlugin
import dev.nightjar.mast.core.api.action.DesiredState
import dev.nightjar.mast.core.api.model.policy.DesiredStateEntry
import dev.nightjar.mast.core.api.service.control.DriftReport
import dev.nightjar.mast.policy.reconcile.schedule.TriggerCause

/** The result of one change that the enforcement runtime ran. */
sealed interface ExecutionResult {
    /** The setting already had the value. Nothing was written. */
    data object NoChange : ExecutionResult

    /** The runtime did not start: nothing was written and no journal record exists. */
    data class NotStarted(val reason: String) : ExecutionResult

    /**
     * The change did not run and nothing changed. [cause] is the typed reason: decide from it, not
     * from [reason], which is for display only. A refusal before the journal leaves no record.
     */
    data class Aborted(val reason: String, val cause: RefusalCause = RefusalCause.APPLY_FAILED) : ExecutionResult

    /** The change is committed. */
    data object Committed : ExecutionResult

    /** The change is committed, and the old value was not saved: a revert cannot put it back. */
    data object CommittedOldValueNotSaved : ExecutionResult

    /** The change failed. Nothing is written back. */
    data class Failed(val reason: String) : ExecutionResult

    /** The change was applied and then reverted. */
    data class Reverted(val reason: String) : ExecutionResult
}

/**
 * Hands one change to the enforcement runtime. The app binds it to the runtime's execute call. It
 * is the only way the reconciler changes a setting: the reconciler never calls apply itself. The
 * runtime journals the change, runs every check again and writes through the guarded writer.
 */
fun interface PlanExecutor {
    /**
     * Runs the change of [action] to [desired] as one journalled transaction. [trigger] goes into
     * the journal. It must not throw, except for cancellation.
     */
    suspend fun execute(action: ActionPlugin, desired: DesiredState, trigger: String): ExecutionResult

    /**
     * Puts the stock value back (a switch-off): the open NightJar changes of the setting of [action]
     * on the SIM of [desired] are reverted through the journal, to the value saved before the first
     * of them. A setting without an open change is not written ([ExecutionResult.NoChange]). The
     * app binds it to the journal revert; an executor with no such rule runs it like [execute].
     */
    suspend fun executeToStock(action: ActionPlugin, desired: DesiredState, trigger: String): ExecutionResult =
        execute(action, desired, trigger)
}

/**
 * Converts a desired state entry (a feature value such as `on`) to the canonical value of the
 * mechanism of [action] (lower-case hexadecimal bytes). The app binds it per mechanism.
 */
fun interface DesiredEncoder {
    /** The canonical value, or null when [action] does not take the value of [entry]. */
    fun encode(action: ActionPlugin, entry: DesiredStateEntry): String?
}

/**
 * One drift: a setting no longer has the value that the last NightJar transaction left, and no
 * NightJar transaction changed it.
 *
 * @property report the setting, the expected and the actual value, and the cause.
 * @property trigger what started the reconcile run that found the drift.
 * @property recurrences how often the drift of this feature came back in the last 24 hours.
 * @property held true when the reconciler stopped applying the feature because of this drift.
 * @property notCounted why the drift does not count as a reset by the phone, or null when it counts:
 *   [DriftExemption.RESTART] for a value that a modem restart, a SIM load or an app start reset,
 *   [DriftExemption.OWN_CONDITION] for a value that the action itself must change because a
 *   condition that it follows changed. A drift that does not count is put back like any other, but
 *   it never moves the [DriftLedger] towards a hold.
 */
data class DriftEvent(
    val report: DriftReport,
    val trigger: Set<TriggerCause>,
    val recurrences: Int,
    val held: Boolean,
    val notCounted: DriftExemption? = null,
)

/** Why a drift does not count as a reset by the phone. [key] is the stable lower-case key for logs. */
enum class DriftExemption(val key: String) {
    /**
     * A modem restart, a SIM load, a radio power-on, a phone update or an app start came after the
     * transaction whose value drifted. The phone loads its settings again at such an event, so a
     * changed value is the reset of that event, not the phone that keeps changing the value back.
     */
    RESTART("restart"),

    /**
     * The action follows a condition of its own (for example "Wi-Fi calling off while not on a
     * trusted Wi-Fi network"), and the condition changed since its last transaction. The action must
     * change the setting itself; nothing outside NightJar changed it.
     */
    OWN_CONDITION("own_condition"),
}
