package dev.nightjar.mast.enforcement.snapshot

import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.enforcement.runtime.FakeLog
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class StockSnapshotCoordinatorTest {
    private class Begin(
        val scope: SnapshotScope,
        val slot: Int,
        val items: List<StockItem>,
        val serial: String?,
    )

    private class FakePort : StockSnapshotPort {
        val begins = mutableListOf<Begin>()
        var statusCalls = 0

        /** The status answer. */
        var status: SnapshotAnswer = SnapshotAnswer.Reported(report(SnapshotState.NONE))

        /** What a begin answers. A test can hold the answer with [gate]. */
        var beginAnswer: SnapshotAnswer = SnapshotAnswer.Reported(report(SnapshotState.SEALED))
        var gate: CompletableDeferred<Unit>? = null

        override suspend fun begin(
            scope: SnapshotScope,
            slot: Int,
            items: List<StockItem>,
            serialDigits: ByteArray?,
        ): SnapshotAnswer {
            // Copy the text before the coordinator clears the digits.
            begins += Begin(scope, slot, items, serialDigits?.toString(Charsets.US_ASCII))
            gate?.await()
            return beginAnswer
        }

        override suspend fun status(): SnapshotAnswer {
            statusCalls++
            return status
        }

        override suspend fun record(item: StockItem, slot: Int): Boolean = true
    }

    private class FakeSource(private val items: (SnapshotScope, Int, Set<String>?) -> List<StockItem>) :
        FrameworkStockSource {
        val reads = mutableListOf<Triple<SnapshotScope, Int, Set<String>?>>()

        override suspend fun read(scope: SnapshotScope, slot: Int, only: Set<String>?): List<StockItem> {
            reads += Triple(scope, slot, only)
            return items(scope, slot, only)
        }
    }

    private class FakeSerials(var slots: List<Int> = emptyList()) : SimSerialSource {
        override suspend fun presentSlots(): List<Int> = slots

        override suspend fun serialDigits(slot: Int): ByteArray? = "8991000000000000$slot".toByteArray(Charsets.US_ASCII)
    }

    private val port = FakePort()
    private val log = FakeLog()
    private val serials = FakeSerials()
    private val airplane = StockItem.value(StockKeys.AIRPLANE, "0")
    private val source = FakeSource { scope, _, _ -> if (scope == SnapshotScope.GLOBAL) listOf(airplane) else emptyList() }

    private fun TestScope.coordinator(deadlineMs: Long = 60_000L) =
        StockSnapshotCoordinator(port, { setOf(source) }, serials, log, backgroundScope, deadlineMs)

    @Test
    fun `at the first launch the status is none and the global snapshot starts with the app items`() = runTest {
        val coordinator = coordinator()

        coordinator.onBridgeUp()

        val begin = port.begins.single()
        assertThat(begin.scope).isEqualTo(SnapshotScope.GLOBAL)
        assertThat(begin.slot).isEqualTo(-1)
        assertThat(begin.items).containsExactly(airplane)
        assertThat(coordinator.report.value?.state).isEqualTo(SnapshotState.SEALED)
    }

    @Test
    fun `after an app data clear the snapshot is sealed on the bridge and no new snapshot starts`() = runTest {
        port.status = SnapshotAnswer.Reported(report(SnapshotState.SEALED, openJournalEntries = 3))
        val coordinator = coordinator()

        coordinator.onBridgeUp()

        assertThat(port.begins).isEmpty()
        assertThat(source.reads).isEmpty()
        assertThat(coordinator.report.value?.openJournalEntries).isEqualTo(3)
    }

    @Test
    fun `a partial snapshot gets one more read of only its unknown items`() = runTest {
        port.status = SnapshotAnswer.Reported(report(SnapshotState.SEALED_PARTIAL, unknown = setOf(StockKeys.AIRPLANE)))
        val coordinator = coordinator()

        coordinator.onBridgeUp()

        assertThat(port.begins.single().scope).isEqualTo(SnapshotScope.GLOBAL)
        assertThat(source.reads.single().third).containsExactly(StockKeys.AIRPLANE)
    }

    @Test
    fun `a snapshot with a newer schema is never started or written`() = runTest {
        port.status = SnapshotAnswer.Reported(report(SnapshotState.NEWER_SCHEMA))
        val coordinator = coordinator()

        coordinator.onBridgeUp()
        val ready = coordinator.beforeChange(null)
        runCurrent()

        assertThat(ready).isTrue()
        assertThat(port.begins).isEmpty()
    }

    @Test
    fun `a damaged snapshot starts again and the bridge decides what to keep`() = runTest {
        port.status = SnapshotAnswer.Reported(report(SnapshotState.DAMAGED))
        val coordinator = coordinator()

        coordinator.onBridgeUp()

        assertThat(port.begins.map { it.scope }).containsExactly(SnapshotScope.GLOBAL)
    }

    @Test
    fun `each SIM in the phone gets one snapshot with its serial digits that go nowhere else`() = runTest {
        serials.slots = listOf(0, 1)
        port.status = SnapshotAnswer.Reported(report(SnapshotState.SEALED))
        val coordinator = coordinator()

        coordinator.onBridgeUp()
        coordinator.onBridgeUp()

        val sims = port.begins.filter { it.scope == SnapshotScope.SIM }
        assertThat(sims.map { it.slot }).containsExactly(0, 1).inOrder()
        assertThat(sims.map { it.serial }).containsExactly("89910000000000000", "89910000000000001").inOrder()
        assertThat(log.messages.joinToString()).doesNotContain("8991")
    }

    @Test
    fun `a SIM added later sends one capture before a change to that SIM`() = runTest {
        val coordinator = coordinator()
        coordinator.onBridgeUp()
        port.begins.clear()

        coordinator.onSimChanged(1)
        coordinator.beforeChange(1)
        runCurrent()

        assertThat(port.begins.map { it.slot }).containsExactly(1)
    }

    @Test
    fun `a SIM that shows up is captured once and a second sighting asks nothing`() = runTest {
        val coordinator = coordinator()

        coordinator.onSimAdded(1)
        coordinator.onSimAdded(1)
        coordinator.onSimAdded(-1)

        assertThat(port.begins.map { it.slot }).containsExactly(1)
        assertThat(port.begins.single().scope).isEqualTo(SnapshotScope.SIM)
    }

    @Test
    fun `a swapped SIM is captured again`() = runTest {
        val coordinator = coordinator()
        coordinator.beforeChange(0)
        runCurrent()
        coordinator.onSimChanged(0)

        assertThat(port.begins.filter { it.scope == SnapshotScope.SIM }.map { it.slot }).containsExactly(0, 0)
    }

    @Test
    fun `a change never waits, it starts the snapshot, says it is not ready, and a second change does not ask again`() = runTest {
        port.gate = CompletableDeferred()
        val coordinator = coordinator()

        val first = coordinator.beforeChange(0)
        val second = coordinator.beforeChange(0)
        runCurrent()
        assertThat(first).isFalse()
        assertThat(second).isFalse()

        port.gate!!.complete(Unit)
        runCurrent()
        assertThat(coordinator.beforeChange(0)).isTrue()
        runCurrent()

        // One global run and one run for slot 0, however many changes came.
        assertThat(port.begins.map { it.scope }).containsExactly(SnapshotScope.GLOBAL, SnapshotScope.SIM)
    }

    @Test
    fun `a bridge that does not answer in time leaves the change alone and the log says so`() = runTest {
        port.gate = CompletableDeferred()
        val coordinator = coordinator(deadlineMs = 1_000L)

        assertThat(coordinator.beforeChange(null)).isFalse()
        runCurrent()
        advanceTimeBy(1_001L)
        runCurrent()

        assertThat(log.messages.single()).contains("no answer in time")
        assertThat(coordinator.beforeChange(null)).isFalse()
    }

    @Test
    fun `a failed run is tried again at the next event and not before`() = runTest {
        port.beginAnswer = SnapshotAnswer.Failed("not_connected")
        val coordinator = coordinator()

        coordinator.beforeChange(null)
        runCurrent()
        assertThat(port.begins).hasSize(1)
        port.beginAnswer = SnapshotAnswer.Reported(report(SnapshotState.SEALED))
        coordinator.beforeChange(null)
        runCurrent()
        coordinator.beforeChange(null)
        runCurrent()

        assertThat(port.begins).hasSize(2)
    }

    @Test
    fun `a source that throws does not stop the other items`() = runTest {
        val broken = FakeSource { _, _, _ -> error("the read failed") }
        val coordinator = StockSnapshotCoordinator(port, { setOf(broken, source) }, serials, log, backgroundScope)

        coordinator.beforeChange(null)
        runCurrent()

        assertThat(port.begins.single().items).containsExactly(airplane)
        assertThat(log.messages).hasSize(1)
    }

    @Test
    fun `with the bridge down a change starts no capture`() = runTest {
        val coordinator = coordinator()
        coordinator.onBridgeDown()

        val ready = coordinator.beforeChange(0)
        runCurrent()

        assertThat(ready).isFalse()
        assertThat(port.begins).isEmpty()
    }

    @Test
    fun `refresh asks the status and starts nothing`() = runTest {
        port.status = SnapshotAnswer.Reported(report(SnapshotState.SEALED_PARTIAL, origin = SnapshotOrigin.AFTER_EARLIER_INSTALL))
        val coordinator = coordinator()

        val report = coordinator.refresh()

        assertThat(report?.leftoverFromEarlierInstall).isTrue()
        assertThat(port.begins).isEmpty()
    }

    @Test
    fun `an unanswered status leaves the old report`() = runTest {
        val coordinator = coordinator()
        coordinator.onBridgeUp()
        port.status = SnapshotAnswer.Failed("timeout")

        assertThat(coordinator.refresh()?.state).isEqualTo(SnapshotState.SEALED)
    }

    private companion object {
        fun report(
            state: SnapshotState,
            origin: SnapshotOrigin = SnapshotOrigin.FRESH,
            unknown: Set<String> = emptySet(),
            openJournalEntries: Int = 0,
        ) = SnapshotReport(state, origin, 1L, unknown, emptyList(), openJournalEntries)
    }
}
