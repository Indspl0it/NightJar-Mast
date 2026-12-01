package dev.nightjar.mast.core.api.fakes.service

import dev.nightjar.mast.core.api.action.RevertResult
import dev.nightjar.mast.core.api.model.detection.IncidentId
import dev.nightjar.mast.core.api.model.policy.ActiveLockdown
import dev.nightjar.mast.core.api.model.policy.DesiredStateEntry
import dev.nightjar.mast.core.api.model.policy.Level
import dev.nightjar.mast.core.api.model.policy.LockdownEnd
import dev.nightjar.mast.core.api.model.policy.LockdownReport
import dev.nightjar.mast.core.api.model.policy.PolicyState
import dev.nightjar.mast.core.api.service.control.AlertRequest
import dev.nightjar.mast.core.api.service.control.BridgeControl
import dev.nightjar.mast.core.api.service.control.BridgeState
import dev.nightjar.mast.core.api.service.control.DriftReport
import dev.nightjar.mast.core.api.service.control.EnforcementControl
import dev.nightjar.mast.core.api.service.control.Notifier
import dev.nightjar.mast.core.api.service.control.PolicyEngineApi
import dev.nightjar.mast.core.api.service.control.ReconcileReason
import dev.nightjar.mast.core.api.service.control.ReconcilerApi
import dev.nightjar.mast.core.api.service.control.RestoreProgress
import dev.nightjar.mast.core.api.service.platform.Clock
import dev.nightjar.mast.dal.api.plugin.ControlResult
import dev.nightjar.mast.dal.api.plugin.SimSlot
import dev.nightjar.mast.dal.api.plugin.TxnId
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.flow

/**
 * An in-memory [PolicyEngineApi].
 *
 * - Each SIM of [sims] starts at [initialLevel] without a lockdown. Another slot is a programming
 *   error and throws [IllegalArgumentException]; [SimSlot.DEVICE] is allowed for device-wide
 *   overrides only.
 * - [desired] is the preset entries ([setPreset]) with the user overrides on top. An override with a
 *   null value is removed, so the preset applies again.
 * - [lockdown] sets the level [Level.LOCKDOWN] with an [ActiveLockdown] on one SIM or on all SIMs.
 *   For [LockdownEnd.HERE] it uses [placeKey]; without a place it falls back to
 *   [LockdownEnd.UNTIL_STOPPED], so the lockdown never ends early by mistake. [endLockdown] puts back
 *   the level that each SIM had before.
 */
public class FakePolicyEngine(
    public val sims: Set<SimSlot> = setOf(SimSlot(0), SimSlot(1)),
    initialLevel: Level = Level.WATCH,
    private val clock: Clock = FakeClock(),
) : PolicyEngineApi {
    private data class Key(val sim: SimSlot, val featureId: String)

    private val lock = Any()
    private val levels: Map<SimSlot, MutableStateFlow<PolicyState>>
    private val levelBeforeLockdown = HashMap<SimSlot, Level>()
    private val preset = LinkedHashMap<Key, DesiredStateEntry>()
    private val overrides = LinkedHashMap<Key, String>()
    private val desiredFlow = MutableStateFlow<List<DesiredStateEntry>>(emptyList())

    init {
        require(sims.isNotEmpty() && sims.none { it.isDevice }) { "The fake needs real SIM slots" }
        levels = sims.associateWith { MutableStateFlow(PolicyState(it, initialLevel, null, clock.wallMs())) }
    }

    /** The place key that a lockdown for this place uses, or null when the location is not known. */
    @Volatile public var placeKey: String? = null

    override val desired: StateFlow<List<DesiredStateEntry>> = desiredFlow.asStateFlow()

    /** Sets the preset entries that the level gives, before overrides. */
    public fun setPreset(entries: List<DesiredStateEntry>) {
        val keys = entries.map { Key(it.sim, it.featureId) }
        require(keys.toSet().size == keys.size) { "Two preset entries name the same SIM and feature" }
        synchronized(lock) {
            preset.clear()
            entries.forEach { preset[Key(it.sim, it.featureId)] = it }
            publishLocked()
        }
    }

    override fun level(sim: SimSlot): StateFlow<PolicyState> =
        requireNotNull(levels[sim]) { "No SIM slot ${sim.index} on this fake" }.asStateFlow()

    override suspend fun setLevel(sim: SimSlot, level: Level) {
        val flow = requireNotNull(levels[sim]) { "No SIM slot ${sim.index} on this fake" }
        synchronized(lock) { flow.value = flow.value.copy(level = level, updatedMs = clock.wallMs()) }
    }

    override suspend fun setOverride(sim: SimSlot, featureId: String, value: String?) {
        require(sim.isDevice || sim in sims) { "No SIM slot ${sim.index} on this fake" }
        require(featureId.isNotBlank()) { "An override needs a feature ID" }
        synchronized(lock) {
            val key = Key(sim, featureId)
            if (value == null) overrides.remove(key) else overrides[key] = value
            publishLocked()
        }
    }

    override suspend fun lockdown(sim: SimSlot?, end: LockdownEnd): List<LockdownReport> {
        val targets = if (sim == null) sims else setOf(sim)
        targets.forEach { require(it in sims) { "No SIM slot ${it.index} on this fake" } }
        val now = clock.wallMs()
        val place = placeKey?.takeIf { it.isNotEmpty() }
        val active = when (end) {
            LockdownEnd.ONE_HOUR -> ActiveLockdown.oneHour(now)
            LockdownEnd.HERE ->
                if (place == null) ActiveLockdown(LockdownEnd.UNTIL_STOPPED, now) else ActiveLockdown(LockdownEnd.HERE, now, placeKey = place)
            LockdownEnd.UNTIL_STOPPED -> ActiveLockdown(LockdownEnd.UNTIL_STOPPED, now)
        }
        synchronized(lock) {
            for (target in targets) {
                val flow = levels.getValue(target)
                if (flow.value.lockdown == null) levelBeforeLockdown[target] = flow.value.level
                flow.value = flow.value.copy(level = Level.LOCKDOWN, lockdown = active, updatedMs = now)
            }
        }
        return emptyList()
    }

    override suspend fun endLockdown(): List<LockdownReport> {
        val now = clock.wallMs()
        synchronized(lock) {
            for ((sim, flow) in levels) {
                if (flow.value.lockdown == null) continue
                val before = levelBeforeLockdown.remove(sim) ?: Level.WATCH
                flow.value = flow.value.copy(level = before, lockdown = null, updatedMs = now)
            }
        }
        return emptyList()
    }

    private fun publishLocked() {
        val merged = LinkedHashMap(preset)
        val now = clock.wallMs()
        for ((key, value) in overrides) {
            merged[key] = DesiredStateEntry(key.sim, key.featureId, value, source = SOURCE_OVERRIDE, computedMs = now)
        }
        desiredFlow.value = merged.values.toList()
    }

    public companion object {
        /** The source of a desired entry that a user override made. */
        public const val SOURCE_OVERRIDE: String = "override"
    }
}

/**
 * An in-memory [ReconcilerApi]. [requestRun] records the reason and returns at once. Requests that
 * come while [runActive] is true join into one pending run, as the contract says. [emitDrift]
 * publishes a drift report to collectors of [drift].
 */
public class FakeReconciler : ReconcilerApi {
    private val lock = Any()
    private val reasons = ArrayList<ReconcileReason>()
    private val driftFlow = MutableSharedFlow<DriftReport>(extraBufferCapacity = DRIFT_BUFFER)
    private var pending = false

    /** True while a run is active. Requests made then join into one pending run. */
    @Volatile public var runActive: Boolean = false

    /** Every requested reason, oldest first (the newest [MAX_REQUESTS]). */
    public val requests: List<ReconcileReason>
        get() = synchronized(lock) { reasons.toList() }

    /** The number of runs that were started: each request outside a run, plus one per joined batch. */
    public var runs: Int = 0
        private set

    override fun requestRun(reason: ReconcileReason) {
        synchronized(lock) {
            reasons.add(reason)
            while (reasons.size > MAX_REQUESTS) reasons.removeAt(0)
            if (runActive) {
                pending = true
            } else {
                runs += 1
            }
        }
    }

    /** Ends the active run. A request that came during it starts one more run. */
    public fun finishRun() {
        synchronized(lock) {
            runActive = false
            if (pending) {
                pending = false
                runs += 1
            }
        }
    }

    /** Publishes [report]. Returns false when the buffer of a slow collector is full. */
    public fun emitDrift(report: DriftReport): Boolean = driftFlow.tryEmit(report)

    override fun drift(): Flow<DriftReport> = driftFlow.asSharedFlow()

    public companion object {
        /** The most requests that [requests] keeps. */
        public const val MAX_REQUESTS: Int = 1_000
        private const val DRIFT_BUFFER = 64
    }
}

/**
 * An in-memory [EnforcementControl].
 *
 * - [recordApplied] adds a change that the fake can revert; changes are reverted newest first.
 * - A revert gives [RevertResult.Reverted] for a known change unless [revertResults] says otherwise,
 *   and [RevertResult.NothingToRevert] for an unknown one.
 * - [restoreEverything] reverts every applied change, newest first, and emits one progress value per
 *   step, then a last value with `finished` true. A change whose revert did not succeed stays applied
 *   and is listed in `failed`.
 * - [applyNow] returns [applyResult].
 */
public class FakeEnforcementControl : EnforcementControl {
    private val lock = Any()
    private val applied = ArrayList<TxnId>()

    /** The result of a revert per transaction. A missing entry reverts successfully. */
    public val revertResults: MutableMap<TxnId, RevertResult> = java.util.concurrent.ConcurrentHashMap()

    /** The result of [applyNow] when the guard allows writes. */
    @Volatile public var applyResult: ControlResult = ControlResult.Done(readBack = null)

    /** The number of [applyNow] calls. */
    @Volatile public var applyCalls: Int = 0
        private set

    /** The applied changes, oldest first. */
    public val appliedTxns: List<TxnId>
        get() = synchronized(lock) { applied.toList() }

    /** Records [txn] as an applied change. */
    public fun recordApplied(txn: TxnId) {
        synchronized(lock) {
            if (txn !in applied) applied.add(txn)
        }
    }

    private fun revertOne(txn: TxnId): RevertResult {
        val known = synchronized(lock) { txn in applied }
        if (!known) return RevertResult.NothingToRevert("no applied change has this transaction")
        val result = revertResults[txn] ?: RevertResult.Reverted(readBack = null)
        if (result is RevertResult.Reverted) {
            synchronized(lock) {
                applied.remove(txn)
            }
        }
        return result
    }

    override fun restoreEverything(): Flow<RestoreProgress> = flow {
        val order = synchronized(lock) { applied.reversed() }
        val failed = ArrayList<TxnId>()
        var reverted = 0
        for (txn in order) {
            emit(RestoreProgress(order.size, reverted, failed.toList(), current = txn, finished = false))
            if (revertOne(txn) is RevertResult.Reverted) reverted += 1 else failed.add(txn)
        }
        emit(RestoreProgress(order.size, reverted, failed.toList(), current = null, finished = true))
    }

    override suspend fun applyNow(): ControlResult {
        synchronized(lock) { applyCalls += 1 }
        return applyResult
    }
}

/** One notification that [FakeNotifier] shows. */
public data class FakeNotification(public val alert: AlertRequest, public val resolved: Boolean = false)

/**
 * An in-memory [Notifier]. One incident has at most one notification: a second post updates it.
 * [resolve] and [cancel] do nothing for an incident without a notification. [events] lists every
 * call in order (the newest [MAX_EVENTS]).
 */
public class FakeNotifier : Notifier {
    private val lock = Any()
    private val shown = LinkedHashMap<IncidentId, FakeNotification>()
    private val log = ArrayList<String>()

    /** The notifications that show now, by incident. */
    public val notifications: Map<IncidentId, FakeNotification>
        get() = synchronized(lock) { LinkedHashMap(shown) }

    /** Every call, for example `post:7`, oldest first. */
    public val events: List<String>
        get() = synchronized(lock) { log.toList() }

    override suspend fun post(alert: AlertRequest) {
        synchronized(lock) {
            shown[alert.incidentId] = FakeNotification(alert)
            note("post:${alert.incidentId.value}")
        }
    }

    override suspend fun resolve(incidentId: IncidentId) {
        synchronized(lock) {
            note("resolve:${incidentId.value}")
            val current = shown[incidentId] ?: return
            shown[incidentId] = current.copy(resolved = true)
        }
    }

    override suspend fun cancel(incidentId: IncidentId) {
        synchronized(lock) {
            note("cancel:${incidentId.value}")
            shown.remove(incidentId)
        }
    }

    private fun note(event: String) {
        log.add(event)
        while (log.size > MAX_EVENTS) log.removeAt(0)
    }

    public companion object {
        /** The most calls that [events] keeps. */
        public const val MAX_EVENTS: Int = 1_000
    }
}

/**
 * An in-memory [BridgeControl].
 *
 * - With [available] false, [start] and [restart] give [BridgeState.UNAVAILABLE].
 * - [start] gives [BridgeState.RUNNING] when [startSucceeds], else [BridgeState.FAILED]. It does
 *   nothing while the bridge runs or starts.
 * - [restart] tries a start at once, with no wait and no retry.
 * - [stop] gives [BridgeState.STOPPED].
 */
public class FakeBridgeControl : BridgeControl {
    private val lock = Any()
    private val stateFlow = MutableStateFlow(BridgeState.STOPPED)

    /** False on a device that cannot run the bridge. */
    @Volatile public var available: Boolean = true

    /** False to make every start fail. */
    @Volatile public var startSucceeds: Boolean = true

    override val state: StateFlow<BridgeState> = stateFlow.asStateFlow()

    override suspend fun start() {
        synchronized(lock) {
            if (stateFlow.value == BridgeState.RUNNING || stateFlow.value == BridgeState.STARTING) return
            attemptLocked()
        }
    }

    override suspend fun stop() {
        synchronized(lock) { stateFlow.value = BridgeState.STOPPED }
    }

    override suspend fun restart() {
        synchronized(lock) { attemptLocked() }
    }

    private fun attemptLocked() {
        stateFlow.value = when {
            !available -> BridgeState.UNAVAILABLE
            startSucceeds -> BridgeState.RUNNING
            else -> BridgeState.FAILED
        }
    }
}
