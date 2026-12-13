package dev.nightjar.mast.enforcement.runtime

import dev.nightjar.mast.core.api.action.ActionPlugin
import dev.nightjar.mast.core.api.action.ActualState
import dev.nightjar.mast.core.api.action.ApplyResult
import dev.nightjar.mast.core.api.action.DesiredState
import dev.nightjar.mast.core.api.action.Plan
import dev.nightjar.mast.core.api.action.PlanOutcome
import dev.nightjar.mast.core.api.action.PreflightResult
import dev.nightjar.mast.core.api.action.Target
import dev.nightjar.mast.core.api.action.VerifyResult
import dev.nightjar.mast.core.api.event.EventBus
import dev.nightjar.mast.core.api.model.entity.JournalRecord
import dev.nightjar.mast.core.api.model.policy.JournalState
import dev.nightjar.mast.core.api.service.control.CallContext
import dev.nightjar.mast.core.api.service.control.blocksChanges
import dev.nightjar.mast.core.api.service.platform.Clock
import dev.nightjar.mast.core.api.store.JournalStore
import dev.nightjar.mast.dal.api.plugin.SimSlot
import dev.nightjar.mast.dal.api.plugin.TxnId
import dev.nightjar.mast.enforcement.mechanisms.PhoneReadiness
import dev.nightjar.mast.enforcement.snapshot.UnsavedPriors
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import nightjar.contract.v1.EnforcementEvent.Phase
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.time.Duration

/**
 * One request to bring a setting to a desired value.
 *
 * @property action the action that owns the setting.
 * @property desired the target and the desired value, in the canonical form of the mechanism.
 * @property trigger why the change runs, for example `policy`, `user` or `reaction`. It goes into
 *   the journal.
 * @property toStock true when the change puts the stock value back (a switch-off).
 */
data class EnforcementRequest(
    val action: ActionPlugin,
    val desired: DesiredState,
    val trigger: String,
    val toStock: Boolean = false,
)

/**
 * An action whose policy value stands for a mechanism value that depends on the phone state, for
 * example "follow the hints" for the blocked network types of the current network. The runtime
 * asks it for the mechanism value before the plan, and the plan must then match that value.
 */
interface DesiredValueResolver {
    /** The desired state in the canonical form of the mechanism, or null when it is not known now. */
    suspend fun resolve(desired: DesiredState): DesiredState?
}

/**
 * An action whose value can be partly on: a group setting such as coarse location mode, which is on with a part
 * that does not have its value. Only such an action reads as partly on on the screens; any other value that is
 * neither on nor off is custom.
 *
 * @property partialValue The value of the action while it is partly on.
 */
interface PartialStateAction {
    val partialValue: String
}

/**
 * An action whose change reaches the whole phone, whatever SIM the target names. For example a
 * modem settings file feature writes the file of each SIM in one transaction, so a change for SIM 1
 * also changes what SIM 2 reads. The runtime runs the changes of such an action one at a time, so
 * the second target starts from the value that the first one left and plans nothing when the value
 * is already the wanted one. Without this, both targets plan from the old value, and the second
 * one aborts with "the value changed before apply".
 */
interface DeviceWideAction

/**
 * The enforcement runtime. Every protective change runs through [execute] as a write-ahead
 * journalled transaction:
 *
 * 0. While a call is active on the phone ([CallContext] is not idle), the request is skipped:
 *    nothing is read, planned or written, and no queue keeps it. The reconciler runs once when
 *    the call ends, and the change then lands. Without a call, every request goes on at once.
 * 1. Observe the current value and make the plan. No change needed ends here and writes nothing.
 *    A current value that cannot be read does not stop the change: the plan has no old value, the
 *    change applies, and the user is told that the old value was not saved.
 * 2. Persist the begin record (`begun`) with the previous and the new value. Nothing changes on
 *    the device before this record is durable.
 * 3. Run the checks: the action's own preflight and every bound [PreflightCheck]. A refusal
 *    ends the record `aborted(reason)` and apply never runs.
 * 4. Just before apply: read the value again (expected-previous check). Any refusal aborts.
 * 5. Apply, then read back. A matching read-back commits the record. A mismatch ends the record
 *    `failed(readback_mismatch)` and sends a [ChangeNotice]. The runtime reports a failed change.
 *    It never writes the previous value back. "Restore everything" puts the stock value back from
 *    the journal.
 *
 * Power loss or a crash at any step leaves a record that [resolve] settles at the next start:
 * the value is the new value: commit. The value is the previous value: abort. Any other value:
 * mark the record `failed(interrupted)` and send a [ChangeNotice]. A value that cannot be read
 * leaves the record open until the next start.
 *
 * Errors: an exception or a timeout inside an action never escapes. Before step 2 it ends the call
 * with nothing changed. After step 2 the runtime settles the transaction by reading the value, as
 * above. Steps after the begin record run in a non-cancellable context, so cancelling the caller
 * cannot leave a half transaction. One target runs one transaction at a time. Other targets keep
 * running.
 *
 * This class never writes to the modem itself. Only the actions write, through their guarded
 * writers, and only inside a journal transaction.
 */
@Singleton
class EnforcementRuntime internal constructor(
    private val journal: JournalStore,
    checks: Set<PreflightCheck>,
    private val bus: EventBus,
    private val clock: Clock,
    private val log: EnforcementLog,
    private val config: RuntimeConfig,
    private val targetLocks: TargetLocks = TargetLocks(),
    private val unsaved: UnsavedPriors = UnsavedPriors(),
    private val calls: CallContext = CallContext.NONE,
) {
    @Inject
    constructor(
        journal: JournalStore,
        checks: Set<@JvmSuppressWildcards PreflightCheck>,
        bus: EventBus,
        clock: Clock,
        log: AndroidEnforcementLog,
        targetLocks: TargetLocks,
        unsaved: UnsavedPriors,
        calls: CallContext,
    ) : this(journal, checks, bus, clock, log, RuntimeConfig.DEFAULT, targetLocks, unsaved, calls)

    constructor(
        journal: JournalStore,
        checks: Set<@JvmSuppressWildcards PreflightCheck>,
        bus: EventBus,
        clock: Clock,
        log: AndroidEnforcementLog,
    ) : this(journal, checks, bus, clock, log, RuntimeConfig.DEFAULT)

    private val boundChecks: List<PreflightCheck> = checks.sortedBy { it.name }
    private val ids = TxnIdSource.PROCESS
    private val seq = WallSeq()
    // The newest notices are kept (replay), so a collector that starts after a failure still gets them.
    private val noticeFlow = MutableSharedFlow<ChangeNotice>(
        replay = NOTICE_BUFFER,
        onBufferOverflow = BufferOverflow.DROP_OLDEST,
    )

    /** Changes that failed, for the notification "the change failed". */
    val notices: SharedFlow<ChangeNotice> = noticeFlow.asSharedFlow()

    /**
     * Runs [request] as one journalled transaction. It never throws, except when the caller is
     * cancelled before the begin record.
     */
    suspend fun execute(request: EnforcementRequest): TransactionOutcome {
        val action = request.action
        val target = request.desired.target
        if (target.featureId != action.featureId) {
            return TransactionOutcome.NotStarted("The request is for another feature than the action.")
        }
        if (request.trigger.isBlank()) return TransactionOutcome.NotStarted("The request has no trigger.")
        return lockFor(action, target).withLock { executeLocked(request, ActionFacts.of(action)) }
    }

    /**
     * Settles a transaction that a crash left open (`begun`), for the start-up resolution. [action]
     * must be the action of [record]. It never throws, except when the caller is cancelled before
     * it starts.
     */
    suspend fun resolve(record: JournalRecord, action: ActionPlugin): TransactionOutcome {
        val txn = when (val open = openTxnOf(record, action)) {
            is OpenTxn.Ready -> open.txn
            is OpenTxn.Refused -> return open.outcome
        }
        return lockFor(action, txn.plan.target).withLock { settleOpen(txn) }
    }

    /**
     * [resolve] for a caller that already holds the lock of the setting of [record]
     * ([TargetLocks.withLock] with [action] and the record's target), so it can read the record
     * again under that lock first. The start-up resolution does this, so it never settles a
     * transaction that runs now. It never throws, except when the caller is cancelled before it starts.
     */
    internal suspend fun resolveHoldingLock(record: JournalRecord, action: ActionPlugin): TransactionOutcome =
        when (val open = openTxnOf(record, action)) {
            is OpenTxn.Ready -> settleOpen(open.txn)
            is OpenTxn.Refused -> open.outcome
        }

    private sealed interface OpenTxn {
        data class Ready(val txn: Txn) : OpenTxn
        data class Refused(val outcome: TransactionOutcome) : OpenTxn
    }

    /** The transaction of the open [record] of [action], or why it cannot be settled. */
    private fun openTxnOf(record: JournalRecord, action: ActionPlugin): OpenTxn {
        if (record.state != JournalState.BEGUN) return OpenTxn.Refused(TransactionOutcome.NotStarted("The record is not open."))
        // A revert record is settled by the journal reverter, which never reverts a revert.
        if (record.revertOf != null) return OpenTxn.Refused(TransactionOutcome.NotStarted("The record is a revert."))
        if (record.actionId != action.meta.id || record.featureId != action.featureId) {
            return OpenTxn.Refused(TransactionOutcome.NotStarted("The record belongs to another action."))
        }
        val plan = planOf(record) ?: return OpenTxn.Refused(
            TransactionOutcome.Unresolved(record.txnId, "$INTERRUPTED: the record has no valid plan."),
        )
        return OpenTxn.Ready(Txn(record, plan, action, ActionFacts.of(action)))
    }

    private suspend fun settleOpen(txn: Txn): TransactionOutcome =
        withContext(NonCancellable) { guarded(txn) { settle(txn, INTERRUPTED) } }

    /**
     * The plan for a change whose current value cannot be read: no previous value, and the old value
     * is not saved. The mechanism and the risk flag come from what the action declares
     * ([ActionPlugin.changeKind]); the action is not asked to plan. An action whose declaration fails
     * is known by its own ID.
     */
    private suspend fun unknownPlanFor(action: ActionPlugin, target: Target, desired: DesiredState): Plan {
        val kind = read("change kind", null) { action.changeKind(desired) }
        return Plan(
            target = target,
            previousValue = null,
            previousAbsent = false,
            newValue = desired.value,
            mechanism = kind?.mechanism ?: action.meta.id,
            risky = kind?.risky ?: false,
            previousUnknown = true,
        )
    }

    private suspend fun executeLocked(request: EnforcementRequest, facts: ActionFacts): TransactionOutcome {
        // The one call rule: no change while a call is active. The reconciler runs again on the end
        // of the call. The check runs after the setting lock is taken, so a request that waited for
        // a busy setting while a call started does not apply.
        if (calls.blocksChanges) return TransactionOutcome.NotStarted(CallContext.NO_CHANGE_DURING_CALL)
        val action = request.action
        val target = request.desired.target
        // A current value that cannot be read does not stop the change. It runs with an unknown
        // previous value, and the user is told "old value not saved".
        val observed = read("observe", null) { action.observe(target) }
        val actual = observed?.takeIf { it.target == target && it.known } ?: ActualState.unknown(target)
        val desired = if (action is DesiredValueResolver) {
            // The read helper needs a non-null result, so an unknown value is an empty list.
            read("resolve", null) { listOfNotNull(action.resolve(request.desired)) }
                ?.firstOrNull()
                ?.takeIf { it.target == target }
                ?: return TransactionOutcome.NotStarted("The desired value is not known.")
        } else {
            request.desired
        }
        val plan = if (!actual.known) {
            unknownPlanFor(action, target, desired)
        } else {
            when (val outcome = read("plan", null) { action.plan(desired, actual) }) {
                null -> return TransactionOutcome.NotStarted("The plan failed.")
                PlanOutcome.NoChange -> return TransactionOutcome.NoChange
                PlanOutcome.Unknown -> unknownPlanFor(action, target, desired)
                is PlanOutcome.Change -> outcome.plan
            }
        }
        if (plan.target != target || !expectsBefore(plan, actual) || plan.newValue != desired.value) {
            return TransactionOutcome.NotStarted("The plan does not match the current and desired values.")
        }
        // Every refusal comes before the journal. A change that is refused writes nothing to the
        // phone, so it leaves no journal row: the caller keeps the cause and the feature shows it.
        // Once per process: the next ID is above every ID in the journal, also with the clock set back.
        ids.seedFrom(journal, log)
        val firstId = ids.next(clock.wallMs())
        refusalBeforeBegin(action, facts, plan, firstId, request.trigger)?.let { refusal ->
            return TransactionOutcome.Aborted(firstId, bounded(refusal.text), refusal.cause)
        }
        val record = begin(plan, facts, request.trigger, firstId)
            ?: return TransactionOutcome.NotStarted("The journal did not persist the begin record.")
        val txn = Txn(record, plan, action, facts)
        return withContext(NonCancellable) { guarded(txn) { protocol(txn) } }
    }

    // ---------------------------------------------------------------------------------------------
    // The protocol after the begin record

    private suspend fun protocol(txn: Txn): TransactionOutcome {
        publish(Phase.PHASE_BEGIN, txn)
        val refusal = try {
            lastChecks(txn)
        } catch (e: Exception) {
            // Also a cancellation from inside a check: the context is non-cancellable here.
            failure(txn, "before apply", e)
            Refusal(RefusalCause.CHECK_ERROR, "error before apply: ${e::class.java.simpleName}")
        }
        // Nothing is applied yet, so an abort is always correct here.
        if (refusal != null) return abort(txn, refusal.text, refusal.cause)

        val applied = write("apply", txn) { txn.action.apply(txn.plan, txn.id) }
            ?: ApplyResult.Uncertain("The apply call failed or did not answer.")
        if (applied is ApplyResult.Applied) {
            if (applied.oldValueNotSaved) txn.oldValueNotSaved = true
            publish(Phase.PHASE_APPLIED, txn)
            // The change ran and there is no old value to put back: tell the user.
            if (txn.plan.previousUnknown) unsaved.note(txn.action.featureId)
        }
        return when (applied) {
            is ApplyResult.Applied -> verify(txn)
            // The reason goes into the outcome text, so the log says why nothing changed. An apply that a down
            // bridge link stopped is not ready, never a failed or refused change: it runs again on the next pass.
            is ApplyResult.Refused -> settle(
                txn,
                "apply_refused (${applied.reason.name.lowercase()}: ${applied.detail})",
                when {
                    systemDown() || PhoneReadiness.isRefusal(applied.reason, applied.detail) -> RefusalCause.NOT_READY
                    else -> RefusalCause.of(applied.reason, txn.action is HookDependentAction)
                },
                refused = true,
            )
            is ApplyResult.Failed -> settle(
                txn,
                "apply_failed (${applied.error})",
                if (systemDown()) RefusalCause.NOT_READY else RefusalCause.APPLY_FAILED,
            )
            ApplyResult.Unsupported -> settle(txn, "apply_unsupported")
            is ApplyResult.Uncertain -> settle(txn, "apply_uncertain")
        }
    }

    private suspend fun verify(txn: Txn): TransactionOutcome {
        return when (val result = read("verify", txn) { txn.action.verify(txn.plan) }) {
            null, is VerifyResult.Unknown -> settle(txn, "readback_unknown", applied = true)
            is VerifyResult.Verified -> {
                val observed = result.observed
                when {
                    observed.target != txn.plan.target -> settle(txn, "readback_unknown", applied = true)
                    isNewValue(txn, observed) -> {
                        publish(Phase.PHASE_VERIFIED, txn)
                        commit(txn, observed.value)
                    }
                    // An action that calls a wrong value verified is still a mismatch.
                    observed.known -> fail(txn, observed, READBACK_MISMATCH)
                    else -> settle(txn, "readback_unknown", applied = true)
                }
            }
            is VerifyResult.Mismatch -> {
                val observed = result.observed
                when {
                    observed.target != txn.plan.target || !observed.known ->
                        settle(txn, "readback_unknown", applied = true)
                    isNewValue(txn, observed) -> commit(txn, observed.value)
                    else -> fail(txn, observed, READBACK_MISMATCH)
                }
            }
        }
    }

    /**
     * Reads the value and settles the transaction from it. It never applies the new value and never
     * writes a value back: it commits a change that is already there, aborts a change that did not
     * happen, or reports a change that ended on another value as failed.
     *
     * @param applied true when the apply call reported that it ran. With no old value saved, the
     *   runtime cannot tell "nothing changed" from "changed to something else", so a known value
     *   that is not the new value after a call that ran is a failed change, not an abort.
     * @param refused true when the action refused the apply: it says that it changed nothing. With the
     *   cause "not ready" (the bridge link is down) and a value that cannot be read, the change is
     *   aborted, so no record stays open and no failure is reported for a write that never went out.
     */
    private suspend fun settle(
        txn: Txn,
        reason: String,
        cause: RefusalCause = RefusalCause.APPLY_FAILED,
        applied: Boolean = false,
        refused: Boolean = false,
    ): TransactionOutcome {
        val actual = read("observe", txn) { txn.action.observe(txn.plan.target) }
        return when {
            actual == null || actual.target != txn.plan.target || !actual.known ->
                if (refused && cause == RefusalCause.NOT_READY) {
                    abort(txn, "$reason: the bridge link is down.", cause)
                } else {
                    TransactionOutcome.Unresolved(txn.id, "$reason: the value cannot be read.")
                }
            isNewValue(txn, actual) -> commit(txn, actual.value)
            applied && txn.plan.previousUnknown -> fail(txn, actual, reason)
            txn.plan.expects(actual) -> abort(txn, "$reason: the value did not change.", cause)
            else -> fail(txn, actual, reason)
        }
    }

    private suspend fun commit(txn: Txn, readBack: String?): TransactionOutcome {
        val atMs = clock.wallMs()
        val persisted = persist("commit", txn) {
            journal.transition(txn.id, JournalState.COMMITTED, atMs, readback = readBack)
        }
        if (!persisted) {
            // The change stays and the record stays open: the start-up resolution commits it.
            return TransactionOutcome.Unresolved(txn.id, "The commit could not be persisted.")
        }
        publish(Phase.PHASE_COMMITTED, txn)
        return TransactionOutcome.Committed(txn.id, readBack, txn.oldValueNotSaved)
    }

    /**
     * The value is [observed], which is neither the new value nor the previous value. Ends the
     * record `failed` and sends a notice. Nothing is written back.
     */
    private suspend fun fail(txn: Txn, observed: ActualState, reasonKey: String): TransactionOutcome {
        // The record keeps the expected value as its new value. The journal stores no read-back for
        // a failed record, so the reason names the actual value.
        val reason = bounded("$reasonKey: actual=" + actualText(observed))
        val persisted = persist("fail", txn) {
            journal.transition(
                txn.id,
                JournalState.FAILED,
                clock.wallMs(),
                readback = observed.value,
                abortReason = reason,
            )
        }
        if (persisted) publish(Phase.PHASE_FAILED, txn)
        noticeFlow.tryEmit(
            ChangeNotice(
                txn = txn.id,
                featureId = txn.facts.featureId,
                sim = txn.plan.target.sim,
                reason = reasonKey,
                expected = txn.plan.newValue,
                actual = observed.value,
            ),
        )
        return TransactionOutcome.Failed(txn.id, reason)
    }

    private suspend fun abort(
        txn: Txn,
        reason: String,
        cause: RefusalCause = RefusalCause.APPLY_FAILED,
    ): TransactionOutcome {
        val text = bounded(reason)
        val persisted = persist("abort", txn) {
            journal.transition(txn.id, JournalState.ABORTED, clock.wallMs(), abortReason = text)
        }
        // A failed abort leaves the record open. Nothing was written, so the start-up resolution
        // finds the previous value and aborts it then.
        if (persisted) publish(Phase.PHASE_ABORTED, txn)
        return TransactionOutcome.Aborted(txn.id, text, cause)
    }

    // ---------------------------------------------------------------------------------------------
    // Checks

    /**
     * Runs the action's preflight and the bound checks, before the journal
     * record exists. Returns the first refusal, or null when the change may start. An error in a
     * check is a refusal too. Nothing is written for a refusal.
     */
    private suspend fun refusalBeforeBegin(
        action: ActionPlugin,
        facts: ActionFacts,
        plan: Plan,
        id: TxnId,
        trigger: String,
    ): Refusal? {
        try {
            val own = read("preflight", null) { action.preflight(plan) }
            refusalText(ACTION_CHECK, own)?.let { return Refusal(causeOf(own, action), it) }
            val context = PreflightContext(facts, plan, id, trigger)
            for (check in boundChecks) {
                val result = read("check ${check.name}", null) { check.check(context) }
                refusalText(check.name, result)?.let { return Refusal(boundCauseOf(result), it) }
            }
            return null
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            log.warn("${facts.featureId}: a check failed before the begin record.", e)
            return Refusal(RefusalCause.CHECK_ERROR, "error before apply: ${e::class.java.simpleName}")
        }
    }

    /** A refusal: the typed cause for callers, and the text for display. */
    private class Refusal(val cause: RefusalCause, val text: String)

    /** The cause of a refusal by a bound check: never a hook or a capability of the action. */
    private fun boundCauseOf(result: PreflightResult?): RefusalCause = when (result) {
        is PreflightResult.Refused -> RefusalCause.ofBoundCheck(result.reason)
        PreflightResult.Unsupported -> RefusalCause.UNSUPPORTED
        PreflightResult.Ready, null -> RefusalCause.CHECK_ERROR
    }

    /** The cause of a refusal by the preflight of the action itself. */
    private fun causeOf(result: PreflightResult?, action: ActionPlugin): RefusalCause = when (result) {
        // A phone that is not ready passes: the next pass tries again, it is no missing capability.
        is PreflightResult.Refused ->
            if (PhoneReadiness.isRefusal(result.reason, result.detail)) {
                RefusalCause.NOT_READY
            } else {
                RefusalCause.of(result.reason, action is HookDependentAction)
            }
        PreflightResult.Unsupported -> RefusalCause.UNSUPPORTED
        PreflightResult.Ready, null -> RefusalCause.CHECK_ERROR
    }

    /** The check just before apply: the value did not move since the plan. */
    private suspend fun lastChecks(txn: Txn): Refusal? {
        val now = read("observe", txn) { txn.action.observe(txn.plan.target) }
        // With no old value to compare, an unreadable value is the expected case: the change applies.
        if (txn.plan.previousUnknown) return null
        // A value that cannot be read now does not stop the change: the plan holds the value read when it
        // was made, and the write carries it as the expected previous value.
        if (now == null || now.target != txn.plan.target || !now.known) return null
        if (!expectsBefore(txn.plan, now)) {
            return Refusal(RefusalCause.VALUE_MOVED, "$PREV_CHECK: the value changed before apply.")
        }
        return null
    }

    private fun refusalText(name: String, result: PreflightResult?): String? = when (result) {
        PreflightResult.Ready -> null
        null -> "$name: error: the check failed or did not answer."
        PreflightResult.Unsupported -> "$name: unsupported"
        is PreflightResult.Refused -> "$name: ${result.reason.name.lowercase()}: ${result.detail}"
    }

    // ---------------------------------------------------------------------------------------------
    // Journal

    /** One try: a refused transaction ID is a failed begin, not a reason to try another ID. */
    private suspend fun begin(plan: Plan, facts: ActionFacts, trigger: String, firstId: TxnId): JournalRecord? {
        val wallMs = clock.wallMs()
        val record = try {
            JournalRecord(
                // The ID that the checks saw.
                txnId = firstId,
                featureId = facts.featureId,
                actionId = facts.actionId,
                mechanism = plan.mechanism,
                target = EnforcementEvents.targetText(plan.target),
                sim = plan.target.sim,
                prevValue = plan.previousValue,
                prevAbsent = plan.previousAbsent,
                newValue = plan.newValue,
                state = JournalState.BEGUN,
                trigger = trigger,
                risky = plan.risky,
                begunMs = wallMs,
            )
        } catch (e: IllegalArgumentException) {
            log.warn("${facts.featureId}: the plan values are not in canonical form.", e)
            return null
        }
        val persisted = try {
            journal.begin(record)
        } catch (e: CancellationException) {
            currentCoroutineContext().ensureActive()
            log.warn("${facts.featureId}: the begin record was cancelled.", e)
            return null
        } catch (e: Exception) {
            log.warn("${facts.featureId}: the begin record failed.", e)
            return null
        }
        if (persisted) return record
        log.warn("${facts.featureId}: the journal refused the transaction ID.")
        return null
    }

    // ---------------------------------------------------------------------------------------------
    // Guarded calls

    /** Runs [body] and turns an escaped exception into a settle, and a second one into "unresolved". */
    private suspend fun guarded(txn: Txn, body: suspend () -> TransactionOutcome): TransactionOutcome = try {
        body()
    } catch (e: Exception) {
        failure(txn, "protocol", e)
        try {
            settle(txn, "error")
        } catch (second: Exception) {
            failure(txn, "settle", second)
            TransactionOutcome.Unresolved(txn.id, "An error stopped the transaction.")
        }
    }

    private suspend fun <T : Any> read(step: String, txn: Txn?, block: suspend () -> T): T? =
        bounded(step, txn, config.readTimeout, block)

    private suspend fun <T : Any> write(step: String, txn: Txn, block: suspend () -> T): T? =
        bounded(step, txn, config.writeTimeout, block)

    private suspend fun <T : Any> bounded(step: String, txn: Txn?, timeout: Duration, block: suspend () -> T): T? {
        val result = try {
            withTimeoutOrNull(timeout) { block() }
        } catch (e: CancellationException) {
            // Before the begin record the caller can cancel. After it, the context is non-cancellable
            // and a cancellation from inside the action counts as a failed call.
            currentCoroutineContext().ensureActive()
            warn(step, txn, e)
            return null
        } catch (e: Exception) {
            warn(step, txn, e)
            return null
        }
        if (result == null) warn(step, txn, null)
        return result
    }

    /** Runs one journal write. Returns false when it failed or the journal refused it. */
    private suspend fun persist(step: String, txn: Txn?, block: suspend () -> Boolean): Boolean =
        storeValue(step, txn, block) ?: false

    private suspend fun <T : Any> storeValue(step: String, txn: Txn?, block: suspend () -> T): T? = try {
        block()
    } catch (e: CancellationException) {
        currentCoroutineContext().ensureActive()
        warn("journal $step", txn, e)
        null
    } catch (e: Exception) {
        warn("journal $step", txn, e)
        null
    }

    /** True when a bound check says that a part that every change needs is down now (the bridge link). */
    private fun systemDown(): Boolean = boundChecks.any { check ->
        try {
            check.systemDown
        } catch (@Suppress("TooGenericExceptionCaught") e: Exception) {
            log.warn("check ${check.name}: the link state cannot be read.", e)
            false
        }
    }

    private fun warn(step: String, txn: Txn?, error: Throwable?) {
        val who = txn?.label ?: "enforcement"
        log.warn(if (error == null) "$who: $step did not answer in time." else "$who: $step failed.", error)
    }

    private fun failure(txn: Txn, step: String, error: Throwable) {
        log.warn("${txn.label}: an error at $step. The transaction is settled from the observed value.", error)
    }

    private fun publish(phase: Phase, txn: Txn) {
        try {
            val wallMs = clock.wallMs()
            val event = EnforcementEvents.step(
                phase,
                txn.id,
                txn.facts,
                txn.plan.target,
                seq.next(wallMs),
                clock.elapsedNs(),
                wallMs,
            )
            bus.tryPublish(event)
            // A radio change of one SIM can drop the other SIM too: the drop detectors of every SIM hear it.
            if (EnforcementEvents.affectsAllSims(txn.plan.mechanism, txn.plan.target)) {
                bus.tryPublish(EnforcementEvents.deviceWide(event, seq.next(wallMs)))
            }
        } catch (e: Exception) {
            log.warn("${txn.label}: the step event was not published.", e)
        }
    }

    private fun lockFor(action: ActionPlugin, target: Target): Mutex = targetLocks.mutexFor(action, target)

    private fun isNewValue(txn: Txn, state: ActualState): Boolean =
        state.known && !state.absent && state.value == txn.plan.newValue

    private fun planOf(record: JournalRecord): Plan? {
        val newValue = record.newValue ?: return null
        return try {
            Plan(
                target = Target(record.featureId, record.sim ?: SimSlot.DEVICE),
                previousValue = record.prevValue,
                previousAbsent = record.prevAbsent,
                newValue = newValue,
                mechanism = record.mechanism,
                risky = record.risky,
                previousUnknown = record.prevValue == null && !record.prevAbsent,
            )
        } catch (e: IllegalArgumentException) {
            log.warn("txn ${record.txnId.toText()}: the record has no valid plan.", e)
            null
        }
    }

    private fun actualText(state: ActualState): String {
        val value = state.value
        return when {
            state.absent -> "absent"
            value == null -> "unknown"
            value.length <= MAX_VALUE_TEXT -> value
            else -> value.take(MAX_VALUE_TEXT) + "..."
        }
    }

    private fun bounded(text: String): String = if (text.length <= MAX_REASON) text else text.take(MAX_REASON)

    /** One transaction in flight. */
    private class Txn(
        val record: JournalRecord,
        val plan: Plan,
        val action: ActionPlugin,
        val facts: ActionFacts,
    ) {
        val id: TxnId get() = record.txnId

        /**
         * True when the old value was not saved: a journal record with no previous value that is
         * not marked absent, or an apply that reported it.
         */
        var oldValueNotSaved: Boolean = record.prevValue == null && !record.prevAbsent
        val label: String get() = "txn ${record.txnId.toText()} ${facts.featureId}"
    }

    companion object {
        /**
         * True when [actual] is the state that [plan] expects before its change. Besides
         * [Plan.expects], it accepts a clean-up plan: an action that still keeps state from an
         * earlier change (saved values, a recorded mode) after the setting went back to off plans a
         * change to off with no item before ("previous absent"), so its revert goes back to off.
         * The setting already holds that value, so it does not read as absent.
         */
        fun expectsBefore(plan: Plan, actual: ActualState): Boolean =
            plan.expects(actual) ||
                (
                    plan.previousAbsent && actual.target == plan.target && actual.known && !actual.absent &&
                        actual.value == plan.newValue
                    )

        /** The reason key of a transaction that a crash left open. */
        const val INTERRUPTED: String = "interrupted"

        /** The reason key of a read-back that does not show the new value. */
        const val READBACK_MISMATCH: String = "readback_mismatch"

        /** The name of the action's own preflight in abort reasons. */
        const val ACTION_CHECK: String = "action_preflight"

        /** The name of the expected-previous check in abort reasons. */
        const val PREV_CHECK: String = "expected_previous"

        private const val NOTICE_BUFFER: Int = 32
        private const val MAX_REASON: Int = 240
        private const val MAX_VALUE_TEXT: Int = 64
    }
}
