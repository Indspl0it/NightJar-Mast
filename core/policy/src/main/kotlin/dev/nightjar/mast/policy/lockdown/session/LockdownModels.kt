package dev.nightjar.mast.policy.lockdown.session

import dev.nightjar.mast.core.api.feature.CostImpact
import dev.nightjar.mast.core.api.feature.StringRef
import dev.nightjar.mast.core.api.model.policy.ActiveLockdown
import dev.nightjar.mast.core.api.model.policy.LockdownEnd
import dev.nightjar.mast.dal.api.plugin.SimSlot
import dev.nightjar.mast.policy.merge.MergeInputs
import dev.nightjar.mast.policy.model.PresetSet
import dev.nightjar.mast.policy.reconcile.diff.RunReport
import kotlinx.coroutines.flow.StateFlow

/**
 * One line of the Lockdown sheet: a feature whose desired value Lockdown changes.
 *
 * @property featureId The feature key.
 * @property title The feature title.
 * @property costText What the user gives up, or for a feature without cost, what keeps working.
 * @property impact The kind of cost. [CostImpact.NONE] puts the line under "Keeps working".
 * @property before The desired value before the change, in its wire text.
 * @property after The desired value after the change, in its wire text.
 */
data class LockdownItem(
    val featureId: String,
    val title: StringRef,
    val costText: StringRef,
    val impact: CostImpact,
    val before: String,
    val after: String,
)

/**
 * The preview of a Lockdown for one SIM.
 *
 * @property sim The SIM.
 * @property keepsWorking The changes without cost: their cost text says what keeps working.
 * @property stops The changes with a cost: their cost text says what stops or gets worse.
 * @property dropped The number of changed features that are not shown: a feature that resolves to
 *   unavailable, or a feature without a valid descriptor.
 */
data class LockdownPreview(
    val sim: SimSlot,
    val keepsWorking: List<LockdownItem>,
    val stops: List<LockdownItem>,
    val dropped: Int,
)

/** The state of one item after a Lockdown start or stop. */
enum class LockdownItemStatus {
    /** The setting has the new value. */
    APPLIED,

    /** The change did not complete. The detail says why. */
    FAILED,

    /** The change waits: the protection is paused, the SIM has no service, or a call is active. */
    WAITING,

    /** No result is known yet: the reconcile run did not report on the item. */
    PENDING,
}

/**
 * The result of one item.
 *
 * @property featureId The feature key.
 * @property status The state.
 * @property reasonKey The string resource key of the text for the user.
 * @property detail The technical reason for the log, or null. It holds no identifier.
 */
data class LockdownItemResult(
    val featureId: String,
    val status: LockdownItemStatus,
    val reasonKey: String,
    val detail: String? = null,
)

/** What a start or stop did for one SIM. */
enum class LockdownOutcome {
    /** A new Lockdown started. */
    STARTED,

    /** A Lockdown was active and the new end condition replaced its end condition. */
    REPLACED,

    /** The Lockdown ended and the previous desired state applies again. */
    STOPPED,

    /** No Lockdown was active, so there was nothing to stop. */
    NOT_ACTIVE,

    /** A Lockdown was active, so a start only if none is active changed nothing. */
    ALREADY_ACTIVE,

    /** The change could not be saved. Nothing changed. */
    NOT_SAVED,
}

/**
 * The result of a start or stop for one SIM.
 *
 * @property sim The SIM.
 * @property outcome What happened.
 * @property session The Lockdown that is active after the call, or null.
 * @property items The result of each changed item. Empty when nothing changed.
 * @property reasonKey For [LockdownOutcome.NOT_SAVED]: the string resource key of the text for the
 *   user. Null otherwise.
 */
data class LockdownSimResult(
    val sim: SimSlot,
    val outcome: LockdownOutcome,
    val session: ActiveLockdown?,
    val items: List<LockdownItemResult>,
    val reasonKey: String? = null,
)

/**
 * The public Lockdown API for the Lockdown sheet, the Quick Settings tile, the persistent
 * notification and incident actions.
 */
interface LockdownController {
    /**
     * The active Lockdown of each SIM. A SIM without a Lockdown is not in the map. The persistent
     * notification ("Lockdown on" with "Restore") and the tile state read it.
     */
    val sessions: StateFlow<Map<SimSlot, ActiveLockdown>>

    /**
     * The "Keeps working" and "Stops" lists for a Lockdown of [sim]. It changes nothing. Null when
     * the policy state cannot be read: an unknown preview never reads as "nothing changes".
     */
    suspend fun preview(sim: SimSlot): LockdownPreview?

    /**
     * Starts a manual Lockdown on [sim], or on every SIM when [sim] is null or
     * [SimSlot.DEVICE], with the end condition [end]. For [LockdownEnd.HERE] without a known place
     * it uses [LockdownEnd.UNTIL_STOPPED], so the Lockdown never ends early by mistake.
     */
    suspend fun start(sim: SimSlot?, end: LockdownEnd): List<LockdownSimResult>

    /**
     * Starts a Lockdown like [start], but only on a SIM that has no active Lockdown. A SIM with an
     * active Lockdown keeps it and its end condition, and its result is
     * [LockdownOutcome.ALREADY_ACTIVE]. The check and the start run under the same lock, so an
     * automatic Lockdown never replaces a manual one that started in between.
     */
    suspend fun startIfNone(sim: SimSlot?, end: LockdownEnd): List<LockdownSimResult>

    /**
     * Ends the Lockdown of [sim], or of every SIM when [sim] is null or [SimSlot.DEVICE]
     * ("Restore"). The previous desired state applies again.
     */
    suspend fun stop(sim: SimSlot?): List<LockdownSimResult>

    /** Ends every "Here" Lockdown that started at [placeKey], because the phone left the place. */
    suspend fun placeExited(placeKey: String): List<LockdownSimResult>
}

/** What the Lockdown session reads from the policy engine. The app binds it. */
interface LockdownPolicyPort {
    /** The protection level presets. */
    suspend fun presets(): PresetSet

    /**
     * The merge inputs of [sim] at [nowMs]. The session sets [MergeInputs.lockdownActive] itself,
     * so the value in the result does not matter. [MergeInputs.sim] must be [sim].
     */
    suspend fun inputs(sim: SimSlot, nowMs: Long): MergeInputs

    /** The place key of the current coarse location, or null when the location is not known. */
    suspend fun currentPlaceKey(): String?
}

/**
 * Runs one reconcile pass of [SimSlot] now and gives its report. The app binds it to the
 * reconciler. It must not throw, except for cancellation.
 */
fun interface LockdownRunner {
    suspend fun run(sim: SimSlot): RunReport
}
