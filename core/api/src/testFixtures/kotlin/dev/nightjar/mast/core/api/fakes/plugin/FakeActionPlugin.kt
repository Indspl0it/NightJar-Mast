package dev.nightjar.mast.core.api.fakes.plugin

import dev.nightjar.mast.core.api.action.ActionPlugin
import dev.nightjar.mast.core.api.action.ActualState
import dev.nightjar.mast.core.api.action.ApplyResult
import dev.nightjar.mast.core.api.action.CanonicalValue
import dev.nightjar.mast.core.api.action.ChangeKind
import dev.nightjar.mast.core.api.action.DesiredState
import dev.nightjar.mast.core.api.action.Plan
import dev.nightjar.mast.core.api.action.PlanOutcome
import dev.nightjar.mast.core.api.action.PreflightResult
import dev.nightjar.mast.core.api.action.RevertResult
import dev.nightjar.mast.core.api.action.VerifyResult
import dev.nightjar.mast.core.api.action.guardedApply
import dev.nightjar.mast.core.api.action.guardedRevert
import dev.nightjar.mast.core.api.model.entity.JournalRecord
import dev.nightjar.mast.dal.api.plugin.ControlResult
import dev.nightjar.mast.dal.api.plugin.PluginMeta
import dev.nightjar.mast.dal.api.plugin.RefuseReason
import dev.nightjar.mast.dal.api.plugin.SimSlot
import dev.nightjar.mast.dal.api.plugin.TxnId
import kotlinx.coroutines.awaitCancellation
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds
import dev.nightjar.mast.core.api.action.Target as ActionTarget

/**
 * An in-memory [ActionPlugin] that keeps one value per target and follows every action contract
 * rule. It records the call order (observe, plan, preflight, apply, verify, revert), and a test can
 * inject a failure at each step with [failNext] or [failAlways].
 *
 * Values are in the canonical form: lower-case hexadecimal bytes. A target has one of three
 * states: present (a value), absent ([setAbsent]) or unknown (never set, or [setUnknown]).
 *
 * Rules that the fake follows:
 * - [plan] uses [PlanOutcome.of]: no change when the value is already the desired value, no plan
 *   when the current value is unknown.
 * - [preflight] checks, in this order: support, the allow-list and the backup. There is no rate limit.
 * - [apply] runs the write through [guardedApply]: non-cancellable, with the timeout
 *   [writeTimeout]. The write repeats the checks of the guarded writer: a valid journal
 *   transaction (0 is not valid), the allow-list, the backup and the
 *   expected previous value ([Plan.expects]). A refused or failed write changes nothing. A
 *   timeout, an exception or a hang gives [ApplyResult.Uncertain].
 * - [verify] reads the value back and uses [VerifyResult.of].
 * - [revert] uses [RevertResult.precheck] and then runs the write through [guardedRevert]. The
 *   write runs the precheck again and, when the value changed in between, reports that precheck
 *   result and writes nothing. A revert puts back the previous value, or removes the
 *   item when it did not exist before.
 *
 * @param featureId The ID of the feature that this action serves.
 * @param signallingCost True when the change causes network signalling.
 * @param mechanism The mechanism that plans name.
 * @param initialValues The first value of each target. Null means the item is absent. A target
 *   without an entry is unknown.
 * @param risky True when plans of this action can cut service.
 * @param writeTimeout The timeout of each apply and revert write. Positive and finite.
 */
public class FakeActionPlugin(
    override val featureId: String = DEFAULT_FEATURE_ID,
    override val signallingCost: Boolean = false,
    public val mechanism: String = DEFAULT_MECHANISM,
    initialValues: Map<ActionTarget, String?> = emptyMap(),
    public val risky: Boolean = false,
    public val writeTimeout: Duration = 5.seconds,
    override val meta: PluginMeta = pluginFakeMeta("fake_action_$featureId"),
) : ActionPlugin {
    init {
        require(featureId.isNotBlank()) { "An action needs a feature ID." }
        require(mechanism.isNotBlank()) { "An action needs a mechanism." }
        require(writeTimeout.isPositive() && writeTimeout.isFinite()) {
            "The write timeout must be positive and finite: $writeTimeout"
        }
        initialValues.forEach { (target, value) ->
            requireCanonical(value)
            requireOwnTarget(target)
        }
    }

    private val lock = Any()
    private val values: MutableMap<ActionTarget, String?> = initialValues.toMutableMap()
    private val queuedFaults = mutableMapOf<ActionStep, ArrayDeque<ActionFault>>()
    private val persistentFaults = mutableMapOf<ActionStep, ActionFault>()

    /** The calls on this fake. Arguments are recorded as the caller passed them. */
    public val callLog: PluginCallLog = PluginCallLog()

    /** False makes [preflight] and [apply] report that the change is not supported. */
    @Volatile public var supported: Boolean = true

    /** False makes [preflight] and [apply] refuse with [RefuseReason.NOT_AVAILABLE]. */
    @Volatile public var available: Boolean = true

    /**
     * The targets that the action may change, or null for every target of [featureId]. A target
     * of another feature is never allowed.
     */
    @Volatile public var allowList: Set<ActionTarget>? = null

    /**
     * Runs at the start of each apply and revert write, after the injected faults that stop a write
     * and before the write checks the current value. A test can change the value here to simulate
     * a change by something else inside the write window. It runs outside the lock of the fake.
     */
    @Volatile public var onWriteStart: ((ActionStep) -> Unit)? = null

    /** The steps of the recorded calls in call order. */
    public fun steps(): List<ActionStep> = callLog.methods().mapNotNull(ActionStep::of)

    /** The journal transactions that [apply] received, in call order. */
    public fun appliedTxns(): List<TxnId> =
        callLog.callsTo(ActionStep.APPLY.method).mapNotNull { call -> call.args.getOrNull(1) as? TxnId }

    /** Returns the current state of [target], without a recorded call and without faults. */
    public fun valueOf(target: ActionTarget): ActualState = synchronized(lock) { read(target) }

    /**
     * Sets [target] to [value] (lower-case hexadecimal bytes), for example to simulate a change by
     * something else.
     *
     * @throws IllegalArgumentException when [value] is not canonical or [target] is for another feature.
     */
    public fun setValue(target: ActionTarget, value: String) {
        requireCanonical(value)
        requireOwnTarget(target)
        synchronized(lock) { values[target] = value }
    }

    /** Marks [target] as absent: the item does not exist. */
    public fun setAbsent(target: ActionTarget) {
        requireOwnTarget(target)
        synchronized(lock) { values[target] = null }
    }

    /** Marks [target] as unknown: the action cannot read it. */
    public fun setUnknown(target: ActionTarget) {
        synchronized(lock) { values.remove(target) }
    }

    /**
     * Makes the next [times] calls of [step] fail with [fault]. A queued fault applies before a
     * fault from [failAlways].
     *
     * @throws IllegalArgumentException when [fault] is not valid for [step] or [times] is less than 1.
     */
    public fun failNext(step: ActionStep, fault: ActionFault, times: Int = 1) {
        require(times >= 1) { "times must be 1 or more: $times" }
        requireValid(step, fault)
        synchronized(lock) {
            val queue = queuedFaults.getOrPut(step) { ArrayDeque() }
            repeat(times) { queue.addLast(fault) }
        }
    }

    /**
     * Makes every call of [step] fail with [fault] until [clearFaults].
     *
     * @throws IllegalArgumentException when [fault] is not valid for [step].
     */
    public fun failAlways(step: ActionStep, fault: ActionFault) {
        requireValid(step, fault)
        synchronized(lock) { persistentFaults[step] = fault }
    }

    /** Removes the faults of [step], or of all steps when [step] is null. */
    public fun clearFaults(step: ActionStep? = null) {
        synchronized(lock) {
            if (step == null) {
                queuedFaults.clear()
                persistentFaults.clear()
            } else {
                queuedFaults.remove(step)
                persistentFaults.remove(step)
            }
        }
    }

    override suspend fun changeKind(desired: DesiredState): ChangeKind = ChangeKind(mechanism, risky)

    override suspend fun observe(target: ActionTarget): ActualState {
        callLog.record(ActionStep.OBSERVE.method, target)
        return when (val fault = takeFault(ActionStep.OBSERVE)) {
            null -> synchronized(lock) { read(target) }
            is ActionFault.Fail -> ActualState.unknown(target)
            else -> raise(fault)
        }
    }

    override suspend fun plan(desired: DesiredState, actual: ActualState): PlanOutcome {
        callLog.record(ActionStep.PLAN.method, desired, actual)
        requireCanonical(desired.value)
        return when (val fault = takeFault(ActionStep.PLAN)) {
            null -> PlanOutcome.of(desired, actual, mechanism, risky)
            is ActionFault.Fail -> PlanOutcome.Unknown
            else -> raise(fault)
        }
    }

    override suspend fun preflight(plan: Plan): PreflightResult {
        callLog.record(ActionStep.PREFLIGHT.method, plan)
        when (val fault = takeFault(ActionStep.PREFLIGHT)) {
            null -> Unit
            is ActionFault.Fail -> return PreflightResult.Refused(RefuseReason.NOT_AVAILABLE, fault.detail)
            is ActionFault.Refuse -> return PreflightResult.Refused(fault.reason, fault.detail)
            ActionFault.Unsupported -> return PreflightResult.Unsupported
            else -> raise(fault)
        }
        if (!supported) return PreflightResult.Unsupported
        if (!allowed(plan.target)) {
            return PreflightResult.Refused(RefuseReason.NOT_ALLOW_LISTED, "The target is not on the allow-list.")
        }
        if (!available) return PreflightResult.Refused(RefuseReason.NOT_AVAILABLE, "The control is not available.")
        return PreflightResult.Ready
    }

    override suspend fun apply(plan: Plan, txn: TxnId): ApplyResult {
        callLog.record(ActionStep.APPLY.method, plan, txn)
        val fault = takeFault(ActionStep.APPLY)
        return guardedApply(writeTimeout) { applyWrite(plan, txn, fault) }
    }

    override suspend fun verify(plan: Plan): VerifyResult {
        callLog.record(ActionStep.VERIFY.method, plan)
        return when (val fault = takeFault(ActionStep.VERIFY)) {
            null -> VerifyResult.of(plan, synchronized(lock) { read(plan.target) })
            is ActionFault.Fail -> VerifyResult.Unknown(fault.detail)
            else -> raise(fault)
        }
    }

    override suspend fun revert(record: JournalRecord): RevertResult {
        callLog.record(ActionStep.REVERT.method, record)
        if (record.featureId != featureId) {
            return RevertResult.Refused(RefuseReason.NOT_ALLOW_LISTED, "The record is for another feature.")
        }
        val target = targetOf(record)
        RevertResult.precheck(record, synchronized(lock) { read(target) })?.let { return it }
        if (!record.prevAbsent && record.prevValue == null) {
            return RevertResult.Refused(RefuseReason.NOT_AVAILABLE, "The record has no previous value.")
        }
        // The fault is taken only when the revert reaches the write, so a precheck result never uses it.
        val fault = takeFault(ActionStep.REVERT)
        // The value can change between the precheck and the write. Then the write reports the
        // precheck result of that moment, the same as a precheck before the write.
        var lateCheck: RevertResult? = null
        val result = guardedRevert(writeTimeout) { revertWrite(target, record, fault) { lateCheck = it } }
        return lateCheck ?: result
    }

    private suspend fun applyWrite(plan: Plan, txn: TxnId, fault: ActionFault?): ControlResult {
        earlyWriteResult(fault)?.let { return it }
        onWriteStart?.invoke(ActionStep.APPLY)
        val written: String = synchronized(lock) {
            val current = read(plan.target)
            val refusal = when {
                txn.value == 0L -> ControlResult.Refused(RefuseReason.NO_TXN, "The journal transaction is not valid.")
                !supported -> ControlResult.Unsupported
                !allowed(plan.target) ->
                    ControlResult.Refused(RefuseReason.NOT_ALLOW_LISTED, "The target is not on the allow-list.")
                !available -> ControlResult.Refused(RefuseReason.NOT_AVAILABLE, "The control is not available.")
                !current.known -> ControlResult.Refused(RefuseReason.NOT_AVAILABLE, "The current value is not known.")
                !plan.expects(current) ->
                    ControlResult.Refused(RefuseReason.PREV_MISMATCH, "The current value is not the expected value.")
                else -> null
            }
            if (refusal != null) return refusal
            val stored = (fault as? ActionFault.ReadBackDiffers)?.readBack ?: plan.newValue
            values[plan.target] = stored
            stored
        }
        if (fault == ActionFault.WrittenNoAnswer) awaitCancellation()
        return ControlResult.Done(hexToBytes(written))
    }

    private suspend fun revertWrite(
        target: ActionTarget,
        record: JournalRecord,
        fault: ActionFault?,
        onLateCheck: (RevertResult) -> Unit,
    ): ControlResult {
        earlyWriteResult(fault)?.let { return it }
        onWriteStart?.invoke(ActionStep.REVERT)
        val written: String? = synchronized(lock) {
            // Check again inside the write: something may have changed the value since the precheck.
            // The caller reports this result. The control result only ends the write without a change.
            val late = RevertResult.precheck(record, read(target))
            if (late != null) {
                onLateCheck(late)
                return ControlResult.Failed("The value changed before the revert write.")
            }
            val stored = (fault as? ActionFault.ReadBackDiffers)?.readBack ?: record.prevValue
            values[target] = stored
            stored
        }
        if (fault == ActionFault.WrittenNoAnswer) awaitCancellation()
        return ControlResult.Done(written?.let(::hexToBytes))
    }

    /** The result of a write fault that stops the write before it changes anything, or null. */
    private suspend fun earlyWriteResult(fault: ActionFault?): ControlResult? = when (fault) {
        is ActionFault.Fail -> ControlResult.Failed(fault.detail)
        is ActionFault.Refuse -> ControlResult.Refused(fault.reason, fault.detail)
        ActionFault.Unsupported -> ControlResult.Unsupported
        is ActionFault.Throw -> throw fault.error
        ActionFault.Hang -> awaitCancellation()
        ActionFault.WrittenNoAnswer, is ActionFault.ReadBackDiffers, null -> null
    }

    /** Throws or hangs for [fault]. Only [ActionFault.Throw] and [ActionFault.Hang] reach this. */
    private suspend fun raise(fault: ActionFault): Nothing = when (fault) {
        is ActionFault.Throw -> throw fault.error
        ActionFault.Hang -> awaitCancellation()
        else -> error("The fault $fault is not valid for this step.")
    }

    private fun takeFault(step: ActionStep): ActionFault? = synchronized(lock) {
        val queue = queuedFaults[step]
        val next = queue?.removeFirstOrNull()
        if (queue != null && queue.isEmpty()) queuedFaults.remove(step)
        next ?: persistentFaults[step]
    }

    /** The state of [target]. The caller holds [lock]. */
    private fun read(target: ActionTarget): ActualState = when {
        !values.containsKey(target) -> ActualState.unknown(target)
        else -> when (val value = values[target]) {
            null -> ActualState(target, value = null, absent = true)
            else -> ActualState(target, value)
        }
    }

    private fun allowed(target: ActionTarget): Boolean {
        val list = allowList
        return target.featureId == featureId && (list == null || target in list)
    }

    private fun targetOf(record: JournalRecord): ActionTarget = ActionTarget(record.featureId, record.sim ?: SimSlot.DEVICE)

    private fun requireOwnTarget(target: ActionTarget) {
        require(target.featureId == featureId) { "The target is for another feature: ${target.featureId}" }
    }

    private fun requireValid(step: ActionStep, fault: ActionFault) {
        require(step in fault.steps) { "The fault $fault is not valid for the step $step." }
    }

    /** Defaults of the fake action. */
    public companion object {
        /** The default feature ID. */
        public const val DEFAULT_FEATURE_ID: String = "fake_feature"

        /** The default mechanism. */
        public const val DEFAULT_MECHANISM: String = "fake_setting"

        private const val HEX_RADIX: Int = 16

        private fun requireCanonical(value: String?) {
            require(value == null || CanonicalValue.isHexBytes(value)) {
                "A value must be lower-case hexadecimal bytes."
            }
        }

        private fun hexToBytes(hex: String): ByteArray =
            ByteArray(hex.length / 2) { i -> hex.substring(i * 2, i * 2 + 2).toInt(HEX_RADIX).toByte() }
    }
}
