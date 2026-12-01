package dev.nightjar.mast.policy.lockdown.session

import dev.nightjar.mast.core.api.feature.CostImpact
import dev.nightjar.mast.core.api.feature.FeatureDescriptor
import dev.nightjar.mast.core.api.feature.FeatureDescriptorSource
import dev.nightjar.mast.core.api.model.policy.ActiveLockdown
import dev.nightjar.mast.core.api.model.policy.LockdownEnd
import dev.nightjar.mast.core.api.model.policy.PolicyState
import dev.nightjar.mast.core.api.security.NjLog
import dev.nightjar.mast.core.api.service.control.CallContext
import dev.nightjar.mast.dal.api.plugin.SimSlot
import dev.nightjar.mast.policy.merge.MergeInputs
import dev.nightjar.mast.policy.merge.PolicyClock
import dev.nightjar.mast.policy.merge.PolicyMerge
import dev.nightjar.mast.policy.merge.PolicyStateRepository
import dev.nightjar.mast.policy.merge.Resolution
import dev.nightjar.mast.policy.merge.ResolvedFeature
import dev.nightjar.mast.policy.reconcile.diff.ExecutionResult
import dev.nightjar.mast.policy.reconcile.diff.RunReport
import dev.nightjar.mast.policy.reconcile.diff.SkipReason
import dev.nightjar.mast.policy.reconcile.schedule.SimRoster
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.merge
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * The manual Lockdown sessions of every SIM.
 *
 * - A session is the [ActiveLockdown] of the SIM's stored policy state, so it survives a restart
 *   and a reboot. A "1 hour" session ends at its end time, a "Here" session when the phone leaves
 *   the place ([placeExited]), and an "Until I stop" session only on [stop] (the "Restore" button,
 *   or "Restore everything").
 * - [start] and [stop] write the policy state and the desired state of the SIM in one commit: the
 *   merge with Lockdown on (the Lockdown layer is above the user overrides and the overlays, below
 *   the safety holds), or with Lockdown off, which is the previous desired
 *   state. Then one reconcile run applies the change, and its report gives the result of each item.
 * - Start, stop and expiry run one at a time. Each one reads the stored state again inside the
 *   lock, so a stop that comes after the session ended reports [LockdownOutcome.NOT_ACTIVE].
 *
 * @param repository The policy state store.
 * @param port The presets, the merge inputs and the current place.
 * @param descriptors The feature descriptors, for titles, cost texts and action IDs.
 * @param runner Runs one reconcile pass after a change.
 * @param roster The SIM slots. [SimSlot.DEVICE] in the list is ignored.
 * @param clock The wall clock.
 */
class LockdownSessionManager(
    private val repository: PolicyStateRepository,
    private val port: LockdownPolicyPort,
    private val descriptors: FeatureDescriptorSource,
    private val runner: LockdownRunner,
    private val roster: SimRoster,
    private val clock: PolicyClock,
) : LockdownController {
    private val mutex = Mutex()
    private val state = MutableStateFlow<Map<SimSlot, ActiveLockdown>>(emptyMap())

    override val sessions: StateFlow<Map<SimSlot, ActiveLockdown>> = state.asStateFlow()

    /** Reads the stored session of every SIM of the roster. A SIM that cannot be read keeps its current state. */
    suspend fun restore() {
        mutex.withLock {
            var next = state.value
            for (sim in rosterSims()) {
                val lockdown = (loadOrNull(sim) ?: continue).lockdown
                next = if (lockdown != null) next + (sim to lockdown) else next - sim
            }
            state.value = next
        }
    }

    /**
     * Clears the published session of each SIM whose stored state has no Lockdown. The store can
     * change without this manager (restore everything pauses the protection and clears each
     * Lockdown). The stored state is read again under the lock, so a start that is being saved is
     * never cleared by an older store value. A SIM that cannot be read keeps its session. The
     * sessions flow then changes, so the end alarm of a cleared session is cancelled.
     */
    suspend fun clearWhereStoreHasNone() {
        mutex.withLock {
            for (sim in state.value.keys.sortedBy { it.index }) {
                val stored = loadOrNull(sim) ?: continue
                if (stored.lockdown != null) continue
                publish(sim, null)
                NjLog.i(TAG, "lockdown cleared: sim=${sim.index} cause=restore")
            }
        }
    }

    override suspend fun preview(sim: SimSlot): LockdownPreview? {
        if (sim.isDevice) return null
        return try {
            val now = clock.wallMs()
            val stored = repository.load(sim)
            val presets = port.presets()
            val inputs = inputsOf(sim, now)
            // The lists show what Lockdown does. The preview is never committed.
            val before = PolicyMerge.merge(presets, inputs.copy(lockdownActive = stored.lockdown != null))
            val after = PolicyMerge.merge(presets, inputs.copy(lockdownActive = true)).associateBy { it.key }
            val catalog = catalog()
            val keeps = ArrayList<LockdownItem>()
            val stops = ArrayList<LockdownItem>()
            var dropped = 0
            for (old in before) {
                val new = after[old.key] ?: continue
                if (old.resolution.wire == new.resolution.wire) continue
                val descriptor = catalog[old.key]
                if (new.resolution is Resolution.Unavailable || descriptor == null) {
                    dropped++
                    continue
                }
                val item = LockdownItem(
                    featureId = old.key,
                    title = descriptor.title,
                    costText = descriptor.cost.text,
                    impact = descriptor.cost.impact,
                    before = old.resolution.wire,
                    after = new.resolution.wire,
                )
                if (descriptor.cost.impact == CostImpact.NONE) keeps += item else stops += item
            }
            LockdownPreview(sim, keeps, stops, dropped)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            NjLog.w(TAG, "The Lockdown preview cannot be computed.", e)
            null
        }
    }

    override suspend fun start(sim: SimSlot?, end: LockdownEnd): List<LockdownSimResult> = finish(stageStart(sim, end))

    override suspend fun startIfNone(sim: SimSlot?, end: LockdownEnd): List<LockdownSimResult> =
        finish(stageStartIfNone(sim, end))

    override suspend fun stop(sim: SimSlot?): List<LockdownSimResult> = finish(stageStop(sim))

    override suspend fun placeExited(placeKey: String): List<LockdownSimResult> = finish(stagePlaceExited(placeKey))

    /**
     * Saves a start on each target and publishes it. It does not run the reconcile pass: the
     * caller releases its locks, then calls [finish]. A slow pass of one SIM never holds a lock.
     */
    suspend fun stageStart(sim: SimSlot?, end: LockdownEnd): List<Staged> =
        stageStartOn(sim, end, replace = true, cause = CAUSE_USER)

    /** Like [stageStart], but a target with a stored session keeps it. */
    suspend fun stageStartIfNone(sim: SimSlot?, end: LockdownEnd): List<Staged> =
        stageStartOn(sim, end, replace = false, cause = CAUSE_ATTACK_RULE)

    /** Saves a stop on each target and publishes it. Call [finish] after the locks are released. */
    suspend fun stageStop(sim: SimSlot?): List<Staged> {
        val targets = if (sim == null || sim.isDevice) {
            (rosterSims() + state.value.keys).distinct().sortedBy { it.index }
        } else {
            listOf(sim)
        }
        return targets.map { target -> stage(target, "stop", CAUSE_USER) { current, _ -> stopDecision(current) } }
    }

    /** Saves the end of every "Here" session of [placeKey]. Call [finish] after the locks are released. */
    suspend fun stagePlaceExited(placeKey: String): List<Staged> {
        val targets = state.value.filter { (_, lockdown) -> lockdown.end == LockdownEnd.HERE && lockdown.placeKey == placeKey }
            .keys.sortedBy { it.index }
        return targets.map { target ->
            stage(target, "stop", CAUSE_PLACE_EXIT) { current, _ ->
                val here = current != null && current.end == LockdownEnd.HERE && current.placeKey == placeKey
                if (here) stopDecision(current) else Decision.Keep(LockdownOutcome.NOT_ACTIVE)
            }
        }
    }

    /** Stages each target. With [replace] false, a target with a stored session keeps it. */
    private suspend fun stageStartOn(sim: SimSlot?, end: LockdownEnd, replace: Boolean, cause: String): List<Staged> {
        val targets = targetsOf(sim)
        if (targets.isEmpty()) return emptyList()
        val place = if (end == LockdownEnd.HERE) placeKeyOrNull() else null
        return targets.map { target ->
            stage(target, "start", cause) { current, now ->
                when {
                    current == null -> Decision.Change(sessionOf(end, now, place), LockdownOutcome.STARTED)
                    replace -> Decision.Change(sessionOf(end, now, place), LockdownOutcome.REPLACED)
                    else -> Decision.Keep(LockdownOutcome.ALREADY_ACTIVE)
                }
            }
        }
    }

    /**
     * Ends every "1 hour" session whose end time is at or before [nowMs].
     * Returns true when one ended.
     */
    suspend fun expireDue(nowMs: Long): Boolean = finishExpired(stageExpireDue(nowMs))

    /** Saves the end of every due "1 hour" session. Call [finishExpired] after the locks are released. */
    suspend fun stageExpireDue(nowMs: Long): List<Staged> {
        val due = state.value.filter { (_, lockdown) -> lockdown.dueAt(nowMs) }.keys.sortedBy { it.index }
        return due.map { sim ->
            stage(sim, "stop", CAUSE_EXPIRY) { current, now ->
                if (current != null && current.dueAt(now)) stopDecision(current) else Decision.Keep(LockdownOutcome.NOT_ACTIVE)
            }
        }
    }

    /** Runs the pass of each staged expiry. Returns true when a session ended. */
    suspend fun finishExpired(staged: List<Staged>): Boolean = finish(staged).any { it.outcome == LockdownOutcome.STOPPED }

    /**
     * A change that is saved and published, with the reconcile pass still to run. [ready] is set
     * when the change needs no pass (nothing changed, or nothing saved).
     */
    class Staged internal constructor(
        internal val sim: SimSlot,
        internal val outcome: LockdownOutcome,
        internal val session: ActiveLockdown?,
        internal val features: List<ResolvedFeature>,
        internal val ready: LockdownSimResult?,
        internal val verb: String,
        internal val cause: String,
        internal val level: String,
    )

    /**
     * Runs the reconcile pass of each staged change, one SIM after the other, and gives the result
     * of each item. It takes no lock: a Lockdown change does not hold up a level change.
     */
    suspend fun finish(staged: List<Staged>): List<LockdownSimResult> = staged.map { finishOne(it) }

    private suspend fun finishOne(staged: Staged): LockdownSimResult {
        staged.ready?.let {
            logResult(staged, it)
            return it
        }
        val report = runOrNull(staged.sim)
        val catalog = if (staged.features.isEmpty()) emptyMap() else catalogOrEmpty()
        val result = LockdownSimResult(
            staged.sim,
            staged.outcome,
            staged.session,
            staged.features.map { resultOf(it, report, catalog[it.key]) },
        )
        logResult(staged, result)
        return result
    }

    private fun logResult(staged: Staged, result: LockdownSimResult) {
        val applied = result.items.count { it.status == LockdownItemStatus.APPLIED }
        val pending = result.items.count { it.status == LockdownItemStatus.PENDING || it.status == LockdownItemStatus.WAITING }
        val failed = result.items.filter { it.status == LockdownItemStatus.FAILED }
        NjLog.i(
            TAG,
            "lockdown ${staged.verb}: sim=${staged.sim.index} cause=${staged.cause} " +
                "outcome=${result.outcome.name.lowercase()} level_under=${staged.level}",
        )
        NjLog.i(
            TAG,
            "lockdown items: sim=${staged.sim.index} applied=$applied failed=${failed.size} " +
                "[${failed.joinToString(",") { it.featureId }}] pending=$pending",
        )
    }

    private sealed interface Decision {
        /** Write [next] as the session (null ends it). */
        data class Change(val next: ActiveLockdown?, val outcome: LockdownOutcome) : Decision

        /** Change nothing and report [outcome]. */
        data class Keep(val outcome: LockdownOutcome) : Decision
    }

    private fun stopDecision(current: ActiveLockdown?): Decision =
        if (current == null) Decision.Keep(LockdownOutcome.NOT_ACTIVE) else Decision.Change(null, LockdownOutcome.STOPPED)

    /**
     * Saves and publishes one start, stop or expiry of [sim] under the lock. [decide] gets the
     * stored session and the time. The reconcile pass is not run here: [finish] runs it.
     */
    private suspend fun stage(
        sim: SimSlot,
        verb: String,
        cause: String,
        decide: (ActiveLockdown?, Long) -> Decision,
    ): Staged = mutex.withLock {
        val now = clock.wallMs()
        val stored = loadOrNull(sim) ?: return@withLock notSavedStage(sim, state.value[sim], verb, cause)
        // Keep the published state in step with the store, also when nothing changes.
        publish(sim, stored.lockdown)
        val decision = decide(stored.lockdown, now)
        val level = stored.level.name.lowercase()
        if (decision is Decision.Keep) {
            val ready = LockdownSimResult(sim, decision.outcome, stored.lockdown, emptyList())
            return@withLock Staged(sim, decision.outcome, stored.lockdown, emptyList(), ready, verb, cause, level)
        }
        val next = (decision as Decision.Change).next
        val features = try {
            val presets = port.presets()
            val inputs = inputsOf(sim, now)
            val before = PolicyMerge.merge(presets, inputs.copy(lockdownActive = stored.lockdown != null))
            val afterInputs = inputs.copy(lockdownActive = next != null)
            val after = PolicyMerge.merge(presets, afterInputs)
            repository.commit(PolicyState(sim, stored.level, next, now), PolicyMerge.desired(presets, afterInputs))
            changed(before, after)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            NjLog.w(TAG, "The Lockdown change cannot be saved. Nothing changed.", e)
            return@withLock notSavedStage(sim, stored.lockdown, verb, cause)
        }
        publish(sim, next)
        Staged(sim, decision.outcome, next, features, null, verb, cause, level)
    }

    private fun notSavedStage(sim: SimSlot, session: ActiveLockdown?, verb: String, cause: String): Staged =
        Staged(sim, LockdownOutcome.NOT_SAVED, session, emptyList(), notSaved(sim, session), verb, cause, "unknown")

    private suspend fun inputsOf(sim: SimSlot, now: Long): MergeInputs {
        val inputs = port.inputs(sim, now)
        require(inputs.sim == sim) { "The merge inputs are for another SIM." }
        return inputs.copy(nowMs = now)
    }

    private fun publish(sim: SimSlot, lockdown: ActiveLockdown?) {
        val current = state.value
        if (current[sim] == lockdown) return
        state.value = if (lockdown == null) current - sim else current + (sim to lockdown)
    }

    private suspend fun loadOrNull(sim: SimSlot): PolicyState? = try {
        repository.load(sim)
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        NjLog.w(TAG, "The policy state of a SIM cannot be read.", e)
        null
    }

    private suspend fun runOrNull(sim: SimSlot): RunReport? = try {
        runner.run(sim)
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        NjLog.w(TAG, "The reconcile run after a Lockdown change failed.", e)
        null
    }

    private suspend fun placeKeyOrNull(): String? = try {
        port.currentPlaceKey()?.takeIf { it.isNotBlank() }
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        NjLog.w(TAG, "The current place cannot be read. The Lockdown runs until the user stops it.", e)
        null
    }

    private suspend fun catalogOrEmpty(): Map<String, FeatureDescriptor> = try {
        catalog()
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        NjLog.w(TAG, "The feature descriptors cannot be read.", e)
        emptyMap()
    }

    /** The valid descriptors by ID. A descriptor with problems or a repeated ID is skipped. */
    private suspend fun catalog(): Map<String, FeatureDescriptor> {
        val out = LinkedHashMap<String, FeatureDescriptor>()
        for (descriptor in descriptors.descriptors()) {
            if (descriptor.problems().isEmpty()) out.putIfAbsent(descriptor.id, descriptor)
        }
        return out
    }

    private fun rosterSims(): List<SimSlot> = roster.sims().filterNot { it.isDevice }.distinct().sortedBy { it.index }

    private fun targetsOf(sim: SimSlot?): List<SimSlot> = if (sim == null || sim.isDevice) rosterSims() else listOf(sim)

    private fun notSaved(sim: SimSlot, session: ActiveLockdown?) =
        LockdownSimResult(sim, LockdownOutcome.NOT_SAVED, session, emptyList(), LockdownReasons.NOT_SAVED)

    companion object {
        private const val TAG: String = "LockdownSession"
        private const val CAUSE_USER: String = "user"
        private const val CAUSE_EXPIRY: String = "expiry"
        private const val CAUSE_PLACE_EXIT: String = "place_exit"
        private const val CAUSE_ATTACK_RULE: String = "attack_rule"

        /** The detail of an applied item whose old value was not saved. */
        private const val OLD_VALUE_NOT_SAVED: String = "old_value_not_saved"
        /** The session for [end] that starts at [nowMs]. "Here" without a place runs until the user stops it. */
        internal fun sessionOf(end: LockdownEnd, nowMs: Long, placeKey: String?): ActiveLockdown = when (end) {
            LockdownEnd.ONE_HOUR -> ActiveLockdown.oneHour(nowMs)
            LockdownEnd.HERE ->
                if (placeKey.isNullOrBlank()) {
                    ActiveLockdown(LockdownEnd.UNTIL_STOPPED, nowMs)
                } else {
                    ActiveLockdown(LockdownEnd.HERE, nowMs, placeKey = placeKey)
                }
            LockdownEnd.UNTIL_STOPPED -> ActiveLockdown(LockdownEnd.UNTIL_STOPPED, nowMs)
        }

        private fun ActiveLockdown.dueAt(nowMs: Long): Boolean {
            val until = untilMs
            return until != null && nowMs >= until
        }

        /** The features whose resolved value differs between [before] and [after], in feature key order. */
        internal fun changed(before: List<ResolvedFeature>, after: List<ResolvedFeature>): List<ResolvedFeature> {
            val old = before.associateBy { it.key }
            return after.filter { old[it.key]?.resolution?.wire != it.resolution.wire }.sortedBy { it.key }
        }

        /**
         * The result of one changed feature from the reconcile [report] of its actions. The worst
         * action result wins: failed, then rate limited, then waiting, then pending, then applied.
         */
        internal fun resultOf(feature: ResolvedFeature, report: RunReport?, descriptor: FeatureDescriptor?): LockdownItemResult {
            val key = feature.key
            when (val resolution = feature.resolution) {
                is Resolution.Unavailable ->
                    return LockdownItemResult(key, LockdownItemStatus.FAILED, LockdownReasons.UNAVAILABLE, resolution.reason)
                is Resolution.Value -> Unit
            }
            val actions = descriptor?.actionIds.orEmpty()
            if (report == null || actions.isEmpty()) return LockdownItemResult(key, LockdownItemStatus.PENDING, LockdownReasons.PENDING)
            return actions.map { actionResult(key, it, report) }
                .maxWith(compareBy<LockdownItemResult> { rank(it.status) })
        }

        private fun actionResult(key: String, actionId: String, report: RunReport): LockdownItemResult {
            report.executed[actionId]?.let { return executionResult(key, it) }
            report.skipped[actionId]?.let { return skipResult(key, it) }
            // The action was read and needed no change: it already has the value.
            if (actionId in report.observed) return LockdownItemResult(key, LockdownItemStatus.APPLIED, LockdownReasons.APPLIED)
            return LockdownItemResult(key, LockdownItemStatus.PENDING, LockdownReasons.PENDING)
        }

        private fun executionResult(key: String, result: ExecutionResult): LockdownItemResult = when (result) {
            ExecutionResult.NoChange, ExecutionResult.Committed ->
                LockdownItemResult(key, LockdownItemStatus.APPLIED, LockdownReasons.APPLIED)
            ExecutionResult.CommittedOldValueNotSaved ->
                LockdownItemResult(key, LockdownItemStatus.APPLIED, LockdownReasons.APPLIED, OLD_VALUE_NOT_SAVED)
            is ExecutionResult.NotStarted -> if (result.reason == CallContext.NO_CHANGE_DURING_CALL) {
                // A call holds the change. It lands at the end of the call, so it is not refused.
                LockdownItemResult(key, LockdownItemStatus.WAITING, LockdownReasons.WAITING_CALL, result.reason)
            } else {
                refused(key, result.reason)
            }
            is ExecutionResult.Aborted -> refused(key, result.reason)
            is ExecutionResult.Failed -> LockdownItemResult(key, LockdownItemStatus.FAILED, LockdownReasons.FAILED, result.reason)
            is ExecutionResult.Reverted -> LockdownItemResult(key, LockdownItemStatus.FAILED, LockdownReasons.FAILED, result.reason)
        }

        private fun refused(key: String, reason: String): LockdownItemResult =
            LockdownItemResult(key, LockdownItemStatus.FAILED, LockdownReasons.FAILED, reason)

        private fun skipResult(key: String, reason: SkipReason): LockdownItemResult = when (reason) {
            SkipReason.PAUSED -> LockdownItemResult(key, LockdownItemStatus.WAITING, LockdownReasons.WAITING_PAUSED, reason.key)
            SkipReason.NO_DESIRED -> LockdownItemResult(key, LockdownItemStatus.PENDING, LockdownReasons.PENDING, reason.key)
            SkipReason.NOT_ENCODED,
            SkipReason.UNAVAILABLE,
            SkipReason.DRIFT_HOLD,
            SkipReason.PREFLIGHT,
            SkipReason.REFUSED,
            SkipReason.ERROR,
            -> LockdownItemResult(key, LockdownItemStatus.FAILED, LockdownReasons.FAILED, reason.key)
        }

        private fun rank(status: LockdownItemStatus): Int = when (status) {
            LockdownItemStatus.APPLIED -> 0
            LockdownItemStatus.PENDING -> 1
            LockdownItemStatus.WAITING -> 2
            LockdownItemStatus.FAILED -> 3
        }
    }
}

/** The string resource keys of the Lockdown session (`strings_policy_lockdown.xml`). */
object LockdownReasons {
    const val APPLIED: String = "policy_lockdown_result_applied"
    const val FAILED: String = "policy_lockdown_result_failed"
    const val UNAVAILABLE: String = "policy_lockdown_result_unavailable"
    const val WAITING_PAUSED: String = "policy_lockdown_result_waiting_paused"
    const val WAITING_CALL: String = "policy_lockdown_result_waiting_call"
    const val PENDING: String = "policy_lockdown_result_pending"
    const val NOT_SAVED: String = "policy_lockdown_not_saved"
}
