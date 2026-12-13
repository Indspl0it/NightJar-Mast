package dev.nightjar.mast.app.wiring.policyengine

import dev.nightjar.mast.policy.reconcile.diff.UserChangeLedger
import dev.nightjar.mast.core.api.model.policy.DesiredStateEntry
import dev.nightjar.mast.core.api.model.policy.Level
import dev.nightjar.mast.core.api.model.policy.LockdownEnd
import dev.nightjar.mast.core.api.model.policy.LockdownReport
import dev.nightjar.mast.core.api.model.policy.PolicyState
import dev.nightjar.mast.core.api.security.NjLog
import dev.nightjar.mast.core.api.service.control.PolicyEngineApi
import dev.nightjar.mast.dal.api.plugin.SimSlot
import dev.nightjar.mast.policy.lockdown.session.LockdownController
import dev.nightjar.mast.policy.lockdown.session.LockdownItemStatus
import dev.nightjar.mast.policy.lockdown.session.LockdownOutcome
import dev.nightjar.mast.policy.lockdown.session.LockdownSimResult
import dev.nightjar.mast.policy.merge.PolicyStateRepository
import dev.nightjar.mast.policy.reconcile.diff.PassOutcome
import dev.nightjar.mast.policy.reconcile.diff.UserPassOutcomes
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.merge
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** A shield override that the policy did not store. [reasonKey] is the string resource key of the reason. */
class OverrideRefusedException(val reasonKey: String) : IllegalStateException("The override was refused: $reasonKey")

/** A Lockdown start or stop that stored nothing for any SIM. */
class LockdownNotSavedException(val reasonKey: String?) : IllegalStateException("The Lockdown change was not saved.")

/**
 * The app's policy engine for the screens: the level control, the shield switches and the
 * Lockdown control. It changes only the policy. The reconciler compares the new desired values
 * with the actual values and the enforcement module makes the changes. No change waits for a call.
 *
 * - [setLevel] stores the level of each target SIM ([SimSlot.DEVICE] means every SIM slot) under
 *   the SIM binding lock, so a SIM card change never gets the level of the card before it. It
 *   returns when the level is stored. The merge of the desired state runs after that in the engine
 *   scope, so the caller never waits for the merge or for the binding lock to be free of it. A merge
 *   that fails or waits for a call to end keeps the stored level: the next merge uses it.
 * - [setOverride] stores a shield override through the shield service. A value that the shield
 *   service refuses throws [OverrideRefusedException] and stores nothing. A value that is not a
 *   valid feature value throws [IllegalArgumentException].
 * - [lockdown] and [endLockdown] go through the Lockdown controller. A change that saved nothing
 *   for any SIM throws [LockdownNotSavedException]. The result of each SIM, with the applied,
 *   failed and waiting items, is in [lockdownResults] after the call.
 * - [outcomes] tells what the pass of the last level change did to the radio.
 * - [level] and [desired] read the policy store. A SIM with no stored row reads as Guard with no
 *   Lockdown. The [SimSlot.DEVICE] view shows the level of the first SIM slot and the first active
 *   Lockdown of any SIM.
 *
 * @param slots The SIM slots that the policy keeps a state for, in slot order.
 * @param states The stored policy state of every SIM: the current list, then each change.
 * @param readDesired Reads the stored desired values.
 * @param writeLevel Stores the level of one SIM slot. It publishes no desired-state event: the merge
 *   that follows does, so no reconcile pass runs on the desired entries of the old level.
 * @param refresh Merges and commits the desired state of every SIM again. Returns the SIMs whose
 *   entries changed; each of those commits published a desired-state event.
 * @param announce Publishes a desired-state event for one SIM, so the reconciler runs a pass for it.
 * @param writeOverride Stores or removes a shield override. Returns null when it is stored, or the
 *   string resource key of the reason when it is refused.
 * @param lockdowns The Lockdown controller.
 * @param bindingLock The SIM binding lock.
 * @param scope The scope that keeps the state flows up to date.
 * @param onUserChange Called first for each change of the user (level, override, Lockdown), before
 *   it is stored. The app ends the pause of restore everything with it.
 * @param outcomes The outcome of the last pass that carried a change of the user. A level change
 *   clears it.
 * @param desiredChanges Emits after each commit of desired entries (the desired-state event), so
 *   [desired] reads the entries again.
 */
@Suppress("LongParameterList")
class AppPolicyEngine(
    private val slots: List<SimSlot>,
    states: Flow<List<PolicyState>>,
    private val readDesired: suspend () -> List<DesiredStateEntry>,
    private val writeLevel: suspend (SimSlot, Level) -> Unit,
    private val refresh: suspend () -> Set<SimSlot>,
    private val writeOverride: suspend (SimSlot, String, String?) -> String?,
    private val lockdowns: () -> LockdownController,
    private val bindingLock: () -> Mutex,
    private val scope: CoroutineScope,
    private val announce: suspend (SimSlot) -> Unit = {},
    private val userChanges: UserChangeLedger = UserChangeLedger(),
    private val onUserChange: suspend () -> Unit = {},
    private val outcomes: UserPassOutcomes = UserPassOutcomes(),
    private val desiredChanges: Flow<Unit> = emptyFlow(),
) : PolicyEngineApi {

    private val lockdownState = MutableStateFlow<List<LockdownSimResult>>(emptyList())

    /**
     * The result of each SIM for the last Lockdown start or stop, with the result of each item.
     * Empty before the first change.
     */
    val lockdownResults: StateFlow<List<LockdownSimResult>> = lockdownState.asStateFlow()

    /** What the pass of the last level change did to the radio, or null when no pass has reported. */
    val passOutcome: StateFlow<PassOutcome?> = outcomes.outcome

    private val stored: StateFlow<List<PolicyState>> = states
        .catch { error ->
            if (error is CancellationException) throw error
            NjLog.w(TAG, "The policy states cannot be read.", error)
            emit(emptyList())
        }
        .stateIn(scope, SharingStarted.Eagerly, emptyList())

    private val views = ConcurrentHashMap<SimSlot, StateFlow<PolicyState>>()

    // The desired entries are read again at each state change and at each desired-state commit. An override
    // change commits new desired entries but often the same policy state row, and the state flow drops an
    // equal value: without the commit event the entries stayed old after an override change.
    override val desired: StateFlow<List<DesiredStateEntry>> = merge(stored.map { }, desiredChanges)
        .map { readDesiredOrEmpty() }
        .stateIn(scope, SharingStarted.Eagerly, emptyList())

    override fun level(sim: SimSlot): StateFlow<PolicyState> = views.computeIfAbsent(sim) { key ->
        stored.map { view(key, it) }.stateIn(scope, SharingStarted.Eagerly, view(key, stored.value))
    }

    override suspend fun setLevel(sim: SimSlot, level: Level) {
        val targets = targets(sim)
        // The earlier outcome says nothing about this change. Cleared first: marking the change or
        // telling the pause can start a pass, and that pass reports into the new outcome.
        outcomes.begin()
        // A level change is the user's own: its changes apply at once and take no signalling slot.
        targets.forEach { userChanges.markSim(it) }
        onUserChange()
        val asked = System.nanoTime()
        bindingLock().withLock {
            val waited = (System.nanoTime() - asked) / NANOS_PER_MS
            if (waited > LOCK_WAIT_LOG_MS) NjLog.i(TAG, "waited ${waited}ms for binding lock")
            targets.forEach { writeLevelLogged(it, level) }
        }
        // Marked again after the write: a pass that began before the write must not clear the mark
        // of this change. The ledger clears only the marks that are older than the pass.
        targets.forEach { userChanges.markSim(it) }
        // The level is stored, so the caller is done. The merge and the pass that follows run in the
        // engine scope: they never hold the caller or the binding lock.
        scope.launch { mergeAfterLevelChange(targets) }
    }

    private suspend fun writeLevelLogged(slot: SimSlot, level: Level) {
        val old = stored.value.firstOrNull { it.sim == slot }?.level ?: PolicyStateRepository.DEFAULT_LEVEL
        try {
            writeLevel(slot, level)
            NjLog.i(TAG, "set level: sim=${slot.index} ${old.key} to ${level.key} store=ok")
        } catch (e: CancellationException) {
            throw e
        } catch (@Suppress("TooGenericExceptionCaught") e: Exception) {
            NjLog.w(TAG, "set level: sim=${slot.index} ${old.key} to ${level.key} store=failed:${e.javaClass.simpleName}")
            throw e
        }
    }

    /**
     * Merges the desired state of the new level. The level write published no event, so no pass ran
     * on the entries of the old level. The commit of each changed SIM publishes the event that starts
     * its pass. A target SIM whose entries stayed the same, or whose merge failed, gets the event
     * here, so the user's change still gets a pass and an outcome.
     */
    private suspend fun mergeAfterLevelChange(targets: List<SimSlot>) {
        val changed = try {
            refresh()
        } catch (e: CancellationException) {
            throw e
        } catch (@Suppress("TooGenericExceptionCaught") e: Exception) {
            // The level is stored. The next merge (any layer change or the app start) uses it.
            NjLog.w(TAG, "The desired state was not merged after the level change.", e)
            emptySet()
        }
        for (sim in targets) {
            if (sim in changed) continue
            try {
                announce(sim)
            } catch (e: CancellationException) {
                throw e
            } catch (@Suppress("TooGenericExceptionCaught") e: Exception) {
                NjLog.w(TAG, "No pass was asked for slot ${sim.index} after the level change.", e)
            }
        }
    }

    override suspend fun setOverride(sim: SimSlot, featureId: String, value: String?) {
        require(value == null || VALUE.matches(value)) { "Not a feature value: \"$value\"" }
        // Marked before the write, so a pass that the write starts sees a change of the user.
        userChanges.markFeature(featureId, sim)
        onUserChange()
        val refused = writeOverride(sim, featureId, value)
        if (refused != null) {
            userChanges.settle(featureId, sim)
            throw OverrideRefusedException(refused)
        }
    }

    override suspend fun lockdown(sim: SimSlot?, end: LockdownEnd): List<LockdownReport> {
        userChanges.markSim(sim ?: SimSlot.DEVICE)
        onUserChange()
        val results = lockdowns().start(sim, end).also { lockdownState.value = it }
        checkSaved(results)
        return results.map(::reportOf)
    }

    override suspend fun endLockdown(): List<LockdownReport> {
        userChanges.markSim(SimSlot.DEVICE)
        val results = lockdowns().stop(null).also { lockdownState.value = it }
        checkSaved(results)
        return results.map(::reportOf)
    }

    /** The applied, failed and pending (or waiting) feature IDs of one SIM. */
    private fun reportOf(result: LockdownSimResult): LockdownReport = LockdownReport(
        sim = result.sim,
        applied = result.items.filter { it.status == LockdownItemStatus.APPLIED }.map { it.featureId },
        failed = result.items.filter { it.status == LockdownItemStatus.FAILED }.map { it.featureId },
        pending = result.items
            .filter { it.status == LockdownItemStatus.PENDING || it.status == LockdownItemStatus.WAITING }
            .map { it.featureId },
    )

    private fun targets(sim: SimSlot): List<SimSlot> = when {
        !sim.isDevice -> listOf(sim)
        slots.isEmpty() -> listOf(FIRST_SLOT)
        else -> slots
    }

    private fun view(sim: SimSlot, list: List<PolicyState>): PolicyState {
        if (!sim.isDevice) return list.firstOrNull { it.sim == sim } ?: defaultState(sim)
        val rows = targets(sim).map { slot -> list.firstOrNull { it.sim == slot } ?: defaultState(slot) }
        return PolicyState(
            sim = SimSlot.DEVICE,
            level = rows.first().level,
            lockdown = rows.firstNotNullOfOrNull { it.lockdown },
            updatedMs = rows.maxOf { it.updatedMs },
        )
    }

    private suspend fun readDesiredOrEmpty(): List<DesiredStateEntry> = try {
        readDesired()
    } catch (e: CancellationException) {
        throw e
    } catch (@Suppress("TooGenericExceptionCaught") e: Exception) {
        NjLog.w(TAG, "The desired values cannot be read.", e)
        emptyList()
    }

    private fun checkSaved(results: List<LockdownSimResult>) {
        if (results.isNotEmpty() && results.all { it.outcome == LockdownOutcome.NOT_SAVED }) {
            throw LockdownNotSavedException(results.firstNotNullOfOrNull { it.reasonKey })
        }
    }

    private companion object {
        const val TAG: String = "NjPolicy"

        /** A wait for the binding lock that is longer than this goes to the log. */
        const val LOCK_WAIT_LOG_MS: Long = 500L

        const val NANOS_PER_MS: Long = 1_000_000L

        val FIRST_SLOT: SimSlot = SimSlot(0)

        /** The text form of a feature value: lower case words, digits and the separators `_` and `:`. */
        val VALUE: Regex = Regex("^[a-z][a-z0-9_]*(:[a-z0-9_]+)?$")

        /** The state of a SIM with no stored row: Guard, no Lockdown. */
        fun defaultState(sim: SimSlot): PolicyState =
            PolicyState(sim, PolicyStateRepository.DEFAULT_LEVEL, lockdown = null, updatedMs = 0L)
    }
}
