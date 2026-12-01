package dev.nightjar.mast.app.wiring.readers

import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.app.wiring.readmodels.LiveRadioState
import dev.nightjar.mast.app.wiring.readmodels.readsOnChange
import dev.nightjar.mast.core.api.event.BusStats
import dev.nightjar.mast.core.api.event.EventBus
import dev.nightjar.mast.core.api.event.EventFilter
import dev.nightjar.mast.core.api.model.CellKeys
import dev.nightjar.mast.core.api.model.detection.Finding
import dev.nightjar.mast.core.api.model.detection.Incident
import dev.nightjar.mast.core.api.model.detection.IncidentId
import dev.nightjar.mast.core.api.model.detection.UserVerdict
import dev.nightjar.mast.core.api.model.entity.CellRole
import dev.nightjar.mast.core.api.model.entity.CellSample
import dev.nightjar.mast.core.api.model.entity.CellSighting
import dev.nightjar.mast.core.api.read.TimeSpan
import dev.nightjar.mast.core.api.read.TimelineDay
import dev.nightjar.mast.core.api.read.WeekSummary
import dev.nightjar.mast.core.api.store.ArrivalRecord
import dev.nightjar.mast.core.api.store.ArrivalStore
import dev.nightjar.mast.core.api.store.CellStore
import dev.nightjar.mast.core.api.store.GeoBox
import dev.nightjar.mast.core.api.store.IncidentStore
import dev.nightjar.mast.core.api.store.SampleRollup
import dev.nightjar.mast.core.api.store.SampleStore
import dev.nightjar.mast.dal.api.plugin.SimSlot
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import nightjar.contract.v1.NetType
import nightjar.contract.v1.NormalizedEvent
import org.junit.Test
import java.time.LocalDate
import java.time.ZoneOffset

/** Overlapping monitoring gaps must merge, or the day never emits. */
@OptIn(ExperimentalCoroutinesApi::class)
class BlindSpanMergeTest {
    private val zone = ZoneOffset.UTC
    private val day = LocalDate.of(2026, 11, 25)
    private val dayStart = dayStartMs(day, zone)
    private val sim0 = SimSlot(0)

    private fun span(from: Long, to: Long) = TimeSpan(from, to)

    @Test
    fun `merge of nothing and of one span is unchanged`() {
        assertThat(mergeSpans(emptyList())).isEmpty()
        assertThat(mergeSpans(listOf(span(1, 5)))).containsExactly(span(1, 5))
    }

    @Test
    fun `merge joins touching spans`() {
        assertThat(mergeSpans(listOf(span(1, 5), span(5, 9)))).containsExactly(span(1, 9))
    }

    @Test
    fun `merge keeps a nested span inside its parent`() {
        assertThat(mergeSpans(listOf(span(1, 10), span(3, 4), span(2, 10)))).containsExactly(span(1, 10))
    }

    @Test
    fun `merge sorts unsorted spans and keeps disjoint ones apart`() {
        assertThat(mergeSpans(listOf(span(20, 30), span(1, 5), span(4, 8)))).containsExactly(span(1, 8), span(20, 30)).inOrder()
    }

    private class Samples(private val rows: List<CellSample>) : SampleStore {
        override suspend fun appendSamples(samples: List<CellSample>) = Unit
        override suspend fun samples(sim: SimSlot, fromMs: Long, toMs: Long): List<CellSample> =
            rows.filter { it.sim == sim && it.tsMs in fromMs..toMs }.sortedBy { it.tsMs }
        override suspend fun rollups(sim: SimSlot, fromMs: Long, toMs: Long, bucketMs: Long): List<SampleRollup> = emptyList()
        override suspend fun purgeBefore(cutoffMs: Long): Int = 0
    }

    private object NoIncidents : IncidentStore {
        override suspend fun upsert(incident: Incident): IncidentId = IncidentId(1L)
        override suspend fun addFindings(id: IncidentId, findings: List<Finding>) = Unit
        override suspend fun get(id: IncidentId): Incident? = null
        override fun observeOpen(): Flow<List<Incident>> = emptyFlow()
        override suspend fun list(fromMs: Long, toMs: Long, limit: Int): List<Incident> = emptyList()
        override suspend fun markReviewed(id: IncidentId) = Unit
        override suspend fun setUserVerdict(id: IncidentId, verdict: UserVerdict) = Unit
    }

    private object NoArrivals : ArrivalStore {
        override suspend fun add(record: ArrivalRecord) = Unit
        override suspend fun between(fromMs: Long, toMs: Long): List<ArrivalRecord> = emptyList()
    }

    private object OldCells : CellStore {
        override suspend fun upsertSighting(sighting: CellSighting) = Unit
        override suspend fun get(cellKey: String, limit: Int): List<CellSighting> =
            listOf(CellSighting(tsMs = 1L, sim = null, cellKey = cellKey, role = CellRole.SERVING))
        override suspend fun queryBox(box: GeoBox, limit: Int): List<CellSighting> = emptyList()
        override suspend fun history(cellKey: String, fromMs: Long, toMs: Long): List<CellSighting> = emptyList()
    }

    private class IdleBus : EventBus {
        private val flow = MutableSharedFlow<NormalizedEvent>(extraBufferCapacity = 1)
        override suspend fun publish(events: List<NormalizedEvent>) = Unit
        override fun tryPublish(event: NormalizedEvent): Boolean = flow.tryEmit(event)
        override fun events(filter: EventFilter): Flow<NormalizedEvent> = flow.filter { filter.matches(it) }
        override val stats: StateFlow<BusStats> = MutableStateFlow(BusStats(0, 0, 0, 0))
    }

    private fun sampleAt(ts: Long): CellSample {
        val key = CellKeys.global(checkNotNull(CellKeys.netTypeKey(NetType.NET_TYPE_LTE)), "001", "01", 7, 1L)
        return CellSample(tsMs = ts, sim = sim0, netType = NetType.NET_TYPE_LTE, cellKey = key, screenOn = true)
    }

    /** SIM 0 and SIM 1 open gaps (stretched to the range end), plus a closed device-wide gap across both. */
    private fun overlappingGaps(): BlindSpans = { _, toMs ->
        listOf(
            TimeSpan(dayStart + 2 * HOUR, toMs),
            TimeSpan(dayStart + 3 * HOUR, toMs),
            TimeSpan(dayStart + HOUR, dayStart + 4 * HOUR),
        )
    }

    @Test
    fun `a day with overlapping gaps emits merged blind spans`() = runTest {
        val now = dayStart + 6 * HOUR
        val clock = { now }
        val reader = StoreTimelineReader(
            Samples(listOf(sampleAt(dayStart + 30 * 60_000L))), NoIncidents, NoArrivals,
            LiveRadioState(IdleBus(), backgroundScope, clock), { zone }, clock,
            changes = TestTableChanges(),
            refreshOn = emptyFlow(),
            blindSpans = overlappingGaps(),
        )
        val seen = ArrayList<TimelineDay>()
        backgroundScope.launch { reader.day(day).collect { seen += it } }
        runCurrent()

        assertThat(seen).hasSize(1)
        assertThat(seen.single().blindSpans).containsExactly(TimeSpan(dayStart + HOUR, now))
    }

    @Test
    fun `the week counts overlapping blind time once`() = runTest {
        val weekStart = day
        val now = dayStart + 8 * HOUR
        val clock = { now }
        val reader = StoreWeekSummaryReader(
            Samples(listOf(sampleAt(dayStart + 30 * 60_000L))), NoIncidents, OldCells,
            LiveRadioState(IdleBus(), backgroundScope, clock), { zone }, clock,
            changes = TestTableChanges(),
            refreshOn = emptyFlow(),
            blindSpans = { _, _ ->
                listOf(
                    TimeSpan(dayStart + 2 * HOUR, dayStart + 4 * HOUR),
                    TimeSpan(dayStart + 3 * HOUR, dayStart + 5 * HOUR),
                    TimeSpan(dayStart + 3 * HOUR, dayStart + 4 * HOUR),
                )
            },
        )
        val seen = ArrayList<WeekSummary>()
        backgroundScope.launch { reader.week(weekStart).collect { seen += it } }
        runCurrent()

        assertThat(seen).isNotEmpty()
        assertThat(seen.last().blindMs).isEqualTo(3 * HOUR)
    }

    @Test
    fun `a read that has started is not cancelled by the next change`() = runTest {
        val changes = TestTableChanges()
        var started = 0
        val seen = ArrayList<Int>()
        backgroundScope.launch {
            changes.readsOnChange(setOf("cell_samples")) {
                val n = ++started
                delay(100)
                n
            }.collect { seen += it }
        }
        runCurrent()
        advanceTimeBy(50)
        changes.changed("cell_samples")
        changes.changed("cell_samples")
        advanceTimeBy(1_000)
        runCurrent()

        // The first read finishes and shows; the changes that came meanwhile give one more read.
        assertThat(seen).containsExactly(1, 2).inOrder()
    }

    @Test
    fun `a failed read emits nothing and the next change reads again`() = runTest {
        val changes = TestTableChanges()
        var calls = 0
        val seen = ArrayList<Int>()
        backgroundScope.launch {
            changes.readsOnChange(setOf("cell_samples")) {
                calls++
                if (calls == 1) throw IllegalArgumentException("bad")
                calls
            }.collect { seen += it }
        }
        runCurrent()
        assertThat(seen).isEmpty()

        changes.changed("cell_samples")
        runCurrent()
        assertThat(seen).containsExactly(2)
    }

    @Test
    fun `reads also lets a started read finish before the next one`() = runTest {
        val changes = TestTableChanges()
        var started = 0
        val seen = ArrayList<Int>()
        backgroundScope.launch {
            changes.reads(setOf("cell_samples")) {
                val n = ++started
                delay(100)
                n
            }.collect { seen += it }
        }
        runCurrent()
        advanceTimeBy(50)
        changes.changed("cell_samples")
        changes.changed("cell_samples")
        advanceTimeBy(1_000)
        runCurrent()

        assertThat(seen).containsExactly(1, 2).inOrder()
    }

    private companion object {
        const val HOUR = 3_600_000L
    }
}
