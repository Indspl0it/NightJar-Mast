package dev.nightjar.mast.ui.onboarding.level

import dev.nightjar.mast.core.api.model.policy.DesiredStateEntry
import dev.nightjar.mast.core.api.model.policy.Level
import dev.nightjar.mast.core.api.model.policy.LockdownEnd
import dev.nightjar.mast.core.api.model.policy.LockdownReport
import dev.nightjar.mast.core.api.model.policy.PolicyState
import dev.nightjar.mast.core.api.security.NjLog
import dev.nightjar.mast.core.api.service.control.PolicyEngineApi
import dev.nightjar.mast.dal.api.plugin.SimSlot
import dev.nightjar.mast.ui.design.chart.core.ChartNetworkType
import dev.nightjar.mast.ui.design.chart.core.NetworkAccess
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], qualifiers = "w390dp-h1200dp-xxhdpi")
class LevelViewModelTest {

    @BeforeTest
    fun setUp() = Dispatchers.setMain(UnconfinedTestDispatcher())

    @AfterTest
    fun tearDown() = Dispatchers.resetMain()

    @Test
    fun guardIsSelectedOnFirstRunAndTheOnlyRecommendedLevel() {
        val state = LevelViewModel(FakePolicy(), unknownTowersProven = false).uiState.value
        assertEquals(Level.GUARD, state.selected)
        assertEquals(listOf(Level.WATCH, Level.GUARD, Level.LOCKDOWN), state.options.map { it.level })
        assertEquals(listOf(Level.GUARD), state.options.filter { it.recommended }.map { it.level })
    }

    @Test
    fun laddersComeFromTheLevelPolicy() {
        val blocked = { level: Level ->
            LevelPolicies.ladder(level).filterValues { it == NetworkAccess.Blocked }.keys
        }
        assertTrue(blocked(Level.WATCH).isEmpty())
        assertEquals(setOf(ChartNetworkType.TwoG), blocked(Level.GUARD))
        assertEquals(setOf(ChartNetworkType.TwoG, ChartNetworkType.ThreeG), blocked(Level.LOCKDOWN))
    }

    @Test
    fun unknownTowersNotProvenIsCarriedToTheScreen() {
        assertFalse(LevelViewModel(FakePolicy(), unknownTowersProven = false).uiState.value.unknownTowersProven)
        assertTrue(LevelViewModel(FakePolicy(), unknownTowersProven = true).uiState.value.unknownTowersProven)
    }

    @Test
    fun startWritesTheSelectedLevelForTheDevice() = runTest {
        val policy = FakePolicy()
        val vm = LevelViewModel(policy, unknownTowersProven = false)
        vm.select(Level.LOCKDOWN)
        vm.start()
        assertEquals(listOf(SimSlot.DEVICE to Level.LOCKDOWN), policy.writes)
        assertTrue(vm.uiState.value.done)
        assertFalse(vm.uiState.value.saving)
    }

    @Test
    fun failedWriteEnablesTheButtonAgainWithTheReason() = runTest {
        val vm = LevelViewModel(FakePolicy(failWith = "The radio is busy"), unknownTowersProven = false)
        vm.start()
        val state = vm.uiState.value
        assertFalse(state.saving)
        assertFalse(state.done)
        assertEquals("The radio is busy", state.error)
        vm.select(Level.WATCH)
        assertNull(vm.uiState.value.error)
    }

    @Test
    fun aFailedWriteLogsItsTypeAndNotItsMessage() = runTest {
        val lines = mutableListOf<String>()
        val previous = NjLog.sink
        NjLog.sink = NjLog.Sink { _, _, message -> lines += message }
        try {
            LevelViewModel(FakePolicy(failWith = "did_not_run"), unknownTowersProven = false).start()
        } finally {
            NjLog.sink = previous
        }
        assertEquals(1, lines.count { it.startsWith("The level was not saved:") })
        assertTrue(lines.none { it.contains("did_not_run") })
    }

    @Test
    fun aCheckedFailureOfTheEngineAlsoBringsTheButtonBack() = runTest {
        val vm = LevelViewModel(FakePolicy(checkedFailure = "store closed"), unknownTowersProven = false)
        vm.start()
        val state = vm.uiState.value
        assertFalse(state.saving)
        assertFalse(state.done)
        assertEquals("store closed", state.error)
    }

    @Test
    fun noPolicyEngineInThisBuildStillFinishes() = runTest {
        val vm = LevelViewModel(null, unknownTowersProven = false)
        vm.start()
        assertTrue(vm.uiState.value.done)
    }

    private class FakePolicy(
        private val failWith: String? = null,
        private val checkedFailure: String? = null,
    ) : PolicyEngineApi {
        val writes = mutableListOf<Pair<SimSlot, Level>>()
        override val desired: StateFlow<List<DesiredStateEntry>> = MutableStateFlow(emptyList())
        override fun level(sim: SimSlot): StateFlow<PolicyState> = throw UnsupportedOperationException("not used")
        override suspend fun setLevel(sim: SimSlot, level: Level) {
            failWith?.let { throw IllegalStateException(it) }
            checkedFailure?.let { throw java.io.IOException(it) }
            writes += sim to level
        }
        override suspend fun setOverride(sim: SimSlot, featureId: String, value: String?) = Unit
        override suspend fun lockdown(sim: SimSlot?, end: LockdownEnd): List<LockdownReport> = emptyList()
        override suspend fun endLockdown(): List<LockdownReport> = emptyList()
    }
}
