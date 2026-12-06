package dev.nightjar.mast.policy.autoblock

import dev.nightjar.mast.core.api.event.EventBus
import dev.nightjar.mast.core.api.event.EventFilter
import dev.nightjar.mast.core.api.event.EventType
import dev.nightjar.mast.core.api.model.AreaKey
import dev.nightjar.mast.core.api.model.CellKeys
import dev.nightjar.mast.core.api.model.tower.TowerState
import dev.nightjar.mast.core.api.model.tower.TowerStateMark
import dev.nightjar.mast.core.api.model.tower.TowerStateSetter
import dev.nightjar.mast.core.api.security.NjLog
import dev.nightjar.mast.dal.api.plugin.SimSlot
import dev.nightjar.mast.policy.reconcile.servicelost.ServiceLostWatcher
import dev.nightjar.mast.policy.triggers.untrusted.UntrustedTowerTrigger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.launch
import nightjar.contract.v1.CellObserved
import nightjar.contract.v1.EnforcementEvent
import nightjar.contract.v1.NormalizedEvent
import nightjar.contract.v1.RegistrationState
import java.util.concurrent.atomic.AtomicBoolean

/**
 * The automatic block of a tower that the app marked as untrusted from evidence.
 *
 * What it decides:
 * - **Which towers to block.** An app mark ([TowerStateSetter.APP], [TowerState.UNTRUSTED]) is a
 *   block, unless the app lifted it before in the area where the phone is now ([BlockSuppression]).
 *   [blocks] lists them, the newest first. [active] is the one the phone avoids: none while the user
 *   marked any tower as untrusted, because the mark of the user always blocks and comes first.
 * - **Never during a call.** This class does not apply anything. The block is a wanted state. The
 *   one apply path of the enforcement runtime skips every change while a call is active, and the
 *   reconciler runs once when the call ends. The block therefore lands after the call.
 * - **Registration events, no timer.** After the block is applied, a watch follows each SIM:
 *   - the SIM registers on another tower: the watch turns [BlockPhase.HELD] and the block stays;
 *   - the SIM searches or reports no service before that: the app lifts the block at once, records
 *     the tower and the area so it never blocks the tower again there, and tells the user. The phone
 *     must never stay unreachable because of an app block, and no timer can say that a search is lost.
 *   A SIM that reports no service while the block is held keeps it: the user accepts that.
 * - **Refused blocks.** A block that the change path refuses or that fails is reported once for each
 *   SIM and tower. The app does not try it again by itself.
 * - **The user's mark.** A tower that the user marked as untrusted is never lifted, and the watch
 *   ignores it.
 * - **Restore everything.** [releaseAll] ends every app block and records the towers and the area,
 *   so the app does not block them again right after the restore.
 *
 * One coroutine handles every input in order, so the state needs no lock and no I/O runs under one.
 * The watches and the suppressions go to the [ledger] before a block starts and before a lift is
 * shown, so a kill of the app at any point leaves a state that the next run continues from.
 * There is no timer and no retry: each step waits for the next event that can change the outcome.
 *
 * @param bus the event bus. The coordinator reads cell, registration and enforcement events.
 * @param marks the tower marks that the app made, now and after each change.
 * @param userMarked the cell keys that the user marked as untrusted, now and after each change.
 * @param areas the keys of the area where the phone is, primary first, now and after each change.
 *   An empty list means the area is not known.
 * @param ledger the saved watches and suppressions.
 * @param notices the messages to the user.
 * @param probe reads whether the block is applied on a SIM.
 * @param wallMs the wall clock, in UTC epoch milliseconds.
 */
@Suppress("LongParameterList", "TooManyFunctions")
class AutoBlockCoordinator(
    private val bus: EventBus,
    private val marks: Flow<List<TowerStateMark>>,
    private val userMarked: Flow<Set<String>>,
    private val areas: Flow<List<AreaKey>>,
    private val ledger: AutoBlockLedger,
    private val notices: AutoBlockNotices,
    private val probe: AppliedBlockProbe = AppliedBlockProbe.NONE,
    private val wallMs: () -> Long = System::currentTimeMillis,
) {
    private sealed interface Input {
        data class Marks(val value: List<TowerStateMark>) : Input
        data class UserMarked(val value: Set<String>) : Input
        data class Areas(val value: List<AreaKey>) : Input
        data class Event(val event: NormalizedEvent) : Input
        data class Release(val done: CompletableDeferred<Unit>) : Input
    }

    private val inbox = Channel<Input>(Channel.UNLIMITED)
    private val running = AtomicBoolean(false)

    private val blocksFlow = MutableStateFlow<List<AppBlock>>(emptyList())
    private val activeFlow = MutableStateFlow<AppBlock?>(null)
    private val loadedFlow = MutableStateFlow(false)

    /** Every app block that is wanted now, the newest first. */
    val blocks: StateFlow<List<AppBlock>> = blocksFlow.asStateFlow()

    /**
     * The block that the phone avoids now, or null. Null while the user marked any tower as untrusted
     * (the user's mark wins) and while no app block is wanted.
     */
    val active: StateFlow<AppBlock?> = activeFlow.asStateFlow()

    /** True after the marks, the user's marks and the saved state are read. [blocks] and [active] are valid then. */
    val loaded: StateFlow<Boolean> = loadedFlow.asStateFlow()

    // State. Only the coroutine of [run] reads or writes it.
    private var appMarks: List<TowerStateMark> = emptyList()
    private var userCells: Set<String> = emptySet()
    private var currentAreas: List<AreaKey> = emptyList()
    private var suppressions: List<BlockSuppression> = emptyList()
    private val watches = HashMap<Int, BlockWatch>()
    private val lastRegistered = HashMap<Int, String>()

    // The watches that the ledger held at start and that the phone still had in force. If the start-up
    // reconcile ends the block and then applies it again, that apply is the same block: the user already
    // got the notice for it, so it gets no second one, and the phase of the old watch carries over.
    private val restored = HashMap<Int, BlockWatch>()

    // A failed or refused block is reported once for each SIM and tower, not on every pass of the reconciler.
    private val failedNoticed = HashSet<Pair<Int, String>>()
    private var gotMarks = false
    private var gotUser = false

    /**
     * Starts the coordinator in [scope]. Cancel the returned job to stop it. Call it once at a time.
     */
    fun start(scope: CoroutineScope): Job {
        check(running.compareAndSet(false, true)) { "The auto-block coordinator is already running." }
        return scope.launch { run() }
    }

    /**
     * Ends every app block and records that the app never blocks those towers again in the area
     * where the phone is. Returns after the state is saved and [blocks] is updated. Does nothing
     * when the coordinator is not running.
     */
    suspend fun releaseAll() {
        if (!running.get()) return
        val done = CompletableDeferred<Unit>()
        inbox.send(Input.Release(done))
        // The loop may have ended before it saw the request. Nothing is left to release then.
        if (!running.get()) done.complete(Unit)
        done.await()
    }

    private suspend fun run() = coroutineScope {
        launch { marks.catching("tower marks").collect { inbox.send(Input.Marks(it)) } }
        launch { userMarked.catching("user marks").collect { inbox.send(Input.UserMarked(it)) } }
        launch { areas.catching("areas").collect { inbox.send(Input.Areas(it)) } }
        launch { bus.events(FILTER).catching("events").collect { inbox.send(Input.Event(it)) } }
        try {
            load()
            for (input in inbox) handle(input)
        } finally {
            running.set(false)
            while (true) {
                val left = inbox.tryReceive().getOrNull() ?: break
                if (left is Input.Release) left.done.complete(Unit)
            }
        }
    }

    private fun <T> Flow<T>.catching(what: String): Flow<T> = catch { error ->
        NjLog.w(TAG, "The $what cannot be read. The last value stays.", error)
    }

    private suspend fun load() {
        val saved = ledger.load()
        suppressions = saved.suppressions
        for (watch in saved.watches) {
            // The state of the phone decides: a block that is not in force has no watch.
            val kept = when (probe.isApplied(SimSlot(watch.sim))) {
                false -> null
                true -> watch.copy(applied = true)
                null -> watch
            } ?: continue
            watches[watch.sim] = kept
            if (kept.applied) restored[watch.sim] = kept
        }
        if (watches.size != saved.watches.size) persist()
    }

    private suspend fun handle(input: Input) {
        try {
            when (input) {
                is Input.Marks -> {
                    appMarks = input.value.filter { it.state == TowerState.UNTRUSTED && it.setBy == TowerStateSetter.APP }
                    gotMarks = true
                    refresh()
                }
                is Input.UserMarked -> {
                    userCells = input.value
                    gotUser = true
                    refresh()
                }
                is Input.Areas -> {
                    currentAreas = input.value
                    refresh()
                }
                is Input.Event -> onEvent(input.event)
                is Input.Release -> {
                    try {
                        release()
                    } finally {
                        input.done.complete(Unit)
                    }
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (@Suppress("TooGenericExceptionCaught") e: Exception) {
            // One bad input never ends the coordinator. The next event runs again.
            NjLog.w(TAG, "The automatic block could not handle one input.", e)
        }
    }

    // ---- blocks ----

    private fun candidates(): List<AppBlock> = appMarks
        .filter { it.cellKey !in userCells && !isSuppressed(it.cellKey) }
        .sortedWith(compareByDescending<TowerStateMark> { it.setAtMs }.thenBy { it.cellKey })
        .map { AppBlock(it.cellKey, it.areaKey, it.setAtMs) }

    private fun isSuppressed(cellKey: String): Boolean {
        val here = currentAreas.map { it.text }.toSet()
        return suppressions.any { it.cellKey == cellKey && (it.area == null || here.isEmpty() || it.area in here) }
    }

    /** Publishes the blocks and drops the watches of a block that is no longer the active one. */
    private suspend fun refresh() {
        if (!gotMarks || !gotUser) return
        val wanted = candidates()
        val chosen = if (userCells.isEmpty()) wanted.firstOrNull() else null
        blocksFlow.value = wanted
        activeFlow.value = chosen
        loadedFlow.value = true
        // Memory of a block that is no longer the active one is gone with it.
        restored.values.removeAll { it.cellKey != chosen?.cellKey }
        failedNoticed.removeAll { it.second != chosen?.cellKey }
        val stale = watches.filterValues { it.cellKey != chosen?.cellKey }.keys.toList()
        if (stale.isNotEmpty()) {
            stale.forEach { watches.remove(it) }
            persist()
        }
    }

    private fun addSuppressions(cellKey: String, reason: SuppressionReason) {
        val now = wallMs()
        val places: List<String?> = currentAreas.map { it.text }.distinct().ifEmpty { listOf(null) }
        var list = suppressions
        for (place in places) {
            if (list.none { it.cellKey == cellKey && it.area == place }) {
                list = list + BlockSuppression(cellKey, place, now, reason)
            }
        }
        suppressions = FileAutoBlockLedger.clean(AutoBlockLedgerState(suppressions = list)).suppressions
    }

    private suspend fun persist() {
        val state = AutoBlockLedgerState(watches.values.sortedBy { it.sim }, suppressions)
        if (!ledger.save(state)) NjLog.w(TAG, "The automatic block state cannot be saved. It stays in memory.")
    }

    private suspend fun release() {
        for (block in candidates()) addSuppressions(block.cellKey, SuppressionReason.RESTORE_EVERYTHING)
        watches.clear()
        // The record goes to disk first, then the block ends.
        persist()
        refresh()
    }

    // ---- events ----

    private suspend fun onEvent(event: NormalizedEvent) {
        event.cell_observed?.let { onCell(event.sim, it) }
        event.registration_state?.let { onRegistration(event.sim, it) }
        event.enforcement_event?.let { onEnforcement(event, it) }
    }

    /** The SIM is registered on another tower than the blocked one: the block holds. */
    private suspend fun onCell(sim: Int, cell: CellObserved) {
        if (sim < 0 || !cell.serving || !cell.registered) return
        val key = cell.cell?.let { CellKeys.fromProto(it) } ?: return
        lastRegistered[sim] = key
        val watch = watches[sim] ?: return
        if (watch.phase == BlockPhase.PENDING && watch.applied && key != watch.cellKey) hold(watch)
    }

    /**
     * The first registration event after the block applied that shows no registration elsewhere
     * lifts the block. The phone must never stay unreachable because of an app block, and no timer
     * can say that a search is lost, so a search (or any state without service) counts as no service.
     * A SIM that registered on another tower keeps the block: its watch is held, and [onCell] holds it.
     */
    private suspend fun onRegistration(sim: Int, state: RegistrationState) {
        if (sim < 0 || !state.sim_present) return
        val watch = watches[sim] ?: return
        if (watch.phase != BlockPhase.PENDING || !watch.applied) return
        if (state.state in NO_SERVICE) lift(watch)
    }

    private suspend fun hold(watch: BlockWatch) {
        watches[watch.sim] = watch.copy(phase = BlockPhase.HELD)
        persist()
    }

    /**
     * No service before the SIM registered elsewhere: the app ends the block, records the tower and the
     * area, then tells the user. The phone goes back to the tower and stays connected.
     */
    private suspend fun lift(watch: BlockWatch) {
        // The mark of the user is never lifted. A watch of a tower that the user marked is not valid.
        if (watch.cellKey in userCells || watch.cellKey != activeFlow.value?.cellKey) {
            watches.remove(watch.sim)
            persist()
            return
        }
        addSuppressions(watch.cellKey, SuppressionReason.NO_SERVICE_LIFT)
        // Every SIM follows the same block, so a lift ends the watches of all of them.
        watches.values.removeAll { it.cellKey == watch.cellKey }
        persist()
        refresh()
        notices.lifted(SimSlot(watch.sim), watch.cellKey)
    }

    private suspend fun onEnforcement(event: NormalizedEvent, change: EnforcementEvent) {
        if (change.feature_id != UntrustedTowerTrigger.FEATURE) return
        val sim = (if (event.sim >= 0) event.sim else ServiceLostWatcher.simOfTarget(change.target)) ?: return
        if (sim < 0) return
        when (change.phase) {
            EnforcementEvent.Phase.PHASE_BEGIN -> onBegin(sim)
            EnforcementEvent.Phase.PHASE_APPLIED -> onApplied(sim)
            EnforcementEvent.Phase.PHASE_ABORTED -> onAborted(sim)
            EnforcementEvent.Phase.PHASE_FAILED -> onFailed(sim)
            EnforcementEvent.Phase.PHASE_REVERTED -> {
                if (watches.remove(sim) != null) persist()
            }
            else -> Unit
        }
    }

    /** A change of the avoid feature starts while a block is wanted: the watch exists before the change. */
    private suspend fun onBegin(sim: Int) {
        val block = activeFlow.value ?: return
        if (watches[sim]?.cellKey == block.cellKey) return
        watches[sim] = BlockWatch(sim, block.cellKey)
        persist()
    }

    private suspend fun onApplied(sim: Int) {
        val block = activeFlow.value ?: return
        // A change that switched the feature off is not a block. The phone says what is in force.
        val inForce = probe.isApplied(SimSlot(sim)) ?: true
        if (!inForce) {
            dropUnapplied(sim)
            return
        }
        val known = watches[sim]?.takeIf { it.cellKey == block.cellKey }
        // The device-wide copy and the SIM copy of one event both come here: the second changes nothing.
        if (known != null && known.applied) {
            // The block of the ledger is still in force: it is not a new block, and its memory is used up.
            restored.remove(sim)
            return
        }
        val elsewhere = lastRegistered[sim]?.let { it != block.cellKey } == true
        // The same block that the ledger held at start, applied again by the start-up reconcile: the
        // old phase carries over and the user gets no second notice.
        val prior = restored.remove(sim)?.takeIf { it.cellKey == block.cellKey }
        val phase = if (elsewhere || prior?.phase == BlockPhase.HELD) BlockPhase.HELD else BlockPhase.PENDING
        watches[sim] = BlockWatch(sim, block.cellKey, phase, applied = true)
        failedNoticed.removeAll { it.first == sim }
        persist()
        if (prior == null) notices.blocked(SimSlot(sim), block.cellKey)
    }

    private suspend fun dropUnapplied(sim: Int) {
        val watch = watches[sim] ?: return
        if (!watch.applied) {
            watches.remove(sim)
            persist()
        }
    }

    /**
     * The change was refused or stopped after it began (a check before the apply, a value that moved, an
     * apply that the phone refused). The block did not apply, so the watch goes. For the block that is
     * wanted now, the user is told once that it did not apply. A watch of a tower that is no longer the
     * active block is dropped without a notice.
     */
    private suspend fun onAborted(sim: Int) {
        val watch = watches[sim] ?: return
        if (watch.applied) return
        dropUnapplied(sim)
        if (watch.cellKey == activeFlow.value?.cellKey) reportFailed(sim, watch.cellKey)
    }

    private suspend fun onFailed(sim: Int) {
        val watch = watches[sim] ?: return
        if (watch.applied) return
        watches.remove(sim)
        persist()
        // A failed block is reported once. The app does not try it again.
        reportFailed(sim, watch.cellKey)
    }

    /** Tells the user once for this SIM and tower that the block did not apply. */
    private fun reportFailed(sim: Int, cellKey: String) {
        if (failedNoticed.add(sim to cellKey)) notices.failed(SimSlot(sim), cellKey)
    }

    private companion object {
        const val TAG: String = "NjAutoBlock"

        val FILTER = EventFilter(
            types = setOf(EventType.CELL_OBSERVED, EventType.REGISTRATION_STATE, EventType.ENFORCEMENT_EVENT),
        )

        // No service after the block applied. A search counts too: the phone must never stay unreachable
        // because of an app block, and only an event can end the wait, so the first event without a
        // registration elsewhere lifts the block. Radio off (deregistered) is not a loss of service
        // because of a block and does not count.
        val NO_SERVICE = setOf(
            RegistrationState.State.STATE_SEARCHING,
            RegistrationState.State.STATE_NO_SERVICE,
            RegistrationState.State.STATE_LIMITED_SERVICE,
            RegistrationState.State.STATE_EMERGENCY_ONLY,
            RegistrationState.State.STATE_DENIED,
        )
    }
}
