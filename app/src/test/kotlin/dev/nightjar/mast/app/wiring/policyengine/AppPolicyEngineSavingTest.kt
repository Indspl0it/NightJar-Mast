package dev.nightjar.mast.app.wiring.policyengine

import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.core.api.model.policy.ActiveLockdown
import dev.nightjar.mast.core.api.model.policy.Level
import dev.nightjar.mast.core.api.model.policy.LockdownEnd
import dev.nightjar.mast.core.api.model.policy.PolicyState
import dev.nightjar.mast.core.api.security.NjLog
import dev.nightjar.mast.dal.api.plugin.SimSlot
import dev.nightjar.mast.policy.lockdown.session.LockdownController
import dev.nightjar.mast.policy.lockdown.session.LockdownItemResult
import dev.nightjar.mast.policy.lockdown.session.LockdownItemStatus
import dev.nightjar.mast.policy.lockdown.session.LockdownOutcome
import dev.nightjar.mast.policy.lockdown.session.LockdownPreview
import dev.nightjar.mast.policy.lockdown.session.LockdownSimResult
import dev.nightjar.mast.policy.reconcile.diff.PassOutcome
import dev.nightjar.mast.policy.reconcile.diff.RunReport
import dev.nightjar.mast.policy.reconcile.diff.UserPassOutcomes
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Before
import org.junit.Test

/**
 * The level change returns when the level is stored. The merge runs after that in the engine
 * scope and never holds the caller or the binding lock. The Lockdown results stay in the engine.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class AppPolicyEngineSavingTest {
    private val sim0 = SimSlot(0)
    private val lines = mutableListOf<String>()
    private val oldSink = NjLog.sink

    @Before
    fun setUp() {
        NjLog.sink = NjLog.Sink { _, tag, message -> lines += "$tag $message" }
    }

    @After
    fun tearDown() {
        NjLog.sink = oldSink
    }

    private class Lockdowns(var results: List<LockdownSimResult>) : LockdownController {
        override val sessions: StateFlow<Map<SimSlot, ActiveLockdown>> = MutableStateFlow(emptyMap())

        override suspend fun preview(sim: SimSlot): LockdownPreview? = null

        override suspend fun start(sim: SimSlot?, end: LockdownEnd): List<LockdownSimResult> = results

        override suspend fun startIfNone(sim: SimSlot?, end: LockdownEnd): List<LockdownSimResult> = results

        override suspend fun stop(sim: SimSlot?): List<LockdownSimResult> = results

        override suspend fun placeExited(placeKey: String): List<LockdownSimResult> = emptyList()
    }

    @Test
    fun `a level change returns when the level is stored and does not wait for the merge`() =
        runTest(UnconfinedTestDispatcher()) {
            val states = MutableStateFlow<List<PolicyState>>(emptyList())
            val mergeGate = CompletableDeferred<Unit>()
            var mergeStarted = false
            val engine = AppPolicyEngine(
                slots = listOf(sim0),
                states = states,
                readDesired = { emptyList() },
                writeLevel = { sim, level -> states.value = listOf(PolicyState(sim, level, updatedMs = 5)) },
                refresh = {
                    mergeStarted = true
                    mergeGate.await()
                    emptySet()
                },
                writeOverride = { _, _, _ -> null },
                lockdowns = { Lockdowns(emptyList()) },
                bindingLock = { Mutex() },
                scope = backgroundScope,
            )

            engine.setLevel(SimSlot.DEVICE, Level.WATCH)

            // The call came back while the merge is still open.
            assertThat(mergeStarted).isTrue()
            assertThat(mergeGate.isCompleted).isFalse()
            assertThat(engine.level(SimSlot.DEVICE).value.level).isEqualTo(Level.WATCH)
            mergeGate.complete(Unit)
        }

    @Test
    fun `the binding lock is free while the merge runs`() = runTest(UnconfinedTestDispatcher()) {
        val lock = Mutex()
        val mergeGate = CompletableDeferred<Unit>()
        val engine = AppPolicyEngine(
            slots = listOf(sim0),
            states = MutableStateFlow(emptyList()),
            readDesired = { emptyList() },
            writeLevel = { _, _ -> },
            refresh = { mergeGate.await(); emptySet() },
            writeOverride = { _, _, _ -> null },
            lockdowns = { Lockdowns(emptyList()) },
            bindingLock = { lock },
            scope = backgroundScope,
        )

        engine.setLevel(sim0, Level.GUARD)

        assertThat(lock.isLocked).isFalse()
        // A second level change is not held up by the open merge.
        engine.setLevel(sim0, Level.WATCH)
        mergeGate.complete(Unit)
    }

    @Test
    fun `the store write and the merge are logged with fixed text`() = runTest(UnconfinedTestDispatcher()) {
        val engine = AppPolicyEngine(
            slots = listOf(sim0),
            states = MutableStateFlow(emptyList()),
            readDesired = { emptyList() },
            writeLevel = { _, _ -> },
            refresh = { emptySet() },
            writeOverride = { _, _, _ -> null },
            lockdowns = { Lockdowns(emptyList()) },
            bindingLock = { Mutex() },
            scope = backgroundScope,
        )

        engine.setLevel(SimSlot.DEVICE, Level.WATCH)

        assertThat(lines).contains("NjPolicy set level: sim=0 guard to watch store=ok")
    }

    @Test
    fun `a failed store write is logged and thrown`() = runTest(UnconfinedTestDispatcher()) {
        val engine = AppPolicyEngine(
            slots = listOf(sim0),
            states = MutableStateFlow(emptyList()),
            readDesired = { emptyList() },
            writeLevel = { _, _ -> throw IllegalStateException("disk") },
            refresh = { emptySet() },
            writeOverride = { _, _, _ -> null },
            lockdowns = { Lockdowns(emptyList()) },
            bindingLock = { Mutex() },
            scope = backgroundScope,
        )

        val thrown = runCatching { engine.setLevel(sim0, Level.WATCH) }.exceptionOrNull()

        assertThat(thrown).isInstanceOf(IllegalStateException::class.java)
        assertThat(lines).contains("NjPolicy set level: sim=0 guard to watch store=failed:IllegalStateException")
    }

    @Test
    fun `a level change clears the earlier pass outcome`() = runTest(UnconfinedTestDispatcher()) {
        val outcomes = UserPassOutcomes()
        outcomes.record(RunReport(sim0, emptyList(), emptyMap(), emptyMap(), emptyList(), userChange = true))
        assertThat(outcomes.outcome.value).isEqualTo(PassOutcome.APPLIED)
        val engine = AppPolicyEngine(
            slots = listOf(sim0),
            states = MutableStateFlow(emptyList()),
            readDesired = { emptyList() },
            writeLevel = { _, _ -> },
            refresh = { emptySet() },
            writeOverride = { _, _, _ -> null },
            lockdowns = { Lockdowns(emptyList()) },
            bindingLock = { Mutex() },
            scope = backgroundScope,
            outcomes = outcomes,
        )

        engine.setLevel(sim0, Level.WATCH)

        assertThat(engine.passOutcome.value).isNull()
    }

    @Test
    fun `the result of each Lockdown item stays in the engine`() = runTest(UnconfinedTestDispatcher()) {
        val items = listOf(
            LockdownItemResult("block_2g", LockdownItemStatus.APPLIED, "policy_lockdown_result_applied"),
            LockdownItemResult("require_encryption", LockdownItemStatus.FAILED, "policy_lockdown_result_failed", "error"),
            LockdownItemResult("hide_sim_id", LockdownItemStatus.PENDING, "policy_lockdown_result_pending"),
        )
        val result = LockdownSimResult(sim0, LockdownOutcome.STARTED, ActiveLockdown(LockdownEnd.UNTIL_STOPPED, 1L), items)
        val engine = AppPolicyEngine(
            slots = listOf(sim0),
            states = MutableStateFlow(emptyList()),
            readDesired = { emptyList() },
            writeLevel = { _, _ -> },
            refresh = { emptySet() },
            writeOverride = { _, _, _ -> null },
            lockdowns = { Lockdowns(listOf(result)) },
            bindingLock = { Mutex() },
            scope = backgroundScope,
        )
        assertThat(engine.lockdownResults.value).isEmpty()

        val returned = engine.lockdown(sim0, LockdownEnd.UNTIL_STOPPED)

        val report = returned.single()
        assertThat(report.failed).containsExactly("require_encryption")
        assertThat(report.applied).containsExactly("block_2g")
        assertThat(report.pending).containsExactly("hide_sim_id")
        val kept = engine.lockdownResults.value.single()
        assertThat(kept.items.filter { it.status == LockdownItemStatus.FAILED }.map { it.featureId })
            .containsExactly("require_encryption")
        assertThat(kept.items.count { it.status == LockdownItemStatus.APPLIED }).isEqualTo(1)
        assertThat(kept.items.count { it.status == LockdownItemStatus.PENDING }).isEqualTo(1)
    }
}
