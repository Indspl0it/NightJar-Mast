package dev.nightjar.mast.store.towers.area

import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.store.api.CellDao
import dev.nightjar.mast.store.api.CellRow
import dev.nightjar.mast.store.api.TowerRow
import dev.nightjar.mast.store.api.fake.FakeCellDao
import dev.nightjar.mast.store.api.fake.FakeTowerDao
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertThrows
import org.junit.Test
import java.io.IOException
import kotlin.random.Random

// Synthetic fixtures only: test network 001-01 and invented cell IDs.
class TowerAreaQueryTest {
    private val towers = FakeTowerDao()
    private val cells = FakeCellDao()
    private val query = TowerAreaQuery(towers, cells)

    // A synthetic point in the open sea, and about 1 m in degrees of latitude.
    private val lat0 = 13.3716
    private val lon0 = 63.4146
    private val metre = 1.0 / 111_320.0

    private suspend fun tower(
        radio: String,
        cid: Long,
        lat: Double?,
        lon: Double?,
        mcc: Int = 1,
        mnc: Int = 1,
        area: Long = 100L,
        trust: String? = null,
    ): Long = towers.upsertTower(
        TowerRow(
            radio = radio,
            mcc = mcc,
            mnc = mnc,
            area = area,
            cid = cid,
            lat = lat,
            lon = lon,
            firstSeenMs = 1_000L + cid,
            lastSeenMs = 5_000L + cid,
            trust = trust,
        ),
    )

    private suspend fun cell(radio: String, cid: Long, serving: Int, band: String?, mcc: Int = 1, mnc: Int = 1, area: Long = 100L) {
        cells.upsertCell(
            CellRow(
                cellKey = "$radio:00$mcc-0$mnc:$area:$cid",
                netType = radio,
                mcc = mcc,
                mnc = mnc,
                tacLac = area,
                cid = cid,
                band = band,
                firstSeenMs = 1L,
                lastSeenMs = 2L,
                servingCount = serving,
                neighbourCount = 3,
            ),
        )
    }

    private val box = GeoBox(lat0 - 0.1, lon0 - 0.1, lat0 + 0.1, lon0 + 0.1)

    @Test
    fun boxQueryReturnsOnlyOwnTowersWithAPositionInside() = runTest {
        tower("lte", 256L, lat0, lon0)
        tower("lte", 512L, lat0 + 1.0, lon0) // Outside the box.
        tower("lte", 768L, null, null) // No position.
        towers.upsertTower(TowerRow(source = "pack", radio = "lte", mcc = 1, mnc = 1, area = 100L, cid = 1024L, lat = lat0, lon = lon0))
        tower("wimax", 9L, lat0, lon0) // Radio not known.

        val result = query.query(box)
        assertThat(result.sites.flatMap { it.cells }.map { it.cid }).containsExactly(256L)
        assertThat(result.skippedTowers).isAtLeast(1)
        assertThat(result.truncated).isFalse()
    }

    @Test
    fun operatorFilterKeepsOnlyListedOperators() = runTest {
        tower("lte", 256L, lat0, lon0, mcc = 1, mnc = 1)
        tower("lte", 512L, lat0, lon0 + 0.01, mcc = 1, mnc = 2)
        tower("lte", 768L, lat0, lon0 + 0.02, mcc = 2, mnc = 1)

        val one = query.query(box, setOf(OperatorFilter(1, 1)))
        assertThat(one.sites.map { it.mnc to it.mcc }).containsExactly(1 to 1)
        val two = query.query(box, setOf(OperatorFilter(1, 1), OperatorFilter(1, 2)))
        assertThat(two.sites).hasSize(2)
        assertThat(query.query(box, emptySet()).sites).isEmpty()
        assertThat(query.query(box, null).sites).hasSize(3)
    }

    @Test
    fun lteCellsWithTheSameEnbFormOneSite() = runTest {
        // ECI 0x12345_01, 0x12345_02 and 0x12345_03 share eNB 0x12345. 0x12346_01 is another eNB.
        tower("lte", 0x1234501L, lat0, lon0)
        tower("lte", 0x1234502L, lat0 + 30 * metre, lon0)
        tower("lte", 0x1234503L, lat0 + 400 * metre, lon0) // Far, but the same eNB.
        tower("lte", 0x1234601L, lat0 + 10 * metre, lon0)
        tower("lte", 0x1234501L, lat0, lon0, mnc = 2) // Same eNB number on another operator.

        val sites = query.query(box).sites
        assertThat(sites).hasSize(3)
        val enb = sites.single { it.key == "lte:1-1:enb:${0x12345}" }
        assertThat(enb.grouping).isEqualTo(SiteGrouping.LTE_ENB)
        assertThat(enb.enbId).isEqualTo(0x12345L)
        assertThat(enb.cells.map { it.cid }).containsExactly(0x1234501L, 0x1234502L, 0x1234503L).inOrder()
    }

    @Test
    fun nrCellsWithin50mFormOneSiteAndJoinAnLteSite() = runTest {
        tower("lte", 0x1234501L, lat0, lon0)
        tower("nr", 1_000_001L, lat0 + 20 * metre, lon0)
        tower("nr", 1_000_002L, lat0 + 45 * metre, lon0)
        // 80 m away: its own site.
        tower("nr", 1_000_003L, lat0 + 80 * metre, lon0)
        // 200 m away and another NR cell 30 m from it: one more site.
        tower("nr", 1_000_004L, lat0 + 200 * metre, lon0)
        tower("nr", 1_000_005L, lat0 + 230 * metre, lon0)

        val sites = query.query(box).sites
        val lte = sites.single { it.grouping == SiteGrouping.LTE_ENB }
        assertThat(lte.cells.map { it.cid }).containsExactly(0x1234501L, 1_000_001L, 1_000_002L).inOrder()
        assertThat(lte.radios).containsExactly("lte", "nr")
        val positional = sites.filter { it.grouping == SiteGrouping.POSITION }
        assertThat(positional.map { s -> s.cells.map { it.cid } })
            .containsExactly(listOf(1_000_003L), listOf(1_000_004L, 1_000_005L))
    }

    @Test
    fun chainOfCellsNeverStretchesOneSite() = runTest {
        // Cells every 40 m along a line: each is within 50 m of the previous one only.
        for (i in 0 until 5) tower("nr", 2_000_000L + i, lat0 + i * 40 * metre, lon0)
        val sites = query.query(box).sites
        for (site in sites) {
            for (c in site.cells) {
                assertThat(TowerAreaQuery.distanceM(c.lat, c.lon, site.cells.first().lat, site.cells.first().lon))
                    .isAtMost(SiteGrouper.SAME_SITE_M)
            }
        }
        assertThat(sites.size).isAtLeast(3)
    }

    @Test
    fun differentOperatorsNeverShareAPositionSite() = runTest {
        tower("nr", 1L, lat0, lon0, mnc = 1)
        tower("nr", 2L, lat0, lon0, mnc = 2)
        assertThat(query.query(box).sites).hasSize(2)
    }

    @Test
    fun siteShowsRadiosBandsUsedAndSeenTimesAndTrust() = runTest {
        tower("lte", 0x1234501L, lat0, lon0, trust = "{\"stage\":\"trusted\"}")
        tower("lte", 0x1234502L, lat0, lon0)
        cell("lte", 0x1234501L, serving = 4, band = "B3")
        cell("lte", 0x1234502L, serving = 0, band = "B40")

        val site = query.query(box).sites.single()
        assertThat(site.used).isTrue()
        assertThat(site.bands).containsExactly("B3", "B40")
        assertThat(site.firstSeenMs).isEqualTo(1_000L + 0x1234501L)
        assertThat(site.lastSeenMs).isEqualTo(5_000L + 0x1234502L)
        assertThat(site.cells.first().trust).isEqualTo("{\"stage\":\"trusted\"}")
        assertThat(site.cells.map { it.used }).containsExactly(true, false).inOrder()
    }

    @Test
    fun neighbourOnlySiteIsNotUsedAndMissingHistoryIsUnknown() = runTest {
        tower("lte", 0x1234501L, lat0, lon0)
        cell("lte", 0x1234501L, serving = 0, band = null)
        tower("lte", 0x2234501L, lat0 + 0.01, lon0) // No cell row.

        val result = query.query(box)
        val bySite = result.sites.associateBy { it.enbId }
        assertThat(bySite.getValue(0x12345L).used).isFalse()
        assertThat(bySite.getValue(0x22345L).used).isNull()
        assertThat(result.historyMissing).isTrue()
    }

    @Test
    fun historyReadErrorGivesUnknownNeverNotUsed() = runTest {
        val failing = object : CellDao by cells {
            override suspend fun cellsByArea(mcc: Int, mnc: Int, tacLac: Long): List<CellRow> = throw IOException("read fails")
        }
        tower("lte", 0x1234501L, lat0, lon0)
        cell("lte", 0x1234501L, serving = 5, band = "B3")
        val result = TowerAreaQuery(towers, failing).query(box)
        assertThat(result.sites.single().used).isNull()
        assertThat(result.historyMissing).isTrue()
    }

    @Test
    fun boxAcrossTheAntimeridian() = runTest {
        tower("nr", 1L, 0.0, 179.9999)
        tower("nr", 2L, 0.0, -179.9999) // About 22 m away across the meridian.
        tower("nr", 3L, 0.0, 0.0)
        val result = query.query(GeoBox(-1.0, 179.0, 1.0, -179.0))
        assertThat(result.sites).hasSize(1)
        assertThat(result.sites.single().cells.map { it.cid }).containsExactly(1L, 2L).inOrder()
    }

    @Test
    fun circleQueryKeepsOnlyTowersInsideTheRadius() = runTest {
        tower("nr", 1L, lat0, lon0)
        tower("nr", 2L, lat0 + 9_000 * metre, lon0)
        tower("nr", 3L, lat0 + 7_500 * metre, lon0 + 7_500 * metre / kotlin.math.cos(Math.toRadians(lat0))) // About 10.6 km.
        val result = query.queryCircle(lat0, lon0, 10_000.0)
        assertThat(result.sites.flatMap { it.cells }.map { it.cid }).containsExactly(1L, 2L)
    }

    @Test
    fun invalidInputsAreRefused() = runTest {
        assertThrows(IllegalArgumentException::class.java) { GeoBox(1.0, 0.0, 0.0, 1.0) }
        assertThrows(IllegalArgumentException::class.java) { GeoBox(Double.NaN, 0.0, 1.0, 1.0) }
        assertThrows(IllegalArgumentException::class.java) { GeoBox(-91.0, 0.0, 1.0, 1.0) }
        assertThrows(IllegalArgumentException::class.java) { GeoBox(0.0, -181.0, 1.0, 1.0) }
        assertThrows(IllegalArgumentException::class.java) { OperatorFilter(1_000, 1) }
        for (radius in listOf(0.0, 60_000.0, Double.NaN)) {
            val error = runCatching { query.queryCircle(0.0, 0.0, radius) }.exceptionOrNull()
            assertThat(error).isInstanceOf(IllegalArgumentException::class.java)
        }
        val badLat = runCatching { query.queryCircle(95.0, 0.0, 100.0) }.exceptionOrNull()
        assertThat(badLat).isInstanceOf(IllegalArgumentException::class.java)
    }

    @Test
    fun emptyAreaGivesNoSites() = runTest {
        val result = query.query(box)
        assertThat(result.sites).isEmpty()
        assertThat(result.historyMissing).isFalse()
    }

    @Test
    fun eciOutOfRangeIsGroupedByPosition() {
        val bad = SiteCell(1L, "lte", 1, 1, 100L, 1L shl 28, lat0, lon0, null, null, null, null, null)
        assertThat(SiteGrouper.enbIdOf(bad)).isNull()
        assertThat(SiteGrouper.group(listOf(bad)).single().grouping).isEqualTo(SiteGrouping.POSITION)
        assertThat(SiteGrouper.enbIdOf(bad.copy(cid = -1L))).isNull()
        assertThat(SiteGrouper.enbIdOf(bad.copy(cid = 0x1234501L))).isEqualTo(0x12345L)
    }

    @Test
    fun groupingIsDeterministic() {
        val random = Random(7)
        val input = (1..500L).map { id ->
            SiteCell(
                towerId = id,
                radio = if (id % 3 == 0L) "lte" else "nr",
                mcc = 1,
                mnc = 1,
                area = 100L,
                cid = if (id % 3 == 0L) (id % 40) * 256 + 1 else id,
                lat = lat0 + random.nextDouble(-0.005, 0.005),
                lon = lon0 + random.nextDouble(-0.005, 0.005),
                band = null,
                used = null,
                firstSeenMs = null,
                lastSeenMs = null,
                trust = null,
            )
        }
        assertThat(SiteGrouper.group(input.shuffled(Random(1)))).isEqualTo(SiteGrouper.group(input))
        assertThat(SiteGrouper.group(input).sumOf { it.cells.size }).isEqualTo(500)
    }

    // The 150 ms target is for the reference device with the database. This host test only checks
    // that grouping 20 000 cells in a 10 km circle stays far from that bound in order of growth.
    @Test
    fun grouping20000CellsIsFast() {
        val random = Random(42)
        val input = (1..20_000L).map { id ->
            val lte = id % 2 == 0L
            SiteCell(
                towerId = id,
                radio = if (lte) "lte" else "nr",
                mcc = 1,
                mnc = 1,
                area = 100L + id % 50,
                cid = if (lte) (id / 2) * 256 + 1 else id,
                lat = lat0 + random.nextDouble(-0.09, 0.09),
                lon = lon0 + random.nextDouble(-0.09, 0.09),
                band = "n78",
                used = random.nextBoolean(),
                firstSeenMs = id,
                lastSeenMs = id + 1,
                trust = null,
            )
        }
        SiteGrouper.group(input) // Warm-up.
        val start = System.nanoTime()
        val sites = SiteGrouper.group(input)
        val ms = (System.nanoTime() - start) / 1_000_000
        assertThat(sites.sumOf { it.cells.size }).isEqualTo(20_000)
        assertThat(ms).isLessThan(5_000L)
    }
}
