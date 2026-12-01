package dev.nightjar.mast.app.wiring.readers

import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.app.wiring.readmodels.LiveRadioState
import dev.nightjar.mast.core.api.event.BusStats
import dev.nightjar.mast.core.api.event.EventBus
import dev.nightjar.mast.core.api.event.EventFilter
import dev.nightjar.mast.core.api.model.CellKeys
import dev.nightjar.mast.core.api.model.detection.Finding
import dev.nightjar.mast.core.api.model.detection.Incident
import dev.nightjar.mast.core.api.model.detection.IncidentId
import dev.nightjar.mast.core.api.model.detection.UserVerdict
import dev.nightjar.mast.core.api.model.entity.CellSample
import dev.nightjar.mast.core.api.model.entity.CellRole
import dev.nightjar.mast.core.api.model.entity.CellSighting
import dev.nightjar.mast.core.api.read.WeekSummary
import dev.nightjar.mast.core.api.store.CellStore
import dev.nightjar.mast.core.api.store.GeoBox
import dev.nightjar.mast.core.api.store.IncidentStore
import dev.nightjar.mast.core.api.store.SampleRollup
import dev.nightjar.mast.core.api.store.SampleStore
import dev.nightjar.mast.dal.api.plugin.SimSlot
import kotlinx.coroutines.ExperimentalCoroutinesApi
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
import java.util.concurrent.atomic.AtomicLong

/** The week summary reads a finished day once; only the days that are not over are read again. */
@OptIn(ExperimentalCoroutinesApi::class)
class StoreWeekSummaryReaderTest {
    private val sim0 = SimSlot(0)
    private val zone = ZoneOffset.UTC
    private val weekStart = LocalDate.of(2026, 11, 23)
    private val weekFrom = dayStartMs(weekStart, zone)

    private class CountingSamples : SampleStore {
        private val rows = ArrayList<CellSample>()
        val read = AtomicLong()

        fun add(sample: CellSample) {
            rows += sample
        }

        override suspend fun appendSamples(samples: List<CellSample>) {
            rows += samples
        }

        override suspend fun samples(sim: SimSlot, fromMs: Long, toMs: Long): List<CellSample> {
            val found = rows.filter { it.sim == sim && it.tsMs in fromMs..toMs }.sortedBy { it.tsMs }
            read.addAndGet(found.size.toLong())
            return found
        }

        override suspend fun rollups(sim: SimSlot, fromMs: Long, toMs: Long, bucketMs: Long): List<SampleRollup> =
            emptyList()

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

    private class CountingCells : CellStore {
        val asked = AtomicLong()

        override suspend fun upsertSighting(sighting: CellSighting) = Unit

        override suspend fun get(cellKey: String, limit: Int): List<CellSighting> {
            asked.incrementAndGet()
            // The cell was first seen long ago, so it is not a new tower.
            return listOf(CellSighting(tsMs = 1L, sim = null, cellKey = cellKey, role = CellRole.SERVING))
        }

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
        val key = CellKeys.global(checkNotNull(CellKeys.netTypeKey(NetType.NET_TYPE_LTE)), "001", "01", 7, 1L + ts / DAY_MS)
        return CellSample(tsMs = ts, sim = sim0, netType = NetType.NET_TYPE_LTE, cellKey = key, screenOn = true)
    }

    @Test
    fun aFinishedDayIsReadOnceAndCellsAreAskedOnce() = runTest {
        val samples = CountingSamples()
        // Monday and Tuesday are over; it is Wednesday noon. One sample a minute for those days.
        var ts = weekFrom
        val now0 = weekFrom + 2 * DAY_MS + 12 * HOUR_MS
        while (ts < now0) {
            samples.add(sampleAt(ts))
            ts += 60_000L
        }
        val cells = CountingCells()
        val clock = { now0 + testScheduler.currentTime }
        val reader = StoreWeekSummaryReader(
            samples, NoIncidents, cells, LiveRadioState(IdleBus(), backgroundScope, clock), { zone }, clock,
            changes = TestTableChanges(),
            refreshOn = refresh,
        )
        val seen = ArrayList<WeekSummary>()
        backgroundScope.launch { reader.week(weekStart).collect { seen += it } }
        runCurrent()
        assertThat(seen).hasSize(1)
        val firstRows = samples.read.get()
        val firstCells = cells.asked.get()
        // Two finished days of 1 440 rows and half of today are read at first.
        assertThat(firstRows).isAtLeast(2L * 1_440L)

        // Without an event nothing is read, however much time passes.
        advanceTimeBy(3 * REFRESH_MS + 1)
        runCurrent()
        assertThat(samples.read.get()).isEqualTo(firstRows)

        repeat(3) {
            advanceTimeBy(REFRESH_MS)
            refresh.tryEmit(Unit)
            runCurrent()
        }

        // Later refreshes read today only: no finished day again, and no cell asked again.
        val laterRows = samples.read.get() - firstRows
        assertThat(laterRows).isAtMost(3L * 780L)
        assertThat(cells.asked.get()).isEqualTo(firstCells)
    }

    private val refresh = MutableSharedFlow<Unit>(extraBufferCapacity = 16)

    private companion object {
        const val HOUR_MS = 3_600_000L
        const val DAY_MS = 24 * HOUR_MS
        const val REFRESH_MS = 120_000L
    }
}
