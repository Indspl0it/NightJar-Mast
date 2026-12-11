package dev.nightjar.mast.ui.status.state.lockdown

import android.content.Context
import android.provider.Settings
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import dev.nightjar.mast.core.api.model.policy.ActiveLockdown
import dev.nightjar.mast.core.api.model.policy.DesiredStateEntry
import dev.nightjar.mast.core.api.model.policy.Level
import dev.nightjar.mast.core.api.model.policy.LockdownEnd
import dev.nightjar.mast.core.api.model.policy.LockdownReport
import dev.nightjar.mast.core.api.model.policy.PolicyState
import dev.nightjar.mast.core.api.read.ProtectionState
import dev.nightjar.mast.core.api.read.ProtectionStateReader
import dev.nightjar.mast.core.api.service.control.PolicyEngineApi
import dev.nightjar.mast.dal.api.plugin.SimSlot
import dev.nightjar.mast.ui.design.theme.NjMastTheme
import java.time.ZoneId
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class LockdownStateTest {

    @get:Rule
    val compose = createComposeRule()

    private val utc = ZoneId.of("UTC")
    private val startMs = 1_000L * 60 * 60 * 14

    private fun state(vararg policies: PolicyState) = ProtectionState(
        policies = policies.toList(),
        shields = emptyList(),
        updatedMs = 0L,
    )

    private fun policy(sim: SimSlot, lockdown: ActiveLockdown?) =
        PolicyState(sim, Level.GUARD, lockdown, updatedMs = 0L)

    @Test
    fun theEndComesFromTheActiveLockdown() {
        assertNull(LockdownRules.until(state(policy(SimSlot.DEVICE, null))))
        assertNull(LockdownRules.until(null))
        assertEquals(
            LockdownUntil.At(startMs + LockdownEnd.ONE_HOUR_MS),
            LockdownRules.until(state(policy(SimSlot(0), ActiveLockdown.oneHour(startMs)))),
        )
        val here = ActiveLockdown(LockdownEnd.HERE, startMs, placeKey = "place-1")
        val device = ActiveLockdown(LockdownEnd.UNTIL_STOPPED, startMs)
        assertEquals(
            LockdownUntil.UserStops,
            LockdownRules.until(state(policy(SimSlot(0), here), policy(SimSlot.DEVICE, device))),
        )
        assertEquals(LockdownUntil.LeaveArea, LockdownRules.until(state(policy(SimSlot(0), here))))
    }

    @Test
    fun oneTapEndsTheLockdown() {
        val engine = RecordingPolicy()
        val reader = TestReader(state(policy(SimSlot.DEVICE, ActiveLockdown.oneHour(startMs))))
        setHourFormat("24")
        compose.setContent {
            NjMastTheme { LockdownChipProvider(reader, engine, CoroutineScope(Dispatchers.Unconfined)) { utc }.Content() }
        }
        compose.onNodeWithText("Lockdown on until 15:00").assertExists()
        compose.onNodeWithText("End").performClick()
        compose.waitForIdle()
        assertEquals(1, engine.ends)
        assertEquals(0, engine.otherWrites)
    }

    @Test
    fun theUntilTimeFollowsTheTwelveHourChoice() {
        val reader = TestReader(state(policy(SimSlot.DEVICE, ActiveLockdown.oneHour(startMs))))
        setHourFormat("12")
        compose.setContent {
            NjMastTheme { LockdownChipProvider(reader, RecordingPolicy(), CoroutineScope(Dispatchers.Unconfined)) { utc }.Content() }
        }
        compose.onNodeWithText("Lockdown on until 3:00", substring = true).assertExists()
        compose.onNodeWithText("15:00", substring = true).assertDoesNotExist()
    }

    /** Sets the 12 or 24 hour choice of the test device. */
    private fun setHourFormat(value: String) {
        val context: Context = RuntimeEnvironment.getApplication()
        Settings.System.putString(context.contentResolver, Settings.System.TIME_12_24, value)
    }

    @Test
    fun aFailedEndSaysSoAndNoEngineHidesTheButton() = runTest {
        val reader = TestReader(state(policy(SimSlot.DEVICE, ActiveLockdown(LockdownEnd.UNTIL_STOPPED, startMs))))
        assertFalse(LockdownChipProvider(reader, RecordingPolicy(fail = true)).end())
        assertFalse(LockdownChipProvider(reader, null).end())
        assertEquals(true, LockdownChipProvider(reader, null).visible.first())
        assertEquals(false, LockdownChipProvider(null, null).visible.first())
    }

    @Test
    fun anEndRunsInTheProviderScopeAndNeverStaysEnding() = runTest {
        val gate = CompletableDeferred<Unit>()
        val engine = RecordingPolicy(gate = gate)
        val reader = TestReader(state(policy(SimSlot.DEVICE, ActiveLockdown(LockdownEnd.UNTIL_STOPPED, startMs))))
        val provider = LockdownChipProvider(reader, engine, CoroutineScope(UnconfinedTestDispatcher(testScheduler)))

        provider.endLockdown()
        assertEquals(EndStep.ENDING, provider.step.value)
        // The screen goes away or rotates: the state is in the provider, the end goes on.
        // A second tap while the end runs starts nothing new.
        provider.endLockdown()
        assertEquals(EndStep.ENDING, provider.step.value)
        gate.complete(Unit)
        assertEquals(EndStep.IDLE, provider.step.value)
        assertEquals(1, engine.ends)
    }

    @Test
    fun aFailedEndCanBeTriedAgainAndACancelledEndShowsAsFailed() = runTest {
        val engine = RecordingPolicy(fail = true)
        val reader = TestReader(state(policy(SimSlot.DEVICE, ActiveLockdown(LockdownEnd.UNTIL_STOPPED, startMs))))
        val provider = LockdownChipProvider(reader, engine, CoroutineScope(UnconfinedTestDispatcher(testScheduler)))
        provider.endLockdown()
        assertEquals(EndStep.FAILED, provider.step.value)

        engine.failNext = false
        provider.endLockdown() // "Try again" after the failure.
        assertEquals(EndStep.IDLE, provider.step.value)
        assertEquals(1, engine.ends)

        val scope = CoroutineScope(UnconfinedTestDispatcher(testScheduler))
        val cancellable = LockdownChipProvider(reader, RecordingPolicy(gate = CompletableDeferred()), scope)
        cancellable.endLockdown()
        scope.cancel()
        assertEquals(EndStep.FAILED, cancellable.step.value)
    }

    @Test
    fun aFailedEndDoesNotShowAgainOnTheNextLockdown() = runTest {
        val reader = TestReader(state(policy(SimSlot.DEVICE, ActiveLockdown(LockdownEnd.UNTIL_STOPPED, startMs))))
        val provider = LockdownChipProvider(
            reader,
            RecordingPolicy(fail = true),
            CoroutineScope(UnconfinedTestDispatcher(testScheduler)),
        )
        val watcher = CoroutineScope(UnconfinedTestDispatcher(testScheduler))
        watcher.launch { provider.visible.collect {} }
        provider.endLockdown()
        assertEquals(EndStep.FAILED, provider.step.value)

        // The lockdown ends by another way. The failure must not wait for the next lockdown.
        reader.value.value = state(policy(SimSlot.DEVICE, null))
        assertEquals(EndStep.IDLE, provider.step.value)
        watcher.cancel()
    }

    private class TestReader(initial: ProtectionState) : ProtectionStateReader {
        val value = MutableStateFlow(initial)
        override fun state(): Flow<ProtectionState> = value
    }

    private class RecordingPolicy(
        fail: Boolean = false,
        private val gate: CompletableDeferred<Unit>? = null,
    ) : PolicyEngineApi {
        var failNext = fail
        var ends = 0
        var otherWrites = 0
        override val desired: StateFlow<List<DesiredStateEntry>> = MutableStateFlow(emptyList())
        override fun level(sim: SimSlot): StateFlow<PolicyState> = throw UnsupportedOperationException("not used")
        override suspend fun setLevel(sim: SimSlot, level: Level) {
            otherWrites++
        }
        override suspend fun setOverride(sim: SimSlot, featureId: String, value: String?) {
            otherWrites++
        }
        override suspend fun lockdown(sim: SimSlot?, end: LockdownEnd): List<LockdownReport> {
            otherWrites++
            return emptyList()
        }
        override suspend fun endLockdown(): List<LockdownReport> {
            gate?.await()
            if (failNext) error("engine down")
            ends++
            return emptyList()
        }
    }
}
