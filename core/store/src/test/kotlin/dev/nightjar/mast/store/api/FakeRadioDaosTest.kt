package dev.nightjar.mast.store.api

import app.cash.turbine.test
import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.store.api.fake.FakeStore
import kotlinx.coroutines.test.runTest
import org.junit.Test
import kotlin.test.assertFailsWith

class FakeRadioDaosTest {
    private val store = FakeStore()

    private fun cell(key: String, lastSeenMs: Long) =
        CellRow(cellKey = key, netType = "lte", mcc = 1, mnc = 1, tacLac = 10, pci = 7, arfcn = 100, firstSeenMs = 0, lastSeenMs = lastSeenMs)

    @Test
    fun cellUpsertReplacesByKeyAndQueriesFilter() = runTest {
        val dao = store.cellDao
        dao.upsertCell(cell("lte:001-01:10:2", 50))
        dao.upsertCell(cell("lte:001-01:10:1", 80))
        dao.upsertCell(cell("lte:001-01:10:1", 90))
        assertThat(dao.cell("lte:001-01:10:1")?.lastSeenMs).isEqualTo(90)
        assertThat(dao.cellsSeenSince(60).map { it.cellKey }).containsExactly("lte:001-01:10:1")
        assertThat(dao.cellsByPciArfcn(7, 100).map { it.cellKey }).containsExactly("lte:001-01:10:1", "lte:001-01:10:2").inOrder()
        assertThat(dao.cellsByPciArfcn(8, 100)).isEmpty()
        assertThat(dao.cellsByArea(1, 1, 10)).hasSize(2)
        dao.insertSightings(
            listOf(
                CellSightingRow(tsMs = 5, cellKey = "lte:001-01:10:1", role = "serving"),
                CellSightingRow(tsMs = 15, cellKey = "lte:001-01:10:1", role = "neighbour"),
            ),
        )
        assertThat(dao.sightings("lte:001-01:10:1", 0, 10).map { it.tsMs }).containsExactly(5L)
        assertFailsWith<IllegalArgumentException> {
            dao.insertSightings(listOf(CellSightingRow(tsMs = 1, simId = 42, cellKey = "lte:001-01:10:1", role = "serving")))
        }
    }

    @Test
    fun observeCellEmitsEachChange() = runTest {
        store.cellDao.observeCell("lte:001-01:10:1").test {
            assertThat(awaitItem()).isNull()
            store.cellDao.upsertCell(cell("lte:001-01:10:1", 10))
            assertThat(awaitItem()?.lastSeenMs).isEqualTo(10)
            store.cellDao.upsertCell(cell("lte:001-01:10:2", 10))
            expectNoEvents()
        }
    }

    @Test
    fun samplesNeedAKnownSim() = runTest {
        assertFailsWith<IllegalArgumentException> { store.sampleDao.insertSamples(listOf(sample(10, simId = 5))) }
        val simId = store.eventDao.upsertSim(sim())
        store.sampleDao.insertSamples(listOf(sample(20, simId), sample(10, simId)))
        assertThat(store.sampleDao.samples(simId, 0, 100).map { it.tsMs }).containsExactly(10L, 20L).inOrder()
        assertThat(store.sampleDao.samples(simId, 0, 20).map { it.tsMs }).containsExactly(10L)
        store.sampleDao.insertNeighbourReports(listOf(neighbours(30, simId)))
        assertThat(store.sampleDao.neighbourReports(simId, 0, 100)).hasSize(1)
    }

    @Test
    fun spansOpenAndClose() = runTest {
        val dao = store.sampleDao
        val simId = store.eventDao.upsertSim(sim())
        val first = dao.insertSpan(NetTypeSpanRow(simId = simId, startMs = 0, netType = "lte"))
        assertThat(dao.openSpan(simId)?.id).isEqualTo(first)
        assertThat(dao.closeSpan(first, 100)).isTrue()
        val second = dao.insertSpan(NetTypeSpanRow(simId = simId, startMs = 100, netType = "gsm"))
        assertThat(dao.openSpan(simId)?.id).isEqualTo(second)
        assertThat(dao.spans(simId, 50, 60).map { it.id }).containsExactly(first)
        assertThat(dao.spans(simId, 100, 200).map { it.id }).containsExactly(first, second).inOrder()
        assertThat(dao.spans(simId, 101, 200).map { it.id }).containsExactly(second)
        assertThat(dao.closeSpan(99, 1)).isFalse()
    }

    @Test
    fun rollupsAndSibListsKeepTheLatestRow() = runTest {
        val simId = store.eventDao.upsertSim(sim())
        val rollup = CellSampleRollupRow(simId = simId, minuteMs = 60_000, netTypeSeconds = "{}", sampleCount = 1)
        store.sampleDao.upsertRollups(listOf(rollup, rollup.copy(sampleCount = 60)))
        assertThat(store.sampleDao.rollups(simId, 0, 120_000).single().sampleCount).isEqualTo(60)
        val serving = "lte:001-01:10:1"
        store.sampleDao.insertSibLists(
            listOf(
                SibNeighbourListRow(tsMs = 1, simId = simId, servingCellKey = serving, advertised = Blob.EMPTY),
                SibNeighbourListRow(tsMs = 2, simId = simId, servingCellKey = serving, advertised = Blob.of(byteArrayOf(1))),
            ),
        )
        assertThat(store.sampleDao.latestSibList(serving)?.tsMs).isEqualTo(2)
        assertThat(store.sampleDao.latestSibList("lte:001-01:10:9")).isNull()
    }

    @Test
    fun latestFixFollowsInserts() = runTest {
        store.locationDao.observeLatestFix().test {
            assertThat(awaitItem()).isNull()
            store.locationDao.insertFixes(listOf(fix(20), fix(10)))
            assertThat(awaitItem()?.tsMs).isEqualTo(20)
        }
        assertThat(store.locationDao.fixes(0, 20).map { it.tsMs }).containsExactly(10L)
        assertThat(store.locationDao.latestFix()?.tsMs).isEqualTo(20)
    }

    @Test
    fun modemHealthRatesGapsAndRestarts() = runTest {
        val dao = store.modemHealthDao
        val rate = ModemRateRow(tsMs = 1_000, msgClass = "rrc", count = 3, bytes = 90)
        dao.upsertRates(listOf(rate, rate.copy(count = 5), rate.copy(msgClass = "nas")))
        assertThat(dao.rates(0, 2_000).map { it.msgClass }).containsExactly("nas", "rrc").inOrder()
        assertThat(dao.rates(0, 2_000, "rrc").single().count).isEqualTo(5)
        val rollup = ModemRateRollupRow(minuteMs = 0, msgClass = "rrc", count = 1, bytes = 1)
        dao.upsertRateRollups(listOf(rollup, rollup.copy(count = 9)))
        assertThat(dao.rateRollups(0, 60_000).single().count).isEqualTo(9)
        val gap = dao.insertGap(MonitoringGapRow(startMs = 100, cause = GapCause.BRIDGE_DOWN))
        assertThat(dao.openGaps().map { it.id }).containsExactly(gap)
        assertThat(dao.closeGap(gap, 200)).isTrue()
        assertThat(dao.openGaps()).isEmpty()
        assertThat(dao.gaps(200, 300)).hasSize(1)
        assertThat(dao.gaps(201, 300)).isEmpty()
        dao.insertRestart(ModemRestartRow(tsMs = 150))
        assertThat(dao.restarts(100, 200)).hasSize(1)
        assertThat(dao.restarts(151, 200)).isEmpty()
    }

    @Test
    fun learnedTwoGPresenceAndFamiliarWifi() = runTest {
        val twoG = store.twoGPresenceDao
        twoG.upsert(TwoGPresenceRow(plmn = "001-01", placeKey = "b", daysSeen = 1))
        twoG.upsert(TwoGPresenceRow(plmn = "001-01", placeKey = "a"))
        twoG.upsert(TwoGPresenceRow(plmn = "001-01", placeKey = "b", daysSeen = 2))
        assertThat(twoG.get("001-01", "b")?.daysSeen).isEqualTo(2)
        assertThat(twoG.forPlmn("001-01").map { it.placeKey }).containsExactly("a", "b").inOrder()
        val wifi = store.wifiFamiliarDao
        wifi.observeFamiliar().test {
            assertThat(awaitItem()).isEmpty()
            wifi.upsert(WifiFamiliarRow(bssidHash = "b1", ssidHash = "s", daysSeen = 2, firstDay = 1, lastDay = 2))
            expectNoEvents()
            wifi.upsert(WifiFamiliarRow(bssidHash = "b1", ssidHash = "s", daysSeen = 3, firstDay = 1, lastDay = 3))
            assertThat(awaitItem().map { it.bssidHash }).containsExactly("b1")
        }
        assertThat(wifi.bySsid("s")).hasSize(1)
        assertThat(wifi.get("b1")?.daysSeen).isEqualTo(3)
        wifi.upsert(WifiFamiliarRow(bssidHash = "b0", ssidHash = "s", daysSeen = 1, firstDay = 1, lastDay = 1))
        wifi.observeAll().test {
            assertThat(awaitItem().map { it.bssidHash }).containsExactly("b0", "b1").inOrder()
            cancelAndIgnoreRemainingEvents()
        }
    }
}
