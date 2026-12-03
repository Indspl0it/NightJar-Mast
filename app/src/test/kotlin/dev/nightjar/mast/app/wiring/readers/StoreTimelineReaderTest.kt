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
import dev.nightjar.mast.core.api.read.DayMark
import dev.nightjar.mast.core.api.read.TimeSpan
import dev.nightjar.mast.core.api.read.TimelineDay
import dev.nightjar.mast.core.api.store.ArrivalRecord
import dev.nightjar.mast.core.api.store.ArrivalStore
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

/** The day read is incremental: a refresh reads only the rows since the last one. */
@OptIn(ExperimentalCoroutinesApi::class)
class StoreTimelineReaderTest {
    private val sim0 = SimSlot(0)
    private val zone = ZoneOffset.UTC
    private val day = LocalDate.of(2026, 11, 25)
    private val dayStart = dayStartMs(day, zone)
    private val base = dayStart + 12 * HOUR_MS

    private class CountingSamples : SampleStore {
        private val rows = ArrayList<CellSample>()
        val read = AtomicLong()

        fun add(sample: CellSample) {
            rows += sample
        }

        fun all(): List<CellSample> = rows.toList()

        override suspend fun appendSamples(samples: List<CellSample>) {
            rows += samples
        }

        /** The number of next sample reads that fail. */
        var failures = 0

        override suspend fun samples(sim: SimSlot, fromMs: Long, toMs: Long): List<CellSample> {
            if (failures > 0) {
                failures--
                error("store closed")
            }
            val found = rows.filter { it.sim == sim && it.tsMs in fromMs..toMs }.sortedBy { it.tsMs }
            read.addAndGet(found.size.toLong())
            return found
        }

        override suspend fun rollups(sim: SimSlot, fromMs: Long, toMs: Long, bucketMs: Long): List<SampleRollup> =
            emptyList()

        /** The bucket starts that hold data, and the start of each range that was asked for. */
        val active = ArrayList<Long>()
        val asked = ArrayList<Long>()

        override suspend fun activeBuckets(sim: SimSlot, fromMs: Long, toMs: Long, bucketMs: Long): List<Long> {
            asked += fromMs
            return if (sim == SimSlot(0)) active.filter { it in fromMs until toMs }.sorted() else emptyList()
        }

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

    /** An incident store with no incident that counts the lists that the reader asks for. */
    private class CountingIncidents : IncidentStore {
        val lists = AtomicLong()

        override suspend fun upsert(incident: Incident): IncidentId = IncidentId(1L)
        override suspend fun addFindings(id: IncidentId, findings: List<Finding>) = Unit
        override suspend fun get(id: IncidentId): Incident? = null
        override fun observeOpen(): Flow<List<Incident>> = emptyFlow()
        override suspend fun list(fromMs: Long, toMs: Long, limit: Int): List<Incident> {
            lists.incrementAndGet()
            return emptyList()
        }
        override suspend fun markReviewed(id: IncidentId) = Unit
        override suspend fun setUserVerdict(id: IncidentId, verdict: UserVerdict) = Unit
    }

    private object NoArrivals : ArrivalStore {
        override suspend fun add(record: ArrivalRecord) = Unit
        override suspend fun between(fromMs: Long, toMs: Long): List<ArrivalRecord> = emptyList()
    }

    private class IdleBus : EventBus {
        private val flow = MutableSharedFlow<NormalizedEvent>(extraBufferCapacity = 1)
        override suspend fun publish(events: List<NormalizedEvent>) = Unit
        override fun tryPublish(event: NormalizedEvent): Boolean = flow.tryEmit(event)
        override fun events(filter: EventFilter): Flow<NormalizedEvent> = flow.filter { filter.matches(it) }
        override val stats: StateFlow<BusStats> = MutableStateFlow(BusStats(0, 0, 0, 0))
    }

    /** One sample per second; the serving cell changes every 1000 s and the network type every hour. */
    private fun sampleAt(ts: Long): CellSample {
        val type = if ((ts / HOUR_MS) % 2L == 0L) NetType.NET_TYPE_LTE else NetType.NET_TYPE_NR_SA
        val cid = 1L + ts / 1_000_000L
        val key = CellKeys.global(checkNotNull(CellKeys.netTypeKey(type)), "001", "01", 7, cid)
        return CellSample(tsMs = ts, sim = sim0, netType = type, cellKey = key, screenOn = true)
    }

    @Test
    fun aLargeDayIsReadOnceAndLaterRefreshesReadOnlyNewRows() = runTest {
        val store = CountingSamples()
        var ts = dayStart
        while (ts < base) {
            store.add(sampleAt(ts))
            ts += 1_000L
        }
        val clock = { base + testScheduler.currentTime }
        val reader = StoreTimelineReader(
            store, NoIncidents, NoArrivals, LiveRadioState(IdleBus(), backgroundScope, clock), { zone }, clock,
            changes = TestTableChanges(),
            refreshOn = refresh,
        )
        val seen = ArrayList<TimelineDay>()
        backgroundScope.launch { reader.day(day).collect { seen += it } }
        runCurrent()

        assertThat(seen).hasSize(1)
        val firstRead = store.read.get()
        // The settled rows once, plus the tail of the last half minute.
        assertThat(firstRead).isAtMost(12L * 3_600L + 60L)
        assertThat(firstRead).isAtLeast(12L * 3_600L - 60L)

        repeat(5) {
            val from = base + testScheduler.currentTime
            for (offset in 0 until REFRESH_MS step 1_000L) store.add(sampleAt(from + offset))
            val before = store.read.get()
            advanceTimeBy(REFRESH_MS)
            refresh.tryEmit(Unit)
            runCurrent()
            assertThat(store.read.get() - before).isAtMost(120L)
        }

        assertThat(seen).hasSize(6)
        val expected = buildTrack(sim0, store.all().filter { it.tsMs < clock() }, endMs = clock())
        val last = seen.last()
        assertThat(last.tracks).hasSize(1)
        assertThat(last.tracks.single().segments).isEqualTo(expected.track.segments)
        assertThat(last.tracks.single().towers).isEqualTo(expected.track.towers)
        assertThat(last.events.filter { it.sim == sim0 && it.incidentId == null }.size).isEqualTo(expected.events.size)
    }

    @Test
    fun aPastDayIsNotReadAgainAfterItSettles() = runTest {
        val store = CountingSamples()
        var ts = dayStart
        while (ts < dayStart + 2 * HOUR_MS) {
            store.add(sampleAt(ts))
            ts += 1_000L
        }
        // Two days later: the whole day is settled.
        val clock = { dayStart + 2 * DAY_MS + testScheduler.currentTime }
        val reader = StoreTimelineReader(
            store, NoIncidents, NoArrivals, LiveRadioState(IdleBus(), backgroundScope, clock), { zone }, clock,
            changes = TestTableChanges(),
            refreshOn = refresh,
        )
        val seen = ArrayList<TimelineDay>()
        backgroundScope.launch { reader.day(day).collect { seen += it } }
        runCurrent()
        val firstRead = store.read.get()
        assertThat(firstRead).isEqualTo(2L * 3_600L)

        advanceTimeBy(5 * REFRESH_MS)
        runCurrent()
        // No timer reads: nothing was read without an event.

        assertThat(store.read.get()).isEqualTo(firstRead)
    }

    @Test
    fun dayMarksAskForAPastDayOnceAndOnlyTodayAgain() = runTest {
        val store = CountingSamples()
        val today = dayStart + 3 * DAY_MS
        // Data on day 0 (old, from a minute rollup) and on today; nothing in between.
        store.active += dayStart + 2 * HOUR_MS
        store.active += today + HOUR_MS
        val clock = { today + 12 * HOUR_MS + testScheduler.currentTime }
        val reader = StoreTimelineReader(
            store, NoIncidents, NoArrivals, LiveRadioState(IdleBus(), backgroundScope, clock), { zone }, clock,
            changes = TestTableChanges(),
            refreshOn = refresh,
        )
        val seen = ArrayList<List<DayMark>>()
        backgroundScope.launch { reader.marks(day, day.plusDays(3)).collect { seen += it } }
        runCurrent()

        assertThat(seen.single().map { it.monitored }).containsExactly(true, false, false, true).inOrder()
        val firstAsks = store.asked.size
        assertThat(store.asked.first()).isEqualTo(dayStart)

        repeat(5) {
            advanceTimeBy(REFRESH_MS)
            refresh.tryEmit(Unit)
            runCurrent()
        }

        // Later refreshes ask only from today on, for each of the two SIMs.
        assertThat(store.asked.drop(firstAsks).toSet()).containsExactly(today)
        assertThat(seen.last().map { it.monitored }).containsExactly(true, false, false, true).inOrder()
    }

    @Test
    fun cipherOfKeepsOnlyTheOffSpansInsideTheRangeAndKnowsWhenTheStateWasSeen() {
        val read = cipherOf(
            listOf(
                Triple(0L, 100L, CIPHER_ON),
                Triple(100L, 200L, CIPHER_OFF),
                Triple(150L, 260L, CIPHER_OFF),
                Triple(260L, 300L, "unknown"),
                Triple(300L, null, CIPHER_OFF),
            ),
            fromMs = 50L,
            toMs = 400L,
        )
        assertThat(read.seen).isTrue()
        assertThat(read.notEncrypted).containsExactly(TimeSpan(100L, 260L), TimeSpan(300L, 400L)).inOrder()

        val unknown = cipherOf(listOf(Triple(0L, 100L, null), Triple(100L, 200L, "unknown")), 0L, 200L)
        assertThat(unknown).isEqualTo(CipherRead.NONE)
        assertThat(cipherOf(listOf(Triple(500L, 600L, CIPHER_OFF)), 0L, 400L)).isEqualTo(CipherRead.NONE)
    }

    @Test
    fun aDayCarriesTheNotEncryptedSpansOfEachSimAndAFailedCipherReadKnowsNothing() = runTest {
        val store = CountingSamples()
        var ts = dayStart
        while (ts < dayStart + 2 * HOUR_MS) {
            store.add(sampleAt(ts))
            ts += 1_000L
        }
        val clock = { dayStart + 2 * DAY_MS }
        val off = TimeSpan(dayStart + HOUR_MS, dayStart + HOUR_MS + 60_000L)
        val reader = StoreTimelineReader(
            store, NoIncidents, NoArrivals, LiveRadioState(IdleBus(), backgroundScope, clock), { zone }, clock,
            changes = TestTableChanges(),
            refreshOn = refresh,
            cipherSpans = { sim, _, _ ->
                if (sim == sim0) CipherRead(listOf(off), seen = true) else CipherRead.NONE
            },
        )
        val seen = ArrayList<TimelineDay>()
        backgroundScope.launch { reader.day(day).collect { seen += it } }
        runCurrent()
        val track = seen.last().tracks.single()
        assertThat(track.notEncrypted).containsExactly(off)
        assertThat(track.encryptionSeen).isTrue()

        val failing = StoreTimelineReader(
            store, NoIncidents, NoArrivals, LiveRadioState(IdleBus(), backgroundScope, clock), { zone }, clock,
            changes = TestTableChanges(),
            refreshOn = refresh,
            cipherSpans = { _, _, _ -> error("store closed") },
        )
        val second = ArrayList<TimelineDay>()
        backgroundScope.launch { failing.day(day).collect { second += it } }
        runCurrent()
        val blind = second.last().tracks.single()
        assertThat(blind.notEncrypted).isEmpty()
        assertThat(blind.encryptionSeen).isFalse()
        assertThat(blind.segments).isEqualTo(track.segments)
    }

    @Test
    fun aSettledDayDoesNotReadAgainForASampleWriteButTodayDoes() = runTest {
        val store = CountingSamples()
        store.add(sampleAt(dayStart + HOUR_MS))
        val incidents = CountingIncidents()
        val clock = { dayStart + 3 * DAY_MS + 12 * HOUR_MS }
        val changes = TestTableChanges()
        val reader = StoreTimelineReader(
            store, incidents, NoArrivals, LiveRadioState(IdleBus(), backgroundScope, clock), { zone }, clock,
            changes = changes,
            refreshOn = refresh,
        )
        val settledDay = day
        val today = day.plusDays(3)
        backgroundScope.launch { reader.day(settledDay).collect { } }
        backgroundScope.launch { reader.day(today).collect { } }
        runCurrent()
        // One read for each of the two days at the start.
        assertThat(incidents.lists.get()).isEqualTo(2L)

        changes.changed("cell_samples")
        runCurrent()

        // Only today read again: the settled day does not wait on samples.
        assertThat(incidents.lists.get()).isEqualTo(3L)

        changes.changed("incidents")
        runCurrent()

        // An incident can start on any day, so both days read again.
        assertThat(incidents.lists.get()).isEqualTo(5L)
        assertThat(changes.requested.count { "cell_samples" !in it }).isEqualTo(1)
    }

    @Test
    fun aFailedFirstReadGivesADayThatWasNotReadAndTheNextChangeReadsAgain() = runTest {
        val store = CountingSamples()
        var ts = dayStart
        while (ts < dayStart + 2 * HOUR_MS) {
            store.add(sampleAt(ts))
            ts += 1_000L
        }
        store.failures = 1
        // Yesterday: a day that still watches sample writes. A settled day reads again on refresh only.
        val clock = { dayStart + DAY_MS + 2 * HOUR_MS }
        val changes = TestTableChanges()
        val reader = StoreTimelineReader(
            store, NoIncidents, NoArrivals, LiveRadioState(IdleBus(), backgroundScope, clock), { zone }, clock,
            changes = changes,
            refreshOn = refresh,
        )
        val seen = ArrayList<TimelineDay>()
        backgroundScope.launch { reader.day(day).collect { seen += it } }
        runCurrent()

        // The failure is a value, not silence: a screen that waits for every day gets its answer.
        assertThat(seen).hasSize(1)
        assertThat(seen.single().readFailed).isTrue()
        assertThat(seen.single().tracks).isEmpty()

        changes.changed("cell_samples")
        runCurrent()

        assertThat(seen).hasSize(2)
        assertThat(seen.last().readFailed).isFalse()
        assertThat(seen.last().tracks).hasSize(1)
    }

    @Test
    fun aFailureAfterAGoodReadKeepsTheLastDay() = runTest {
        val store = CountingSamples()
        var ts = dayStart
        while (ts < dayStart + 2 * HOUR_MS) {
            store.add(sampleAt(ts))
            ts += 1_000L
        }
        // Today, 3 hours in: each read asks for the open tail of the day, so a failure can hit it.
        val clock = { dayStart + 3 * HOUR_MS }
        val changes = TestTableChanges()
        val reader = StoreTimelineReader(
            store, NoIncidents, NoArrivals, LiveRadioState(IdleBus(), backgroundScope, clock), { zone }, clock,
            changes = changes,
            refreshOn = refresh,
        )
        val seen = ArrayList<TimelineDay>()
        backgroundScope.launch { reader.day(day).collect { seen += it } }
        runCurrent()
        assertThat(seen).hasSize(1)

        store.failures = 1
        changes.changed("cell_samples")
        runCurrent()

        assertThat(seen.none { it.readFailed }).isTrue()
    }

    private val refresh = MutableSharedFlow<Unit>(extraBufferCapacity = 16)

    private companion object {
        const val HOUR_MS = 3_600_000L
        const val DAY_MS = 24 * HOUR_MS
        const val REFRESH_MS = 60_000L
    }
}
