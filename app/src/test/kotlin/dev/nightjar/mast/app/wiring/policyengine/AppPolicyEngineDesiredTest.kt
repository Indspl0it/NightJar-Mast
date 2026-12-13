package dev.nightjar.mast.app.wiring.policyengine

import app.cash.turbine.test
import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.core.api.model.policy.DesiredStateEntry
import dev.nightjar.mast.core.api.model.policy.Level
import dev.nightjar.mast.core.api.model.policy.LockdownEnd
import dev.nightjar.mast.core.api.model.policy.ActiveLockdown
import dev.nightjar.mast.core.api.model.policy.PolicyState
import dev.nightjar.mast.dal.api.plugin.SimSlot
import dev.nightjar.mast.policy.lockdown.session.LockdownController
import dev.nightjar.mast.policy.lockdown.session.LockdownPreview
import dev.nightjar.mast.policy.lockdown.session.LockdownSimResult
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.Test

/** The desired entries of the engine follow each commit, also when the policy state row stays the same. */
@OptIn(ExperimentalCoroutinesApi::class)
class AppPolicyEngineDesiredTest {
    private val sim0 = SimSlot(0)

    private object NoLockdowns : LockdownController {
        override val sessions: StateFlow<Map<SimSlot, ActiveLockdown>> = MutableStateFlow(emptyMap())
        override suspend fun preview(sim: SimSlot): LockdownPreview? = null
        override suspend fun start(sim: SimSlot?, end: LockdownEnd): List<LockdownSimResult> = emptyList()
        override suspend fun startIfNone(sim: SimSlot?, end: LockdownEnd): List<LockdownSimResult> = emptyList()
        override suspend fun stop(sim: SimSlot?): List<LockdownSimResult> = emptyList()
        override suspend fun placeExited(placeKey: String): List<LockdownSimResult> = emptyList()
    }

    @Test
    fun `an override commit with the same policy state row refreshes the desired entries`() =
        runTest(UnconfinedTestDispatcher()) {
            // The policy state row stays equal, as after an override change: the state flow does not emit.
            val states = MutableStateFlow(listOf(PolicyState(sim0, Level.GUARD, updatedMs = 5)))
            var stored = emptyList<DesiredStateEntry>()
            val commits = MutableSharedFlow<Unit>()
            val engine = AppPolicyEngine(
                slots = listOf(sim0),
                states = states,
                readDesired = { stored },
                writeLevel = { _, _ -> },
                refresh = { emptySet() },
                writeOverride = { sim, featureId, value ->
                    // The merge after the override commits new entries and publishes the commit event.
                    stored = listOfNotNull(
                        value?.let { DesiredStateEntry(sim, featureId, it, source = "override", computedMs = 6) },
                    )
                    null
                },
                lockdowns = { NoLockdowns },
                bindingLock = { Mutex() },
                scope = backgroundScope,
                desiredChanges = commits,
            )

            engine.desired.test {
                assertThat(awaitItem()).isEmpty()
                engine.setOverride(SimSlot.DEVICE, "supl_xtra_control", "mode:off")
                states.value = listOf(PolicyState(sim0, Level.GUARD, updatedMs = 5))
                // Before the fix the entries were read only when the state flow emitted, so they stayed empty.
                commits.emit(Unit)
                assertThat(awaitItem().single().value).isEqualTo("mode:off")
                cancelAndIgnoreRemainingEvents()
            }
        }
}
