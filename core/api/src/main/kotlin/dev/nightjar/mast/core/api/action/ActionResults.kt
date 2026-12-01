package dev.nightjar.mast.core.api.action

import dev.nightjar.mast.core.api.model.entity.JournalRecord
import dev.nightjar.mast.core.api.model.policy.JournalState
import dev.nightjar.mast.dal.api.plugin.ControlResult
import dev.nightjar.mast.dal.api.plugin.RefuseReason

/**
 * The result of making a plan.
 *
 * @since apiLevel 1
 */
public sealed interface PlanOutcome {
    /**
     * The setting already has the desired value. No change is necessary.
     *
     * @since apiLevel 1
     */
    public data object NoChange : PlanOutcome

    /**
     * The current value could not be read. No plan is possible, because a plan needs the previous
     * value for the expected-previous check and the revert.
     *
     * @since apiLevel 1
     */
    public data object Unknown : PlanOutcome

    /**
     * A change is necessary.
     *
     * @property plan The change to make.
     * @since apiLevel 1
     */
    public data class Change(public val plan: Plan) : PlanOutcome

    /** @since apiLevel 1 */
    public companion object {
        /**
         * Returns the outcome for [desired] and [actual]. Both values must be in the canonical form
         * of [mechanism] (see [CanonicalValue]).
         *
         * @throws IllegalArgumentException when [desired] and [actual] are for different targets,
         *   or when [mechanism] is blank.
         * @since apiLevel 1
         */
        public fun of(desired: DesiredState, actual: ActualState, mechanism: String, risky: Boolean = false): PlanOutcome {
            require(desired.target == actual.target) { "The desired and actual states are for different targets." }
            require(mechanism.isNotBlank()) { "A plan needs a mechanism." }
            return when {
                !actual.known -> Unknown
                actual.value == desired.value -> NoChange
                else -> Change(
                    Plan(
                        target = desired.target,
                        previousValue = actual.value,
                        previousAbsent = actual.absent,
                        newValue = desired.value,
                        mechanism = mechanism,
                        risky = risky,
                    ),
                )
            }
        }
    }
}

/**
 * The result of the checks before a change: backup, support and rate limit.
 *
 * @since apiLevel 1
 */
public sealed interface PreflightResult {
    /**
     * All checks passed. The change can start.
     *
     * @since apiLevel 1
     */
    public data object Ready : PreflightResult

    /**
     * A check failed. The change must not start.
     *
     * @property reason The check that failed.
     * @property detail A short technical description for logs. It never contains an identifier.
     * @since apiLevel 1
     */
    public data class Refused(public val reason: RefuseReason, public val detail: String) : PreflightResult

    /**
     * This device or backend does not support the change.
     *
     * @since apiLevel 1
     */
    public data object Unsupported : PreflightResult
}

/**
 * The result of applying a plan.
 *
 * [Failed] and [Refused] mean that nothing was written. [Uncertain] means that the write may have
 * happened: the engine reads the setting and settles the change from the value it finds. It
 * commits a change that is there, aborts a change that did not happen, and reports any other value
 * as a failed change. It never writes the old value back by itself.
 *
 * @since apiLevel 1
 */
public sealed interface ApplyResult {
    /**
     * The change is applied.
     *
     * @property readBack The value read back after the change as lower-case hexadecimal bytes, or
     *   null when the control has no read-back.
     * @property oldValueNotSaved True when the change is applied but the old value could not be
     *   saved, so a revert cannot put it back.
     * @since apiLevel 1
     */
    public data class Applied(
        public val readBack: String?,
        public val oldValueNotSaved: Boolean = false,
    ) : ApplyResult {
        init {
            require(readBack == null || CanonicalValue.isHexBytes(readBack)) {
                "The read-back value must be lower-case hexadecimal bytes."
            }
        }
    }

    /**
     * A safety check stopped the change. Nothing was written.
     *
     * @property reason The check that stopped the change.
     * @property detail A short technical description for logs. It never contains an identifier.
     * @since apiLevel 1
     */
    public data class Refused(public val reason: RefuseReason, public val detail: String) : ApplyResult

    /**
     * The change did not complete and nothing was written.
     *
     * @property error A short technical description for logs. It never contains an identifier.
     * @since apiLevel 1
     */
    public data class Failed(public val error: String) : ApplyResult

    /**
     * The write may have happened, for example after a timeout or an error once the request was
     * sent. The engine reads the setting and settles the change from the value it finds (see
     * [ApplyResult]). It does not revert the change.
     *
     * @property detail A short technical description for logs. It never contains an identifier.
     * @since apiLevel 1
     */
    public data class Uncertain(public val detail: String) : ApplyResult

    /**
     * This device or backend does not support the change. Nothing was written.
     *
     * @since apiLevel 1
     */
    public data object Unsupported : ApplyResult

    /** @since apiLevel 1 */
    public companion object {
        /**
         * Returns the apply result for the result of a provider call.
         *
         * @since apiLevel 1
         */
        public fun of(result: ControlResult): ApplyResult = when (result) {
            is ControlResult.Done ->
                Applied(result.readBack?.let(CanonicalValue::ofBytes), result.oldValueNotSaved)
            is ControlResult.Refused -> Refused(result.reason, result.detail)
            is ControlResult.Failed -> Failed(result.error)
            ControlResult.Unsupported -> Unsupported
        }
    }
}

/**
 * The result of reading a setting back after a change.
 *
 * @since apiLevel 1
 */
public sealed interface VerifyResult {
    /**
     * The setting has the new value of the plan.
     *
     * @property observed The state that was read back.
     * @since apiLevel 1
     */
    public data class Verified(public val observed: ActualState) : VerifyResult

    /**
     * The setting does not have the new value of the plan.
     *
     * @property expected The new value of the plan.
     * @property observed The state that was read back.
     * @since apiLevel 1
     */
    public data class Mismatch(public val expected: String, public val observed: ActualState) : VerifyResult

    /**
     * The setting could not be read back.
     *
     * @property detail A short technical description for logs. It never contains an identifier.
     * @since apiLevel 1
     */
    public data class Unknown(public val detail: String) : VerifyResult

    /** @since apiLevel 1 */
    public companion object {
        /**
         * Compares the read-back [observed] state with the new value of [plan].
         *
         * @throws IllegalArgumentException when [observed] is for another target than [plan].
         * @since apiLevel 1
         */
        public fun of(plan: Plan, observed: ActualState): VerifyResult {
            require(observed.target == plan.target) { "The read-back state is for another target." }
            return when {
                !observed.known -> Unknown("The setting could not be read back.")
                observed.value == plan.newValue -> Verified(observed)
                else -> Mismatch(plan.newValue, observed)
            }
        }
    }
}

/**
 * The result of reverting one journal transaction.
 *
 * [Failed] and [Refused] mean that nothing was written. [Uncertain] means that the write may have happened.
 *
 * @since apiLevel 1
 */
public sealed interface RevertResult {
    /**
     * The previous value is restored.
     *
     * @property readBack The value read back after the revert as lower-case hexadecimal bytes, or
     *   null when the control has no read-back.
     * @since apiLevel 1
     */
    public data class Reverted(public val readBack: String?) : RevertResult {
        init {
            require(readBack == null || CanonicalValue.isHexBytes(readBack)) {
                "The read-back value must be lower-case hexadecimal bytes."
            }
        }
    }

    /**
     * Nothing to revert: the transaction changed nothing, a later transaction already reverted it,
     * or the setting already has the previous value.
     *
     * @property detail A short technical description for logs. It never contains an identifier.
     * @since apiLevel 1
     */
    public data class NothingToRevert(public val detail: String) : RevertResult

    /**
     * A safety check stopped the revert. Nothing was written.
     *
     * @property reason The check that stopped the revert.
     * @property detail A short technical description for logs. It never contains an identifier.
     * @since apiLevel 1
     */
    public data class Refused(public val reason: RefuseReason, public val detail: String) : RevertResult

    /**
     * The revert did not complete and nothing was written.
     *
     * @property error A short technical description for logs. It never contains an identifier.
     * @since apiLevel 1
     */
    public data class Failed(public val error: String) : RevertResult

    /**
     * The write of the revert may have happened, for example after a timeout. The engine must
     * read the setting again.
     *
     * @property detail A short technical description for logs. It never contains an identifier.
     * @since apiLevel 1
     */
    public data class Uncertain(public val detail: String) : RevertResult

    /**
     * This device or backend does not support the revert. Nothing was written.
     *
     * @since apiLevel 1
     */
    public data object Unsupported : RevertResult

    /** @since apiLevel 1 */
    public companion object {
        /**
         * Returns the revert result for the result of a provider call.
         *
         * @since apiLevel 1
         */
        public fun of(result: ControlResult): RevertResult = when (result) {
            is ControlResult.Done -> Reverted(result.readBack?.let(CanonicalValue::ofBytes))
            is ControlResult.Refused -> Refused(result.reason, result.detail)
            is ControlResult.Failed -> Failed(result.error)
            ControlResult.Unsupported -> Unsupported
        }

        /**
         * The check before a revert of [record], with the [current] state of its target.
         *
         * The value of [current] must be in the journal form (lower-case hexadecimal bytes).
         * Returns null when the revert can start: the setting still has the new value of the
         * record. Otherwise returns the result to report, and nothing is written:
         * - [NothingToRevert] when the record is aborted or already reverted, or when the setting
         *   already has the previous value.
         * - [Refused] with [RefuseReason.NOT_AVAILABLE] when the current value is not known.
         * - [Refused] with [RefuseReason.PREV_MISMATCH] when something else changed the setting.
         *
         * @since apiLevel 1
         */
        public fun precheck(record: JournalRecord, current: ActualState): RevertResult? = when {
            record.state == JournalState.ABORTED -> NothingToRevert("The transaction changed nothing.")
            record.state == JournalState.REVERTED -> NothingToRevert("The transaction is already reverted.")
            !current.known -> Refused(RefuseReason.NOT_AVAILABLE, "The current value is not known.")
            current.hasValue(record.prevValue, record.prevAbsent) ->
                NothingToRevert("The setting already has the previous value.")
            current.hasValue(record.newValue, record.newValue == null) -> null
            else -> Refused(RefuseReason.PREV_MISMATCH, "The current value is not the value of the transaction.")
        }

        private fun ActualState.hasValue(expected: String?, expectedAbsent: Boolean): Boolean =
            if (expectedAbsent) absent else value != null && value == expected
    }
}
