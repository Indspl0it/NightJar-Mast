package dev.nightjar.mast.policy.reconcile.diff

import dev.nightjar.mast.core.api.action.ActionPlugin
import dev.nightjar.mast.core.api.action.ActualState
import dev.nightjar.mast.core.api.action.CanonicalValue
import dev.nightjar.mast.core.api.action.DesiredState
import dev.nightjar.mast.core.api.action.PlanOutcome
import dev.nightjar.mast.core.api.action.PreflightResult
import dev.nightjar.mast.core.api.action.Target
import dev.nightjar.mast.core.api.event.EventBus
import dev.nightjar.mast.core.api.model.entity.JournalRecord
import dev.nightjar.mast.core.api.model.policy.DesiredStateEntry
import dev.nightjar.mast.core.api.model.policy.JournalState
import dev.nightjar.mast.core.api.read.SourceState
import dev.nightjar.mast.core.api.security.NjLog
import dev.nightjar.mast.core.api.service.control.CallContext
import dev.nightjar.mast.core.api.service.control.DriftCause
import dev.nightjar.mast.core.api.service.control.DriftReport
import dev.nightjar.mast.core.api.service.detection.HealthRegistry
import dev.nightjar.mast.core.api.service.detection.PipelineHealth
import dev.nightjar.mast.core.api.store.JournalStore
import dev.nightjar.mast.core.api.store.PolicyStateStore
import dev.nightjar.mast.dal.api.plugin.SimSlot
import dev.nightjar.mast.dal.api.plugin.TxnId
import dev.nightjar.mast.policy.merge.PolicyClock
import dev.nightjar.mast.policy.merge.WallSeq
import dev.nightjar.mast.policy.reconcile.schedule.ReconcileRunner
import dev.nightjar.mast.policy.reconcile.schedule.TriggerCause
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import nightjar.contract.v1.Confidence
import nightjar.contract.v1.EnforcementEvent
import nightjar.contract.v1.NormalizedEvent
import nightjar.contract.v1.Source
import java.util.concurrent.ConcurrentHashMap
import javax.inject.Inject

/** Why the reconciler did not plan a change for one action. */
enum class SkipReason(val key: String) {
    /** The policy has no desired value for the feature on this SIM. */
    NO_DESIRED("no_desired"),

    /** The action does not take the desired value. */
    NOT_ENCODED("not_encoded"),

    /**
     * The policy resolved the feature to unavailable (a capability that does not work, or an
     * install level that the phone does not have). [RunReport.unavailable] holds the reason.
     */
    UNAVAILABLE("unavailable"),

    /** The drift ledger holds the feature until the user changes it. */
    DRIFT_HOLD("drift_hold"),

    /** The protection is paused (restore everything), or its paused state could not be read. */
    PAUSED("paused"),

    /** The action's preflight refused the change. */
    PREFLIGHT("preflight"),

    /**
     * The enforcement runtime refused the change before it wrote anything (a hook that is not
     * linked, a loop guard, a missing capability). The feature shows the reason in
     * [RunReport.unavailable]. The reconciler asks again only when an event that can clear the cause
     * arrives (see [RefusalMemo]).
     */
    REFUSED("refused"),

    /** An action call failed or timed out. */
    ERROR("error"),
}

/**
 * What one reconcile pass read from the journal for its SIM.
 *
 * @property newest the newest record of each action, by action ID.
 * @property open the actions with an open change: a committed change that no revert closed, or a
 *   failed change that wrote something. A switch-off reverts them.
 * @property unsaved the actions of [open] whose oldest open change has no saved previous value:
 *   the journal revert cannot put the stock value back for them.
 * @property read false when the journal could not be read: then nothing is known.
 */
internal data class JournalView(
    val newest: Map<String, JournalRecord>,
    val open: Set<String>,
    val read: Boolean,
    val unsaved: Set<String> = emptySet(),
)

/** One change that waits for the end of a call: [featureId] on [sim]. */
data class CallHold(val featureId: String, val sim: SimSlot)

/**
 * The result of one reconcile run for one SIM.
 *
 * @property observed the actions whose value was read.
 * @property executed the results of the changes handed to the enforcement runtime, by action ID.
 * @property skipped the actions that needed a change but were not handed over, with the reason.
 * @property drifts the drift events found in this run.
 * @property unhandled the protective features that the policy wants on this SIM but that no
 *   bound action applies, sorted. Nothing changes the phone for them.
 * @property unavailable for each action skipped as [SkipReason.UNAVAILABLE], why the policy
 *   resolved its feature to unavailable, for example `install_level:L2` or `ctl.nv.write:unavailable`.
 *   For an action skipped as [SkipReason.REFUSED] or [SkipReason.PREFLIGHT] it holds the refusal text.
 * @property userChange true when a change of the user (a level, a shield or a Lockdown change) was
 *   still unapplied for this SIM when the pass ran.
 * @property freshRefusals the refusals that this pass made, by action ID, with the typed cause. A
 *   refusal that an earlier pass stored is not in it: it says nothing about this pass.
 */
data class RunReport(
    val sim: SimSlot,
    val observed: List<String>,
    val executed: Map<String, ExecutionResult>,
    val skipped: Map<String, SkipReason>,
    val drifts: List<DriftEvent>,
    val unhandled: List<String> = emptyList(),
    val unavailable: Map<String, String> = emptyMap(),
    val userChange: Boolean = false,
    val freshRefusals: Map<String, RefusalCause> = emptyMap(),
)

/**
 * The reconciler: for one SIM it reads the current value of every registered action, compares it
 * with the desired state, and hands each needed change to the enforcement runtime.
 *
 * - When desired equals actual for every action, it hands over nothing and writes nothing.
 * - Drift: a setting whose value is not the value of its last committed (or reverted) journal
 *   transaction, and not the desired value either, changed without NightJar. The reconciler
 *   publishes an info enforcement event of phase drift for that transaction and plans the change
 *   again only when the action's preflight passes.
 * - A drift puts the value back. When the phone resets the same feature a second time in a row, the
 *   [DriftLedger] holds it and the reconciler stops applying it (no timer, a count only).
 * - A drift that NightJar or a restart caused does not count towards that hold ([DriftExemption]):
 *   the value of a transaction that was the newest one when a pass for a modem restart, a SIM load
 *   ([TriggerCause.PHONE_READY]), a SIM change, a radio power-on, a phone update or an app start ran
 *   ([RESET_CAUSES]), and a value that the action must change because a condition of its own
 *   changed ([isOwnCondition]). Such a drift is put back like any other. A write of a reset pass is
 *   exposed to the same reset, because it can land before the phone loads the SIM. A transaction stays exposed
 *   to the restart until a [TriggerCause.PHONE_READY] pass finds its value in place, so a later reset
 *   by the phone counts again. The exposure is kept in memory only: an app start is itself a reset
 *   cause, so it needs no store.
 * - A feature that the [DriftLedger] holds is not applied again until the user changes it. A change
 *   of the user ends the hold at once and applies.
 * - A current value that cannot be read does not stop a change: the runtime applies it without an
 *   old value and tells the user that the old value was not saved.
 * - While the protection is paused ([paused], after restore everything), it hands over no
 *   automatic change, so nothing that was put back to stock is applied again. A change of the
 *   user is never paused.
 * - A call never holds a change: every change runs at once.
 * - A protective feature that the policy wants (any value but off or suggest) and that no bound
 *   action serves is never dropped silently: the reconciler logs it once and reports the health
 *   component [HEALTH_ACTIONS_COMPONENT] as degraded while one exists ([RunReport.unhandled]).
 *   [isEnforcement] tells the protective features from the detectors, which have no action.
 *

 * It never writes itself: [PlanExecutor] runs each change through the journalled enforcement
 * runtime, which runs every check again. The scheduler calls [run] once at a time per SIM.
 */
class DiffReconciler @Inject constructor(
    actions: Set<@JvmSuppressWildcards ActionPlugin>,
    private val policy: PolicyStateStore,
    private val journal: JournalStore,
    private val encoder: DesiredEncoder,
    private val executor: PlanExecutor,
    private val ledger: DriftLedger,
    private val health: HealthRegistry,
    private val bus: EventBus,
    private val clock: PolicyClock,
    private val paused: suspend () -> Boolean = { false },
    private val isEnforcement: suspend (featureId: String) -> Boolean = { true },
    private val userChanges: UserChangeLedger = UserChangeLedger(),
    private val isHookDependent: (ActionPlugin) -> Boolean = { false },
    private val dispatcher: CoroutineDispatcher = Dispatchers.Default,
    private val isOwnCondition: suspend (action: ActionPlugin, target: Target) -> Boolean = { _, _ -> false },
    private val restartRequired: suspend () -> Set<String> = { emptySet() },
) : ReconcileRunner {
    private val actions: List<ActionPlugin> = usable(actions)
    private val servedFeatures: Set<String> = this.actions.mapTo(HashSet()) { it.featureId }
    private val warnedUnhandled = ConcurrentHashMap.newKeySet<String>()
    private val unhandledBySim = ConcurrentHashMap<SimSlot, List<String>>()
    private val seq = WallSeq(WallSeq.DRIFT_OFFSET)
    private val refusals = RefusalMemo()

    /**
     * For each SIM, the journal transactions whose values a reset may have changed: the newest
     * transaction of each action when a pass with a [RESET_CAUSES] cause ran. The scheduler runs one
     * pass at a time per SIM, so each entry has one writer; the map is concurrent for the SIMs.
     */
    private val resetExposed = ConcurrentHashMap<SimSlot, Set<Long>>()

    /** The drift that was logged last as not counted, by feature and SIM: one log line per transaction. */
    private val loggedExempt = ConcurrentHashMap<DriftKey, Long>()

    /**
     * The features that wait for a cause to clear, with the cause. The app shows it on the feature
     * row. It emits at each change, so nothing polls.
     */
    val heldFeatures: Flow<Map<String, RefusalCause>> = refusals.held

    /** For each SIM, the capabilities that the features skipped as unavailable in its newest pass wait for. */
    private val unavailableWaits = ConcurrentHashMap<SimSlot, Set<String>>()
    private val callHeldState = MutableStateFlow<Set<CallHold>>(emptySet())

    /**
     * The changes that the single call check of the apply path skipped, one entry for each feature
     * and SIM. A skip writes nothing to the journal, so this is the only record of the wait. An entry
     * ends at the next pass that finds the feature applied, wanted no more, or refused for another
     * cause. The reconcile pass after the call ends reads every feature again, so it clears the
     * entries that the call-ended pass applies. It emits at each change, so nothing polls.
     */
    val callHeld: StateFlow<Set<CallHold>> = callHeldState.asStateFlow()

    /**
     * Replaces the call holds of [sim] with [held], the features of this pass that the call check
     * skipped. A feature can have more than one action, so the set is built for the whole pass and
     * written once: a later action of the same feature that did not reach the call check cannot clear
     * the hold of an earlier one.
     */
    private fun setCallHeld(sim: SimSlot, held: Set<String>) {
        callHeldState.update { old ->
            val next = old.filterTo(HashSet()) { it.sim != sim }
            held.mapTo(next) { CallHold(it, sim) }
            if (next == old) old else next
        }
    }

    /**
     * Ends the call holds of every SIM that is not in [present]. A removed SIM gets no more passes,
     * so its holds would stay. The SIM change event calls this; holds of the device stay.
     */
    fun retainCallHolds(present: Set<SimSlot>) {
        callHeldState.update { old ->
            val next = old.filterTo(HashSet()) { it.sim.isDevice || it.sim in present }
            if (next.size == old.size) old else next
        }
    }

    private val driftFlow = MutableSharedFlow<DriftEvent>(
        extraBufferCapacity = DRIFT_BUFFER,
        onBufferOverflow = BufferOverflow.DROP_OLDEST,
    )

    @Volatile
    private var reportedHolds: Int? = null

    @Volatile
    private var reportedUnhandled: Set<String>? = null

    @Volatile
    private var reportedPausedUnreadable: Boolean? = null

    /** The drift events, as they are found. */
    val drifts: SharedFlow<DriftEvent> = driftFlow.asSharedFlow()

    override suspend fun run(sim: SimSlot, causes: Set<TriggerCause>) {
        reconcile(sim, causes)
    }

    /**
     * The capabilities that a skipped or held feature waits for: the capabilities of the actions of the features
     * that a standing refusal holds until a capability change, and of the features that the newest pass of a SIM
     * skipped as unavailable, with the capability that the policy named. A change of another capability cannot
     * change the outcome of a pass, so it needs none. It only reads memory.
     */
    fun capabilitiesWaitedFor(): Set<String> {
        val held = refusals.snapshot()
            .filterValues { TriggerCause.CAPABILITY_CHANGED in it.cause.clearedBy }
            .keys.mapTo(HashSet()) { it.first }
        val out = HashSet<String>()
        for (action in actions) if (action.featureId in held) action.meta.requires.mapTo(out) { it.value }
        for (waits in unavailableWaits.values) out += waits
        out.remove("")
        return out
    }

    /** Runs one reconcile pass for [sim] and returns what it did. It never throws, except for cancellation. */
    suspend fun reconcile(sim: SimSlot, causes: Set<TriggerCause>): RunReport {
        val passStart = userChanges.beginPass()
        ledger.load()
        val desired = desiredFor(sim)
        val journalView = journalView(sim)
        val resetPass = causes.any { it in RESET_CAUSES }
        val exposed = exposeToReset(sim, journalView, resetPass)
        val observed = ArrayList<String>()
        val executed = LinkedHashMap<String, ExecutionResult>()
        val skipped = LinkedHashMap<String, SkipReason>()
        val unavailable = LinkedHashMap<String, String>()
        val fresh = LinkedHashMap<String, RefusalCause>()
        val drifts = ArrayList<DriftEvent>()
        val callSkips = HashSet<String>()
        // True when this pass carried a change of the user: a mark of the user ledger is set for a feature of the SIM.
        var userChange = false
        val waits = HashSet<String>()
        for (action in actions) {
            val id = action.meta.id
            val target = Target(action.featureId, sim)
            if (userChanges.isUserChange(action.featureId, sim)) userChange = true
            val actual = observe(action, target)
            // The paused state is read for each action, not once for the pass: a restore that
            // pauses the protection in the middle of a pass stops the changes that follow.
            val paused = pausedNow()
            observed += id
            val entry = desired[action.featureId]
            val canonical = entry?.let { encode(action, it) }
            val record = journalView.newest[id]
            if (record != null && actual.known) {
                drift(action, record, target, actual, canonical, causes, exposed)?.let { event ->
                    drifts += event
                    holdIfModemRestores(action, target, record, event, canonical)
                }
            }
            val reason = decide(action, target, actual, entry, canonical, paused, causes, journalView, executed, fresh)
            if (reason != null) skipped[id] = reason
            val result = executed[id]
            if (result is ExecutionResult.NotStarted && result.reason == CallContext.NO_CHANGE_DURING_CALL) callSkips += action.featureId
            if (reason == SkipReason.UNAVAILABLE && entry != null) {
                unavailable[id] = entry.value.removePrefix(UNAVAILABLE_PREFIX)
                waits += action.meta.requires.map { it.value }
                waits += entry.value.removePrefix(UNAVAILABLE_PREFIX).substringBefore(':')
            } else if (reason == SkipReason.REFUSED || reason == SkipReason.PREFLIGHT) {
                refusals.reasonOf(action.featureId, sim)?.let { unavailable[id] = it }
            }
        }
        // A write of a reset pass can land before the phone has loaded the SIM again, and the load
        // can reset it once more: its transaction is exposed to the same reset.
        if (resetPass && executed.isNotEmpty()) exposeNewWrites(sim, journalView, exposed)
        resetExposed[sim] = exposed.toSet()
        unavailableWaits[sim] = waits
        userChanges.endPass(sim, passStart)
        setCallHeld(sim, callSkips)
        reportHolds()
        val unhandled = unhandled(desired)
        reportUnhandled(sim, unhandled)
        return RunReport(sim, observed, executed, skipped, drifts, unhandled, unavailable, userChange, fresh)
    }

    /**
     * The features of [desired] that need an action but have none: the value is not off or
     * suggest, no bound action serves the feature, and it is a protective feature.
     */
    private suspend fun unhandled(desired: Map<String, DesiredStateEntry>): List<String> {
        val out = ArrayList<String>()
        for (entry in desired.values) {
            if (entry.featureId in servedFeatures || entry.value in NO_ACTION_VALUES) continue
            val enforcement = try {
                isEnforcement(entry.featureId)
            } catch (e: CancellationException) {
                throw e
            } catch (@Suppress("TooGenericExceptionCaught") e: Exception) {
                NjLog.w(TAG, "The feature kind of ${entry.featureId} cannot be read.", e)
                true
            }
            if (enforcement) out += entry.featureId
        }
        return out.sorted()
    }

    /** Logs each new unhandled feature once and reports the health of all SIMs when it changes. */
    private fun reportUnhandled(sim: SimSlot, unhandled: List<String>) {
        for (id in unhandled) {
            if (warnedUnhandled.add(id)) {
                NjLog.w(TAG, "The policy wants the feature $id, but no action applies it. Nothing changes for it.")
            }
        }
        unhandledBySim[sim] = unhandled
        val all = unhandledBySim.values.flatten().toSortedSet()
        if (all == reportedUnhandled) return
        reportedUnhandled = all
        val state = if (all.isEmpty()) {
            PipelineHealth(SourceState.LIVE)
        } else {
            // No action on this phone applies the feature: a limit of the phone, not a fault.
            PipelineHealth(SourceState.NOT_AVAILABLE, HEALTH_NO_ACTION)
        }
        try {
            health.report(HEALTH_ACTIONS_COMPONENT, state)
        } catch (e: CancellationException) {
            throw e
        } catch (@Suppress("TooGenericExceptionCaught") e: Exception) {
            NjLog.w(TAG, "The action health cannot be reported.", e)
        }
    }

    /**
     * Plans the change of one action and hands it over. Returns the reason when it hands over
     * nothing although a change may be needed; null when no change is needed or it was handed over.
     */
    @Suppress("LongParameterList", "ReturnCount")
    private suspend fun decide(
        action: ActionPlugin,
        target: Target,
        actual: ActualState,
        entry: DesiredStateEntry?,
        canonical: String?,
        paused: Boolean,
        causes: Set<TriggerCause>,
        view: JournalView,
        executed: MutableMap<String, ExecutionResult>,
        fresh: MutableMap<String, RefusalCause>,
    ): SkipReason? {
        if (entry == null) {
            refusals.forget(action.featureId, target.sim)
            userChanges.settle(action.featureId, target.sim)
            return null
        }
        if (canonical == null) {
            // A value that asks for no action (off, or only a suggestion to the user) and that the action has no
            // standing value for, such as a one-shot button action, needs nothing: it is no skip and no noise.
            if (entry.value in NO_ACTION_VALUES) {
                refusals.forget(action.featureId, target.sim)
                userChanges.settle(action.featureId, target.sim)
                return null
            }
            if (entry.value.startsWith(UNAVAILABLE_PREFIX)) {
                if (closeIfBack(action, target, actual, entry, view, executed)) return null
                // The policy cannot apply the feature here: a user change of it has its outcome. A later value of
                // the policy is no change of the user.
                userChanges.settle(action.featureId, target.sim)
                return SkipReason.UNAVAILABLE
            }
            return SkipReason.NOT_ENCODED
        }
        if (entry.value == OFF_VALUE) {
            return decideOff(action, target, actual, entry, canonical, paused, view, executed)
        }
        if (actual.known && actual.value == canonical) {
            refusals.forget(action.featureId, target.sim)
            userChanges.settle(action.featureId, target.sim)
            return null
        }
        // The user's own change is never held, paused or slowed: it ends a hold and applies.
        val userChange = userChanges.isUserChange(action.featureId, target.sim)
        if (ledger.isHeld(action.featureId, target.sim)) {
            if (!userChange) return SkipReason.DRIFT_HOLD
            ledger.release(action.featureId, target.sim)
        }
        if (paused && !userChange) return SkipReason.PAUSED
        // A refusal that no event has cleared is not asked again: the same cause gives the same answer.
        refusals.blocking(action.featureId, target.sim, canonical, causes)?.let { held ->
            // The user's change was tried and refused, and the refusal is shown: it has its outcome. A tap of the
            // user clears the refusal (cause USER), so it never reaches this line.
            userChanges.settle(action.featureId, target.sim)
            return held.skip
        }
        val desired = DesiredState(target, canonical, entry.source)
        // A current value that cannot be read does not stop the change. The runtime reads the value
        // again, plans without an old value, applies, and tells the user that the old value was not
        // saved. The same holds when the action cannot plan from the value it was given.
        val plan = if (actual.known) {
            when (val outcome = call { action.plan(desired, actual) }) {
                null -> return SkipReason.ERROR
                PlanOutcome.NoChange -> return null
                PlanOutcome.Unknown -> null
                is PlanOutcome.Change -> outcome.plan
            }
        } else {
            null
        }
        if (plan != null) when (val check = call { action.preflight(plan) }) {
            PreflightResult.Ready -> Unit
            null -> return SkipReason.ERROR
            else -> {
                val (cause, text) = when (check) {
                    is PreflightResult.Refused ->
                        RefusalCause.of(check.reason, isHookDependent(action)) to "${check.reason.name.lowercase()}: ${check.detail}"
                    else -> RefusalCause.UNSUPPORTED to "unsupported"
                }
                refusals.remember(action.featureId, target.sim, canonical, cause, text, SkipReason.PREFLIGHT)
                fresh[action.meta.id] = cause
                return SkipReason.PREFLIGHT
            }
        }
        val result = try {
            // The flag is per feature: a user change in a pass with automatic causes stays a user change.
            val own = if (userChange) {
                UserChangeLedger.USER_TRIGGER
            } else {
                sourceTrigger(entry.source)
            }
            executor.execute(action, desired, own)
        } catch (e: CancellationException) {
            throw e
        } catch (@Suppress("TooGenericExceptionCaught") e: Exception) {
            NjLog.w(TAG, "The enforcement runtime failed for ${action.meta.id}.", e)
            ExecutionResult.NotStarted("error")
        }
        executed[action.meta.id] = result
        logWrite(action, target.sim, false, actual, canonical, plan?.mechanism, result)
        when {
            result is ExecutionResult.Aborted -> {
                refusals.remember(action.featureId, target.sim, canonical, result.cause, result.reason, SkipReason.REFUSED)
                fresh[action.meta.id] = result.cause
                // A standing refusal is the outcome of the user's change. A cause that is not standing runs again on
                // the next pass, still as the user's change.
                if (result.cause.standing) userChanges.settle(action.featureId, target.sim)
            }
            result is ExecutionResult.Committed || result is ExecutionResult.CommittedOldValueNotSaved ||
                result is ExecutionResult.NoChange -> {
                refusals.forget(action.featureId, target.sim)
                userChanges.settle(action.featureId, target.sim)
            }
        }
        if (result is ExecutionResult.Failed) {
            val report = DriftReport(target, canonical, actual, DriftCause.APPLY_FAILED, clock.wallMs())
            emitDrift(report, emptySet(), recurrences = 0, held = false)
        }
        return null
    }

    /**
     * A feature that the policy wants off: NightJar puts back what it changed, and changes nothing
     * else. A level that does not want a feature (Detect wants none) therefore reverts every change
     * that the level before it made.
     *
     * - The setting has an open NightJar change in the journal: the executor reverts it through the
     *   journal to the stock value saved before the first open change. This runs also when the
     *   current value already looks like the off value, so the journal closes the change and no
     *   screen lists it as applied.
     * - The value already reads off, but the action still keeps state from its change (saved
     *   values, a recorded mode, held settings, for example after a modem restart put the stock
     *   value back): the action's plan asks for a change, and that change runs first, so the action
     *   clears its state. An open chain from before is then reverted in the same pass, with the
     *   clean-up record in it. A clean-up record alone is closed by the next pass.
     * - An open change whose stock value was not saved cannot be reverted: while the setting does not
     *   read off, the off value is written as a normal change, the only value NightJar can put back.
     * - No open change and no state left: nothing is written, whatever the current value is. The
     *   stock value of the phone is not NightJar's to change.
     * - The journal could not be read: the open changes are not known. A setting that differs from
     *   the off value goes to the executor, which reads the journal itself and writes nothing when
     *   no change is open.
     *
     * A drift hold and a pause hold the revert like any automatic change; a change of the user ends
     * them. A revert has no preflight: it moves the setting back to a value that it had before.
     */
    @Suppress("LongParameterList", "ReturnCount", "CyclomaticComplexMethod")
    private suspend fun decideOff(
        action: ActionPlugin,
        target: Target,
        actual: ActualState,
        entry: DesiredStateEntry,
        canonical: String,
        paused: Boolean,
        view: JournalView,
        executed: MutableMap<String, ExecutionResult>,
    ): SkipReason? {
        val id = action.meta.id
        val desired = DesiredState(target, canonical, entry.source)
        val readsOff = actual.known && actual.value == canonical
        val open = if (view.read) id in view.open else !readsOff
        val revertible = open && !(view.read && id in view.unsaved)
        val forwardOff = open && !revertible && !readsOff
        val leftover = readsOff && call { action.plan(desired, actual) } is PlanOutcome.Change
        if (!revertible && !forwardOff && !leftover) {
            refusals.forget(action.featureId, target.sim)
            userChanges.settle(action.featureId, target.sim)
            return null
        }
        val userChange = userChanges.isUserChange(action.featureId, target.sim)
        if (ledger.isHeld(action.featureId, target.sim)) {
            if (!userChange) return SkipReason.DRIFT_HOLD
            ledger.release(action.featureId, target.sim)
        }
        if (paused && !userChange) return SkipReason.PAUSED
        val own = if (userChange) UserChangeLedger.USER_TRIGGER else sourceTrigger(entry.source)
        // The forward change runs first: a leftover clean-up then joins the chain that the revert closes.
        val forward = if (leftover || forwardOff) {
            guarded("change") { executor.execute(action, desired, own) }.also {
                logWrite(action, target.sim, true, actual, canonical, null, it)
            }
        } else {
            null
        }
        val revert = if (revertible) {
            guarded("journal revert") { executor.executeToStock(action, desired, own) }.also {
                logWrite(action, target.sim, true, actual, canonical, JOURNAL_REVERT, it)
            }
        } else {
            null
        }
        // A failure of either step is the result of the feature; otherwise the revert speaks for it.
        val result = listOfNotNull(forward, revert).firstOrNull { !it.isDone() } ?: revert ?: forward ?: return null
        executed[id] = result
        if (result.isDone()) {
            refusals.forget(action.featureId, target.sim)
            userChanges.settle(action.featureId, target.sim)
        } else if (result is ExecutionResult.Failed) {
            val report = DriftReport(target, canonical, actual, DriftCause.APPLY_FAILED, clock.wallMs())
            emitDrift(report, emptySet(), recurrences = 0, held = false)
        }
        return null
    }

    /**
     * Closes the open change of a feature that is unavailable now when the setting reads the value from before the
     * change again, for example when the modem put its own value back at its start after an update dropped the
     * feature for this phone. The journal revert finds the old value in place, marks the change reverted and writes
     * nothing. The change then leaves the applied rows and Restore everything. An open change whose value is still
     * in place stays: only the user's Off or Restore everything puts it back. True when the close ran.
     */
    @Suppress("LongParameterList", "ReturnCount")
    private suspend fun closeIfBack(
        action: ActionPlugin,
        target: Target,
        actual: ActualState,
        entry: DesiredStateEntry,
        view: JournalView,
        executed: MutableMap<String, ExecutionResult>,
    ): Boolean {
        val id = action.meta.id
        if (!view.read || id !in view.open || !actual.known) return false
        val record = view.newest[id] ?: return false
        if (record.state != JournalState.COMMITTED || record.revertOf != null) return false
        val previous = record.prevValue
        if (record.prevAbsent || previous == null || actual.value != previous) return false
        val desired = DesiredState(target, previous, entry.source)
        val result = guarded("journal revert") { executor.executeToStock(action, desired, sourceTrigger(entry.source)) }
        logWrite(action, target.sim, true, actual, previous, JOURNAL_REVERT, result)
        executed[id] = result
        return true
    }

    private fun ExecutionResult.isDone(): Boolean =
        this == ExecutionResult.Committed || this == ExecutionResult.CommittedOldValueNotSaved || this == ExecutionResult.NoChange

    /** Runs one executor call. An exception other than a cancellation becomes a result that did not start. */
    private suspend fun guarded(what: String, block: suspend () -> ExecutionResult): ExecutionResult = try {
        block()
    } catch (e: CancellationException) {
        throw e
    } catch (@Suppress("TooGenericExceptionCaught") e: Exception) {
        NjLog.w(TAG, "The $what failed.", e)
        ExecutionResult.NotStarted("error")
    }

    /**
     * One log line for each write that went to the runtime: the feature, the SIM, the old and the new
     * feature value, the mechanism and the result. A feature value is a setting code, never an identifier.
     */
    private fun logWrite(
        action: ActionPlugin,
        sim: SimSlot,
        revert: Boolean,
        actual: ActualState,
        canonical: String,
        mechanism: String?,
        result: ExecutionResult,
    ) {
        val text = when (result) {
            ExecutionResult.Committed, ExecutionResult.CommittedOldValueNotSaved -> "applied"
            ExecutionResult.NoChange -> "applied"
            is ExecutionResult.NotStarted ->
                if (result.reason == CallContext.NO_CHANGE_DURING_CALL) "skipped:call" else "refused:${result.reason}"
            is ExecutionResult.Aborted -> "refused:${result.reason}"
            is ExecutionResult.Failed -> "failed:${result.reason}"
            is ExecutionResult.Reverted -> "failed:reverted:${result.reason}"
        }
        val old = if (actual.known) actual.value ?: "absent" else "unknown"
        val verb = if (revert) "revert" else "apply"
        NjLog.i(POLICY_TAG, "$verb ${action.featureId} sim=${sim.index}: $old to $canonical via ${mechanism ?: "unknown"} result=$text")
    }

    /**
     * The transactions of [sim] that a reset may have changed, for this pass. A pass with a
     * [RESET_CAUSES] cause exposes the newest transaction of every action. Otherwise the transactions
     * exposed before stay exposed while they are still the newest; a newer transaction replaces one,
     * so the set stays as small as the action list. A journal that cannot be read keeps the set.
     */
    private fun exposeToReset(sim: SimSlot, view: JournalView, resetPass: Boolean): MutableSet<Long> {
        val before = resetExposed[sim].orEmpty()
        if (!view.read) return before.toHashSet()
        val newest = view.newest.values.mapTo(HashSet()) { it.txnId.value }
        if (resetPass) return newest
        newest.retainAll(before)
        return newest
    }

    /**
     * Adds to [exposed] the transactions that this reset pass wrote: the newest transactions of
     * [sim] now that were not the newest ones in [before], the view at the start of the pass.
     */
    private suspend fun exposeNewWrites(sim: SimSlot, before: JournalView, exposed: MutableSet<Long>) {
        val after = journalView(sim)
        if (!after.read) return
        val old = before.newest.values.mapTo(HashSet()) { it.txnId.value }
        for (record in after.newest.values) {
            if (record.txnId.value !in old) exposed += record.txnId.value
        }
    }

    /**
     * Checks one action for drift. Returns the event when the drift is new or still there.
     *
     * A drift of a transaction in [exposed] (a reset came after it), or one that the action must make
     * itself because its own condition changed, is reported and put back, but it is not counted in
     * the [DriftLedger]. A [TriggerCause.PHONE_READY] pass that finds the value of an exposed
     * transaction in place ends its exposure: the reset is over and the value survived it.
     */
    @Suppress("LongParameterList")
    private suspend fun drift(
        action: ActionPlugin,
        record: JournalRecord,
        target: Target,
        actual: ActualState,
        canonical: String?,
        causes: Set<TriggerCause>,
        exposed: MutableSet<Long>,
    ): DriftEvent? {
        val (expected, expectedAbsent) = when (record.state) {
            JournalState.COMMITTED -> (record.newValue ?: return null) to false
            JournalState.REVERTED -> record.prevValue to record.prevAbsent
            else -> return null
        }
        val matches = if (expectedAbsent) actual.absent else actual.value == expected
        if (matches) {
            if (TriggerCause.PHONE_READY in causes) exposed.remove(record.txnId.value)
            return null
        }
        // A value that is already the desired one is not a drift to act on.
        if (canonical != null && actual.value == canonical) return null
        val report = DriftReport(
            target = target,
            desired = expected ?: ABSENT_TEXT,
            actual = actual,
            cause = DriftCause.EXTERNAL_CHANGE,
            detectedMs = clock.wallMs(),
        )
        val exemption = when {
            record.txnId.value in exposed -> DriftExemption.RESTART
            ownCondition(action, target) -> DriftExemption.OWN_CONDITION
            else -> null
        }
        if (exemption != null) {
            logExempt(target, record, actual, expected, exemption, causes)
            return emitDrift(report, causes, recurrences = 0, held = false, from = record, notCounted = exemption)
        }
        val count = ledger.recordDrift(target.featureId, target.sim, record.txnId, clock.wallMs())
        return emitDrift(report, causes, count.recurrences, count.held, record)
    }

    /**
     * Stops a change that the modem undoes at each start. The feature takes effect only at a modem start, its
     * committed value drifted at a reset (a modem restart, an app start or a SIM load), and the desired value is
     * still the committed one: writing it again asks for a modem restart that puts the modem value back again,
     * a loop. The refusal is reported and not repaired; a tap of the user on the feature tries once more.
     */
    private suspend fun holdIfModemRestores(
        action: ActionPlugin,
        target: Target,
        record: JournalRecord,
        event: DriftEvent,
        canonical: String?,
    ) {
        if (event.notCounted != DriftExemption.RESTART) return
        if (record.state != JournalState.COMMITTED || canonical == null || canonical != record.newValue) return
        if (userChanges.isUserChange(action.featureId, target.sim)) return
        val needsRestart = try {
            action.featureId in restartRequired()
        } catch (e: CancellationException) {
            throw e
        } catch (@Suppress("TooGenericExceptionCaught") e: Exception) {
            NjLog.w(TAG, "The restart-needed features cannot be read.", e)
            false
        }
        if (!needsRestart) return
        if (refusals.reasonOf(action.featureId, target.sim) == MODEM_RESTORES_REASON) return
        refusals.remember(
            action.featureId,
            target.sim,
            canonical,
            RefusalCause.MODEM_RESTORES_VALUE,
            MODEM_RESTORES_REASON,
            SkipReason.REFUSED,
        )
        NjLog.i(
            POLICY_TAG,
            "hold ${target.featureId} sim=${target.sim.index}: the modem put its own value back at start; no new write",
        )
    }

    /**
     * True when the action says that its own condition explains the value. It runs like every action
     * call (dispatcher and timeout); a check that fails or times out counts as false, so the drift
     * counts as it did before.
     */
    private suspend fun ownCondition(action: ActionPlugin, target: Target): Boolean =
        call { isOwnCondition(action, target) } ?: false

    /** One log line for each transaction whose drift does not count, so the lab can see why. */
    @Suppress("LongParameterList")
    private fun logExempt(
        target: Target,
        record: JournalRecord,
        actual: ActualState,
        expected: String?,
        exemption: DriftExemption,
        causes: Set<TriggerCause>,
    ) {
        val key = DriftKey(target.featureId, target.sim)
        if (loggedExempt.put(key, record.txnId.value) == record.txnId.value) return
        val found = actual.value ?: ABSENT_TEXT
        NjLog.i(
            POLICY_TAG,
            "drift ${target.featureId} sim=${target.sim.index}: ${expected ?: ABSENT_TEXT} to $found not counted: " +
                "${exemption.key} causes=${causes.joinToString(",") { it.key }}",
        )
    }

    /**
     * Sends [report] to [drifts]. A drift from the value of the journal record [from] also goes to
     * the bus as an enforcement event of phase drift. That is an info event: analyzers use it as
     * context and it is never an alert. A failed apply has no such record and does not go to the
     * bus, because the runtime already published the failed step of its transaction.
     */
    @Suppress("LongParameterList")
    private suspend fun emitDrift(
        report: DriftReport,
        causes: Set<TriggerCause>,
        recurrences: Int,
        held: Boolean,
        from: JournalRecord? = null,
        notCounted: DriftExemption? = null,
    ): DriftEvent {
        val event = DriftEvent(report, causes, recurrences, held, notCounted)
        driftFlow.tryEmit(event)
        if (from == null) return event
        try {
            bus.publish(listOf(busEvent(event, from)))
        } catch (e: CancellationException) {
            throw e
        } catch (@Suppress("TooGenericExceptionCaught") e: Exception) {
            NjLog.w(TAG, "The drift event cannot be published.", e)
        }
        return event
    }

    private fun busEvent(event: DriftEvent, from: JournalRecord): NormalizedEvent = NormalizedEvent(
        seq = seq.next(event.report.detectedMs),
        ts_elapsed_ns = clock.elapsedNs(),
        sim = event.report.target.sim.index,
        source = Source.SOURCE_APP,
        confidence = Confidence.CONFIDENCE_HIGH,
        backend = BACKEND,
        ts_wall_ms = event.report.detectedMs,
        enforcement_event = EnforcementEvent(
            feature_id = from.featureId,
            action_id = from.actionId,
            txn_id = from.txnId.value,
            phase = EnforcementEvent.Phase.PHASE_DRIFT,
            target = from.target,
        ),
    )

    private fun reportHolds() {
        val count = ledger.holds.value.size
        if (count == reportedHolds) return
        reportedHolds = count
        // A hold means that a setting was changed outside NightJar and NightJar leaves it as it is.
        // That is a normal state of the phone, not a fault, so the policy stays live and the hold is
        // only a limit line.
        val state = if (count == 0) {
            PipelineHealth(SourceState.LIVE)
        } else {
            PipelineHealth(SourceState.LIVE, HEALTH_DRIFT_HOLD)
        }
        try {
            health.report(HEALTH_COMPONENT, state)
        } catch (e: CancellationException) {
            throw e
        } catch (@Suppress("TooGenericExceptionCaught") e: Exception) {
            NjLog.w(TAG, "The drift health cannot be reported.", e)
        }
    }

    private suspend fun observe(action: ActionPlugin, target: Target): ActualState {
        val actual = call { action.observe(target) } ?: return ActualState.unknown(target)
        return if (actual.target == target) actual else ActualState.unknown(target)
    }

    private fun encode(action: ActionPlugin, entry: DesiredStateEntry): String? {
        val value = try {
            encoder.encode(action, entry)
        } catch (e: CancellationException) {
            throw e
        } catch (@Suppress("TooGenericExceptionCaught") e: Exception) {
            NjLog.w(TAG, "The desired value of ${entry.featureId} cannot be converted.", e)
            null
        }
        return value?.takeIf { CanonicalValue.isHexBytes(it) }
    }

    private suspend fun desiredFor(sim: SimSlot): Map<String, DesiredStateEntry> {
        val all = try {
            policy.desired()
        } catch (e: CancellationException) {
            throw e
        } catch (@Suppress("TooGenericExceptionCaught") e: Exception) {
            // Without a desired state nothing is planned; drift checks still run.
            NjLog.w(TAG, "The desired state cannot be read.", e)
            emptyList()
        }
        return all.filter { it.sim == sim }
            .groupBy { it.featureId }
            .mapValues { (_, list) -> list.maxBy { it.computedMs } }
    }

    /**
     * What the journal says about the actions of [sim]: the newest record of each action, for the
     * drift check, and the actions with an open change, for a switch-off. The journal is read page by
     * page to its end: an old open change is never lost behind newer records of other settings.
     */
    private suspend fun journalView(sim: SimSlot): JournalView {
        val wanted = actions.mapTo(HashSet()) { it.meta.id }
        val newest = HashMap<String, JournalRecord>()
        // The oldest open record of each action: the page order is newest first, so the last one seen.
        val oldestOpen = HashMap<String, JournalRecord>()
        try {
            var before: TxnId? = null
            val seen = HashSet<TxnId>()
            while (true) {
                val page = journal.newestFirst(JOURNAL_PAGE, before)
                val fresh = page.filter { seen.add(it.txnId) }
                if (fresh.isEmpty()) break
                for (record in fresh) {
                    if (record.actionId !in wanted) continue
                    if (record.sim == sim) newest.putIfAbsent(record.actionId, record)
                    // The journal revert keys a setting without a SIM to the device lane.
                    if (sameSim(record, sim) && isOpenChange(record)) oldestOpen[record.actionId] = record
                }
                if (page.size < JOURNAL_PAGE) break
                before = page.last().txnId
            }
        } catch (e: CancellationException) {
            throw e
        } catch (@Suppress("TooGenericExceptionCaught") e: Exception) {
            NjLog.w(TAG, "The journal cannot be read. Drift is not checked in this run.", e)
            return JournalView(emptyMap(), emptySet(), read = false)
        }
        val unsaved = oldestOpen.filterValues { it.prevValue == null && !it.prevAbsent }.keys
        return JournalView(newest, oldestOpen.keys, read = true, unsaved = unsaved)
    }

    /** True when [record] belongs to [sim]. A record without a SIM belongs to the device lane. */
    private fun sameSim(record: JournalRecord, sim: SimSlot): Boolean = (record.sim ?: SimSlot.DEVICE) == sim

    /**
     * True when the protection is paused. A read that fails or times out counts as paused, so
     * nothing that restore everything put back is applied again by mistake. The user sees one
     * health line while the state cannot be read, and it clears at the next read that works.
     */
    private suspend fun pausedNow(): Boolean {
        val read = try {
            withTimeoutOrNull(CALL_TIMEOUT_MS) { withContext(dispatcher) { paused() } }
        } catch (e: CancellationException) {
            throw e
        } catch (@Suppress("TooGenericExceptionCaught") e: Exception) {
            NjLog.w(TAG, "The paused state cannot be read. No change runs in this pass.", e)
            null
        }
        reportPausedReadable(readable = read != null)
        return read ?: true
    }

    /** Reports the health of the paused state read when it changes, not on every read. */
    private fun reportPausedReadable(readable: Boolean) {
        val unreadable = !readable
        if (unreadable == reportedPausedUnreadable) return
        reportedPausedUnreadable = unreadable
        val state = if (unreadable) {
            PipelineHealth(SourceState.DEGRADED, HEALTH_PAUSED_UNREADABLE)
        } else {
            PipelineHealth(SourceState.LIVE)
        }
        try {
            health.report(HEALTH_PAUSED_COMPONENT, state)
        } catch (e: CancellationException) {
            throw e
        } catch (@Suppress("TooGenericExceptionCaught") e: Exception) {
            NjLog.w(TAG, "The paused state health cannot be reported.", e)
        }
    }

    /**
     * Runs one action call with a timeout, on the injected dispatcher: a reconcile pass may start
     * on the main thread, and an action call reads files, binder and the bridge. Null when it
     * throws or times out.
     */
    private suspend fun <T : Any> call(block: suspend () -> T): T? = try {
        withTimeoutOrNull(CALL_TIMEOUT_MS) { withContext(dispatcher) { block() } }
    } catch (e: CancellationException) {
        throw e
    } catch (@Suppress("TooGenericExceptionCaught") e: Exception) {
        NjLog.w(TAG, "An action call failed.", e)
        null
    }

    companion object {
        private const val POLICY_TAG: String = "NjPolicy"

        /** The prefix of a desired value that the policy resolved to unavailable. */
        const val UNAVAILABLE_PREFIX: String = "unavailable:"

        /** The health component of the drift holds. */
        const val HEALTH_COMPONENT: String = "policy.reconcile"

        /** The health reason while a feature is held for drift. */
        const val HEALTH_DRIFT_HOLD: String = "policy_reconcile_health_drift_hold"

        /** The health component of the wanted protective features that no action applies. */
        const val HEALTH_ACTIONS_COMPONENT: String = "policy.reconcile.actions"

        /** The health reason while a wanted protective feature has no action. */
        const val HEALTH_NO_ACTION: String = "policy_reconcile_health_no_action"

        /** The health component of the read of the paused state. */
        const val HEALTH_PAUSED_COMPONENT: String = "policy.reconcile.paused"

        /** The health reason while the paused state cannot be read and no change runs. */
        const val HEALTH_PAUSED_UNREADABLE: String = "policy_reconcile_health_paused_unreadable"

        /** The desired value of a feature that is switched off. */
        const val OFF_VALUE: String = "off"

        /** The desired values that need no action: the feature is off, or only suggested to the user. */
        val NO_ACTION_VALUES: Set<String> = setOf(OFF_VALUE, "suggest")

        /** The backend name on the events of the reconciler. */
        const val BACKEND: String = "policy"

        /** The text of an expected or actual value when the setting does not exist. */
        const val ABSENT_TEXT: String = "absent"

        /** Each action call waits at most 10 seconds. */
        const val CALL_TIMEOUT_MS: Long = 10_000L

        /** The reason key of a change that the modem undoes at each start. */
        const val MODEM_RESTORES_REASON: String = "modem_restores_value"

        /** The journal records read per page by the drift check. */
        const val JOURNAL_PAGE: Int = 200

        /**
         * The pass causes after which the phone may have loaded its settings again, so a drift of a
         * transaction that was the newest one at that pass is a reset, not the phone that keeps
         * changing the value back. A modem restart covers both the restart event and the OEM pass
         * some time after it.
         */
        val RESET_CAUSES: Set<TriggerCause> = setOf(
            TriggerCause.BOOT,
            TriggerCause.MODEM_RESTART,
            TriggerCause.PHONE_READY,
            TriggerCause.SIM_CHANGED,
            TriggerCause.RADIO_ON,
            TriggerCause.OTA,
        )

        private const val DRIFT_BUFFER: Int = 64
        private const val TAG: String = "DiffReconciler"

        /**
         * The journal trigger text of a write: `source:` and the source of the desired state entry that
         * wanted it, for example `source:preset`, `source:lockdown` or `source:overlay:place`. A write of
         * the user's own toggle has the trigger `user` instead.
         */
        fun sourceTrigger(source: String): String = "source:$source"

        /** The mechanism text in the log line of a switch-off: it goes through the journal revert. */
        private const val JOURNAL_REVERT: String = "journal_revert"

        /**
         * True when [record] is an open change that a journal revert puts back: committed and not a
         * revert itself, or a forward change that ended failed but wrote a value other than its saved
         * previous value (the same rule as the journal revert uses). A reverted record is marked
         * reverted, so it is never open.
         */
        internal fun isOpenChange(record: JournalRecord): Boolean = when {
            record.revertOf != null -> false
            record.state == JournalState.COMMITTED -> true
            record.state != JournalState.FAILED -> false
            else -> {
                val written = record.readback
                val previousKnown = record.prevAbsent || record.prevValue != null
                written != null && previousKnown && (record.prevAbsent || written != record.prevValue)
            }
        }

        internal fun usable(actions: Set<ActionPlugin>): List<ActionPlugin> {
            val seen = HashSet<String>()
            val out = ArrayList<ActionPlugin>()
            for (action in actions.sortedBy { it.meta.id }) {
                when {
                    action.featureId.isBlank() -> NjLog.w(TAG, "An action without a feature is ignored.")
                    !seen.add(action.meta.id) ->
                        NjLog.w(TAG, "A second action with the ID ${action.meta.id} is ignored.")
                    else -> out += action
                }
            }
            return out
        }
    }
}
