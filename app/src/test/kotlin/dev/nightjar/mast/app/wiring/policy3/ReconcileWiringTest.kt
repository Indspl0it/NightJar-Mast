package dev.nightjar.mast.app.wiring.policy3

import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.core.api.action.ActionPlugin
import dev.nightjar.mast.core.api.action.DesiredState
import dev.nightjar.mast.core.api.model.policy.DesiredStateEntry
import dev.nightjar.mast.dal.api.plugin.SimSlot
import dev.nightjar.mast.enforcement.actions.disable_log_upload.DisableLogUploadAction
import dev.nightjar.mast.policy.merge.PolicyStateRepository
import dev.nightjar.mast.policy.reconcile.diff.DiffReconciler
import dev.nightjar.mast.policy.reconcile.diff.DriftLedger
import dev.nightjar.mast.policy.reconcile.diff.DriftSnapshot
import dev.nightjar.mast.policy.reconcile.diff.DriftStateStore
import dev.nightjar.mast.policy.reconcile.diff.ExecutionResult
import dev.nightjar.mast.policy.reconcile.diff.PlanExecutor
import dev.nightjar.mast.policy.reconcile.diff.SkipReason
import dev.nightjar.mast.policy.reconcile.schedule.BusTriggerSource
import dev.nightjar.mast.policy.reconcile.schedule.ReconcileScheduler
import dev.nightjar.mast.policy.reconcile.schedule.ReconcileTriggerHub
import dev.nightjar.mast.policy.reconcile.schedule.TriggerCause
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import nightjar.contract.v1.GenericEvent
import nightjar.contract.v1.NormalizedEvent
import org.junit.Test

/** The reconciler as the app wires it: trigger sources, scheduler, encoder and plan executor. */
@OptIn(ExperimentalCoroutinesApi::class)
class ReconcileWiringTest {
    private val sim0 = SimSlot(0)
    private val logUpload = DisableLogUploadAction.ID

    private class MemoryDriftStore : DriftStateStore {
        var snapshot: DriftSnapshot? = null

        override suspend fun load(): DriftSnapshot? = snapshot

        override suspend fun save(snapshot: DriftSnapshot) {
            this.snapshot = snapshot
        }
    }

    private class Rig(
        val reconciler: DiffReconciler,
        val policy: MemoryPolicyStore,
        val bus: MemoryBus,
        val executed: MutableList<DesiredState>,
    )

    private fun TestScope.rig(actions: List<ActionPlugin>): Rig {
        val policy = MemoryPolicyStore()
        val bus = MemoryBus()
        val executed = mutableListOf<DesiredState>()
        val encoder = CatalogDesiredEncoder(mapOf(logUpload to MechanismEncoding { DisableLogUploadAction.encode(it) }))
        val reconciler = DiffReconciler(
            actions = actions.toSet(),
            policy = policy,
            journal = EmptyJournal(),
            encoder = encoder,
            executor = object : PlanExecutor {
                override suspend fun execute(
                    action: ActionPlugin,
                    desired: DesiredState,
                    trigger: String,
                ): ExecutionResult {
                    executed += desired
                    return ExecutionResult.Committed
                }
            },
            ledger = DriftLedger(MemoryDriftStore()),
            health = MemoryHealthRegistry(),
            bus = bus,
            clock = testClock(),
            // The paused state is read under a timeout: on the test scheduler it keeps virtual time.
            dispatcher = UnconfinedTestDispatcher(testScheduler),
        )
        return Rig(reconciler, policy, bus, executed)
    }

    private fun want(rig: Rig, feature: String, value: String) {
        rig.policy.entries = rig.policy.entries.filter { it.featureId != feature } +
            DesiredStateEntry(sim0, feature, value, "level", BASE_MS)
    }

    private fun desiredChanged(sim: Int) =
        NormalizedEvent(sim = sim, generic_event = GenericEvent(type = PolicyStateRepository.EVENT_TYPE))

    @Test
    fun `a desired-state change runs one reconcile pass that hands the plan to the runtime`() = runTest {
        val action = TestAction(logUpload, value = "00")
        val rig = rig(listOf(action))
        val scheduler = ReconcileScheduler(backgroundScope, { listOf(sim0) }, rig.reconciler)
        ReconcileTriggerHub(setOf(BusTriggerSource(rig.bus))).start(backgroundScope, scheduler)
        runCurrent()
        assertThat(rig.executed).isEmpty()

        want(rig, logUpload, "on")
        rig.bus.tryPublish(desiredChanged(sim = 0))
        runCurrent()

        assertThat(rig.executed).hasSize(1)
        assertThat(rig.executed.single().value).isEqualTo(DisableLogUploadAction.ON)
        assertThat(rig.executed.single().target.sim).isEqualTo(sim0)
    }

    @Test
    fun `an unencodable value is refused with a reason and nothing runs`() = runTest {
        val action = TestAction(logUpload, value = "00")
        val unknownMechanism = TestAction("block_2g", value = "00")
        val rig = rig(listOf(action, unknownMechanism))
        // "suggest" asks for no change, so it is no skip; "max" is a value that the action cannot encode.
        want(rig, logUpload, "max")
        want(rig, "block_2g", "on")

        val report = rig.reconciler.reconcile(sim0, setOf(TriggerCause.DESIRED_STATE_CHANGED))

        assertThat(report.skipped).containsExactly(
            action.meta.id, SkipReason.NOT_ENCODED,
            unknownMechanism.meta.id, SkipReason.NOT_ENCODED,
        )
        assertThat(rig.executed).isEmpty()
    }

    @Test
    fun `equal desired and actual values hand nothing over`() = runTest {
        val action = TestAction(logUpload, value = DisableLogUploadAction.ON)
        val rig = rig(listOf(action))
        want(rig, logUpload, "on")

        val report = rig.reconciler.reconcile(sim0, setOf(TriggerCause.USER))

        assertThat(report.executed).isEmpty()
        assertThat(report.skipped).isEmpty()
        assertThat(rig.executed).isEmpty()
    }
}
