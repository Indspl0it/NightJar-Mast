package dev.nightjar.mast.app.wiring.readmodels

import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.app.wiring.readers.TestTableChanges
import dev.nightjar.mast.core.api.event.BusStats
import dev.nightjar.mast.core.api.event.EventBus
import dev.nightjar.mast.core.api.event.EventFilter
import dev.nightjar.mast.core.api.model.entity.CellSample
import dev.nightjar.mast.core.api.read.RadioLive
import dev.nightjar.mast.core.api.read.SignalSteps
import dev.nightjar.mast.core.api.read.TimeSpan
import dev.nightjar.mast.core.api.store.SampleRollup
import dev.nightjar.mast.core.api.store.SampleStore
import dev.nightjar.mast.dal.api.plugin.SimSlot
import dev.nightjar.mast.store.api.MonitoringGapRow
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import nightjar.contract.v1.CellKey
import nightjar.contract.v1.CellObserved
import nightjar.contract.v1.NetType
import nightjar.contract.v1.NormalizedEvent
import org.junit.Test

/** The live radio feed runs no timer: it emits on a change and once at the stale time. */
@OptIn(ExperimentalCoroutinesApi::class)
class LiveRadioFeedTest {
    private val sim0 = SimSlot(0)

    private class TestBus : EventBus {
        private val flow = MutableSharedFlow<NormalizedEvent>(extraBufferCapacity = 64)

        override suspend fun publish(events: List<NormalizedEvent>) {
            events.forEach { flow.emit(it) }
        }

        override fun tryPublish(event: NormalizedEvent): Boolean = flow.tryEmit(event)

        override fun events(filter: EventFilter): Flow<NormalizedEvent> = flow.filter { filter.matches(it) }

        override val stats: StateFlow<BusStats> = MutableStateFlow(BusStats(0, 0, 0, 0))
    }

    /** The live feed never reads the store. */
    private object NoSamples : SampleStore {
        override suspend fun appendSamples(samples: List<CellSample>) = Unit
        override suspend fun samples(sim: SimSlot, fromMs: Long, toMs: Long): List<CellSample> = emptyList()
        override suspend fun rollups(sim: SimSlot, fromMs: Long, toMs: Long, bucketMs: Long): List<SampleRollup> = emptyList()
        override suspend fun purgeBefore(cutoffMs: Long): Int = 0
    }

    private fun serving(atMs: Long) = NormalizedEvent(
        seq = atMs,
        sim = 0,
        ts_wall_ms = atMs,
        cell_observed = CellObserved(
            cell = CellKey(
                net_type = NetType.NET_TYPE_LTE,
                mcc = "001",
                mnc = "01",
                tac_or_lac = 7,
                cell_id = 100,
                pci = 1,
                arfcn = 1300,
                band = "B3",
            ),
            serving = true,
            registered = true,
            rsrp = -95,
        ),
    )

    @Test
    fun theStaleMarkIsWorkedOutWhenTheStateIsReadAndNoTimerMovesIt() = runTest {
        val clock = { testScheduler.currentTime }
        val bus = TestBus()
        val state = LiveRadioState(bus, backgroundScope, clock)
        state.start()
        runCurrent()
        val feed = BusRadioLiveFeed(state, NoSamples, clock, TestTableChanges(), staleAfterMs = STALE_MS)
        val seen = mutableListOf<RadioLive>()
        backgroundScope.launch { feed.live(sim0).collect { seen += it } }
        runCurrent()

        advanceTimeBy(1_000L)
        bus.publish(listOf(serving(testScheduler.currentTime)))
        runCurrent()
        assertThat(seen).hasSize(1)
        assertThat(seen.single().stale).isFalse()

        // No timer: time alone adds no emission, however long.
        advanceTimeBy(24L * 60 * 60 * 1_000)
        assertThat(seen).hasSize(1)

        // A screen that starts to collect later reads the state again and gets the stale mark.
        val later = mutableListOf<RadioLive>()
        backgroundScope.launch { feed.live(sim0).collect { later += it } }
        runCurrent()
        assertThat(later.single().stale).isTrue()
    }

    /** Holds samples per SIM and answers a range read like the store. */
    private class FakeSamples(private val all: MutableList<CellSample> = mutableListOf()) : SampleStore {
        fun add(sample: CellSample) {
            all += sample
        }

        override suspend fun appendSamples(samples: List<CellSample>) {
            all += samples
        }

        /** The number of rows that range reads returned. */
        var rowsRead = 0L

        override suspend fun samples(sim: SimSlot, fromMs: Long, toMs: Long): List<CellSample> =
            all.filter { it.sim == sim && it.tsMs in fromMs..toMs }.also { rowsRead += it.size }

        override suspend fun rollups(sim: SimSlot, fromMs: Long, toMs: Long, bucketMs: Long): List<SampleRollup> =
            emptyList()

        override suspend fun purgeBefore(cutoffMs: Long): Int = 0
    }

    private fun sample(sim: SimSlot, atMs: Long) =
        CellSample(tsMs = atMs, sim = sim, netType = NetType.NET_TYPE_LTE, rsrp = -95.0, screenOn = true)

    @Test
    fun signalHistoryFollowsTheClockAndKeepsSimsApart() = runTest {
        val clock = { testScheduler.currentTime }
        val store = FakeSamples()
        val sim1 = SimSlot(1)
        val bus = TestBus()
        val state = LiveRadioState(bus, backgroundScope, clock)
        val feed = BusRadioLiveFeed(state, store, clock, changes)
        advanceTimeBy(3_600_000L)
        val now = testScheduler.currentTime
        // The screen asks for the last hour, up to now.
        val span = TimeSpan(now - 3_600_000L, now)
        val seen = mutableListOf<List<CellSample>>()
        backgroundScope.launch { feed.signalHistory(sim0, span).collect { seen += it } }
        runCurrent()
        assertThat(seen.last()).isEmpty()

        // A sample stored after the screen opened shows on the next read; the other SIM stays out.
        advanceTimeBy(30_000L)
        runCurrent()
        val readsBefore = seen.size
        store.add(sample(sim0, testScheduler.currentTime))
        store.add(sample(sim1, testScheduler.currentTime))
        // No timer reads: the sample shows only after the store tells the app.
        advanceTimeBy(60_000L)
        assertThat(seen).hasSize(readsBefore)
        changes.changed("cell_samples")
        runCurrent()
        assertThat(seen.last().map { it.sim }).containsExactly(sim0)
    }

    @Test
    fun signalHistoryReadsTheHourOnceAndThenOnlyTheNewestRows() = runTest {
        val clock = { testScheduler.currentTime }
        val store = FakeSamples()
        val feed = BusRadioLiveFeed(LiveRadioState(TestBus(), backgroundScope, clock), store, clock, changes)
        advanceTimeBy(3_600_000L)
        val now = testScheduler.currentTime
        // An hour of 1 Hz samples is stored when the screen opens.
        for (second in 0 until 3_600) store.add(sample(sim0, now - 3_600_000L + second * 1_000L))
        val seen = mutableListOf<List<CellSample>>()
        backgroundScope.launch { feed.signalHistory(sim0, TimeSpan(now - 3_600_000L, now)).collect { seen += it } }
        runCurrent()
        assertThat(seen.last()).hasSize(3_600)
        val first = store.rowsRead

        repeat(6) {
            for (second in 0 until 10) store.add(sample(sim0, testScheduler.currentTime + second * 1_000L))
            val before = store.rowsRead
            advanceTimeBy(10_001L)
            changes.changed("cell_samples")
            runCurrent()
            assertThat(store.rowsRead - before).isAtMost(60L)
        }

        assertThat(first).isEqualTo(3_600L)
        // The window moved by a minute: the oldest rows left, the new ones came, none twice.
        val last = seen.last()
        assertThat(last.map { it.tsMs }).isInStrictOrder()
        assertThat(last.last().tsMs).isAtLeast(now + 50_000L)
        assertThat(last.first().tsMs).isAtLeast(testScheduler.currentTime - 3_600_000L - 10_001L)
    }

    @Test
    fun theSignalStepsHoldTheSampleBeforeTheHourAndTheGapsOfTheSim() = runTest {
        val clock = { testScheduler.currentTime }
        val store = FakeSamples()
        advanceTimeBy(4 * 3_600_000L)
        val now = testScheduler.currentTime
        val from = now - 3_600_000L
        // The screen was off: the last report is 90 minutes old. One report came 10 minutes ago.
        store.add(sample(sim0, now - 90 * 60_000L))
        store.add(sample(sim0, now - 10 * 60_000L))
        val asked = mutableListOf<Pair<Long, Long>>()
        val gap = TimeSpan(now - 30 * 60_000L, now - 20 * 60_000L)
        val feed = BusRadioLiveFeed(
            LiveRadioState(TestBus(), backgroundScope, clock), store, clock, changes,
            gaps = { _, fromMs, toMs -> asked += fromMs to toMs; listOf(gap) },
        )
        val seen = mutableListOf<SignalSteps>()
        backgroundScope.launch { feed.signalSteps(sim0, TimeSpan(from, now)).collect { seen += it } }
        runCurrent()

        val steps = seen.last()
        assertThat(steps.samples.map { it.tsMs }).containsExactly(now - 10 * 60_000L)
        assertThat(steps.before?.tsMs).isEqualTo(now - 90 * 60_000L)
        assertThat(steps.gaps).containsExactly(gap)
        // The gaps are read from the sample before the hour, so an older gap ends its hold too.
        assertThat(asked.last().first).isEqualTo(now - 90 * 60_000L)
        assertThat(steps.heldAt(from)?.tsMs).isEqualTo(now - 90 * 60_000L)
        assertThat(steps.heldAt(now - 25 * 60_000L)).isNull()

        // A new gap row alone reads the steps again. No timer reads.
        val reads = asked.size
        advanceTimeBy(60_000L)
        assertThat(asked).hasSize(reads)
        changes.changed("monitoring_gaps")
        runCurrent()
        assertThat(asked.size).isGreaterThan(reads)
    }

    @Test
    fun aFailedReadOfTheGapsGivesTheSamplesAlone() = runTest {
        val clock = { testScheduler.currentTime }
        val store = FakeSamples()
        advanceTimeBy(3_600_000L)
        val now = testScheduler.currentTime
        store.add(sample(sim0, now - 60_000L))
        val feed = BusRadioLiveFeed(
            LiveRadioState(TestBus(), backgroundScope, clock), store, clock, changes,
            gaps = { _, _, _ -> error("the store is closed") },
        )
        val seen = mutableListOf<SignalSteps>()
        backgroundScope.launch { feed.signalSteps(sim0, TimeSpan(now - 3_600_000L, now)).collect { seen += it } }
        runCurrent()
        assertThat(seen.last().samples).hasSize(1)
        assertThat(seen.last().gaps).isEmpty()
    }

    @Test
    fun theGapsOfASimAreItsOwnRowsAndTheRowsOfThePhone() = runTest {
        val rows = listOf(
            MonitoringGapRow(id = 1, startMs = 1_000, endMs = 2_000, cause = "no_service", simId = 7),
            MonitoringGapRow(id = 2, startMs = 3_000, endMs = 4_000, cause = "no_service", simId = 8),
            MonitoringGapRow(id = 3, startMs = 5_000, endMs = null, cause = "bridge_down", simId = null),
            MonitoringGapRow(id = 4, startMs = 6_000, endMs = 6_000, cause = "no_service", simId = 7),
        )
        val gaps = ReadModelsWiringModule.simGapsOf(rows = { _, _ -> rows }, simIdFor = { _, _ -> 7L })
        assertThat(gaps(sim0, 0L, 9_000L)).containsExactly(TimeSpan(1_000, 2_000), TimeSpan(5_000, 9_000)).inOrder()
        // A SIM with no row still has the gaps of the phone.
        val unknown = ReadModelsWiringModule.simGapsOf(rows = { _, _ -> rows }, simIdFor = { _, _ -> null })
        assertThat(unknown(sim0, 0L, 9_000L)).containsExactly(TimeSpan(5_000, 9_000))
    }

    private val changes = TestTableChanges()

    private companion object {
        const val STALE_MS = 120_000L
    }
}
