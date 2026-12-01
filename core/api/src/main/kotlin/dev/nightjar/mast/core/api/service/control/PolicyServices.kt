package dev.nightjar.mast.core.api.service.control

import dev.nightjar.mast.core.api.action.ActualState
import dev.nightjar.mast.core.api.action.Target
import dev.nightjar.mast.core.api.model.policy.DesiredStateEntry
import dev.nightjar.mast.core.api.model.policy.Level
import dev.nightjar.mast.core.api.model.policy.LockdownEnd
import dev.nightjar.mast.core.api.model.policy.LockdownReport
import dev.nightjar.mast.core.api.model.policy.PolicyState
import dev.nightjar.mast.dal.api.plugin.SimSlot
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow

/**
 * The policy engine. It turns the protection level, the user overrides, the lockdown and the
 * triggers into the desired value of each setting.
 *
 * It never writes to the radio. The reconciler compares the desired values with the actual values
 * and the enforcement module makes the changes.
 *
 * @since apiLevel 1
 */
public interface PolicyEngineApi {
    /**
     * The desired value of every setting, one entry for each feature and SIM. [SimSlot.DEVICE]
     * marks a device-wide setting. It serves the protection level presets and the user overrides.
     */
    public val desired: StateFlow<List<DesiredStateEntry>>

    /** The protection state of [sim]: its level and the active lockdown, if any. */
    public fun level(sim: SimSlot): StateFlow<PolicyState>

    /** Sets the protection level of [sim]. It serves the level control. */
    public suspend fun setLevel(sim: SimSlot, level: Level)

    /**
     * Sets a user override of [featureId] on [sim] to [value]. A null value removes the override, so
     * the level preset applies again. It serves the per-feature controls.
     */
    public suspend fun setOverride(sim: SimSlot, featureId: String, value: String?)

    /**
     * Starts a lockdown on [sim], or on every SIM when [sim] is null. [end] says when it stops. For
     * [LockdownEnd.HERE] the engine takes the place key of the current coarse location; without a
     * known location it uses [LockdownEnd.UNTIL_STOPPED], so the lockdown never ends early by
     * mistake. It serves the lockdown control. It returns the result of each SIM, so the screen can
     * list the items that failed or wait.
     */
    public suspend fun lockdown(sim: SimSlot?, end: LockdownEnd): List<LockdownReport>

    /** Stops every active lockdown. Does nothing when no lockdown is active. Returns the result of each SIM. */
    public suspend fun endLockdown(): List<LockdownReport>
}

/**
 * Why the reconciler runs.
 *
 * @since apiLevel 1
 */
public enum class ReconcileReason {
    /** The app started. */
    BOOT,

    /** A desired value changed. */
    POLICY_CHANGED,

    /** A trigger fired or ended. */
    TRIGGER,

    /** The modem restarted, so modem settings must be checked again. */
    MODEM_RESTART,

    /** A SIM was added, removed or changed. */
    SIM_CHANGED,

    /** The available capabilities changed. */
    CAPABILITY_CHANGED,

    /** The last call ended. The changes that were skipped during the call run now. */
    CALL_ENDED,

    /** The periodic check. */
    PERIODIC,

    /** The user asked for a run. */
    USER,
}

/**
 * Why an actual value differs from the desired value.
 *
 * @since apiLevel 1
 */
public enum class DriftCause {
    /** Something outside the app changed the value after the app applied it. */
    EXTERNAL_CHANGE,

    /** The app tried to apply the value and the change did not complete. */
    APPLY_FAILED,

    /** The app could not read the actual value. An unknown value never counts as in sync. */
    UNKNOWN_STATE,
}

/**
 * One setting whose actual value differs from the desired value.
 *
 * @property target The setting.
 * @property desired The desired value, in the canonical form of the mechanism.
 * @property actual The actual value as the action read it. It can be unknown.
 * @property cause Why the values differ.
 * @property detectedMs When the reconciler found the difference, in wall-clock milliseconds.
 * @since apiLevel 1
 */
public data class DriftReport(
    public val target: Target,
    public val desired: String,
    public val actual: ActualState,
    public val cause: DriftCause,
    public val detectedMs: Long,
)

/**
 * The reconciler. It compares the desired values with the actual values and asks the enforcement
 * module to close each difference.
 *
 * @since apiLevel 1
 */
public interface ReconcilerApi {
    /**
     * Asks for a reconcile run. Requests that come while a run is active join into one more run. It
     * returns at once and never waits for the run.
     */
    public fun requestRun(reason: ReconcileReason)

    /** The differences that each run finds. It serves the drift alerts and the Device check screen. */
    public fun drift(): Flow<DriftReport>
}
