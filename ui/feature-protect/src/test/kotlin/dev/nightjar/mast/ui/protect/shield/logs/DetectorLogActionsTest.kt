package dev.nightjar.mast.ui.protect.shield.logs

import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.core.api.model.entity.RawEventRef
import dev.nightjar.mast.core.api.model.policy.DesiredStateEntry
import dev.nightjar.mast.core.api.model.policy.Level
import dev.nightjar.mast.core.api.model.policy.LockdownEnd
import dev.nightjar.mast.core.api.model.policy.LockdownReport
import dev.nightjar.mast.core.api.model.policy.PolicyState
import dev.nightjar.mast.core.api.service.control.PolicyEngineApi
import dev.nightjar.mast.core.api.store.EventQuery
import dev.nightjar.mast.core.api.store.EventStore
import dev.nightjar.mast.dal.api.plugin.SimSlot
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import nightjar.contract.v1.ForwardingState
import nightjar.contract.v1.NormalizedEvent
import org.junit.After
import org.junit.Before
import org.junit.Test
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset

/** The two log actions go to the policy engine as user overrides. */
@OptIn(ExperimentalCoroutinesApi::class)
class DetectorLogActionsTest {
    @Before
    fun main() = Dispatchers.setMain(UnconfinedTestDispatcher())

    @After
    fun reset() = Dispatchers.resetMain()

    /** Records each override and keeps it in [desired], as the real engine does. */
    private class Engine : PolicyEngineApi {
        val writes = mutableListOf<Triple<SimSlot, String, String?>>()
        var failure: Exception? = null
        private val state = MutableStateFlow<List<DesiredStateEntry>>(emptyList())
        override val desired: StateFlow<List<DesiredStateEntry>> = state

        override fun level(sim: SimSlot): StateFlow<PolicyState> = MutableStateFlow(PolicyState(sim, Level.GUARD, updatedMs = 0))

        override suspend fun setLevel(sim: SimSlot, level: Level) = Unit

        override suspend fun setOverride(sim: SimSlot, featureId: String, value: String?) {
            failure?.let { throw it }
            writes += Triple(sim, featureId, value)
            val rest = state.value.filterNot { it.sim == sim && it.featureId == featureId }
            state.value = if (value == null) rest else rest + DesiredStateEntry(sim, featureId, value, "user", 0L)
        }

        override suspend fun lockdown(sim: SimSlot?, end: LockdownEnd): List<LockdownReport> = emptyList()
        override suspend fun endLockdown(): List<LockdownReport> = emptyList()
    }

    private val clock = Clock.fixed(Instant.ofEpochMilli(40L * 24 * 60 * 60 * 1000), ZoneOffset.UTC)

    private fun forwarding(at: Long, sim: Int, service: ForwardingState.Service, active: Boolean) = NormalizedEvent(
        sim = sim,
        ts_wall_ms = at,
        forwarding_state = ForwardingState(
            service = service,
            active = active,
            target_masked = if (active) "***0001" else "",
            result = ForwardingState.Result.RESULT_OK,
        ),
    )

    /** Returns the same events for every query. */
    private class Store(private val events: List<NormalizedEvent>) : EventStore {
        override suspend fun appendBatch(events: List<NormalizedEvent>) = error("The log never writes.")

        override suspend fun bySeqRange(fromSeq: Long, toSeq: Long, limit: Int): List<NormalizedEvent> = emptyList()

        override suspend fun query(query: EventQuery): List<NormalizedEvent> = events

        override suspend fun maxSeq(): Long? = null

        override suspend fun resolveRaw(ref: RawEventRef): ByteArray? = null

        override suspend fun purgeBefore(cutoffWallMs: Long): Int = error("The log never writes.")
    }

    private fun TestScope.model(events: List<NormalizedEvent>, engine: PolicyEngineApi?): DetectorLogViewModel =
        DetectorLogViewModel(Store(events), clock, engine).also { vm ->
            backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { vm.uiState.collect {} }
        }

    @Test
    fun revertSetsTheOverrideOnlyForTheSimsWithAlwaysForwardingOn() = runTest {
        val engine = Engine()
        val events = listOf(
            forwarding(1_000, 0, ForwardingState.Service.SERVICE_CFU, active = true),
            forwarding(2_000, 0, ForwardingState.Service.SERVICE_CFU, active = false),
            forwarding(1_500, 1, ForwardingState.Service.SERVICE_CFU, active = true),
            forwarding(1_600, 1, ForwardingState.Service.SERVICE_CFB, active = true),
        )
        val vm = model(events, engine)
        vm.show(DetectorLog.FORWARDING, null)
        vm.uiState.first { it.state is DetectorLogState.Forwarding }

        vm.onRevertForwarding()

        assertThat(engine.writes).containsExactly(Triple(SimSlot(1), "forwarding_revert", "on"))
        assertThat(vm.uiState.value.notice).isEqualTo(LogNotice.REVERT_STARTED)
        assertThat(vm.uiState.first { it.forwardingKeptOff.isNotEmpty() }.forwardingKeptOff).containsExactly(1)

        vm.onAllowForwarding()

        assertThat(engine.writes.last()).isEqualTo(Triple(SimSlot(1), "forwarding_revert", null))
        assertThat(vm.uiState.first { it.forwardingKeptOff.isEmpty() }.forwardingKeptOff).isEmpty()
    }

    @Test
    fun onlyConditionalForwardingSaysOnlyAlwaysCanBeRemoved() = runTest {
        val engine = Engine()
        val vm = model(listOf(forwarding(1_000, 0, ForwardingState.Service.SERVICE_CFB, active = true)), engine)
        vm.show(DetectorLog.FORWARDING, null)
        vm.uiState.first { it.state is DetectorLogState.Forwarding }

        vm.onRevertForwarding()

        assertThat(engine.writes).isEmpty()
        assertThat(vm.uiState.value.notice).isEqualTo(LogNotice.NO_ALWAYS_FORWARDING)
    }

    @Test
    fun showingTheLogAgainClearsTheNoticeOfTheEarlierOpening() = runTest {
        val vm = model(listOf(forwarding(1_000, 0, ForwardingState.Service.SERVICE_CFB, active = true)), Engine())
        vm.show(DetectorLog.FORWARDING, null)
        vm.uiState.first { it.state is DetectorLogState.Forwarding }
        vm.onRevertForwarding()
        assertThat(vm.uiState.value.notice).isEqualTo(LogNotice.NO_ALWAYS_FORWARDING)

        vm.show(DetectorLog.FORWARDING, null)

        assertThat(vm.uiState.value.notice).isNull()
    }

    @Test
    fun theCoarseLocationValueIsReadOnlyHereAndFollowsTheEngine() = runTest {
        val engine = Engine()
        val vm = model(emptyList(), engine)
        vm.show(DetectorLog.LOCATION_REQUESTS, null)
        assertThat(vm.uiState.first { it.coarseLocationOn != null }.coarseLocationOn).isFalse()

        engine.setOverride(SimSlot.DEVICE, "coarse_location", "on")

        assertThat(vm.uiState.first { it.coarseLocationOn == true }.coarseLocationOn).isTrue()
    }

    @Test
    fun theNewestAlwaysCheckPerSimDecides() {
        val history = listOf(
            ForwardingEntry(3_000, 0, ForwardingKind.ALWAYS, active = null, target = null),
            ForwardingEntry(2_000, 0, ForwardingKind.ALWAYS, active = true, target = null),
            ForwardingEntry(1_000, 1, ForwardingKind.ALWAYS, active = true, target = null),
            ForwardingEntry(4_000, 1, ForwardingKind.ALWAYS, active = false, target = null),
            ForwardingEntry(5_000, 2, ForwardingKind.WHEN_BUSY, active = true, target = null),
        )
        // SIM 0: the failed check does not count, so the newest known check (on) decides.
        assertThat(simsWithAlwaysForwarding(history)).containsExactly(0)
    }
}
