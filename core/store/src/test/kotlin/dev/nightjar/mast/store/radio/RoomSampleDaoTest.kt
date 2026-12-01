package dev.nightjar.mast.store.radio

import android.database.sqlite.SQLiteConstraintException
import app.cash.turbine.test
import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.store.api.Blob
import dev.nightjar.mast.store.api.CellSampleRollupRow
import dev.nightjar.mast.store.api.CellSampleRow
import dev.nightjar.mast.store.api.NeighbourReportRow
import dev.nightjar.mast.store.api.NetTypeSpanRow
import dev.nightjar.mast.store.api.SibNeighbourListRow
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import kotlin.test.assertFailsWith

@RunWith(RobolectricTestRunner::class)
class RoomSampleDaoTest {
    private lateinit var db: RadioTestDatabase
    private lateinit var dao: RoomSampleDao

    @Before
    fun setUp() = runTest {
        db = RadioTestDatabase.create()
        dao = db.sampleDao()
        db.insertSims(SIM_A, SIM_B)
    }

    @After
    fun tearDown() = db.close()

    @Test
    fun samplesArePerSimInAHalfOpenRange() = runTest {
        val full = sample(ts = 100).copy(
            band = "n78",
            arfcn = 636_666,
            pci = 12,
            cellKey = "nr:001-01:100:4096",
            tac = 100,
            rsrp = -88.5,
            rsrq = -11.0,
            sinr = 14.0,
            ta = 3,
            nrState = "sa",
        )
        dao.insertSamples(listOf(sample(ts = 200), full, sample(ts = 300), sample(ts = 150, sim = SIM_B)))

        val rows = dao.samples(SIM_A, fromMs = 100, toMs = 300)
        assertThat(rows.map { it.tsMs }).containsExactly(100L, 200L).inOrder()
        assertThat(rows.first().copy(id = 0)).isEqualTo(full)
        assertThat(rows.first().id).isGreaterThan(0)
    }

    @Test
    fun sampleWithUnknownSimIsRejected() = runTest {
        assertFailsWith<SQLiteConstraintException> { dao.insertSamples(listOf(sample(ts = 1, sim = 99))) }
    }

    @Test
    fun upsertRollupsReplacesTheSameSimAndMinute() = runTest {
        dao.upsertRollups(listOf(rollup(minute = 60_000, count = 10), rollup(minute = 120_000, count = 20)))
        dao.upsertRollups(listOf(rollup(minute = 60_000, count = 60)))

        val rows = dao.rollups(SIM_A, fromMs = 0, toMs = 180_000)
        assertThat(rows.map { it.minuteMs to it.sampleCount })
            .containsExactly(60_000L to 60, 120_000L to 20).inOrder()
        assertThat(rows.first().netTypeSeconds).isEqualTo("""{"lte":42,"nr":18}""")
        assertThat(dao.rollups(SIM_B, 0, 180_000)).isEmpty()
    }

    @Test
    fun activeBucketsListTheBucketsWithASampleOrAMinuteRollupForOneSim() = runTest {
        val bucket = 900_000L
        dao.insertSamples(
            listOf(
                sample(ts = 10),
                sample(ts = 20),
                sample(ts = 3 * bucket + 5),
                sample(ts = 100, sim = SIM_B),
            ),
        )
        // A minute rollup of a time whose raw samples are gone still counts.
        dao.upsertRollups(listOf(rollup(minute = 8 * bucket + 60_000, count = 30)))

        assertThat(dao.activeBuckets(SIM_A, fromMs = 0, toMs = 10 * bucket, bucketMs = bucket))
            .containsExactly(0L, 3 * bucket, 8 * bucket).inOrder()
        assertThat(dao.activeBuckets(SIM_A, fromMs = 0, toMs = 3 * bucket, bucketMs = bucket)).containsExactly(0L)
        assertThat(dao.activeBuckets(SIM_A, fromMs = 5, toMs = 5, bucketMs = bucket)).isEmpty()
        assertThat(dao.activeBuckets(SIM_B, fromMs = 0, toMs = 10 * bucket, bucketMs = bucket)).containsExactly(0L)
    }

    @Test
    fun firstSamplesByCellGiveOneRowPerCellOldestFirst() = runTest {
        val one = "lte:001-01:100:1"
        val two = "lte:001-01:100:2"
        dao.insertSamples(
            listOf(
                sample(ts = 10).copy(cellKey = one),
                sample(ts = 20).copy(cellKey = two),
                sample(ts = 30).copy(cellKey = one),
                sample(ts = 40),
                sample(ts = 50, sim = SIM_B).copy(cellKey = one),
                sample(ts = 500).copy(cellKey = "lte:001-01:100:3"),
            ),
        )

        val rows = dao.firstSamplesByCell(SIM_A, fromMs = 0, toMs = 100, limit = 10)

        assertThat(rows.map { it.cellKey to it.tsMs }).containsExactly(one to 10L, two to 20L).inOrder()
        assertThat(dao.firstSamplesByCell(SIM_A, 0, 100, limit = 1).map { it.cellKey }).containsExactly(one)
        assertThat(dao.firstSamplesByCell(SIM_A, 15, 100, limit = 10).map { it.cellKey to it.tsMs })
            .containsExactly(two to 20L, one to 30L).inOrder()
    }

    @Test
    fun neighbourReportsKeepTheirBytes() = runTest {
        val bytes = Blob.of(byteArrayOf(1, 2, 3, 4))
        dao.insertNeighbourReports(
            listOf(NeighbourReportRow(tsMs = 10, simId = SIM_A, servingCellKey = "lte:001-01:100:1", neighbours = bytes)),
        )
        val row = dao.neighbourReports(SIM_A, 0, 100).single()
        assertThat(row.neighbours).isEqualTo(bytes)
        assertThat(row.servingCellKey).isEqualTo("lte:001-01:100:1")
    }

    @Test
    fun latestSibListIsTheNewestAndKeepsAnEmptyList() = runTest {
        dao.insertSibLists(
            listOf(
                sibList(ts = 10, advertised = Blob.of(byteArrayOf(9))),
                sibList(ts = 20, advertised = Blob.EMPTY),
            ),
        )
        val latest = dao.latestSibList(CELL)
        assertThat(latest?.tsMs).isEqualTo(20)
        assertThat(latest?.advertised).isEqualTo(Blob.EMPTY)
        assertThat(dao.latestSibList("lte:001-01:100:2")).isNull()
    }

    @Test
    fun openAndCloseSpans() = runTest {
        val first = dao.insertSpan(span(start = 0, end = null, type = "lte"))
        assertThat(dao.openSpan(SIM_A)?.id).isEqualTo(first)

        assertThat(dao.closeSpan(first, endMs = 100)).isTrue()
        assertThat(dao.openSpan(SIM_A)).isNull()
        val second = dao.insertSpan(span(start = 100, end = null, type = "gsm"))
        assertThat(dao.openSpan(SIM_A)?.netType).isEqualTo("gsm")
        assertThat(dao.openSpan(SIM_A)?.id).isEqualTo(second)
        assertThat(dao.openSpan(SIM_B)).isNull()

        assertThat(dao.closeSpan(id = 999, endMs = 1)).isFalse()
    }

    @Test
    fun spansReturnEveryOverlappingSpanInStartOrder() = runTest {
        // Spans of SIM A in sequence: [0,100) [100,200) [200,300) [300,open).
        dao.insertSpan(span(start = 0, end = 100, type = "lte"))
        dao.insertSpan(span(start = 100, end = 200, type = "gsm", cipher = "off"))
        dao.insertSpan(span(start = 200, end = 300, type = "lte"))
        dao.insertSpan(span(start = 300, end = null, type = "nr"))
        dao.insertSpan(span(start = 150, end = null, type = "lte", sim = SIM_B))

        // A span that starts before the range and ends inside it is included.
        assertThat(dao.spans(SIM_A, fromMs = 150, toMs = 250).map { it.startMs }).containsExactly(100L, 200L).inOrder()
        // A span that ends exactly at the range start is included, as in the fake.
        assertThat(dao.spans(SIM_A, fromMs = 200, toMs = 250).map { it.startMs }).containsExactly(100L, 200L).inOrder()
        // A span that starts exactly at the range end is not included.
        assertThat(dao.spans(SIM_A, fromMs = 50, toMs = 100).map { it.startMs }).containsExactly(0L)
        // An open span that started long before the range is included.
        assertThat(dao.spans(SIM_A, fromMs = 10_000, toMs = 20_000).map { it.netType }).containsExactly("nr")
        // Other SIMs are not included.
        assertThat(dao.spans(SIM_B, fromMs = 0, toMs = 1_000).map { it.startMs }).containsExactly(150L)
        assertThat(dao.spans(SIM_A, fromMs = 150, toMs = 160).single().cipher).isEqualTo("off")
    }

    @Test
    fun spanWithUnknownSimIsRejected() = runTest {
        assertFailsWith<SQLiteConstraintException> {
            dao.insertSpan(span(start = 0, end = null, type = "lte", sim = 99))
        }
    }

    @Test
    fun observeSpansEmitsOnEachChange() = runTest {
        dao.observeSpans(SIM_A, fromMs = 0, toMs = 1_000).test {
            assertThat(awaitItem()).isEmpty()
            val id = dao.insertSpan(span(start = 10, end = null, type = "lte"))
            assertThat(awaitItem().single().endMs).isNull()
            dao.closeSpan(id, 50)
            assertThat(awaitItem().single().endMs).isEqualTo(50)
            cancelAndIgnoreRemainingEvents()
        }
    }

    private fun sample(ts: Long, sim: Long = SIM_A) =
        CellSampleRow(tsMs = ts, simId = sim, netType = "lte", screenOn = true)

    private fun rollup(minute: Long, count: Int) = CellSampleRollupRow(
        simId = SIM_A,
        minuteMs = minute,
        cellKey = CELL,
        netType = "lte",
        netTypeSeconds = """{"lte":42,"nr":18}""",
        rsrpMin = -100.0,
        rsrpMean = -95.0,
        rsrpMax = -90.0,
        taMin = 1,
        taMax = 2,
        sampleCount = count,
    )

    private fun sibList(ts: Long, advertised: Blob) =
        SibNeighbourListRow(tsMs = ts, simId = SIM_A, servingCellKey = CELL, advertised = advertised)

    private fun span(start: Long, end: Long?, type: String, sim: Long = SIM_A, cipher: String? = "on") =
        NetTypeSpanRow(simId = sim, startMs = start, endMs = end, netType = type, cipher = cipher, cellKey = CELL)

    private companion object {
        const val CELL = "lte:001-01:100:1"
    }
}
