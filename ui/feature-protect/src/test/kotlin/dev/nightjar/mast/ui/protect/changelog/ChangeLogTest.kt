package dev.nightjar.mast.ui.protect.changelog

import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.core.api.read.AllowedNow
import dev.nightjar.mast.core.api.read.AppliedRow
import dev.nightjar.mast.core.api.read.ChangeEntry
import dev.nightjar.mast.core.api.read.ChangeLog
import dev.nightjar.mast.core.api.read.ChangeOutcome
import dev.nightjar.mast.core.api.read.ChangeSource
import dev.nightjar.mast.core.api.read.HeldReason
import dev.nightjar.mast.core.api.read.JournalReadModel
import dev.nightjar.mast.core.api.read.TimeSpan
import dev.nightjar.mast.core.api.service.control.RestartActions
import dev.nightjar.mast.core.api.service.control.RestartOutcome
import dev.nightjar.mast.dal.api.plugin.SimSlot
import dev.nightjar.mast.ui.protect.home.vm.ProtectNotice
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Before
import org.junit.Test
import java.time.LocalDate
import java.time.ZoneOffset
import java.util.concurrent.atomic.AtomicInteger

@OptIn(ExperimentalCoroutinesApi::class)
class ChangeLogTest {
    @Before
    fun setUp() {
        Dispatchers.setMain(UnconfinedTestDispatcher())
    }

    @After
    fun tearDown() {
        Dispatchers.resetMain()
    }

    private fun entry(atMs: Long, source: ChangeSource = ChangeSource.LEVEL) = ChangeEntry(
        atMs = atMs,
        featureId = "block_2g",
        fromValue = "off",
        toValue = "on",
        source = source,
        outcome = ChangeOutcome.READ_BACK,
        readbackMs = atMs,
    )

    private class Journal(private val log: Flow<ChangeLog>) : JournalReadModel {
        override fun appliedNow(): Flow<List<AppliedRow>> = flowOf(emptyList())
        override fun allowedNow(): Flow<AllowedNow> = flowOf(AllowedNow(rows = emptyList()))
        override fun changeLog(limit: Int): Flow<ChangeLog> = log
        override fun changesIn(span: TimeSpan): Flow<List<ChangeEntry>> = flowOf(emptyList())
        override fun lastChangesOf(featureId: String, limit: Int): Flow<List<ChangeEntry>> = flowOf(emptyList())
    }

    @Test
    fun `days come newest first and keep the order inside a day`() {
        val day = 86_400_000L
        val base = LocalDate.of(2026, 11, 28).atStartOfDay(ZoneOffset.UTC).toInstant().toEpochMilli()
        val entries = listOf(
            entry(base + 2 * day + 5_000),
            entry(base + 2 * day + 1_000),
            entry(base + 1_000),
        )
        val days = changeLogDays(entries, ZoneOffset.UTC)
        assertThat(days.map { it.first }).containsExactly(LocalDate.of(2026, 11, 30), LocalDate.of(2026, 11, 28)).inOrder()
        assertThat(days[0].second.map { it.atMs }).containsExactly(base + 2 * day + 5_000, base + 2 * day + 1_000).inOrder()
    }

    @Test
    fun `an entry just before midnight stays on its own day in the zone of the screen`() {
        val lateUtc = LocalDate.of(2026, 11, 28).atTime(23, 30).toInstant(ZoneOffset.UTC).toEpochMilli()
        val inPlusOne = changeLogDays(listOf(entry(lateUtc)), ZoneOffset.ofHours(1)).single().first
        assertThat(inPlusOne).isEqualTo(LocalDate.of(2026, 11, 29))
    }

    @Test
    fun `no read model is not visible and never a fault`() = runTest {
        val vm = ChangeLogViewModel(null, null)
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { vm.uiState.collect {} }
        val ui = vm.uiState.first { !it.loading }
        assertThat(ui.available).isFalse()
        assertThat(ui.entries).isEmpty()
    }

    @Test
    fun `a failing log source is not visible`() = runTest {
        val vm = ChangeLogViewModel(Journal(flow { throw IllegalStateException("read failed") }), null)
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { vm.uiState.collect {} }
        val ui = vm.uiState.first { !it.loading }
        assertThat(ui.available).isFalse()
    }

    @Test
    fun `the log reaches the state with the counts`() = runTest {
        val log = ChangeLog(
            entries = listOf(entry(3_000, ChangeSource.YOU), entry(2_000), entry(1_000)),
            revertibleCount = 2,
        )
        val vm = ChangeLogViewModel(Journal(flowOf(log)), null)
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { vm.uiState.collect {} }
        val ui = vm.uiState.first { it.available }
        assertThat(ui.entries).hasSize(3)
        assertThat(ui.byYouCount).isEqualTo(1)
        assertThat(ui.revertibleCount).isEqualTo(2)
        assertThat(ui.keptLimit).isEqualTo(ChangeLog.DEFAULT_KEPT_LIMIT)
    }

    private fun held(atMs: Long, featureId: String = "qcom_fake_bts_barring", sim: Int? = null) = ChangeEntry(
        atMs = atMs,
        featureId = featureId,
        sim = sim?.let(::SimSlot),
        fromValue = "off",
        toValue = "on",
        source = ChangeSource.LEVEL,
        outcome = ChangeOutcome.HELD,
        heldReason = HeldReason.NEEDS_MODEM_RESTART,
    )

    private class Restarts(private val outcome: RestartOutcome, private val gate: CompletableDeferred<Unit>? = null) :
        RestartActions {
        val modemCalls = AtomicInteger()
        override suspend fun restartModem(): RestartOutcome {
            modemCalls.incrementAndGet()
            gate?.await()
            return outcome
        }

        override suspend fun restartPhoneProcess(): RestartOutcome = outcome
    }

    @Test
    fun `only the newest held entry of a setting waits for a restart`() {
        val newestHeld = held(5_000)
        val olderHeld = held(1_000)
        val otherSimHeld = held(4_000, featureId = "block_2g", sim = 1)
        val replaced = held(3_000, featureId = "block_3g")
        val entries = listOf(
            newestHeld,
            otherSimHeld,
            entry(3_500).copy(featureId = "block_3g"),
            replaced,
            olderHeld,
        )
        assertThat(restartableEntries(entries)).containsExactly(newestHeld, otherSimHeld)
    }

    @Test
    fun `a held entry for a call or a hook never shows a restart`() {
        val call = held(2_000).copy(heldReason = HeldReason.CALL_ACTIVE)
        val hook = held(1_000, featureId = "block_2g").copy(heldReason = HeldReason.WAITING_FOR_HOOK)
        assertThat(restartableEntries(listOf(call, hook))).isEmpty()
    }

    @Test
    fun `runs break after each restartable entry and keep the order`() {
        val a = entry(5_000)
        val h = held(4_000)
        val b = entry(3_000).copy(featureId = "block_3g")
        val runs = changeLogRuns(listOf(a, h, b), setOf(h))
        assertThat(runs).containsExactly(ChangeLogRun(listOf(a, h), h), ChangeLogRun(listOf(b), null)).inOrder()
        assertThat(changeLogRuns(listOf(a, b), emptySet())).containsExactly(ChangeLogRun(listOf(a, b), null))
    }

    @Test
    fun `the state lists the restartable entries of the log`() = runTest {
        val h = held(2_000)
        val vm = ChangeLogViewModel(Journal(flowOf(ChangeLog(entries = listOf(h, entry(1_000))))), null)
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { vm.uiState.collect {} }
        assertThat(vm.uiState.first { it.available }.restartable).containsExactly(h)
    }

    @Test
    fun `restart without restart actions says not available and changes nothing`() = runTest {
        val vm = ChangeLogViewModel(Journal(flowOf(ChangeLog(entries = emptyList()))), null)
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { vm.uiState.collect {} }
        vm.onRestartModem()
        assertThat(vm.uiState.value.notice).isEqualTo(ProtectNotice.ACTION_NOT_AVAILABLE_YET)
        assertThat(vm.uiState.value.restarting).isFalse()
    }

    @Test
    fun `a second tap while the restart runs starts no second restart`() = runTest {
        val gate = CompletableDeferred<Unit>()
        val restarts = Restarts(RestartOutcome.DONE, gate)
        val vm = ChangeLogViewModel(Journal(flowOf(ChangeLog(entries = emptyList()))), null, restarts)
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { vm.uiState.collect {} }
        vm.onRestartModem()
        assertThat(vm.uiState.value.restarting).isTrue()
        vm.onRestartModem()
        gate.complete(Unit)
        assertThat(vm.uiState.first { !it.restarting }.notice).isNull()
        assertThat(restarts.modemCalls.get()).isEqualTo(1)
    }

    @Test
    fun `a restart skipped for a call says so`() = runTest {
        val vm = ChangeLogViewModel(
            Journal(flowOf(ChangeLog(entries = emptyList()))),
            null,
            Restarts(RestartOutcome.CALL_ACTIVE),
        )
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { vm.uiState.collect {} }
        vm.onRestartModem()
        assertThat(vm.uiState.first { it.notice != null }.notice).isEqualTo(ProtectNotice.RESTART_SKIPPED_CALL)
        vm.onNoticeShown()
        assertThat(vm.uiState.value.notice).isNull()
    }
}
