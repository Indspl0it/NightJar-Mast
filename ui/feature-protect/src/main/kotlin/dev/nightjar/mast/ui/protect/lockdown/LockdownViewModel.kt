package dev.nightjar.mast.ui.protect.lockdown

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dagger.hilt.android.lifecycle.HiltViewModel
import dev.nightjar.mast.core.api.feature.FeatureDescriptorSource
import dev.nightjar.mast.core.api.feature.StringRef
import dev.nightjar.mast.core.api.model.policy.Level
import dev.nightjar.mast.core.api.model.policy.LockdownEnd
import dev.nightjar.mast.core.api.read.AllowedNow
import dev.nightjar.mast.core.api.read.JournalReadModel
import dev.nightjar.mast.core.api.read.ProtectionState
import dev.nightjar.mast.core.api.read.ProtectionStateReader
import dev.nightjar.mast.core.api.security.NjLog
import dev.nightjar.mast.core.api.service.control.CallActivity
import dev.nightjar.mast.core.api.service.control.CallContext
import dev.nightjar.mast.core.api.service.control.PolicyEngineApi
import dev.nightjar.mast.dal.api.plugin.SimSlot
import dev.nightjar.mast.ui.protect.home.vm.effectiveLevel
import dev.nightjar.mast.ui.protect.shield.ShieldVoiceHold
import dev.nightjar.mast.ui.protect.shield.ShieldVoiceHolds
import dev.nightjar.mast.ui.protect.state.lockdown.LockdownUntil
import dev.nightjar.mast.ui.protect.state.lockdown.lockdownUntil
import dev.nightjar.mast.ui.protect.state.simcount.ProtectSimCount
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.getAndUpdate
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.onStart
import kotlinx.coroutines.flow.shareIn
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.Optional
import javax.inject.Inject

/** What keeps working during a lockdown. */
enum class KeepsWorking { CALLS_4G_5G, MOBILE_DATA }

/** What a lockdown stops. */
enum class Stops { TWO_G_THREE_G, UNKNOWN_TOWERS, UNENCRYPTED_LINKS }

/** The note under the duration chips, or the result of "Lock down". */
enum class LockdownNote {
    /** "Here" is selected, but NightJar has no policy engine to find the place. */
    HERE_NOT_AVAILABLE,

    /** "Here" is selected: Lockdown ends when the phone leaves this place. */
    HERE_INFO,

    /** "Lock down" has no enforcement path yet. Nothing changed. */
    NOT_AVAILABLE_YET,

    /** Lockdown could not be saved. Nothing changed. */
    FAILED,

    /** "End lockdown" or "Cancel lockdown" did not finish. Lockdown stays on. */
    END_FAILED,
}

/**
 * The lockdown sheet state.
 *
 * @property simIndex The SIM slot index, or null for all SIMs.
 * @property titleNumber The SIM number from 1 in the title, or null when the sheet is for the whole
 *   phone (one SIM, no SIM, or a SIM that is not in the phone).
 * @property keepsWorking The "Keeps working" column, in order.
 * @property stops The "Stops" column, in order. "Unknown towers" shows only when its mechanism is proven.
 * @property durations The "For how long" chips, in order.
 * @property selected The index of the selected duration.
 * @property saving True while the Lockdown is being saved.
 * @property done True when the Lockdown is saved and applies now: the sheet closes.
 * @property issues The changes of the Lockdown that failed or wait. The sheet stays open and lists them.
 * @property issueTitles The feature titles for the IDs in [issues], when a descriptor has one.
 * @property opening The number of the opening of the sheet that this state belongs to. A state
 * with an older number is stale and must not close the sheet.
 * @property allowed The radio that each SIM allows now. The sheet previews the radio after lockdown from it.
 *   Null when no read model is bound: the sheet shows no preview.
 * @property fromLevel The level that lockdown replaces, for the line "Changes from Guard". Null when not known.
 * @property call The call state from Android. While a call is active NightJar changes nothing, so a
 *   Lockdown started now waits and the sheet shows the call-held list.
 * @property voiceHolds Why 2G stays on, by SIM slot index, for each SIM that has a reason now.
 * @property voiceKnown True when a voice hold source is bound. Without one the sheet has no voice line.
 * @property until When the active Lockdown ends, or null when no Lockdown is active or it is not known.
 * @property ending True while "End lockdown" or "Cancel lockdown" runs.
 */
data class LockdownUiState(
    val simIndex: Int? = null,
    val titleNumber: Int? = null,
    val keepsWorking: List<KeepsWorking> = KeepsWorking.entries,
    val stops: List<Stops> = lockdownStops(unknownTowersProven = false),
    val durations: List<LockdownEnd> = LOCKDOWN_DURATIONS,
    val selected: Int = 0,
    val note: LockdownNote? = null,
    val saving: Boolean = false,
    val done: Boolean = false,
    val opening: Int = 0,
    val issues: LockdownIssues = LockdownIssues(),
    val issueTitles: Map<String, StringRef> = emptyMap(),
    val allowed: AllowedNow? = null,
    val fromLevel: Level? = null,
    val call: CallActivity = CallActivity.IDLE,
    val voiceHolds: Map<Int, ShieldVoiceHold> = emptyMap(),
    val voiceKnown: Boolean = false,
    val until: LockdownUntil? = null,
    val ending: Boolean = false,
) {
    /** True when the Lockdown waits for a call to end: changes are pending and a call is active. */
    val heldByCall: Boolean get() = call != CallActivity.IDLE && issues.pending.isNotEmpty()
}

/** The duration chips: "1 hour", "Here", "Until I stop". */
val LOCKDOWN_DURATIONS: List<LockdownEnd> = listOf(LockdownEnd.ONE_HOUR, LockdownEnd.HERE, LockdownEnd.UNTIL_STOPPED)

/** The "Stops" column. "Unknown towers" shows only when its mechanism is proven. */
fun lockdownStops(unknownTowersProven: Boolean): List<Stops> =
    Stops.entries.filter { it != Stops.UNKNOWN_TOWERS || unknownTowersProven }

/**
 * The lockdown sheet model, for the sheet that Protect, the level control, a deep link and the
 * Quick Settings tile open.
 *
 * "Lock down" starts a Lockdown through the policy engine on the SIM of the sheet, or on every SIM.
 * For "Here" the engine takes the current place; without a known place the Lockdown lasts until
 * the user stops it. The sheet closes when the Lockdown is saved. Without a policy engine the sheet
 * says that Lockdown is not available yet.
 *
 * When a change waits, the sheet stays open. During a call it lists the changes that wait for the end of
 * the call and the ones already on, with "Cancel lockdown". Otherwise it lists the held and failed
 * changes and the applied ones by SIM, with "End lockdown". Both end the Lockdown through the policy
 * engine at once; the sheet closes when that is done.
 */
@HiltViewModel
class LockdownViewModel internal constructor(
    reader: ProtectionStateReader?,
    private val engine: PolicyEngineApi? = null,
    private val descriptorSource: FeatureDescriptorSource? = null,
    journal: JournalReadModel? = null,
    calls: CallContext = CallContext.NONE,
    voiceHolds: ShieldVoiceHolds? = null,
) : ViewModel() {
    @Inject
    internal constructor(
        reader: Optional<ProtectionStateReader>,
        engine: Optional<PolicyEngineApi>,
        descriptorSource: Optional<FeatureDescriptorSource>,
        journal: Optional<JournalReadModel>,
        calls: Optional<CallContext>,
        voiceHolds: Optional<ShieldVoiceHolds>,
    ) : this(
        reader.orElse(null),
        engine.orElse(null),
        descriptorSource.orElse(null),
        journal.orElse(null),
        calls.orElse(CallContext.NONE),
        voiceHolds.orElse(null),
    )

    private val local = MutableStateFlow(LocalState())

    /** The SIMs in the phone from the last state, or null when not known. */
    @Volatile
    private var sims: List<SimSlot>? = null

    private val states: Flow<ProtectionState?> = reader?.let { source ->
        source.state()
            .map<ProtectionState, ProtectionState?> { it }
            .catch { error ->
                if (error is CancellationException) throw error
                NjLog.w(TAG, "lockdown sheet: protection state not readable: ${error.javaClass.simpleName}")
                emit(null)
            }
            .onStart { emit(null) }
            // Shared: the sheet state and the voice holds read it, and the reader is subscribed once.
            .shareIn(viewModelScope, SharingStarted.WhileSubscribed(STOP_TIMEOUT_MS), replay = 1)
    } ?: flowOf(null)

    /**
     * Why 2G stays on, by SIM slot index, for each SIM of the phone that has a reason now. A source that
     * fails gives no reason for that SIM: the sheet then shows only the general voice line.
     */
    @OptIn(ExperimentalCoroutinesApi::class)
    private val holdsFlow: Flow<Map<Int, ShieldVoiceHold>> = voiceHolds?.let { source ->
        states
            .map { state -> ProtectSimCount.sims(state).orEmpty().filter { !it.isDevice }.map { it.index }.sorted() }
            .distinctUntilChanged()
            .flatMapLatest { indices ->
                if (indices.isEmpty()) {
                    flowOf(emptyMap())
                } else {
                    combine(indices.map { index -> holdOf(source, index) }) { pairs ->
                        pairs.mapNotNull { (index, hold) -> hold?.let { index to it } }.toMap()
                    }
                }
            }
    } ?: flowOf(emptyMap())

    private fun holdOf(source: ShieldVoiceHolds, index: Int): Flow<Pair<Int, ShieldVoiceHold?>> =
        source.hold(BLOCK_2G_FEATURE, index)
            .map<ShieldVoiceHold?, Pair<Int, ShieldVoiceHold?>> { index to it }
            .onStart { emit(index to null) }
            .catch { error ->
                if (error is CancellationException) throw error
                NjLog.w(TAG, "lockdown sheet: voice hold of SIM ${index + 1}: ${error.javaClass.simpleName}")
                emit(index to null)
            }

    private val sideFlow: Flow<Side> = combine(calls.state, holdsFlow) { call, holds -> Side(call, holds) }

    private val voiceKnown: Boolean = voiceHolds != null

    /** The allowed radio now. A read model that fails gives no preview, never a wrong one. */
    private val allowedFlow: Flow<AllowedNow?> = journal?.allowedNow()
        ?.map<AllowedNow, AllowedNow?> { it }
        ?.catch { error ->
            if (error is CancellationException) throw error
            emit(null)
        }
        ?.onStart { emit(null) }
        ?: flowOf(null)

    /** The single sheet state. */
    val uiState: StateFlow<LockdownUiState> = combine(
        states,
        local,
        allowedFlow,
        sideFlow,
    ) { state, local, allowed, side ->
        sims = ProtectSimCount.sims(state)
        LockdownUiState(
            simIndex = local.simIndex,
            titleNumber = ProtectSimCount.titleNumber(local.simIndex, sims),
            selected = local.selected,
            note = local.note,
            saving = local.saving,
            done = local.done,
            opening = local.opening,
            issues = local.issues,
            issueTitles = local.issueTitles,
            allowed = allowed,
            fromLevel = state?.let(::effectiveLevel),
            call = side.call,
            voiceHolds = side.holds,
            voiceKnown = voiceKnown,
            until = lockdownUntil(state),
            ending = local.ending,
        )
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(STOP_TIMEOUT_MS), LockdownUiState())

    /**
     * Starts a new opening of the sheet for [simIndex] and returns its number. It clears the state of an earlier opening
     * (done, saving, note, duration), so a sheet that opens again never closes at once.
     */
    fun show(simIndex: Int?): Int {
        val before = local.getAndUpdate { LocalState(simIndex = simIndex, opening = it.opening + 1) }
        NjLog.i(
            TAG,
            "lockdown sheet: open sim=${simIndex?.let { it + 1 } ?: "all"} done_at_open=${if (before.done) "yes" else "no"}",
        )
        return before.opening + 1
    }

    /** The user selected a duration chip. An index out of range is ignored. */
    fun onSelectDuration(index: Int) {
        if (index !in LOCKDOWN_DURATIONS.indices || local.value.saving) return
        val here = LOCKDOWN_DURATIONS[index] == LockdownEnd.HERE
        val note = when {
            !here -> null
            engine == null -> LockdownNote.HERE_NOT_AVAILABLE
            else -> LockdownNote.HERE_INFO
        }
        local.update { it.copy(selected = index, note = note) }
    }

    /** The user tapped "Lock down". Ignored while a save runs. */
    fun onLockDown() {
        val ui = uiState.value
        val end = LOCKDOWN_DURATIONS.getOrNull(ui.selected) ?: LockdownEnd.UNTIL_STOPPED
        if (ui.saving || ui.done) {
            NjLog.i(TAG, "lockdown tap: end=${end.logName()} result=dropped:${if (ui.saving) "saving" else "done"}")
            return
        }
        val policy = engine
        if (policy == null) {
            NjLog.i(TAG, "lockdown tap: end=${end.logName()} result=no_engine")
            local.update { it.copy(note = LockdownNote.NOT_AVAILABLE_YET) }
            return
        }
        // One SIM or no SIM: the lockdown applies to the whole phone.
        val sim = ProtectSimCount.target(ui.simIndex, sims)
        local.update { it.copy(saving = true, note = null, issues = LockdownIssues(), issueTitles = emptyMap()) }
        NjLog.i(TAG, "lockdown tap: end=${end.logName()} result=sent")
        viewModelScope.launch {
            var issues = LockdownIssues()
            val result = try {
                // The user asked for this Lockdown. Closing the sheet clears this view model and
                // cancels its scope. NonCancellable lets a started Lockdown finish instead of
                // stopping half way.
                issues = withContext(NonCancellable) { policy.lockdown(sim, end) }.issues()
                null
            } catch (error: CancellationException) {
                throw error
            } catch (_: Exception) {
                LockdownNote.FAILED
            }
            NjLog.i(TAG, "lockdown save: ${if (result == null) "saved" else "failed"}")
            NjLog.i(TAG, "lockdown result: failed=${issues.failed.size} pending=${issues.pending.size}")
            val titles = if (issues.none) emptyMap() else issueTitles(issues)
            // The sheet closes only when every change is on. Otherwise it stays open and lists them.
            local.update {
                it.copy(
                    saving = false,
                    note = result,
                    done = result == null && issues.none,
                    issues = issues,
                    issueTitles = titles,
                )
            }
        }
    }

    /**
     * "End lockdown" on the result sheet, or "Cancel lockdown" on the call-held sheet: one tap ends the
     * Lockdown through the policy engine. The sheet closes when it is done. A failure keeps the sheet open
     * and says so; the user can tap again. A tap while it runs does nothing.
     */
    fun onEndLockdown() {
        val policy = engine
        if (policy == null) {
            local.update { it.copy(note = LockdownNote.NOT_AVAILABLE_YET) }
            return
        }
        var start = false
        local.update {
            start = !it.ending
            if (start) it.copy(ending = true, note = null) else it
        }
        if (!start) return
        viewModelScope.launch {
            val ended = try {
                // The user asked for this end. Closing the sheet must not stop it half way.
                withContext(NonCancellable) { policy.endLockdown() }
                true
            } catch (error: CancellationException) {
                local.update { it.copy(ending = false) }
                throw error
            } catch (error: Exception) {
                NjLog.w(TAG, "lockdown end: failed ${error.javaClass.simpleName}")
                false
            }
            NjLog.i(TAG, "lockdown end: ${if (ended) "done" else "failed"}")
            local.update {
                if (ended) {
                    it.copy(ending = false, done = true)
                } else {
                    it.copy(ending = false, note = LockdownNote.END_FAILED)
                }
            }
        }
    }

    /** The feature titles of [issues] from the descriptors. An unknown or failed lookup gives no title. */
    private suspend fun issueTitles(issues: LockdownIssues): Map<String, StringRef> {
        val source = descriptorSource ?: return emptyMap()
        val wanted = (issues.failed + issues.pending).toSet()
        return try {
            source.descriptors().filter { it.id in wanted }.associate { it.id to it.title }
        } catch (error: CancellationException) {
            throw error
        } catch (_: Exception) {
            emptyMap()
        }
    }

    private fun LockdownEnd.logName(): String = when (this) {
        LockdownEnd.ONE_HOUR -> "one_hour"
        LockdownEnd.HERE -> "here"
        LockdownEnd.UNTIL_STOPPED -> "until_stopped"
    }

    private data class LocalState(
        val simIndex: Int? = null,
        val selected: Int = 0,
        val note: LockdownNote? = null,
        val saving: Boolean = false,
        val done: Boolean = false,
        val opening: Int = 0,
        val issues: LockdownIssues = LockdownIssues(),
        val issueTitles: Map<String, StringRef> = emptyMap(),
        val ending: Boolean = false,
    )

    private data class Side(val call: CallActivity, val holds: Map<Int, ShieldVoiceHold>)

    private companion object {
        const val STOP_TIMEOUT_MS = 5_000L
        const val TAG = "NjPolicy"

        /** The feature whose 2G block the voice guard holds back. Lockdown blocks 2G through it. */
        const val BLOCK_2G_FEATURE: String = "block_2g"
    }
}
