package dev.nightjar.mast.quality.tests.failure.radio

import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.nightjar.mast.core.api.event.BusStats
import dev.nightjar.mast.core.api.event.EventBus
import dev.nightjar.mast.core.api.event.EventFilter
import dev.nightjar.mast.core.api.model.policy.JournalState
import dev.nightjar.mast.policy.reconcile.diff.ExecutionResult
import dev.nightjar.mast.policy.reconcile.schedule.BusTriggerSource
import dev.nightjar.mast.policy.reconcile.schedule.ReconcileTrigger
import dev.nightjar.mast.policy.reconcile.schedule.TriggerCause
import dev.nightjar.mast.quality.tests.ota.OtaReconcileTest
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import nightjar.contract.v1.EnforcementEvent
import nightjar.contract.v1.ModemCrash
import nightjar.contract.v1.ModemCrash.ModemState
import nightjar.contract.v1.NormalizedEvent
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith

/**
 * The app side of a modem restart, driven by the modem crash event as the bridge sends it:
 * - a modem that is running again after a crash, an offline state or an unknown state asks for one
 *   reconcile pass of every SIM; a modem that goes down, or stays running, asks for none,
 * - the real bus trigger source turns a stream of crash events into exactly one pass per restart,
 * - that pass, on the real reconciler and the real enforcement runtime, reads every modem setting
 *   again, and a setting that the restart reset is applied again through the journal, with the
 *   trigger `modem_restart`.
 *
 * Everything runs in the test process on in-memory settings. Nothing touches the modem. The real
 * restart on the lab device is [ModemRestartTest].
 */
@RunWith(AndroidJUnit4::class)
class ModemRestartSignalTest {

    @Test
    fun aModemRunningAgainAsksForOnePassOfEverySim() {
        val restart = ReconcileTrigger(TriggerCause.MODEM_RESTART, sim = null)
        listOf(ModemState.MODEM_STATE_CRASHED, ModemState.MODEM_STATE_OFFLINE, ModemState.MODEM_STATE_UNSPECIFIED).forEach { from ->
            assertEquals("$from to running", restart, BusTriggerSource.triggerOf(crash(from, ModemState.MODEM_STATE_RUNNING)))
        }
        listOf(
            ModemState.MODEM_STATE_RUNNING to ModemState.MODEM_STATE_CRASHED,
            ModemState.MODEM_STATE_RUNNING to ModemState.MODEM_STATE_OFFLINE,
            ModemState.MODEM_STATE_RUNNING to ModemState.MODEM_STATE_RUNNING,
            ModemState.MODEM_STATE_CRASHED to ModemState.MODEM_STATE_OFFLINE,
        ).forEach { (from, to) ->
            assertNull("$from to $to", BusTriggerSource.triggerOf(crash(from, to)))
        }
    }

    @Test
    fun aCrashAndRecoveryStreamGivesOnePassPerRestart() = runBlocking {
        val stream = listOf(
            crash(ModemState.MODEM_STATE_RUNNING, ModemState.MODEM_STATE_CRASHED),
            crash(ModemState.MODEM_STATE_CRASHED, ModemState.MODEM_STATE_RUNNING),
            crash(ModemState.MODEM_STATE_RUNNING, ModemState.MODEM_STATE_OFFLINE),
            crash(ModemState.MODEM_STATE_OFFLINE, ModemState.MODEM_STATE_RUNNING),
        )
        val triggers = BusTriggerSource(ReplayBus(stream)).triggers().toList()
        assertEquals(List(2) { ReconcileTrigger(TriggerCause.MODEM_RESTART) }, triggers)
    }

    @Test
    fun theRestartPassReadsEverySettingAndReappliesAResetOne() = runBlocking {
        val setup = OtaReconcileTest.Setup()
        setup.actions.forEach { setup.commitBefore(it) }
        // The modem restart reset one setting to the stock value.
        setup.reset.value = OtaReconcileTest.STOCK

        val report = setup.reconciler.reconcile(OtaReconcileTest.SIM, setOf(TriggerCause.MODEM_RESTART))

        assertEquals("Every setting must be read again.", setup.actions.map { it.meta.id }.sorted(), report.observed.sorted())
        assertEquals(listOf(setup.reset.featureId), report.drifts.map { it.report.target.featureId })
        assertEquals(ExecutionResult.Committed, report.executed[setup.reset.meta.id])
        assertEquals(OtaReconcileTest.APPLIED, setup.reset.value)
        val reapply = setup.journal.all().last { it.actionId == setup.reset.meta.id }
        assertEquals(JournalState.COMMITTED, reapply.state)
        assertEquals("source:level:guard", reapply.trigger)
        // The reconciler sends the drift to the bus as an info enforcement event of phase drift,
        // for the transaction whose value drifted.
        val busDrifts = setup.bus.published.mapNotNull { it.enforcement_event }
            .filter { it.phase == EnforcementEvent.Phase.PHASE_DRIFT }
        assertEquals(1, busDrifts.size)
        assertEquals(setup.reset.featureId, busDrifts.single().feature_id)
        assertEquals(setup.reset.meta.id, busDrifts.single().action_id)
        assertEquals("The kept setting was written.", 0, setup.kept.applies)
        assertEquals("The refused setting was written.", 0, setup.refused.applies)
    }

    private fun crash(from: ModemState, to: ModemState): NormalizedEvent =
        NormalizedEvent(sim = -1, modem_crash = ModemCrash(subsystem = "mss", from_state = from, to_state = to))

    /** A bus that replays [events] to each subscriber, then ends. Published events are dropped. */
    private class ReplayBus(private val events: List<NormalizedEvent>) : EventBus {
        private val statsFlow = MutableStateFlow(BusStats(published = 0L, dropped = 0L, reorderWindowMs = 0L, lagMs = 0L))

        override suspend fun publish(events: List<NormalizedEvent>) = Unit

        override fun tryPublish(event: NormalizedEvent): Boolean = true

        override fun events(filter: EventFilter): Flow<NormalizedEvent> = events.asFlow()

        override val stats: StateFlow<BusStats> = statsFlow.asStateFlow()
    }
}
