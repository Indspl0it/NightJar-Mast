@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)

package dev.nightjar.mast.app.wiring.snapshot

import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.backend.bridgeclient.ipc.BridgeHealth
import dev.nightjar.mast.backend.bridgeclient.ipc.BridgeState
import dev.nightjar.mast.dal.api.model.SimInfo
import dev.nightjar.mast.dal.api.plugin.SimSlot
import dev.nightjar.mast.enforcement.runtime.EnforcementLog
import dev.nightjar.mast.enforcement.snapshot.FrameworkStockSource
import dev.nightjar.mast.enforcement.snapshot.SimSerialSource
import dev.nightjar.mast.enforcement.snapshot.SnapshotAnswer
import dev.nightjar.mast.enforcement.snapshot.SnapshotOrigin
import dev.nightjar.mast.enforcement.snapshot.SnapshotReport
import dev.nightjar.mast.enforcement.snapshot.SnapshotScope
import dev.nightjar.mast.enforcement.snapshot.SnapshotState
import dev.nightjar.mast.enforcement.snapshot.StockItem
import dev.nightjar.mast.enforcement.snapshot.StockSnapshotCoordinator
import dev.nightjar.mast.enforcement.snapshot.StockSnapshotPort
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import nightjar.contract.v1.IdHash
import okio.ByteString.Companion.toByteString
import org.junit.After
import org.junit.Test

class StockSnapshotTriggerTest {
    private class Port : StockSnapshotPort {
        val begins = mutableListOf<Pair<SnapshotScope, Int>>()
        var statusCalls = 0
        var state = SnapshotState.SEALED

        private fun report() = SnapshotAnswer.Reported(
            SnapshotReport(state, SnapshotOrigin.FRESH, 1L, emptySet(), emptyList(), 0),
        )

        override suspend fun begin(
            scope: SnapshotScope,
            slot: Int,
            items: List<StockItem>,
            serialDigits: ByteArray?,
        ): SnapshotAnswer {
            begins += scope to slot
            return report()
        }

        override suspend fun status(): SnapshotAnswer {
            statusCalls++
            return report()
        }

        override suspend fun record(item: StockItem, slot: Int): Boolean = true
    }

    private class Serials(var slots: List<Int>) : SimSerialSource {
        override suspend fun presentSlots(): List<Int> = slots

        override suspend fun serialDigits(slot: Int): ByteArray? = null
    }

    private val noLog = object : EnforcementLog {
        override fun warn(message: String, error: Throwable?) = Unit
    }
    private val port = Port()
    private val serials = Serials(listOf(0))
    private val health = MutableStateFlow(BridgeHealth.INITIAL)
    private val slots = MutableStateFlow<List<SimInfo>>(emptyList())
    private val coordinatorScope = CoroutineScope(SupervisorJob())
    private val coordinator = StockSnapshotCoordinator(
        port,
        { emptySet<FrameworkStockSource>() },
        serials,
        noLog,
        coordinatorScope,
    )
    private val trigger = StockSnapshotTrigger(health, slots, coordinator)

    /** Ends the scope of the coordinator, so that no work of this test runs on after it. */
    @After
    fun closeScope() {
        coordinatorScope.cancel()
    }

    private fun sim(slot: Int, fill: Int?, present: Boolean = true) = SimInfo(
        slot = SimSlot(slot),
        present = present,
        iccidHash = fill?.let { IdHash(value_ = ByteArray(16) { _ -> it.toByte() }.toByteString()) },
        imsiHash = null,
        esim = false,
    )

    private fun up(session: Long) = BridgeHealth(BridgeState.UP, sessionId = session)

    @Test
    fun `each new bridge session starts the snapshot once and a repeated up state does not`() = runTest {
        val job = launch { trigger.run() }

        advanceUntilIdle()
        assertThat(port.statusCalls).isEqualTo(0)

        health.value = up(1L)
        advanceUntilIdle()
        health.value = up(1L).copy(bridgeVersion = "x")
        advanceUntilIdle()
        assertThat(port.statusCalls).isEqualTo(1)

        health.value = BridgeHealth(BridgeState.DOWN)
        advanceUntilIdle()
        health.value = up(2L)
        advanceUntilIdle()
        assertThat(port.statusCalls).isEqualTo(2)
        // The SIM in slot 0 is captured once for the process, not once for each session.
        assertThat(port.begins.filter { it.first == SnapshotScope.SIM }).hasSize(1)
        job.cancel()
    }

    @Test
    fun `a SIM that shows up is captured once and a swapped card is captured again`() = runTest {
        val job = launch { trigger.run() }
        slots.value = listOf(sim(0, 1))
        advanceUntilIdle()
        assertThat(port.begins).containsExactly(SnapshotScope.SIM to 0)

        slots.value = listOf(sim(0, 1), sim(1, 2))
        advanceUntilIdle()
        assertThat(port.begins).containsExactly(SnapshotScope.SIM to 0, SnapshotScope.SIM to 1).inOrder()

        slots.value = listOf(sim(0, 9), sim(1, 2))
        advanceUntilIdle()
        assertThat(port.begins)
            .containsExactly(SnapshotScope.SIM to 0, SnapshotScope.SIM to 1, SnapshotScope.SIM to 0)
            .inOrder()
        job.cancel()
    }

    @Test
    fun `a card whose identity cannot be read now counts as unchanged`() = runTest {
        val events = mutableListOf<StockSnapshotTrigger.SimEvent>()
        val job = launch { trigger.simEvents().toList(events) }
        slots.value = listOf(sim(0, 1))
        advanceUntilIdle()

        slots.value = listOf(sim(0, null))
        advanceUntilIdle()
        slots.value = listOf(sim(0, 1))
        advanceUntilIdle()

        assertThat(events).containsExactly(StockSnapshotTrigger.SimEvent(0, swapped = false))
        job.cancel()
    }

    @Test
    fun `an empty slot does not count and the same card that leaves and returns is no event`() = runTest {
        val events = mutableListOf<StockSnapshotTrigger.SimEvent>()
        val job = launch { trigger.simEvents().toList(events) }
        slots.value = listOf(sim(0, 1), sim(1, 2, present = false))
        advanceUntilIdle()

        slots.value = listOf(sim(1, 2, present = false))
        advanceUntilIdle()
        slots.value = listOf(sim(0, 1))
        advanceUntilIdle()

        assertThat(events).containsExactly(StockSnapshotTrigger.SimEvent(0, swapped = false))
        job.cancel()
    }

    @Test
    fun `a different card that comes back in the slot is a swap`() = runTest {
        val events = mutableListOf<StockSnapshotTrigger.SimEvent>()
        val job = launch { trigger.simEvents().toList(events) }
        slots.value = listOf(sim(0, 1))
        advanceUntilIdle()

        slots.value = emptyList()
        advanceUntilIdle()
        slots.value = listOf(sim(0, 5))
        advanceUntilIdle()

        assertThat(events).containsExactly(
            StockSnapshotTrigger.SimEvent(0, swapped = false),
            StockSnapshotTrigger.SimEvent(0, swapped = true),
        ).inOrder()
        job.cancel()
    }
}
