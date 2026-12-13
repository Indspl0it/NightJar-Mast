package dev.nightjar.mast.app.wiring.readmodels

import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent
import dev.nightjar.mast.app.wiring.resume.ResumeSignal
import dev.nightjar.mast.store.radio.TableChanges
import dev.nightjar.mast.core.api.feature.FeatureDescriptorSource
import dev.nightjar.mast.core.api.read.HealthFeed
import dev.nightjar.mast.core.api.read.HeldReason
import dev.nightjar.mast.core.api.read.JournalReadModel
import dev.nightjar.mast.core.api.read.WifiCallingMode
import dev.nightjar.mast.core.api.service.control.CallActivity
import dev.nightjar.mast.core.api.service.control.CallContext
import dev.nightjar.mast.core.api.service.dispatch.IoDispatcher
import dev.nightjar.mast.core.api.store.JournalStore
import dev.nightjar.mast.dal.api.model.SimInfo
import dev.nightjar.mast.dal.api.plugin.SimSlot
import dev.nightjar.mast.dal.api.provider.SimProvider
import dev.nightjar.mast.core.api.read.RadioGeneration
import dev.nightjar.mast.enforcement.actions.block_2g.Enable2gReasonPort
import dev.nightjar.mast.enforcement.actions.block_2g.RootBinderEnable2gPort
import dev.nightjar.mast.enforcement.actions.cell_avoid.CellAvoidFeatures
import dev.nightjar.mast.enforcement.actions.root_toggle.RootTogglePort
import dev.nightjar.mast.enforcement.mechanisms.nettype.AllowedNetworkTypesPort
import dev.nightjar.mast.enforcement.mechanisms.nettype.MaskReading
import dev.nightjar.mast.enforcement.mechanisms.rootbinder.RootToggle
import dev.nightjar.mast.enforcement.readmodel.HeldChange
import dev.nightjar.mast.enforcement.readmodel.JournalContext
import dev.nightjar.mast.enforcement.readmodel.JournalContextSource
import dev.nightjar.mast.enforcement.readmodel.PausedChange
import dev.nightjar.mast.enforcement.readmodel.RadioGenerations
import dev.nightjar.mast.enforcement.readmodel.RadioReadback
import dev.nightjar.mast.enforcement.readmodel.SimReadback
import dev.nightjar.mast.enforcement.readmodel.StoreJournalReadModel
import dev.nightjar.mast.policy.reconcile.diff.CallHold
import dev.nightjar.mast.policy.reconcile.diff.DiffReconciler
import dev.nightjar.mast.policy.reconcile.diff.DriftKey
import dev.nightjar.mast.policy.reconcile.diff.DriftLedger
import dev.nightjar.mast.policy.reconcile.diff.RefusalCause
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.merge
import kotlinx.coroutines.flow.onEach
import java.util.concurrent.atomic.AtomicReference
import javax.inject.Provider
import javax.inject.Singleton

/**
 * Keeps the time at which each key first showed up while it stayed in the input. A key that is
 * still in [current] keeps its time from [previous]; a new key gets [nowMs]; a key that is gone
 * drops out. Pure: no clock, no state.
 */
internal fun <K> stampFirstSeen(previous: Map<K, Long>, current: Collection<K>, nowMs: Long): Map<K, Long> {
    val out = LinkedHashMap<K, Long>(current.size)
    for (key in current) out[key] = previous[key] ?: nowMs
    return out
}

/**
 * One event for each change of the SIM slots after the first value: a SIM added, removed or
 * swapped, or a subscription change. The first value is the state at collect, which the first
 * read already covers. Event-driven: [slots] emits at each subscription change.
 */
internal fun simChangeEvents(slots: Flow<List<SimInfo>>): Flow<Unit> =
    slots.distinctUntilChanged().drop(1).map { }

/**
 * The call holds of the SIMs that are present. At each change of [slots] the holds of a SIM that is
 * gone end through [retain], so a removed SIM never keeps a wait. An empty slot list means the SIMs
 * are not known yet: nothing is removed then. Event-driven: [slots] emits at each subscription change.
 */
internal fun presentCallHolds(
    holds: Flow<Set<CallHold>>,
    slots: Flow<List<SimInfo>>,
    retain: (Set<SimSlot>) -> Unit,
): Flow<Set<CallHold>> {
    val present = slots
        .map { list -> list.filter { it.present }.mapTo(HashSet()) { it.slot }.takeIf { list.isNotEmpty() } }
        .distinctUntilChanged()
        .onEach { known -> if (known != null) retain(known) }
    return combine(holds, present) { held, known ->
        if (known == null) held else held.filterTo(HashSet()) { it.sim.isDevice || it.sim in known }
    }
}

/** The held reason that a remembered refusal gives, or null when the cause is not a wait the screens name. */
internal fun heldReasonOf(cause: RefusalCause): HeldReason? = when (cause) {
    RefusalCause.HOOK_NOT_LINKED -> HeldReason.WAITING_FOR_HOOK
    RefusalCause.LOOP_GUARD,
    RefusalCause.CAPABILITY_MISSING,
    RefusalCause.UNSUPPORTED,
    RefusalCause.NOT_PERMITTED,
    RefusalCause.VALUE_MOVED,
    RefusalCause.APPLY_FAILED,
    RefusalCause.NOT_READY,
    RefusalCause.CHECK_ERROR,
    RefusalCause.MODEM_RESTORES_VALUE,
    -> null
}

/**
 * [JournalContextSource] on the policy engine, the call context, the health feed and the feature
 * descriptors:
 *
 * - A change that the reconciler remembers as refused because the hook is not linked is held for
 *   the hook. The time of the wait is the time the app first saw it. The stamps live in this one
 *   object, so every screen shows the same time.
 * - A change that the drift ledger holds is paused: the phone put the value back.
 * - A call is active while the call context is not idle.
 * - The modem started at its last restart, or at power-on when no restart is known.
 *
 * Every input is a flow that emits at each change. No timer runs.
 */
internal class PolicyJournalContextSource(
    private val heldFeatures: Flow<Map<String, RefusalCause>>,
    private val driftHolds: Flow<Set<DriftKey>>,
    private val callHeld: Flow<Set<CallHold>>,
    private val calls: Flow<CallActivity>,
    private val modemStartedMs: Flow<Long?>,
    private val restartRequired: suspend () -> Set<String>,
    private val clock: () -> Long,
) : JournalContextSource {
    private val heldStamps = AtomicReference<Map<String, Long>>(emptyMap())
    private val pausedStamps = AtomicReference<Map<DriftKey, Long>>(emptyMap())
    private val callStamps = AtomicReference<Map<CallHold, Long>>(emptyMap())

    override fun context(): Flow<JournalContext> {
        val hookHeld = heldFeatures.map { map ->
            val hooks = map.filterValues { heldReasonOf(it) == HeldReason.WAITING_FOR_HOOK }.keys
            val stamps = update(heldStamps, hooks)
            hooks.map { HeldChange(it, null, HeldReason.WAITING_FOR_HOOK, stamps.getValue(it)) }
        }
        val callWaits = callHeld.map { keys ->
            val stamps = update(callStamps, keys)
            keys.map { HeldChange(it.featureId, it.sim, HeldReason.CALL_ACTIVE, stamps.getValue(it)) }
        }
        val held = combine(hookHeld, callWaits) { hooks, waits -> hooks + waits }
        val restored = heldFeatures.map { map -> map.filterValues { it == RefusalCause.MODEM_RESTORES_VALUE }.keys }
            .distinctUntilChanged()
        val heldAndRestored = combine(held, restored) { list, ids -> list to ids }
        val paused = driftHolds.map { keys ->
            val stamps = update(pausedStamps, keys)
            keys.map { PausedChange(it.featureId, it.sim, stamps.getValue(it)) }
        }
        val restart = flow { emit(restartRequired()) }
        return combine(
            heldAndRestored,
            paused,
            calls.map { it != CallActivity.IDLE }.distinctUntilChanged(),
            modemStartedMs.distinctUntilChanged(),
            restart,
        ) { (heldList, restoredIds), pausedList, callActive, started, needsRestart ->
            JournalContext(
                // A wait for a call is the newest fact, so it comes last for a feature and wins.
                held = heldList.sortedWith(compareBy({ it.featureId }, { -it.reason.ordinal })),
                paused = pausedList.sortedWith(compareBy({ it.featureId }, { it.sim?.index ?: -1 })),
                callActive = callActive,
                modemStartedMs = started,
                restartRequired = needsRestart,
                modemRestored = restoredIds,
            )
        }.distinctUntilChanged()
    }

    private fun <K> update(ref: AtomicReference<Map<K, Long>>, current: Collection<K>): Map<K, Long> =
        stampFirstSeenAtomically(ref, current, clock)
}

/**
 * Applies [stampFirstSeen] to [ref] with a compare-and-set loop, so no lock is held. When two
 * folds run at once, the one that loses the compare-and-set folds again over the winner's stamps,
 * so both return the same time for a key that both see.
 */
internal fun <K> stampFirstSeenAtomically(
    ref: AtomicReference<Map<K, Long>>,
    current: Collection<K>,
    clock: () -> Long,
): Map<K, Long> {
    while (true) {
        val before = ref.get()
        val after = stampFirstSeen(before, current, clock())
        if (ref.compareAndSet(before, after)) return after
    }
}

/**
 * [RadioReadback] on the phone: the allowed network types mask of each SIM (the root binder), the
 * null cipher setting and the Wi-Fi calling setting (the toggle port). It never throws for a normal
 * failure: a value that cannot be read is null, which the screens show as "Not visible".
 *
 * - A generation is allowed when the mask holds one of its network types. An empty or unreadable
 *   mask gives no generations (unknown), never "all blocked".
 * - The mask is the user mask and the "enable 2G" reason mask together ([enable2g]): block 2G writes
 *   the reason, so the user mask alone shows 2G as allowed while the reason blocks it. A phone
 *   without the reason uses the user mask. A reason that cannot be read shows 2G as unknown.
 * - Require encryption is the opposite of "null cipher and integrity allowed".
 * - The phone reports Wi-Fi calling as on or off. On reads as every network, off as off. The
 *   familiar-only and follow-level modes are choices of the user, not phone settings, so the
 *   phone read-back cannot tell them apart.
 * - [changes] carries the events that can change the answer without a journal change: a modem
 *   restart, a SIM change (a SIM added, removed or swapped) and the app coming back to the screen
 *   (the resume signal). No timer runs.
 */
internal class PhoneRadioReadback(
    private val masks: AllowedNetworkTypesPort,
    private val toggles: RootTogglePort,
    private val slots: () -> List<SimSlot>,
    restarts: Flow<Unit>,
    simChanges: Flow<Unit>,
    resumes: Flow<Unit>,
    private val enable2g: Enable2gReasonPort? = null,
) : RadioReadback {
    override val changes: Flow<Unit> = merge(restarts, simChanges, resumes)

    override suspend fun sims(): List<SimSlot> = slots().filter { !it.isDevice }.ifEmpty { listOf(SimSlot(0)) }

    override suspend fun read(sim: SimSlot): SimReadback {
        val user = when (val reading = masks.readUserMask(sim.index)) {
            is MaskReading.Mask -> reading.bits.takeIf { it > 0L }
            is MaskReading.Unavailable -> null
        }
        var unknown: Set<RadioGeneration> = emptySet()
        val generations = user?.let { userBits ->
            // Block 2G writes the "enable 2G" reason, not the user mask: the phone allows only what both masks hold.
            when (val reading = enable2g?.read(sim.index)) {
                null -> RadioGenerations.allowedBy(userBits)
                is MaskReading.Mask -> RadioGenerations.allowedBy(userBits and reading.bits)
                is MaskReading.Unavailable -> {
                    val allowed = RadioGenerations.allowedBy(userBits)
                    // A phone without the reason has only the user mask. A reason that exists but cannot be
                    // read leaves 2G unknown when the user mask allows it: the reason may block it.
                    if (!Enable2gReasonPort.isMissing(reading) && RadioGeneration.G2 in allowed) {
                        unknown = setOf(RadioGeneration.G2)
                    }
                    allowed
                }
            }
        }
        val nullCipherAllowed = toggles.read(RootToggle.NULL_CIPHER_AND_INTEGRITY, null)
        val wifiCalling = toggles.read(RootToggle.IMS_WIFI_CALLING, sim.index)?.let {
            if (it) WifiCallingMode.EVERY_NETWORK else WifiCallingMode.OFF
        }
        return SimReadback(
            sim = sim,
            generations = generations,
            unknownGenerations = unknown,
            requireEncryption = nullCipherAllowed?.not(),
            wifiCalling = wifiCalling,
        )
    }
}

/** Binds [JournalReadModel] on the enforcement journal, the policy engine and the phone read-back. */
@Module
@InstallIn(SingletonComponent::class)
object JournalReadModelWiringModule {
    /**
     * The tables the journal read model reads: only the journal. A change of an incident or a finding
     * must not read the journal again.
     */
    private val JOURNAL_TABLES: Set<String> = setOf("journal")

    /** When the phone powered on: the modem came up then, unless it restarted later. Fixed for the process. */
    private val bootMs: Long by lazy { System.currentTimeMillis() - android.os.SystemClock.elapsedRealtime() }

    @Provides
    @Singleton
    fun journalReadModel(
        journal: JournalStore,
        changes: TableChanges,
        descriptors: FeatureDescriptorSource,
        reconciler: Provider<DiffReconciler>,
        drift: DriftLedger,
        calls: CallContext,
        health: HealthFeed,
        masks: AllowedNetworkTypesPort,
        enable2g: RootBinderEnable2gPort,
        toggles: RootTogglePort,
        radio: LiveRadioState,
        sims: Provider<SimProvider>,
        resume: ResumeSignal,
        @IoDispatcher io: CoroutineDispatcher,
    ): JournalReadModel {
        val restartEvents: Flow<Unit> = health.health()
            .map { status -> status.restarts.lastOrNull()?.let { it.atMs + it.durationMs } }
            .distinctUntilChanged()
            .drop(1)
            .map { }
        val context = PolicyJournalContextSource(
            heldFeatures = flow { emitAll(reconciler.get().heldFeatures) },
            callHeld = flow {
                val policy = reconciler.get()
                emitAll(presentCallHolds(policy.callHeld, sims.get().slots, policy::retainCallHolds))
            },
            driftHolds = drift.holds,
            calls = calls.state,
            modemStartedMs = health.health()
                .map { status ->
                    // The modem is back when its last restart ended; with no restart on record it came up at power-on.
                    maxOf(bootMs, status.restarts.maxOfOrNull { it.atMs + it.durationMs } ?: 0L)
                },
            restartRequired = {
                descriptors.descriptors().filter { it.restartRequired }.map { it.id }.toSet()
            },
            clock = System::currentTimeMillis,
        )
        val readback = PhoneRadioReadback(
            masks = masks,
            toggles = toggles,
            slots = { radio.read { it.slots } },
            restarts = restartEvents,
            simChanges = simChangeEvents(flow { emitAll(sims.get().slots) }),
            resumes = resume.generation.drop(1).map { },
            enable2g = enable2g,
        )
        return StoreJournalReadModel(
            journal = journal,
            context = context,
            radio = readback,
            clock = System::currentTimeMillis,
            avoidFeatureIds = setOf(CellAvoidFeatures.AVOID_SUSPECT_CELL_ID),
            readContext = io,
            // The Room tracker tells the app at each journal change; a failed read waits for the next one.
            journalChanges = changes.observe(JOURNAL_TABLES),
        )
    }
}
