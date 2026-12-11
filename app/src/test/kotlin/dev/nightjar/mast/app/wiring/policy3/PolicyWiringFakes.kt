package dev.nightjar.mast.app.wiring.policy3

import dev.nightjar.mast.core.api.action.ActionPlugin
import dev.nightjar.mast.core.api.action.ActualState
import dev.nightjar.mast.core.api.action.ApplyResult
import dev.nightjar.mast.core.api.action.ChangeKind
import dev.nightjar.mast.core.api.action.DesiredState
import dev.nightjar.mast.core.api.action.Plan
import dev.nightjar.mast.core.api.action.PlanOutcome
import dev.nightjar.mast.core.api.action.PreflightResult
import dev.nightjar.mast.core.api.action.RevertResult
import dev.nightjar.mast.core.api.action.Target
import dev.nightjar.mast.core.api.action.VerifyResult
import dev.nightjar.mast.core.api.event.BusStats
import dev.nightjar.mast.core.api.event.EventBus
import dev.nightjar.mast.core.api.event.EventFilter
import dev.nightjar.mast.core.api.model.entity.JournalRecord
import dev.nightjar.mast.core.api.model.policy.DesiredStateEntry
import dev.nightjar.mast.core.api.model.policy.JournalState
import dev.nightjar.mast.core.api.model.policy.PolicyState
import dev.nightjar.mast.core.api.store.JournalStore
import dev.nightjar.mast.core.api.store.PolicyStateStore
import dev.nightjar.mast.dal.api.plugin.CORE_API_LEVEL
import dev.nightjar.mast.dal.api.plugin.PluginMeta
import dev.nightjar.mast.dal.api.plugin.SimSlot
import dev.nightjar.mast.dal.api.plugin.TxnId
import dev.nightjar.mast.policy.merge.PolicyClock
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.TestScope
import nightjar.contract.v1.NormalizedEvent

/** An event bus in memory. It keeps every published event. */
internal class MemoryBus : EventBus {
    val published = mutableListOf<NormalizedEvent>()
    private val flow = MutableSharedFlow<NormalizedEvent>(extraBufferCapacity = 64)

    override suspend fun publish(events: List<NormalizedEvent>) {
        events.forEach { tryPublish(it) }
    }

    override fun tryPublish(event: NormalizedEvent): Boolean {
        published += event
        return flow.tryEmit(event)
    }

    override fun events(filter: EventFilter): Flow<NormalizedEvent> = flow.filter { filter.matches(it) }

    override val stats: StateFlow<BusStats> = MutableStateFlow(BusStats(0, 0, 0, 0))
}

/** A policy store in memory. [onReplace] runs at each desired-state write. */
internal class MemoryPolicyStore : PolicyStateStore {
    val states = linkedMapOf<SimSlot, PolicyState>()
    var entries: List<DesiredStateEntry> = emptyList()
    var onReplace: () -> Unit = {}

    override suspend fun get(sim: SimSlot): PolicyState? = states[sim]

    override suspend fun put(state: PolicyState) {
        states[state.sim] = state
    }

    override fun observe(): Flow<List<PolicyState>> = flowOf(states.values.toList())

    override suspend fun desired(): List<DesiredStateEntry> = entries

    override suspend fun replaceDesired(entries: List<DesiredStateEntry>) {
        onReplace()
        this.entries = entries
    }
}

/** A journal with no records. The reconciler only reads it. */
internal class EmptyJournal : JournalStore {
    override suspend fun begin(record: JournalRecord): Boolean = false

    override suspend fun transition(
        txn: TxnId,
        state: JournalState,
        atMs: Long,
        readback: String?,
        abortReason: String?,
    ): Boolean = false

    override suspend fun get(txn: TxnId): JournalRecord? = null

    override suspend fun unresolved(): List<JournalRecord> = emptyList()

    override suspend fun newestFirst(limit: Int, before: TxnId?): List<JournalRecord> = emptyList()

    override fun observe(limit: Int): Flow<List<JournalRecord>> = flowOf(emptyList())
}

/** A clock on the test scheduler, starting at [baseMs]. */
@OptIn(ExperimentalCoroutinesApi::class)
internal fun TestScope.testClock(baseMs: Long = BASE_MS): PolicyClock = object : PolicyClock {
    override fun wallMs(): Long = baseMs + testScheduler.currentTime

    override fun elapsedNs(): Long = testScheduler.currentTime * 1_000_000
}

/** 2027-01-15 08:00 UTC. */
internal const val BASE_MS: Long = 1_800_000_000_000L

/** An action whose value the test sets. It never writes: plans go to the executor. */
internal class TestAction(id: String, var value: String? = "00") : ActionPlugin {
    override val meta = PluginMeta(id, 1, CORE_API_LEVEL..CORE_API_LEVEL, emptySet(), emptySet())
    override val featureId: String = id
    override val signallingCost: Boolean = false

    override suspend fun changeKind(desired: DesiredState): ChangeKind = ChangeKind("test")

    override suspend fun observe(target: Target): ActualState = ActualState(target, value, absent = false)

    override suspend fun plan(desired: DesiredState, actual: ActualState): PlanOutcome {
        val previous = actual.value ?: return PlanOutcome.Unknown
        if (previous == desired.value) return PlanOutcome.NoChange
        return PlanOutcome.Change(Plan(desired.target, previous, false, desired.value, "test"))
    }

    override suspend fun preflight(plan: Plan): PreflightResult = PreflightResult.Ready

    override suspend fun apply(plan: Plan, txn: TxnId): ApplyResult = ApplyResult.Unsupported

    override suspend fun verify(plan: Plan): VerifyResult = VerifyResult.of(plan, observe(plan.target))

    override suspend fun revert(record: JournalRecord): RevertResult = RevertResult.Unsupported
}
