package dev.nightjar.mast.ui.protect.home.vm

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dagger.hilt.android.lifecycle.HiltViewModel
import dev.nightjar.mast.core.api.feature.FeatureDescriptor
import dev.nightjar.mast.core.api.feature.FeatureDescriptorSource
import dev.nightjar.mast.core.api.model.policy.Level
import dev.nightjar.mast.core.api.model.policy.DesiredStateEntry
import dev.nightjar.mast.core.api.read.AllowedNow
import dev.nightjar.mast.core.api.read.AppliedRow
import dev.nightjar.mast.core.api.read.HeldReason
import dev.nightjar.mast.core.api.read.JournalReadModel
import dev.nightjar.mast.core.api.read.ProtectionState
import dev.nightjar.mast.core.api.read.ProtectionStateReader
import dev.nightjar.mast.core.api.read.RadioGeneration
import dev.nightjar.mast.core.api.read.RadioLive
import dev.nightjar.mast.core.api.read.RadioLiveFeed
import dev.nightjar.mast.core.api.security.NjLog
import dev.nightjar.mast.core.api.service.control.PolicyEngineApi
import dev.nightjar.mast.core.api.service.control.ReconcileReason
import dev.nightjar.mast.core.api.service.control.ReconcilerApi
import dev.nightjar.mast.core.api.service.control.RestartActions
import dev.nightjar.mast.core.api.service.control.RestartOutcome
import dev.nightjar.mast.dal.api.plugin.SimSlot
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.flow.onStart
import kotlinx.coroutines.flow.shareIn
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import dev.nightjar.mast.dal.api.provider.extra.HookState
import dev.nightjar.mast.ui.protect.rules.places.PlaceRule
import dev.nightjar.mast.ui.protect.rules.places.PlaceRulesPort
import dev.nightjar.mast.ui.protect.rules.schedule.ScheduleRulesPort
import dev.nightjar.mast.ui.protect.shield.ShieldDriftHolds
import dev.nightjar.mast.ui.protect.state.lockdown.LockdownEndStep
import dev.nightjar.mast.ui.protect.state.lockdown.lockdownUntil
import dev.nightjar.mast.ui.protect.state.hold.ShieldHold
import dev.nightjar.mast.ui.protect.state.hold.ShieldHoldReader
import dev.nightjar.mast.ui.protect.state.hold.applyHolds
import dev.nightjar.mast.ui.protect.state.lsposed.HookStatusReader
import dev.nightjar.mast.ui.protect.state.lsposed.applyLsposed
import java.time.Clock
import java.time.LocalDate
import java.util.Optional
import javax.inject.Inject
import nightjar.contract.v1.NetType

/**
 * The Protect screen model.
 *
 * It reads the protection state and the feature descriptors when a module binds them, and shows
 * the honest "not available yet" state otherwise.
 *
 * - A level change (Watch or Guard) goes to the policy engine for every SIM. Lockdown never comes
 *   here as a level: it opens its sheet. A tap while a save runs is never dropped: the screen shows
 *   the level that the user wants now, and when the save ends it saves that level if it differs.
 * - The screen also shows what the last pass did to the radio (applied, not applied, or waiting
 *   for a call to end), when a source for it is bound.
 * - A shield toggle stores a user override for the whole phone: "on" when the shield is off, "off"
 *   when it is on. The first toggle of a shield opens its sheet first, so that the user sees the
 *   cost before any change.
 * - The screen shows the policy back. Without a policy engine it says that the action is not
 *   available yet and changes nothing. A write that fails says so and changes nothing.
 */
@HiltViewModel
class ProtectViewModel internal constructor(
    reader: ProtectionStateReader?,
    descriptorSource: FeatureDescriptorSource?,
    private val clock: Clock,
    hookStates: Flow<HookState?> = flowOf(null),
    private val engine: PolicyEngineApi? = null,
    placeRules: PlaceRulesPort? = null,
    holds: Flow<Map<String, ShieldHold>> = flowOf(emptyMap()),
    outcomes: Flow<ApplyOutcome?> = flowOf(null),
    journal: JournalReadModel? = null,
    private val restarts: RestartActions? = null,
    private val reconciler: ReconcilerApi? = null,
    schedules: ScheduleRulesPort? = null,
    radio: RadioLiveFeed? = null,
    snapshots: StockSnapshotFeed? = null,
    private val driftHolds: ShieldDriftHolds? = null,
    modemLogs: ProtectModemLogsSource? = null,
) : ViewModel() {

    @Inject
    internal constructor(
        reader: Optional<ProtectionStateReader>,
        descriptorSource: Optional<FeatureDescriptorSource>,
        hookStatus: HookStatusReader,
        engine: Optional<PolicyEngineApi>,
        placeRules: Optional<PlaceRulesPort>,
        holdReader: ShieldHoldReader,
        outcomeSource: Optional<ProtectApplyOutcomeSource>,
        journal: Optional<JournalReadModel>,
        restarts: Optional<RestartActions>,
        reconciler: Optional<ReconcilerApi>,
        schedules: Optional<ScheduleRulesPort>,
        radio: Optional<RadioLiveFeed>,
        snapshots: Optional<StockSnapshotFeed>,
        driftHolds: Optional<ShieldDriftHolds>,
        modemLogs: Optional<ProtectModemLogsSource>,
    ) : this(
        reader.orElse(null),
        descriptorSource.orElse(null),
        Clock.systemDefaultZone(),
        hookStatus.state,
        engine.orElse(null),
        placeRules.orElse(null),
        holdReader.holds,
        outcomeSource.map { it.outcome }.orElse(flowOf(null)),
        journal.orElse(null),
        restarts.orElse(null),
        reconciler.orElse(null),
        schedules.orElse(null),
        radio.orElse(null),
        snapshots.orElse(null),
        driftHolds.orElse(null),
        modemLogs.orElse(null),
    )

    private val local = MutableStateFlow(LocalState())

    /** True while the modem logs are encrypted. False until the source answers, and when it fails. */
    private val logsEncrypted: Flow<Boolean> = (modemLogs?.encrypted() ?: flowOf(false))
        .catch { error ->
            if (error is CancellationException) throw error
            NjLog.w(TAG, "modem log state not readable: ${error.javaClass.simpleName}")
            emit(false)
        }
        .onStart { emit(false) }
        .distinctUntilChanged()

    /** The sources that failed. A source that emits again leaves the set. */
    private val unreadable = MutableStateFlow<Set<ProtectReadPart>>(emptySet())

    private fun failed(part: ProtectReadPart, error: Throwable) {
        NjLog.w(TAG, "${part.name.lowercase()} not readable: ${error.javaClass.simpleName}")
        unreadable.update { it + part }
    }

    private fun readable(part: ProtectReadPart) {
        if (part in unreadable.value) unreadable.update { it - part }
    }

    private val stateFlow: Flow<StateResult> = reader?.let { source ->
        source.state()
            .map<ProtectionState, StateResult> { StateResult.Value(it) }
            .onEach { readable(ProtectReadPart.STATE) }
            .catch { error ->
                if (error is CancellationException) throw error
                failed(ProtectReadPart.STATE, error)
                emit(StateResult.Failed)
            }
            .onEach { result ->
                // No lockdown any more: a failed end must not show again on the next lockdown.
                val state = (result as? StateResult.Value)?.state
                if (state != null && state.policies.none { it.lockdown != null }) {
                    local.update {
                        if (it.lockdownEnd == LockdownEndStep.FAILED) it.copy(lockdownEnd = LockdownEndStep.IDLE) else it
                    }
                }
            }
    } ?: flowOf(StateResult.None)

    private val descriptorFlow: Flow<List<FeatureDescriptor>> = flow {
        val list = try {
            descriptorSource?.descriptors().orEmpty()
        } catch (error: CancellationException) {
            throw error
        } catch (error: Exception) {
            failed(ProtectReadPart.SHIELDS, error)
            null
        }
        if (list != null) readable(ProtectReadPart.SHIELDS)
        emit(list.orEmpty())
    }.onStart { emit(emptyList()) }

    /** The number of saved places from the place store, or null when no store is bound or readable. */
    private val placesFlow: Flow<Int?> = placeRules?.places
        ?.map<List<PlaceRule>, Int?> { it.size }
        ?.onEach { readable(ProtectReadPart.PLACES) }
        ?.onStart { emit(null) }
        ?.catch { error ->
            if (error is CancellationException) throw error
            failed(ProtectReadPart.PLACES, error)
            emit(null)
        }
        ?: flowOf(null)

    /** The live changes. An unreadable source gives an empty list and marks the part unreadable. */
    private val appliedFlow: Flow<List<AppliedRow>> = journal?.appliedNow()
        ?.onEach { readable(ProtectReadPart.APPLIED) }
        ?.catch { error ->
            if (error is CancellationException) throw error
            failed(ProtectReadPart.APPLIED, error)
            emit(emptyList())
        }
        ?.onStart { emit(emptyList()) }
        ?: flowOf(emptyList())

    /** The radio that each SIM allows now. Null until the read model reports, and when it cannot. */
    private val allowedFlow: Flow<AllowedNow?> = journal?.allowedNow()
        ?.map<AllowedNow, AllowedNow?> { it }
        ?.onEach { readable(ProtectReadPart.ALLOWED) }
        ?.catch { error ->
            if (error is CancellationException) throw error
            failed(ProtectReadPart.ALLOWED, error)
            emit(null)
        }
        ?.onStart { emit(null) }
        // Shared: the matrix and the connected-network dots read it, and the read model is subscribed once.
        ?.shareIn(viewModelScope, SharingStarted.WhileSubscribed(STOP_TIMEOUT_MS), replay = 1)
        ?: flowOf(null)

    /**
     * The radio generation that each SIM of the matrix uses now, by SIM slot index. It follows the SIMs
     * of the allowed-radio rows. A SIM whose live data is stale, has no serving cell, is on Wi-Fi or
     * cannot be read has no entry: the matrix then draws no dot and claims nothing.
     */
    @OptIn(ExperimentalCoroutinesApi::class)
    private val connectedFlow: Flow<Map<Int, RadioGeneration>> = radio?.let { feed ->
        allowedFlow
            .map { allowed -> allowed?.rows?.map { it.sim }.orEmpty().sortedBy { it.index } }
            .distinctUntilChanged()
            .flatMapLatest { sims ->
                if (sims.isEmpty()) {
                    flowOf(emptyMap())
                } else {
                    combine(sims.map { sim -> liveGeneration(feed, sim) }) { pairs ->
                        pairs.mapNotNull { (index, generation) -> generation?.let { index to it } }.toMap()
                    }
                }
            }
    } ?: flowOf(emptyMap())

    private fun liveGeneration(feed: RadioLiveFeed, sim: SimSlot): Flow<Pair<Int, RadioGeneration?>> =
        feed.live(sim)
            .map<RadioLive, Pair<Int, RadioGeneration?>> { sim.index to connectedGeneration(it) }
            .onStart { emit(sim.index to null) }
            .catch { error ->
                if (error is CancellationException) throw error
                NjLog.w(TAG, "live radio of SIM ${sim.index + 1} not readable: ${error.javaClass.simpleName}")
                emit(sim.index to null)
            }

    /** The time of the newest logged change, or null. */
    private val lastChangeFlow: Flow<Long?> = journal?.changeLog(1)
        ?.map { log -> log.entries.firstOrNull()?.atMs }
        ?.onEach { readable(ProtectReadPart.LOG) }
        ?.catch { error ->
            if (error is CancellationException) throw error
            failed(ProtectReadPart.LOG, error)
            emit(null)
        }
        ?.onStart { emit(null) }
        ?: flowOf(null)

    private val desiredFlow: Flow<List<DesiredStateEntry>> = engine?.desired ?: flowOf(emptyList())

    private val scheduleFlow: Flow<Boolean?> = schedules?.schedules
        ?.map<List<dev.nightjar.mast.ui.protect.rules.schedule.ScheduleRule>, Boolean?> { list -> list.any { it.enabled } }
        ?.onEach { readable(ProtectReadPart.SCHEDULE) }
        ?.catch { error ->
            if (error is CancellationException) throw error
            failed(ProtectReadPart.SCHEDULE, error)
            emit(null)
        }
        ?.onStart { emit(null) }
        ?: flowOf(null)

    // A failed or unbound source shows no snapshot row: the copy is not visible, which is neutral.
    private val snapshotFlow: Flow<StockSnapshotView?> = snapshots
        ?.snapshots()
        ?.onStart { emit(null) }
        ?.catch { error ->
            if (error is CancellationException) throw error
            NjLog.w(TAG, "Stock snapshot read failed: ${error.javaClass.simpleName}")
            emit(null)
        }
        ?: flowOf(null)

    private val logFlow: Flow<Pair<Long?, StockSnapshotView?>> = combine(lastChangeFlow, snapshotFlow) { last, snap -> last to snap }

    // Declared after the flows it combines: a property initialiser reads only properties above it.
    private val sideFlow: Flow<Side> =
        combine(
            hookStates.onStart { emit(null) },
            placesFlow,
            holds.onStart { emit(emptyMap()) },
            outcomes.onStart { emit(null) }.catch { error ->
                if (error is CancellationException) throw error
                // The last apply outcome is a one-line extra; without it the screen shows no outcome line.
                NjLog.w(TAG, "apply outcome not readable: ${error.javaClass.simpleName}")
                emit(null)
            },
            connectedFlow,
        ) { hook, places, held, outcome, connected -> Side(hook, places, held, outcome, connected) }

    private val extraFlow: Flow<Extra> = combine(
        appliedFlow,
        allowedFlow,
        logFlow,
        desiredFlow,
        scheduleFlow,
    ) { applied, allowed, (lastChange, snapshot), desired, scheduleOn ->
        Extra(applied, allowed, lastChange, desired, scheduleOn, snapshot)
    }

    /** The single screen state. */
    val uiState: StateFlow<ProtectUiState> = combine(
        stateFlow,
        descriptorFlow,
        sideFlow,
        extraFlow,
        combine(local, unreadable, logsEncrypted) { state, parts, logs -> Triple(state, parts, logs) },
    ) { result, descriptors, (hook, places, held, outcome, connected), extra, (local, failedParts, encryptedLogs) ->
        val state = (result as? StateResult.Value)?.state
        val overrides = extra.desired
            .filter { it.source == OVERRIDE_SOURCE }
            .associate { it.featureId to it.value }
        val shields = withValues(
            applyHolds(applyLsposed(shieldItems(descriptors, state), descriptors, hook), held),
            overrides,
        )
        ProtectUiState(
            loading = false,
            dataAvailable = state != null,
            level = local.wantedLevel ?: state?.let(::effectiveLevel),
            lockdownActive = state?.policies?.any { it.lockdown != null } == true,
            lockdownUntil = lockdownUntil(state),
            lockdownEnd = local.lockdownEnd,
            canEndLockdown = engine != null,
            week = state?.let { weekBlocks(it, LocalDate.now(clock)) },
            shields = shields,
            placesCount = places ?: state?.placesCount,
            modemSettingsLocked = state?.modemSettingsLocked,
            notice = local.notice,
            saving = local.wantedLevel != null,
            // The outcome is of the last saved level. While a save runs or waits, it says nothing.
            applyOutcome = if (local.wantedLevel == null) outcome else null,
            allowed = extra.allowed,
            connected = connected,
            modemLogsEncrypted = encryptedLogs,
            applied = appliedItems(extra.applied, descriptors),
            rules = RulesSummary(
                placesCount = places ?: state?.placesCount,
                scheduleOn = extra.scheduleOn,
                wifiCalling = extra.allowed?.rows?.firstNotNullOfOrNull { it.wifiCalling },
                lockdownOnAttack = attackChoice(extra.desired, LOCKDOWN_ON_ATTACK_ID),
                airplaneOnAttack = attackChoice(extra.desired, AIRPLANE_ON_ATTACK_ID),
                untrustedCount = extra.allowed?.avoidedCells,
            ),
            lastChangeMs = extra.lastChangeMs,
            snapshot = extra.snapshot,
            restarting = local.restarting,
            callActive = extra.applied.any { it.heldReason == HeldReason.CALL_ACTIVE },
            unreadable = failedParts,
        )
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(STOP_TIMEOUT_MS), ProtectUiState())

    /**
     * The user selected a level. Watch and Guard go to the policy engine for every SIM. Lockdown
     * starts from its own sheet, so a Lockdown selection here changes nothing.
     *
     * The screen shows the selected level at once. A tap while a save runs only changes the level
     * that the user wants: when the save ends, the save loop saves the wanted level if it differs
     * from the one it saved. Nothing is dropped, and nothing polls: the next save starts when the
     * one before it ends.
     */
    fun onSelectLevel(level: Level) {
        if (level == Level.LOCKDOWN) return
        val before = local.value
        val shown = before.wantedLevel ?: effectiveShown()
        val saving = if (before.wantedLevel != null) "yes" else "no"
        val policy = engine
        if (policy == null) {
            NjLog.i(TAG, "level tap: want=${level.key} shown=${shown?.key} saving=$saving result=no_engine")
            showNotice(ProtectNotice.ACTION_NOT_AVAILABLE_YET)
            return
        }
        if (level == shown) {
            NjLog.i(TAG, "level tap: want=${level.key} shown=${shown?.key} saving=$saving result=dropped:same")
            return
        }
        var startLoop = false
        local.update {
            // A save loop is running when a wanted level is set: it picks the new level up.
            startLoop = it.wantedLevel == null
            it.copy(wantedLevel = level)
        }
        NjLog.i(
            TAG,
            "level tap: want=${level.key} shown=${shown?.key} saving=$saving result=${if (startLoop) "sent" else "queued"}",
        )
        if (startLoop) viewModelScope.launch { saveLoop(policy) }
    }

    /** The level that the screen shows when no save runs: the effective level of the last state. */
    private fun effectiveShown(): Level? = uiState.value.level

    /**
     * Saves the wanted level, then saves the wanted level again while it differs from the one just
     * saved. It ends when the wanted level is the saved level. A save that fails shows its notice,
     * and a newer wanted level is still saved.
     */
    private suspend fun saveLoop(policy: PolicyEngineApi) {
        while (true) {
            val want = local.value.wantedLevel ?: return
            val notice = write { policy.setLevel(SimSlot.DEVICE, want) }
            var done = false
            local.update {
                done = it.wantedLevel == want
                if (done) it.copy(wantedLevel = null, notice = notice) else it.copy(notice = notice ?: it.notice)
            }
            if (done) return
        }
    }

    /** "End lockdown" on the lockdown chip, or "Try again" after a failure: one tap ends the lockdown through the policy engine. */
    fun onEndLockdown() {
        val policy = engine ?: return
        val step = local.value.lockdownEnd
        if (step != LockdownEndStep.IDLE && step != LockdownEndStep.FAILED) return
        local.update { it.copy(lockdownEnd = LockdownEndStep.ENDING) }
        viewModelScope.launch {
            val ended = try {
                policy.endLockdown()
                true
            } catch (error: CancellationException) {
                local.update { it.copy(lockdownEnd = LockdownEndStep.IDLE) }
                throw error
            } catch (_: Exception) {
                false
            }
            local.update {
                it.copy(lockdownEnd = if (ended) LockdownEndStep.IDLE else LockdownEndStep.FAILED)
            }
        }
    }

    /**
     * The user tapped Restart on a change that needs a modem restart. It runs at once: the restart
     * itself skips during a call and says so. A second tap while the restart runs does nothing.
     */
    fun onRestartModem() {
        val actions = restarts
        if (actions == null) {
            showNotice(ProtectNotice.ACTION_NOT_AVAILABLE_YET)
            return
        }
        var start = false
        local.update {
            start = !it.restarting
            if (start) it.copy(restarting = true) else it
        }
        if (!start) return
        viewModelScope.launch {
            val outcome = try {
                actions.restartModem()
            } catch (error: CancellationException) {
                local.update { it.copy(restarting = false) }
                throw error
            } catch (_: Exception) {
                RestartOutcome.FAILED
            }
            local.update { it.copy(restarting = false, notice = restartNotice(outcome)) }
        }
    }

    /**
     * The user tapped Resume on the paused change of [featureId] on [sim] (null: every SIM). The
     * reconciler skips a feature while its drift hold stays, so the tap first ends the hold through
     * the same path as the shield sheet, then asks for one user run: the change applies at once.
     * Without a reconciler the screen says so and changes nothing. A hold that cannot be ended says
     * that the change failed, and no run starts, because that run would skip the feature again.
     */
    fun onResumePaused(featureId: String, sim: SimSlot?) {
        val engineRun = reconciler
        val simText = sim?.let { if (it == SimSlot.DEVICE) "device" else "${it.index + 1}" } ?: "all"
        if (engineRun == null) {
            NjLog.i(TAG, "resume tap: feature=$featureId sim=$simText result=no_reconciler")
            showNotice(ProtectNotice.ACTION_NOT_AVAILABLE_YET)
            return
        }
        val holds = driftHolds
        viewModelScope.launch {
            val released = if (holds == null) {
                null
            } else {
                try {
                    holds.release(featureId, sim)
                } catch (error: CancellationException) {
                    throw error
                } catch (error: Exception) {
                    NjLog.w(TAG, "resume tap: feature=$featureId sim=$simText result=release_failed:${error.javaClass.simpleName}")
                    showNotice(ProtectNotice.CHANGE_FAILED)
                    return@launch
                }
            }
            NjLog.i(TAG, "resume tap: feature=$featureId sim=$simText released=${released ?: "no_holds_source"} result=run")
            engineRun.requestRun(ReconcileReason.USER)
        }
    }

    /** The screen showed the notice. */
    fun onNoticeShown() {
        local.update { it.copy(notice = null) }
    }

    /** Runs [change] and gives the notice for its result: none on success, "failed" when it throws. */
    private suspend fun write(change: suspend () -> Unit): ProtectNotice? = try {
        change()
        null
    } catch (error: CancellationException) {
        throw error
    } catch (_: Exception) {
        ProtectNotice.CHANGE_FAILED
    }

    private fun showNotice(notice: ProtectNotice) {
        local.update { it.copy(notice = notice) }
    }

    /**
     * The state that only this screen knows.
     *
     * @property wantedLevel The level that the user wants now, shown until it is saved. It is set from
     *   the tap and cleared when the save loop saved it.
     */
    private data class LocalState(
        val notice: ProtectNotice? = null,
        val wantedLevel: Level? = null,
        val lockdownEnd: LockdownEndStep = LockdownEndStep.IDLE,
        val restarting: Boolean = false,
    )

    private data class Extra(
        val applied: List<AppliedRow>,
        val allowed: AllowedNow?,
        val lastChangeMs: Long?,
        val desired: List<DesiredStateEntry>,
        val scheduleOn: Boolean?,
        val snapshot: StockSnapshotView?,
    )

    private data class Side(
        val hook: HookState?,
        val places: Int?,
        val holds: Map<String, ShieldHold>,
        val outcome: ApplyOutcome?,
        val connected: Map<Int, RadioGeneration>,
    )

    private sealed interface StateResult {
        data object None : StateResult

        data object Failed : StateResult

        data class Value(val state: ProtectionState) : StateResult
    }

    internal companion object {
        const val STOP_TIMEOUT_MS = 5_000L
        private const val TAG: String = "NjPolicy"
        private const val OVERRIDE_SOURCE: String = "override"
        private const val LOCKDOWN_ON_ATTACK_ID: String = "lockdown_on_attack"
        private const val AIRPLANE_ON_ATTACK_ID: String = "radio_kill_switch"
    }
}

/** The notice for the end of a restart that the user started, or null when it is done. */
internal fun restartNotice(outcome: RestartOutcome): ProtectNotice? = when (outcome) {
    RestartOutcome.DONE, RestartOutcome.ALREADY_RUNNING -> null
    RestartOutcome.CALL_ACTIVE -> ProtectNotice.RESTART_SKIPPED_CALL
    RestartOutcome.NO_ROOT, RestartOutcome.NOT_FOUND, RestartOutcome.FAILED -> ProtectNotice.RESTART_FAILED
}

/**
 * The rows of "Applied now" with the feature title. A row of a feature that no descriptor names shows
 * the built-in title, or the feature ID when there is none. The order stays newest first.
 */
internal fun appliedItems(rows: List<AppliedRow>, descriptors: List<FeatureDescriptor>): List<AppliedItem> {
    val titles = descriptors.associate { it.id to it.title }
    return rows.map { row ->
        AppliedItem(
            featureId = row.featureId,
            key = ShieldKey.of(row.featureId),
            title = titles[row.featureId],
            sim = row.sim,
            state = row.state,
            readbackMs = row.readbackMs,
            heldReason = row.heldReason,
            failureReason = row.failureReason,
        )
    }
}

/**
 * Whether an attack rule is on, from the desired value of its feature. "on" and an automatic value
 * (starts with "auto") are on. "off" is off. A feature with no entry is not known: null.
 */
internal fun attackChoice(desired: List<DesiredStateEntry>, featureId: String): Boolean? {
    val value = desired.firstOrNull { it.featureId == featureId }?.value ?: return null
    return when {
        value == "off" -> false
        value == "on" || value.startsWith("auto") -> true
        else -> null
    }
}

/**
 * The radio generation that [live] uses now, or null when the data is stale, there is no serving cell,
 * or the serving network is not a cellular generation (Wi-Fi calling, none, not specified).
 */
internal fun connectedGeneration(live: RadioLive): RadioGeneration? {
    if (live.stale) return null
    return when (live.serving?.netType) {
        NetType.NET_TYPE_NR_SA, NetType.NET_TYPE_NR_NSA, NetType.NET_TYPE_NTN_NR -> RadioGeneration.G5
        NetType.NET_TYPE_LTE, NetType.NET_TYPE_NTN_NB_IOT -> RadioGeneration.G4
        NetType.NET_TYPE_UMTS -> RadioGeneration.G3
        NetType.NET_TYPE_GSM -> RadioGeneration.G2
        else -> null
    }
}
