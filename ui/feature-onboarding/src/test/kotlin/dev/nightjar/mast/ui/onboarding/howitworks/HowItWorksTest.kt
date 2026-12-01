package dev.nightjar.mast.ui.onboarding.howitworks

import app.cash.turbine.test
import dev.nightjar.mast.core.api.model.policy.DesiredStateEntry
import dev.nightjar.mast.core.api.model.policy.Level
import dev.nightjar.mast.core.api.model.policy.LockdownEnd
import dev.nightjar.mast.core.api.model.policy.LockdownReport
import dev.nightjar.mast.core.api.model.policy.PolicyState
import dev.nightjar.mast.core.api.nav.Route
import dev.nightjar.mast.core.api.service.control.PolicyEngineApi
import dev.nightjar.mast.dal.api.plugin.SimSlot
import dev.nightjar.mast.ui.onboarding.check.model.CheckHeadline
import dev.nightjar.mast.ui.onboarding.check.model.CheckRow
import dev.nightjar.mast.ui.onboarding.check.model.CheckRowKind
import dev.nightjar.mast.ui.onboarding.check.model.DeviceInfo
import dev.nightjar.mast.ui.onboarding.check.model.DeviceCheckUiState
import dev.nightjar.mast.ui.onboarding.check.model.RowAction
import dev.nightjar.mast.ui.onboarding.check.model.RowState
import dev.nightjar.mast.ui.onboarding.di.FirstRunStore
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain

@OptIn(ExperimentalCoroutinesApi::class)
class HowItWorksTest {

    @BeforeTest
    fun setUp() = Dispatchers.setMain(UnconfinedTestDispatcher())

    @AfterTest
    fun tearDown() = Dispatchers.resetMain()

    @Test
    fun pagesRunInOrderAndEndOnTheLimits() {
        assertEquals(HowItWorksPage.DEVICE_CHECK, HowItWorksPage.WELCOME.next())
        assertEquals(HowItWorksPage.LIMITS, HowItWorksPage.LEVEL.next())
        assertNull(HowItWorksPage.LIMITS.next())
        assertNull(HowItWorksPage.WELCOME.previous())
    }

    @Test
    fun theLimitsPageHasTenLimitsInFourGroups() {
        assertEquals(10, HonestLimits.all.size)
        assertEquals(10, HonestLimits.all.map { it.key }.toSet().size)
        assertEquals(listOf(4, 1, 3, 2), LimitGroup.entries.map { HonestLimits.of(it).size })
        assertEquals(
            listOf("modem_visibility", "evidence_not_proof"),
            HonestLimits.of(LimitGroup.READ_ALERTS).map { it.key },
        )
    }

    @Test
    fun theEntryOpensWelcomeAndHandsOverThePageOnce() {
        val opened = mutableListOf<Route>()
        HowItWorksEntry.open(HowItWorksPage.LIMITS) { opened += it }
        assertEquals(listOf<Route>(Route.Welcome), opened)
        assertEquals(HowItWorksPage.LIMITS, HowItWorksEntry.consume())
        assertNull(HowItWorksEntry.consume())
    }

    @Test
    fun replayHasNoGateAndOnlyTheRootButton() {
        val state = DeviceCheckUiState(
            headline = CheckHeadline.Checking,
            rows = listOf(
                CheckRow(CheckRowKind.ROOT, RowState.FAILED, action = RowAction.GRANT_ROOT),
                CheckRow(CheckRowKind.NOTIFICATIONS, RowState.FAILED, action = RowAction.ALLOW_NOTIFICATIONS),
                CheckRow(CheckRowKind.LOCATION, RowState.FAILED, action = RowAction.ALLOW_LOCATION),
            ),
            addons = emptyList(),
            passed = 0,
            total = 3,
            continueEnabled = false,
            rootRequired = true,
            device = DeviceInfo("Test phone", "TEST.1"),
        )
        val replay = replayState(state)
        assertTrue(replay.continueEnabled)
        assertEquals(listOf(RowAction.GRANT_ROOT, null, null), replay.rows.map { it.action })
    }

    @Test
    fun replayShowsTheLevelAndWritesNothing() = runTest {
        val store = TestFirstRunStore(complete = true)
        val policy = RecordingPolicy(Level.GUARD)
        val vm = HowItWorksViewModel(store, policy, probe = null)
        vm.uiState.test {
            var state = awaitItem()
            while (state.firstRunComplete == null || state.level == null) state = awaitItem()
            assertEquals(true, state.firstRunComplete)
            assertEquals(Level.GUARD, state.level)
            assertNull(state.probe)
            vm.completeFirstRun()
            cancelAndIgnoreRemainingEvents()
        }
        assertEquals(0, store.marks)
        assertEquals(0, policy.writes)
    }

    @Test
    fun beforeTheFirstRunTheFlowCanFinishIt() = runTest {
        val store = TestFirstRunStore(complete = false)
        val vm = HowItWorksViewModel(store, policy = null, probe = null)
        vm.uiState.test {
            var state = awaitItem()
            while (state.firstRunComplete == null) state = awaitItem()
            assertEquals(false, state.firstRunComplete)
            assertNull(state.level)
            vm.completeFirstRun()
            assertEquals(true, awaitItem().firstRunComplete)
        }
        assertEquals(1, store.marks)
    }

    private class TestFirstRunStore(complete: Boolean) : FirstRunStore {
        private val state = MutableStateFlow(complete)
        var marks = 0
        override val complete: Flow<Boolean> = state
        override suspend fun markComplete() {
            marks++
            state.value = true
        }
    }

    private class RecordingPolicy(level: Level) : PolicyEngineApi {
        var writes = 0
        private val state = MutableStateFlow(PolicyState(SimSlot.DEVICE, level, updatedMs = 0L))
        override val desired: StateFlow<List<DesiredStateEntry>> = MutableStateFlow(emptyList())
        override fun level(sim: SimSlot): StateFlow<PolicyState> = state
        override suspend fun setLevel(sim: SimSlot, level: Level) {
            writes++
        }
        override suspend fun setOverride(sim: SimSlot, featureId: String, value: String?) {
            writes++
        }
        override suspend fun lockdown(sim: SimSlot?, end: LockdownEnd): List<LockdownReport> {
            writes++
            return emptyList()
        }
        override suspend fun endLockdown(): List<LockdownReport> {
            writes++
            return emptyList()
        }
    }
}
