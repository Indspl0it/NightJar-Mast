package dev.nightjar.mast.ui.protect.home

import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.core.api.model.policy.DesiredStateEntry
import dev.nightjar.mast.core.api.model.policy.Level
import dev.nightjar.mast.core.api.model.policy.LockdownEnd
import dev.nightjar.mast.core.api.model.policy.LockdownReport
import dev.nightjar.mast.core.api.model.policy.PolicyState
import dev.nightjar.mast.core.api.read.ProtectionState
import dev.nightjar.mast.core.api.read.ProtectionStateReader
import dev.nightjar.mast.core.api.security.NjLog
import dev.nightjar.mast.core.api.service.control.PolicyEngineApi
import dev.nightjar.mast.dal.api.plugin.SimSlot
import dev.nightjar.mast.ui.protect.home.vm.ApplyOutcome
import dev.nightjar.mast.ui.protect.home.vm.ProtectNotice
import dev.nightjar.mast.ui.protect.home.vm.ProtectUiState
import dev.nightjar.mast.ui.protect.home.vm.ProtectViewModel
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Before
import org.junit.Test

/**
 * A level tap while a save runs. The tap must never be dropped: the screen shows the wanted level
 * and the loop saves it when the save before it ends.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class ProtectLevelTapTest {
    private val clock = Clock.fixed(Instant.parse("2026-11-22T10:00:00Z"), ZoneOffset.UTC)
    private val lines = mutableListOf<String>()
    private val oldSink = NjLog.sink

    @Before
    fun setUp() {
        Dispatchers.setMain(UnconfinedTestDispatcher())
        NjLog.sink = NjLog.Sink { _, tag, message -> lines += "$tag $message" }
    }

    @After
    fun tearDown() {
        NjLog.sink = oldSink
        Dispatchers.resetMain()
    }

    /** An engine whose saves wait on a gate each, so a test holds a save open. */
    private class GatedEngine : PolicyEngineApi {
        val saved = mutableListOf<Level>()
        val gates = ArrayDeque<CompletableDeferred<Unit>>()
        var failFirst = false
        private var calls = 0

        override val desired: StateFlow<List<DesiredStateEntry>> = MutableStateFlow(emptyList())

        override fun level(sim: SimSlot): StateFlow<PolicyState> =
            MutableStateFlow(PolicyState(sim, Level.GUARD, updatedMs = 0))

        override suspend fun setLevel(sim: SimSlot, level: Level) {
            val gate = CompletableDeferred<Unit>().also { gates.addLast(it) }
            gate.await()
            calls++
            if (failFirst && calls == 1) throw IllegalStateException("store")
            saved += level
        }

        override suspend fun setOverride(sim: SimSlot, featureId: String, value: String?) = Unit

        override suspend fun lockdown(sim: SimSlot?, end: LockdownEnd): List<LockdownReport> = emptyList()
        override suspend fun endLockdown(): List<LockdownReport> = emptyList()
        fun release() = gates.removeFirst().complete(Unit)
    }

    private class FakeReader(level: Level) : ProtectionStateReader {
        val flow = MutableStateFlow(
            ProtectionState(
                policies = listOf(PolicyState(SimSlot.DEVICE, level, updatedMs = 1)),
                shields = emptyList(),
                blockedPerDay = emptyList(),
                updatedMs = 1,
            ),
        )

        override fun state(): Flow<ProtectionState> = flow
    }

    private fun TestScope.model(engine: PolicyEngineApi, outcomes: Flow<ApplyOutcome?> = flowOf(null)): ProtectViewModel =
        ProtectViewModel(
            FakeReader(Level.GUARD), null, clock, flowOf(null), engine, null, flowOf(emptyMap()), outcomes,
        ).also { vm ->
            backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { vm.uiState.collect {} }
        }

    private suspend fun ProtectViewModel.loaded(): ProtectUiState = uiState.first { !it.loading && it.level != null }

    @Test
    fun `a tap during a save is saved after it and not dropped`() = runTest {
        val engine = GatedEngine()
        val vm = model(engine)
        vm.loaded()

        vm.onSelectLevel(Level.WATCH)
        vm.onSelectLevel(Level.GUARD)

        // The screen shows the level that the user wants now, and a save is open.
        assertThat(vm.uiState.value.level).isEqualTo(Level.GUARD)
        assertThat(vm.uiState.value.saving).isTrue()

        engine.release()
        engine.release()

        assertThat(engine.saved).containsExactly(Level.WATCH, Level.GUARD).inOrder()
        assertThat(vm.uiState.value.saving).isFalse()
        assertThat(vm.uiState.value.notice).isNull()
        assertThat(lines).contains("NjPolicy level tap: want=watch shown=guard saving=no result=sent")
        assertThat(lines).contains("NjPolicy level tap: want=guard shown=watch saving=yes result=queued")
    }

    @Test
    fun `the same level again during a save is not saved twice and is logged`() = runTest {
        val engine = GatedEngine()
        val vm = model(engine)
        vm.loaded()

        vm.onSelectLevel(Level.WATCH)
        vm.onSelectLevel(Level.WATCH)
        engine.release()

        assertThat(engine.saved).containsExactly(Level.WATCH)
        assertThat(lines).contains("NjPolicy level tap: want=watch shown=watch saving=yes result=dropped:same")
    }

    @Test
    fun `a failed save does not stop a newer wanted level from being saved`() = runTest {
        val engine = GatedEngine().apply { failFirst = true }
        val vm = model(engine)
        vm.loaded()

        vm.onSelectLevel(Level.WATCH)
        vm.onSelectLevel(Level.GUARD)
        engine.release()
        engine.release()

        assertThat(engine.saved).containsExactly(Level.GUARD)
        assertThat(vm.uiState.value.saving).isFalse()
        // The notice is for the last save: the newer level was saved, so nothing is left to report.
        assertThat(vm.uiState.value.notice).isNull()
        assertThat(vm.uiState.value.level).isEqualTo(Level.GUARD)
    }

    @Test
    fun `a failed last save shows the notice and the level of the state again`() = runTest {
        val engine = GatedEngine().apply { failFirst = true }
        val vm = model(engine)
        vm.loaded()

        vm.onSelectLevel(Level.WATCH)
        engine.release()

        assertThat(vm.uiState.value.notice).isEqualTo(ProtectNotice.CHANGE_FAILED)
        assertThat(vm.uiState.value.level).isEqualTo(Level.GUARD)
        assertThat(vm.uiState.value.saving).isFalse()
    }

    @Test
    fun `the outcome of the pass shows only when no save is open`() = runTest {
        val engine = GatedEngine()
        val outcomes = MutableStateFlow<ApplyOutcome?>(ApplyOutcome.FAILED)
        val vm = model(engine, outcomes)
        vm.loaded()
        assertThat(vm.uiState.value.applyOutcome).isEqualTo(ApplyOutcome.FAILED)

        vm.onSelectLevel(Level.WATCH)
        assertThat(vm.uiState.value.applyOutcome).isNull()

        engine.release()
        outcomes.value = ApplyOutcome.WAITING_FOR_CALL
        assertThat(vm.uiState.value.applyOutcome).isEqualTo(ApplyOutcome.WAITING_FOR_CALL)
    }

    @Test
    fun `a tap without an engine is logged as no engine`() = runTest {
        val vm = ProtectViewModel(FakeReader(Level.GUARD), null, clock).also { v ->
            backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { v.uiState.collect {} }
        }
        vm.loaded()

        vm.onSelectLevel(Level.WATCH)

        assertThat(lines).contains("NjPolicy level tap: want=watch shown=guard saving=no result=no_engine")
        assertThat(vm.uiState.value.notice).isEqualTo(ProtectNotice.ACTION_NOT_AVAILABLE_YET)
    }
}
