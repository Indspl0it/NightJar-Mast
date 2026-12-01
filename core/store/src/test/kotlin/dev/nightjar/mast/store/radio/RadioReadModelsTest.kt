package dev.nightjar.mast.store.radio

import app.cash.turbine.test
import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.store.api.CellKey
import dev.nightjar.mast.store.api.CellRow
import dev.nightjar.mast.store.api.CellSightingRow
import dev.nightjar.mast.store.api.GapCause
import dev.nightjar.mast.store.api.IncidentCellRow
import dev.nightjar.mast.store.api.IncidentRow
import dev.nightjar.mast.store.api.IncidentState
import dev.nightjar.mast.store.api.ModemRestartRow
import dev.nightjar.mast.store.api.MonitoringGapRow
import dev.nightjar.mast.store.api.NetTypeSpanRow
import dev.nightjar.mast.store.api.TowerRow
import dev.nightjar.mast.store.api.Verdict
import dev.nightjar.mast.store.api.fake.FakeStore
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/**
 * The cell history and timeline read models on the radio tables. Incidents and towers come from
 * the in-memory fakes of their table groups.
 */
@RunWith(RobolectricTestRunner::class)
class RadioReadModelsTest {
    private lateinit var db: RadioTestDatabase
    private val fakes = FakeStore()
    private lateinit var history: RoomCellHistoryDao
    private lateinit var timeline: RoomTimelineDao

    @Before
    fun setUp() = runTest {
        db = RadioTestDatabase.create()
        db.insertSims(SIM_A, SIM_B)
        history = RoomCellHistoryDao(db.cellDao(), fakes.incidentDao, fakes.towerDao, db.testTableChanges())
        timeline = RoomTimelineDao(
            samples = db.sampleDao(),
            modemHealth = db.modemHealthDao(),
            incidents = fakes.incidentDao,
            queries = db.readModelQueries(),
            changes = db.testTableChanges(),
        )
    }

    @After
    fun tearDown() = db.close()

    @Test
    fun historyCombinesCellSightingsIncidentsAndTower() = runTest {
        db.cellDao().upsertCell(cell(GLOBAL_KEY))
        db.cellDao().insertSightings(listOf(sighting(GLOBAL_KEY, ts = 50), sighting(GLOBAL_KEY, ts = 150)))
        val incidentId = fakes.incidentDao.insertIncident(incident(openedMs = 40))
        fakes.incidentDao.addCells(listOf(IncidentCellRow(incidentId, GLOBAL_KEY, "serving")))
        fakes.towerDao.upsertTower(TowerRow(radio = "lte", mcc = 1, mnc = 1, area = 100, cid = 1, firstSeenMs = 0))

        val result = history.history(GLOBAL_KEY, fromMs = 100, toMs = 200)

        assertThat(result?.cell?.cellKey).isEqualTo(GLOBAL_KEY)
        assertThat(result?.sightings?.map { it.tsMs }).containsExactly(150L)
        assertThat(result?.incidents?.map { it.id }).containsExactly(incidentId)
        assertThat(result?.tower?.cid).isEqualTo(1)
    }

    @Test
    fun historyOfALocalCellHasNoTowerAndAnUnknownCellIsNull() = runTest {
        db.cellDao().upsertCell(cell(LOCAL_KEY).copy(mcc = 1, mnc = 1, tacLac = 100, cid = 1))
        fakes.towerDao.upsertTower(TowerRow(radio = "lte", mcc = 1, mnc = 1, area = 100, cid = 1))

        assertThat(history.history(LOCAL_KEY, 0, 1_000)?.tower).isNull()
        assertThat(history.history("lte:001-01:100:404", 0, 1_000)).isNull()
    }

    @Test
    fun recentCellsAreMostRecentFirst() = runTest {
        db.cellDao().upsertCell(cell(GLOBAL_KEY).copy(lastSeenMs = 10))
        db.cellDao().upsertCell(cell(LOCAL_KEY).copy(lastSeenMs = 20))

        assertThat(history.recentCells(10).map { it.cellKey }).containsExactly(LOCAL_KEY, GLOBAL_KEY).inOrder()
        assertThat(history.recentCells(1).map { it.cellKey }).containsExactly(LOCAL_KEY)
    }

    @Test
    fun observeHistoryEmitsWhenARadioTableChanges() = runTest {
        history.observeHistory(GLOBAL_KEY, 0, 1_000).test {
            assertThat(awaitItem()).isNull()
            db.cellDao().upsertCell(cell(GLOBAL_KEY))
            assertThat(awaitItem()?.sightings).isEmpty()
            db.cellDao().insertSightings(listOf(sighting(GLOBAL_KEY, ts = 10)))
            assertThat(awaitItem()?.sightings).hasSize(1)
            cancelAndIgnoreRemainingEvents()
        }
    }

    @Test
    fun stripIsTheSpansOfOneSim() = runTest {
        val samples = db.sampleDao()
        samples.insertSpan(span(SIM_A, start = 0, end = 100, type = "lte"))
        samples.insertSpan(span(SIM_A, start = 100, end = null, type = "gsm"))
        samples.insertSpan(span(SIM_B, start = 50, end = null, type = "nr"))

        assertThat(timeline.strip(SIM_A, fromMs = 50, toMs = 150).map { it.netType })
            .containsExactly("lte", "gsm").inOrder()
        assertThat(timeline.strip(SIM_B, fromMs = 50, toMs = 150).map { it.netType }).containsExactly("nr")
    }

    @Test
    fun windowGroupsSpansPerSimAndAddsGapsRestartsAndIncidents() = runTest {
        val samples = db.sampleDao()
        val health = db.modemHealthDao()
        samples.insertSpan(span(SIM_A, start = 0, end = null, type = "lte"))
        samples.insertSpan(span(SIM_B, start = 5_000, end = null, type = "nr"))
        val gap = health.insertGap(MonitoringGapRow(startMs = 200, endMs = 300, cause = GapCause.APP_KILLED))
        val restart = health.insertRestart(ModemRestartRow(tsMs = 250))
        health.insertRestart(ModemRestartRow(tsMs = 2_000))
        val incidentId = fakes.incidentDao.insertIncident(incident(openedMs = 400))

        val window = timeline.window(fromMs = 100, toMs = 1_000)

        assertThat(window.fromMs).isEqualTo(100)
        assertThat(window.toMs).isEqualTo(1_000)
        // SIM B has no span in the range, so it has no entry.
        assertThat(window.spans.keys).containsExactly(SIM_A)
        assertThat(window.spans.getValue(SIM_A).single().netType).isEqualTo("lte")
        assertThat(window.gaps.map { it.id }).containsExactly(gap)
        assertThat(window.restarts.map { it.id }).containsExactly(restart)
        assertThat(window.incidents.map { it.id }).containsExactly(incidentId)
    }

    @Test
    fun observeStripAndWindowEmitWhenSpansChange() = runTest {
        timeline.observeStrip(SIM_A, 0, 1_000).test {
            assertThat(awaitItem()).isEmpty()
            db.sampleDao().insertSpan(span(SIM_A, start = 10, end = null, type = "lte"))
            assertThat(awaitItem().map { it.netType }).containsExactly("lte")
            cancelAndIgnoreRemainingEvents()
        }
        timeline.observeWindow(0, 1_000).test {
            assertThat(awaitItem().spans.keys).containsExactly(SIM_A)
            db.modemHealthDao().insertGap(MonitoringGapRow(startMs = 20, cause = GapCause.MASK_LOST))
            assertThat(awaitItem().gaps).hasSize(1)
            cancelAndIgnoreRemainingEvents()
        }
    }

    private fun cell(key: String) = CellRow(
        cellKey = key,
        netType = "lte",
        mcc = 1,
        mnc = 1,
        tacLac = 100,
        cid = 1,
        firstSeenMs = 0,
        lastSeenMs = 100,
    )

    private fun sighting(key: String, ts: Long) =
        CellSightingRow(tsMs = ts, simId = SIM_A, cellKey = key, role = "serving")

    private fun span(sim: Long, start: Long, end: Long?, type: String) =
        NetTypeSpanRow(simId = sim, startMs = start, endMs = end, netType = type)

    private fun incident(openedMs: Long) = IncidentRow(
        kind = "info",
        verdict = Verdict.INFO,
        verdictMax = Verdict.INFO,
        verdictPreGate = Verdict.INFO,
        state = IncidentState.OPEN,
        signatureHash = "sig-a",
        openedMs = openedMs,
        lastMs = openedMs + 10,
        ruleVersion = "test",
    )

    private companion object {
        val GLOBAL_KEY = CellKey.global("lte", "001", "01", 100, 1)
        val LOCAL_KEY = CellKey.local("lte", 300, 7)
    }
}
