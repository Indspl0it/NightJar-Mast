package dev.nightjar.mast.app.wiring.contextbus

import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.context.enrich.ContextEnrichmentStage
import dev.nightjar.mast.context.state.ContextRecord
import dev.nightjar.mast.context.state.ContextRecords
import dev.nightjar.mast.context.state.ContextSnapshot
import dev.nightjar.mast.context.state.ContextSnapshotStore
import dev.nightjar.mast.context.state.Stamped
import dev.nightjar.mast.dal.api.model.Plmn
import dev.nightjar.mast.dal.api.plugin.SimSlot
import dev.nightjar.mast.detection.bus.BusClock
import dev.nightjar.mast.detection.bus.BusLog
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import nightjar.contract.v1.CellObserved
import nightjar.contract.v1.Confidence
import nightjar.contract.v1.NormalizedEvent
import nightjar.contract.v1.RegistrationState
import nightjar.contract.v1.Source
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class ContextBusWiringTest {

    private val store = MemoryStore()
    private val records = ContextRecords(listOf(SimSlot(0), SimSlot(1)))

    private class MemoryStore : ContextSnapshotStore {
        val saved = mutableMapOf<SimSlot, ContextSnapshot>()

        override suspend fun load(sim: SimSlot): ContextSnapshot? = saved[sim]

        override suspend fun save(snapshot: ContextSnapshot) {
            saved[snapshot.record.sim] = snapshot
        }
    }

    private val stops = MutableSharedFlow<Unit>(extraBufferCapacity = 4)

    private fun TestScope.wiring(): ContextBusWiring {
        val wiring = ContextBusWiring.create(
            records = records,
            stage = ContextEnrichmentStage(records),
            store = store,
            busScope = backgroundScope,
            busClock = BusClock { testScheduler.currentTime * MS },
            laneDispatcher = { StandardTestDispatcher(testScheduler) },
            log = BusLog { _, _ -> },
            wallMs = { WALL_START_MS + testScheduler.currentTime },
            elapsedNs = { testScheduler.currentTime * MS },
            stops = stops,
        )
        assertThat(wiring.start(workScope = backgroundScope)).isTrue()
        return wiring
    }

    private fun cellEvent(seq: Long, atMs: Long, sim: Int = 0) = NormalizedEvent(
        seq = seq,
        ts_elapsed_ns = atMs * MS,
        sim = sim,
        source = Source.SOURCE_QMI,
        confidence = Confidence.CONFIDENCE_HIGH,
        backend = "qualcomm",
        cell_observed = CellObserved(),
    )

    private fun registrationEvent(seq: Long, atMs: Long) = NormalizedEvent(
        seq = seq,
        ts_elapsed_ns = atMs * MS,
        sim = 0,
        source = Source.SOURCE_QMI,
        confidence = Confidence.CONFIDENCE_HIGH,
        backend = "qualcomm",
        registration_state = RegistrationState(state = RegistrationState.State.STATE_REGISTERED_HOME),
    )

    @Test
    fun `the bus hands an event to a subscriber unchanged`() = runTest {
        val wiring = wiring()
        val seen = mutableListOf<NormalizedEvent>()
        backgroundScope.launch { wiring.bus.events().collect { if (it.cell_observed != null) seen += it } }
        runCurrent()

        val event = cellEvent(seq = 1, atMs = testScheduler.currentTime)
        assertThat(wiring.bus.tryPublish(event)).isTrue()
        advanceTimeBy(WINDOW_PASSED_MS)
        runCurrent()

        assertThat(seen).containsExactly(event)
    }

    @Test
    fun `the analyzers get events after the context stage applied them`() = runTest {
        val wiring = wiring()
        val analyzerSeen = mutableListOf<NormalizedEvent>()
        backgroundScope.launch {
            wiring.analyzerBus.events().collect { if (it.registration_state != null) analyzerSeen += it }
        }
        runCurrent()

        wiring.analyzerBus.tryPublish(registrationEvent(seq = 1, atMs = testScheduler.currentTime))
        advanceTimeBy(WINDOW_PASSED_MS)
        runCurrent()

        assertThat(analyzerSeen).hasSize(1)
        val record = records.record(SimSlot(0))?.value
        assertThat(record?.registrationState?.value).isEqualTo(RegistrationState.State.STATE_REGISTERED_HOME)
        assertThat(wiring.analyzerBus.stageFailures).isEqualTo(0L)
    }

    @Test
    fun `the context comes back from a recent snapshot before the first event`() = runTest {
        val saved = ContextRecord(
            sim = SimSlot(1),
            registrationState = Stamped(RegistrationState.State.STATE_REGISTERED_HOME, atNs = 0L),
        )
        store.saved[SimSlot(1)] = ContextSnapshot(saved, savedWallMs = WALL_START_MS - 1_000L, savedElapsedNs = 0L)

        val wiring = wiring()
        runCurrent()

        assertThat(wiring.restoredSlots.value).containsExactly(1)
        assertThat(records.record(SimSlot(1))?.value?.registrationState?.value)
            .isEqualTo(RegistrationState.State.STATE_REGISTERED_HOME)
    }

    @Test
    fun `snapshots are saved on a change and never hold the home network`() = runTest {
        val wiring = wiring()
        runCurrent()
        assertThat(store.saved).isEmpty()

        // Time alone saves nothing.
        advanceTimeBy(24L * 3_600_000L)
        runCurrent()
        assertThat(store.saved).isEmpty()

        records.setHomePlmn(SimSlot(0), Plmn("001", "01"))
        runCurrent()

        assertThat(store.saved.keys).containsExactly(SimSlot(0), SimSlot(1))
        assertThat(store.saved.values.map { it.record.homePlmn }).containsExactly(null, null)
        // The live record keeps the home network in memory.
        assertThat(records.record(SimSlot(0))?.value?.homePlmn).isEqualTo(Plmn("001", "01"))
        assertThat(wiring.isStarted).isTrue()
        assertThat(wiring.start(backgroundScope)).isFalse()
    }

    @Test
    fun `the app leaving the foreground saves the snapshots even when nothing changed`() = runTest {
        wiring()
        runCurrent()
        assertThat(store.saved).isEmpty()

        stops.tryEmit(Unit)
        runCurrent()

        assertThat(store.saved.keys).containsExactly(SimSlot(0), SimSlot(1))
    }

    private companion object {
        const val MS: Long = 1_000_000L
        const val WALL_START_MS: Long = 1_700_000_000_000L

        /** More than the reorder window of the bus. */
        const val WINDOW_PASSED_MS: Long = 300L
    }
}
