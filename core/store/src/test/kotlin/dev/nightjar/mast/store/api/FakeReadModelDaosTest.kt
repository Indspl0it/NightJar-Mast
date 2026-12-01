package dev.nightjar.mast.store.api

import app.cash.turbine.test
import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.store.api.fake.FakeStore
import kotlinx.coroutines.test.runTest
import org.junit.Test

class FakeReadModelDaosTest {
    private val store = FakeStore()

    @Test
    fun cellHistoryJoinsSightingsIncidentsAndTower() = runTest {
        val key = CellKey.global("lte", "001", "01", 10, 1)
        assertThat(store.cellHistoryDao.history(key, 0, 100)).isNull()
        store.cellDao.upsertCell(
            CellRow(cellKey = key, netType = "lte", mcc = 1, mnc = 1, tacLac = 10, cid = 1, firstSeenMs = 0, lastSeenMs = 50),
        )
        store.cellDao.insertSightings(
            listOf(
                CellSightingRow(tsMs = 20, cellKey = key, role = "serving"),
                CellSightingRow(tsMs = 200, cellKey = key, role = "serving"),
            ),
        )
        val incidentId = store.incidentDao.insertIncident(incident())
        store.incidentDao.addCells(listOf(IncidentCellRow(incidentId, key, "serving")))
        val towerId = store.towerDao.upsertTower(TowerRow(radio = "lte", mcc = 1, mnc = 1, area = 10, cid = 1))

        val history = checkNotNull(store.cellHistoryDao.history(key, 0, 100))
        assertThat(history.sightings.map { it.tsMs }).containsExactly(20L)
        assertThat(history.incidents.map { it.id }).containsExactly(incidentId)
        assertThat(history.tower?.id).isEqualTo(towerId)

        val local = CellKey.local("lte", 100, 7)
        store.cellDao.upsertCell(CellRow(cellKey = local, netType = "lte", pci = 7, arfcn = 100, firstSeenMs = 0, lastSeenMs = 60))
        assertThat(store.cellHistoryDao.history(local, 0, 100)?.tower).isNull()
        assertThat(store.cellHistoryDao.recentCells(1).map { it.cellKey }).containsExactly(local)
    }

    @Test
    fun observeHistoryEmitsWhenANewSightingArrives() = runTest {
        val key = CellKey.global("nr", "001", "01", 10, 5)
        store.cellDao.upsertCell(CellRow(cellKey = key, netType = "nr", firstSeenMs = 0, lastSeenMs = 0))
        store.cellHistoryDao.observeHistory(key, 0, 100).test {
            assertThat(awaitItem()?.sightings).isEmpty()
            store.cellDao.insertSightings(listOf(CellSightingRow(tsMs = 10, cellKey = key, role = "neighbour")))
            assertThat(awaitItem()?.sightings).hasSize(1)
        }
    }

    @Test
    fun timelineWindowGroupsSpansPerSim() = runTest {
        val a = store.eventDao.upsertSim(sim("hash-a"))
        val b = store.eventDao.upsertSim(sim("hash-b"))
        store.sampleDao.insertSpan(NetTypeSpanRow(simId = a, startMs = 0, endMs = 50, netType = "lte"))
        store.sampleDao.insertSpan(NetTypeSpanRow(simId = a, startMs = 50, netType = "gsm"))
        store.sampleDao.insertSpan(NetTypeSpanRow(simId = b, startMs = 10, netType = "nr"))
        store.incidentDao.insertIncident(incident(openedMs = 60, lastMs = 70))
        store.incidentDao.insertIncident(incident(openedMs = 10, lastMs = 20))
        store.modemHealthDao.insertGap(MonitoringGapRow(startMs = 80, endMs = 90, cause = GapCause.REBOOT))
        store.modemHealthDao.insertRestart(ModemRestartRow(tsMs = 85))

        val window = store.timelineDao.window(55, 100)
        assertThat(window.spans.getValue(a).map { it.netType }).containsExactly("gsm")
        assertThat(window.spans.getValue(b).map { it.netType }).containsExactly("nr")
        assertThat(window.incidents.map { it.openedMs }).containsExactly(60L)
        assertThat(window.gaps).hasSize(1)
        assertThat(window.restarts).hasSize(1)
        assertThat(store.timelineDao.strip(a, 0, 100).map { it.netType }).containsExactly("lte", "gsm").inOrder()
    }

    @Test
    fun observeStripEmitsOnSpanChanges() = runTest {
        val simId = store.eventDao.upsertSim(sim())
        store.timelineDao.observeStrip(simId, 0, 100).test {
            assertThat(awaitItem()).isEmpty()
            val id = store.sampleDao.insertSpan(NetTypeSpanRow(simId = simId, startMs = 0, netType = "lte"))
            assertThat(awaitItem().single().endMs).isNull()
            store.sampleDao.closeSpan(id, 40)
            assertThat(awaitItem().single().endMs).isEqualTo(40)
        }
    }
}
