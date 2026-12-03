package dev.nightjar.mast.policy.reconcile.idempotency

import com.google.common.truth.Truth.assertWithMessage
import dev.nightjar.mast.core.api.action.ActionPlugin
import dev.nightjar.mast.core.api.action.DesiredState
import dev.nightjar.mast.core.api.action.Target
import dev.nightjar.mast.core.api.fakes.plugin.ActionStep
import dev.nightjar.mast.core.api.fakes.plugin.FakeActionPlugin
import dev.nightjar.mast.core.api.fakes.plugin.FakeEventBus
import dev.nightjar.mast.core.api.fakes.service.FakeHealthRegistry
import dev.nightjar.mast.core.api.fakes.store.FakeJournalStore
import dev.nightjar.mast.core.api.fakes.store.FakePolicyStateStore
import dev.nightjar.mast.core.api.model.entity.JournalRecord
import dev.nightjar.mast.core.api.model.policy.DesiredStateEntry
import dev.nightjar.mast.core.api.model.policy.JournalState
import dev.nightjar.mast.core.api.store.JournalStore
import dev.nightjar.mast.dal.api.plugin.SimSlot
import dev.nightjar.mast.dal.api.plugin.TxnId
import dev.nightjar.mast.policy.merge.PolicyClock
import dev.nightjar.mast.policy.reconcile.diff.DesiredEncoder
import dev.nightjar.mast.policy.reconcile.diff.DiffReconciler
import dev.nightjar.mast.policy.reconcile.diff.DriftLedger
import dev.nightjar.mast.policy.reconcile.diff.DriftSnapshot
import dev.nightjar.mast.policy.reconcile.diff.DriftStateStore
import dev.nightjar.mast.policy.reconcile.diff.ExecutionResult
import dev.nightjar.mast.policy.reconcile.diff.PlanExecutor
import dev.nightjar.mast.policy.reconcile.diff.RunReport
import dev.nightjar.mast.policy.reconcile.schedule.TriggerCause
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.test.runTest
import org.junit.Test
import kotlin.random.Random

/**
 * Desired state and reconciler: the reconciler converges in one run. For 1,000 random states (the
 * actions, their current values, the desired values and the paused state),
 * the reconciler runs once and then again with the same desired state. The second run must plan
 * nothing, hand nothing to the enforcement runtime and write nothing to the journal.
 *
 * The seed is fixed, so a failure names a state that can be run again.
 */
class ReconcilerIdempotencyPropertyTest {

    @Test
    fun `the second run with the same desired state plans no action`() = runTest {
        val random = Random(SEED)
        repeat(STATES) { index ->
            val state = RandomState.next(random)
            val world = World(state)

            world.reconcileAll()
            val stepsAfterFirst = world.actions.associateWith { it.steps().size }
            val callsAfterFirst = world.runtime.calls.toList()
            val writesAfterFirst = world.journal.writes

            val second = world.reconcileAll()

            val label = "state $index (seed $SEED): $state"
            for (report in second) {
                assertWithMessage("$label, SIM ${report.sim.index}: executed").that(report.executed).isEmpty()
                assertWithMessage("$label, SIM ${report.sim.index}: drifts").that(report.drifts).isEmpty()
            }
            for (action in world.actions) {
                val newSteps = action.steps().drop(stepsAfterFirst.getValue(action))
                // Observe and plan only read. A feature that is off and reads off asks its plan whether
                // the action still keeps state from an earlier change; nothing is applied.
                assertWithMessage("$label, ${action.featureId}: steps of the second run")
                    .that(newSteps.filter { it != ActionStep.OBSERVE && it != ActionStep.PLAN })
                    .isEmpty()
            }
            assertWithMessage("$label: runtime calls").that(world.runtime.calls).isEqualTo(callsAfterFirst)
            assertWithMessage("$label: journal writes").that(world.journal.writes).isEqualTo(writesAfterFirst)
        }
    }

    @Test
    fun `a desired state that is already in place plans nothing on the first run`() = runTest {
        val random = Random(SEED + 1)
        repeat(STATES) { index ->
            val state = RandomState.next(random).inPlace()
            val world = World(state)

            val first = world.reconcileAll()

            val label = "state $index (seed ${SEED + 1}): $state"
            for (report in first) {
                assertWithMessage("$label, SIM ${report.sim.index}: executed").that(report.executed).isEmpty()
            }
            assertWithMessage("$label: journal writes").that(world.journal.writes).isEqualTo(0)
        }
    }

    // ---------------------------------------------------------------------------------------------

    /** The current value of one setting before the first run. */
    private sealed interface Current {
        data class Value(val hex: String) : Current
        data object Absent : Current
        data object Unknown : Current
    }

    /** One action of a random state, with its current and desired value on each SIM. */
    private data class ActionCase(
        val feature: String,
        val current: Map<SimSlot, Current>,
        val desired: Map<SimSlot, String>,
    )

    private data class RandomState(
        val actions: List<ActionCase>,
        val paused: Boolean,
    ) {
        /** The same state with every encodable desired value already in place. */
        fun inPlace(): RandomState = copy(
            actions = actions.map { case ->
                case.copy(
                    current = case.current.mapValues { (sim, current) ->
                        ENCODED[case.desired[sim]]?.let { Current.Value(it) } ?: current
                    },
                )
            },
        )

        companion object {
            fun next(random: Random): RandomState {
                val count = random.nextInt(1, FEATURES.size + 1)
                val features = FEATURES.shuffled(random).take(count)
                val actions = features.map { feature ->
                    val current = SIMS.associateWith { randomCurrent(random) }
                    val desired = SIMS.mapNotNull { sim -> DESIRED.random(random)?.let { sim to it } }.toMap()
                    ActionCase(feature, current, desired)
                }
                return RandomState(actions, paused = random.nextInt(8) == 0)
            }

            private fun randomCurrent(random: Random): Current = when (random.nextInt(6)) {
                0 -> Current.Absent
                1 -> Current.Unknown
                else -> Current.Value(VALUES.random(random))
            }
        }
    }

    /** Counts every journal write, so the test can show that a run wrote nothing. */
    private class CountingJournal(val inner: FakeJournalStore = FakeJournalStore()) : JournalStore by inner {
        var writes = 0

        override suspend fun begin(record: JournalRecord): Boolean {
            writes++
            return inner.begin(record)
        }

        override suspend fun transition(
            txn: TxnId,
            state: JournalState,
            atMs: Long,
            readback: String?,
            abortReason: String?,
        ): Boolean {
            writes++
            return inner.transition(txn, state, atMs, readback, abortReason)
        }
    }

    /**
     * Stands in for the enforcement runtime: it journals and commits each change and sets the value
     * of the fake action. The reconciler never writes itself.
     */
    private class FakeRuntime(private val journal: JournalStore) : PlanExecutor {
        val calls = mutableListOf<Pair<String, DesiredState>>()
        private var next = 1L

        override suspend fun execute(action: ActionPlugin, desired: DesiredState, trigger: String): ExecutionResult {
            calls += action.meta.id to desired
            val fake = action as FakeActionPlugin
            val before = fake.valueOf(desired.target)
            val txn = TxnId(next++)
            journal.begin(
                JournalRecord(
                    txnId = txn,
                    featureId = action.featureId,
                    actionId = action.meta.id,
                    mechanism = fake.mechanism,
                    target = desired.target.featureId,
                    sim = desired.target.sim,
                    prevValue = before.value,
                    prevAbsent = before.absent,
                    newValue = desired.value,
                    state = JournalState.BEGUN,
                    trigger = trigger,
                    begunMs = WALL_MS,
                ),
            )
            fake.setValue(desired.target, desired.value)
            journal.transition(txn, JournalState.COMMITTED, WALL_MS)
            return ExecutionResult.Committed
        }
    }

    private class MemoryDriftStore : DriftStateStore {
        private var snapshot: DriftSnapshot? = null

        override suspend fun load(): DriftSnapshot? = snapshot

        override suspend fun save(snapshot: DriftSnapshot) {
            this.snapshot = snapshot
        }
    }

    /** The reconciler and its fakes for one random state. */
    private class World(state: RandomState) {
        val journal = CountingJournal()
        val runtime = FakeRuntime(journal)
        private val policy = FakePolicyStateStore()
        private val paused = state.paused

        val actions: List<FakeActionPlugin> = state.actions.map { case ->
            FakeActionPlugin(featureId = case.feature, mechanism = "setting").also { fake ->
                for ((sim, current) in case.current) {
                    val target = Target(case.feature, sim)
                    when (current) {
                        is Current.Value -> fake.setValue(target, current.hex)
                        Current.Absent -> fake.setAbsent(target)
                        Current.Unknown -> fake.setUnknown(target)
                    }
                }
            }
        }

        private val entries = state.actions.flatMap { case ->
            case.desired.map { (sim, value) -> DesiredStateEntry(sim, case.feature, value, "level:guard", WALL_MS) }
        }

        private val reconciler = DiffReconciler(
            actions.toSet(),
            policy,
            journal,
            ENCODER,
            runtime,
            DriftLedger(MemoryDriftStore()),
            FakeHealthRegistry(),
            FakeEventBus(),
            CLOCK,
            paused = { paused },
            // The paused state is read under a timeout: inline, so virtual time cannot expire it.
            dispatcher = Dispatchers.Unconfined,
        )

        /** Applies the desired state and runs the reconciler once for each SIM. */
        suspend fun reconcileAll(): List<RunReport> {
            policy.replaceDesired(entries)
            return SIMS.map { reconciler.reconcile(it, setOf(TriggerCause.USER)) }
        }
    }

    private companion object {
        const val SEED = 20_261_123L
        const val STATES = 1_000
        const val WALL_MS = 1_800_000_000_000L

        val SIMS = listOf(SimSlot(0), SimSlot(1))
        val FEATURES = listOf("block_2g", "unknown_towers", "null_cipher_alert", "volte_only", "location_privacy", "sms_guard")
        val VALUES = listOf("00", "01", "02")

        /** The desired values: null is no desired value, `maybe` is a value no action takes. */
        val DESIRED = listOf(null, "on", "off", "maybe")
        val ENCODED = mapOf("on" to "01", "off" to "00")

        val ENCODER = DesiredEncoder { _, entry -> ENCODED[entry.value] }

        val CLOCK = object : PolicyClock {
            override fun wallMs(): Long = WALL_MS

            override fun elapsedNs(): Long = 0L
        }
    }
}
