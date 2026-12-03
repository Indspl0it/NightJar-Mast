package dev.nightjar.mast.ui.protect.home

import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.core.api.service.control.DriftReport
import dev.nightjar.mast.core.api.service.control.ReconcileReason
import dev.nightjar.mast.core.api.service.control.ReconcilerApi
import dev.nightjar.mast.dal.api.plugin.SimSlot
import dev.nightjar.mast.ui.protect.home.vm.ProtectNotice
import dev.nightjar.mast.ui.protect.home.vm.ProtectViewModel
import dev.nightjar.mast.ui.protect.shield.HeldFeature
import dev.nightjar.mast.ui.protect.shield.ShieldDriftHolds
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Before
import org.junit.Test
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset

/** Resume on a paused row of "Applied now" ends the drift hold of that row, then runs the reconciler once. */
@OptIn(ExperimentalCoroutinesApi::class)
class ProtectResumePausedTest {
    private val clock = Clock.fixed(Instant.parse("2026-11-22T10:00:00Z"), ZoneOffset.UTC)
    private val sim1 = SimSlot(0)
    private val sim2 = SimSlot(1)

    @Before
    fun setUp() {
        Dispatchers.setMain(UnconfinedTestDispatcher())
    }

    @After
    fun tearDown() {
        Dispatchers.resetMain()
    }

    /** Drift holds in memory, with the same release rule as the ledger binding. */
    private class MemoryHolds(initial: Set<HeldFeature>) : ShieldDriftHolds {
        val state = MutableStateFlow(initial)
        var failRelease = false

        override val held: Flow<Set<HeldFeature>> = state

        override suspend fun resume(featureId: String) {
            state.value = state.value.filterTo(HashSet()) { it.featureId != featureId }
        }

        override suspend fun release(featureId: String, sim: SimSlot?): Int {
            if (failRelease) throw IllegalStateException("store not writable")
            val before = state.value
            state.value = before.filterTo(HashSet()) {
                !(it.featureId == featureId && (sim == null || it.sim == sim || it.sim == SimSlot.DEVICE))
            }
            return before.size - state.value.size
        }
    }

    /**
     * A reconciler that behaves like the real one for drift holds: a run applies each wanted feature
     * whose SIM is not held, and skips a held one.
     */
    private class HoldAwareReconciler(
        private val holds: MemoryHolds,
        private val wanted: Set<HeldFeature>,
    ) : ReconcilerApi {
        val runs = mutableListOf<ReconcileReason>()
        val applied = mutableListOf<HeldFeature>()
        val skipped = mutableListOf<HeldFeature>()

        override fun requestRun(reason: ReconcileReason) {
            runs += reason
            val held = holds.state.value
            for (item in wanted) {
                if (item in held) skipped += item else applied += item
            }
        }

        override fun drift(): Flow<DriftReport> = emptyFlow()
    }

    private fun TestScope.model(reconciler: ReconcilerApi?, holds: ShieldDriftHolds?) =
        ProtectViewModel(
            reader = null,
            descriptorSource = null,
            clock = clock,
            reconciler = reconciler,
            driftHolds = holds,
        ).also { vm ->
            backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { vm.uiState.collect {} }
        }

    @Test
    fun `resume ends the hold of the row and the next run applies the feature`() = runTest {
        val wifi1 = HeldFeature("volte_vowifi_kill", sim1)
        val wifi2 = HeldFeature("volte_vowifi_kill", sim2)
        val firewall2 = HeldFeature("telemetry_firewall", sim2)
        val holds = MemoryHolds(setOf(wifi1, wifi2, firewall2))
        val reconciler = HoldAwareReconciler(holds, setOf(wifi1))
        val vm = model(reconciler, holds)

        // The old code only asked for a run: the hold stayed and the run skipped the feature.
        reconciler.requestRun(ReconcileReason.USER)
        assertThat(reconciler.skipped).containsExactly(wifi1)
        reconciler.runs.clear()

        vm.onResumePaused("volte_vowifi_kill", sim1)
        testScheduler.advanceUntilIdle()

        assertThat(holds.state.value).containsExactly(wifi2, firewall2)
        assertThat(reconciler.runs).containsExactly(ReconcileReason.USER)
        assertThat(reconciler.applied).containsExactly(wifi1)
    }

    @Test
    fun `resume of a whole-phone pause from a SIM row ends it`() = runTest {
        val phone = HeldFeature("telemetry_firewall", SimSlot.DEVICE)
        val holds = MemoryHolds(setOf(phone))
        val reconciler = HoldAwareReconciler(holds, setOf(phone))
        val vm = model(reconciler, holds)

        vm.onResumePaused("telemetry_firewall", sim2)
        testScheduler.advanceUntilIdle()

        assertThat(holds.state.value).isEmpty()
        assertThat(reconciler.applied).containsExactly(phone)
    }

    @Test
    fun `resume of a row with no SIM ends every pause of the feature`() = runTest {
        val holds = MemoryHolds(setOf(HeldFeature("volte_vowifi_kill", sim1), HeldFeature("volte_vowifi_kill", sim2)))
        val reconciler = HoldAwareReconciler(holds, emptySet())
        val vm = model(reconciler, holds)

        vm.onResumePaused("volte_vowifi_kill", null)
        testScheduler.advanceUntilIdle()

        assertThat(holds.state.value).isEmpty()
        assertThat(reconciler.runs).containsExactly(ReconcileReason.USER)
    }

    @Test
    fun `a hold that cannot end says the change failed and starts no run`() = runTest {
        val wifi1 = HeldFeature("volte_vowifi_kill", sim1)
        val holds = MemoryHolds(setOf(wifi1)).apply { failRelease = true }
        val reconciler = HoldAwareReconciler(holds, setOf(wifi1))
        val vm = model(reconciler, holds)

        vm.onResumePaused("volte_vowifi_kill", sim1)
        testScheduler.advanceUntilIdle()

        assertThat(reconciler.runs).isEmpty()
        assertThat(vm.uiState.first { it.notice != null }.notice).isEqualTo(ProtectNotice.CHANGE_FAILED)
    }

    @Test
    fun `without a reconciler the screen says so and ends no hold`() = runTest {
        val wifi1 = HeldFeature("volte_vowifi_kill", sim1)
        val holds = MemoryHolds(setOf(wifi1))
        val vm = model(null, holds)

        vm.onResumePaused("volte_vowifi_kill", sim1)
        testScheduler.advanceUntilIdle()

        assertThat(holds.state.value).containsExactly(wifi1)
        assertThat(vm.uiState.first { it.notice != null }.notice).isEqualTo(ProtectNotice.ACTION_NOT_AVAILABLE_YET)
    }
}
