package dev.nightjar.mast.correlation.group

import com.google.common.truth.Truth.assertThat
import nightjar.contract.v1.CellKey
import nightjar.contract.v1.NetType
import org.junit.Test
import kotlin.concurrent.thread
import kotlin.test.assertFailsWith

class TowerClustererTest {

    private val noFixes = TowerClusterer(MapFixSource())

    @Test
    fun `lte cells of one eNodeB share a cluster`() {
        // ECI 256 and 511 both shift to eNodeB 1. ECI 512 is eNodeB 2.
        assertThat(noFixes.clusterOf(lteCell(256))).isEqualTo("lte:001-01:enb:1")
        assertThat(noFixes.clusterOf(lteCell(511))).isEqualTo("lte:001-01:enb:1")
        assertThat(noFixes.clusterOf(lteCell(512))).isEqualTo("lte:001-01:enb:2")
    }

    @Test
    fun `lte cluster ignores the tracking area code`() {
        assertThat(noFixes.clusterOf(lteCell(256, tac = 7))).isEqualTo(noFixes.clusterOf(lteCell(300, tac = 9)))
    }

    @Test
    fun `lte cells of different networks never share a cluster`() {
        assertThat(noFixes.clusterOf(lteCell(256, mnc = "01"))).isNotEqualTo(noFixes.clusterOf(lteCell(256, mnc = "001")))
    }

    @Test
    fun `lte cell id above 28 bits has no cluster`() {
        assertThat(noFixes.clusterOf(lteCell(TowerClusterer.MAX_ECI))).isNotNull()
        assertThat(noFixes.clusterOf(lteCell(TowerClusterer.MAX_ECI + 1))).isNull()
    }

    @Test
    fun `gsm and umts cells are each their own cluster`() {
        assertThat(noFixes.clusterOf(gsmCell(lac = 10, ci = 20))).isEqualTo("gsm:001-01:cell:10:20")
        assertThat(noFixes.clusterOf(gsmCell(lac = 10, ci = 21))).isEqualTo("gsm:001-01:cell:10:21")
        assertThat(noFixes.clusterOf(gsmCell(lac = 11, ci = 20))).isEqualTo("gsm:001-01:cell:11:20")
        assertThat(noFixes.clusterOf(umtsCell(lac = 10, cid = 70_000))).isEqualTo("umts:001-01:cell:10:70000")
    }

    @Test
    fun `gsm and umts values out of range have no cluster`() {
        assertThat(noFixes.clusterOf(gsmCell(lac = 0x1_0000, ci = 1))).isNull()
        assertThat(noFixes.clusterOf(gsmCell(lac = 1, ci = 0x1_0000))).isNull()
        assertThat(noFixes.clusterOf(umtsCell(lac = 1, cid = TowerClusterer.MAX_UMTS_CID + 1))).isNull()
        // The "not available" value that Android reports for a missing ID.
        assertThat(noFixes.clusterOf(gsmCell(lac = Int.MAX_VALUE, ci = 1))).isNull()
    }

    @Test
    fun `absent cell, local cell and cell without network type have no cluster`() {
        assertThat(noFixes.clusterOf(null)).isNull()
        assertThat(noFixes.clusterOf(localCell(arfcn = 100, pci = 5))).isNull()
        assertThat(noFixes.clusterOf(CellKey(net_type = NetType.NET_TYPE_UNSPECIFIED, mcc = "001", mnc = "01", cell_id = 1))).isNull()
        assertThat(noFixes.clusterOf(CellKey(net_type = NetType.NET_TYPE_LTE, mcc = "1", mnc = "01", cell_id = 1))).isNull()
    }

    @Test
    fun `satellite cells have no cluster`() {
        val ntn = CellKey(net_type = NetType.NET_TYPE_NTN_NR, mcc = "001", mnc = "01", cell_id = 1, ntn = true)
        assertThat(noFixes.clusterOf(ntn)).isNull()
    }

    @Test
    fun `nr cell without fixes is its own cluster`() {
        assertThat(noFixes.clusterOf(nrCell(1000))).isEqualTo("nr:001-01:cell:1000")
        assertThat(noFixes.clusterOf(nrCell(1001))).isEqualTo("nr:001-01:cell:1001")
    }

    @Test
    fun `nr cells with fixes within 50 m share a site`() {
        val source = MapFixSource(
            mapOf(
                nrKey(2000) to listOf(fixNorth(0.0), fixNorth(10.0)),
                nrKey(2001) to listOf(fixNorth(30.0)),
            ),
        )
        val clusterer = TowerClusterer(source)
        val first = clusterer.clusterOf(nrCell(2000))
        assertThat(first).isEqualTo("nr:001-01:site:2000")
        assertThat(clusterer.clusterOf(nrCell(2001))).isEqualTo(first)
        assertThat(clusterer.stats().nrSites).isEqualTo(1)
        assertThat(clusterer.stats().nrCellsWithSite).isEqualTo(2)
    }

    @Test
    fun `nr cells with fixes more than 50 m apart do not share a site`() {
        val source = MapFixSource(
            mapOf(
                nrKey(3000) to listOf(fixNorth(0.0)),
                nrKey(3001) to listOf(fixNorth(60.0)),
            ),
        )
        val clusterer = TowerClusterer(source)
        assertThat(clusterer.clusterOf(nrCell(3000))).isEqualTo("nr:001-01:site:3000")
        assertThat(clusterer.clusterOf(nrCell(3001))).isEqualTo("nr:001-01:site:3001")
    }

    @Test
    fun `every fix pair must lie within 50 m, not only one pair`() {
        // One fix of 4001 is close to 4000, the other is 80 m away.
        val source = MapFixSource(
            mapOf(
                nrKey(4000) to listOf(fixNorth(0.0)),
                nrKey(4001) to listOf(fixNorth(5.0), fixNorth(80.0)),
            ),
        )
        val clusterer = TowerClusterer(source)
        assertThat(clusterer.clusterOf(nrCell(4000))).isEqualTo("nr:001-01:site:4000")
        assertThat(clusterer.clusterOf(nrCell(4001))).isEqualTo("nr:001-01:site:4001")
    }

    @Test
    fun `nr cells of different networks never share a site`() {
        val source = MapFixSource(
            mapOf(
                nrKey(5000, "01") to listOf(fixNorth(0.0)),
                nrKey(5001, "02") to listOf(fixNorth(1.0)),
            ),
        )
        val clusterer = TowerClusterer(source)
        assertThat(clusterer.clusterOf(nrCell(5000, "01"))).isEqualTo("nr:001-01:site:5000")
        assertThat(clusterer.clusterOf(nrCell(5001, "02"))).isEqualTo("nr:001-02:site:5001")
    }

    @Test
    fun `fixes with unknown or poor accuracy or bad coordinates are not used`() {
        val source = MapFixSource(
            mapOf(
                nrKey(6000) to listOf(fixNorth(0.0, accuracyM = null)),
                nrKey(6001) to listOf(fixNorth(0.0, accuracyM = 51.0)),
                nrKey(6002) to listOf(PositionFix(Double.NaN, 0.0, 5.0)),
                nrKey(6003) to listOf(PositionFix(91.0, 0.0, 5.0)),
                nrKey(6004) to listOf(PositionFix(0.0, 181.0, 5.0)),
                nrKey(6005) to listOf(fixNorth(0.0, accuracyM = Double.POSITIVE_INFINITY)),
                nrKey(6006) to listOf(fixNorth(0.0, accuracyM = -1.0)),
            ),
        )
        val clusterer = TowerClusterer(source)
        for (nci in 6000L..6006L) {
            assertThat(clusterer.clusterOf(nrCell(nci))).isEqualTo("nr:001-01:cell:$nci")
        }
        assertThat(clusterer.stats().nrSites).isEqualTo(0)
    }

    @Test
    fun `a failing fix lookup gives the cell its own cluster and is counted`() {
        val clusterer = TowerClusterer(ServingFixSource { throw IllegalStateException("store closed") })
        assertThat(clusterer.clusterOf(nrCell(7000))).isEqualTo("nr:001-01:cell:7000")
        assertThat(clusterer.stats().fixLookupFailures).isEqualTo(1)
    }

    @Test
    fun `the fix lookup runs without the clusterer lock`() {
        var otherThreadFinished = false
        lateinit var clusterer: TowerClusterer
        val source = ServingFixSource {
            val other = thread { clusterer.stats() }
            other.join(5_000)
            otherThreadFinished = !other.isAlive
            listOf(fixNorth(0.0))
        }
        clusterer = TowerClusterer(source)
        assertThat(clusterer.clusterOf(nrCell(7100))).isEqualTo("nr:001-01:site:7100")
        assertThat(otherThreadFinished).isTrue()
    }

    @Test
    fun `a site stays with its cell and is not looked up again`() {
        val source = MapFixSource(mapOf(nrKey(8000) to listOf(fixNorth(0.0))))
        val clusterer = TowerClusterer(source)
        val first = clusterer.clusterOf(nrCell(8000))
        repeat(5) { assertThat(clusterer.clusterOf(nrCell(8000))).isEqualTo(first) }
        assertThat(source.calls).isEqualTo(1)
    }

    @Test
    fun `a cell without fixes gets a site once fixes exist`() {
        val fixes = HashMap<String, List<PositionFix>>()
        val clusterer = TowerClusterer(ServingFixSource { key -> fixes[key].orEmpty() })
        assertThat(clusterer.clusterOf(nrCell(8100))).isEqualTo("nr:001-01:cell:8100")
        fixes[nrKey(8100)] = listOf(fixNorth(0.0))
        assertThat(clusterer.clusterOf(nrCell(8100))).isEqualTo("nr:001-01:site:8100")
    }

    @Test
    fun `the cell limit evicts the oldest assignment and counts it`() {
        val source = MapFixSource(
            mapOf(
                nrKey(9000) to listOf(fixNorth(0.0)),
                nrKey(9001) to listOf(fixNorth(1_000.0)),
                nrKey(9002) to listOf(fixNorth(2_000.0)),
            ),
        )
        val clusterer = TowerClusterer(source, ClusterConfig(maxNrCells = 2))
        clusterer.clusterOf(nrCell(9000))
        clusterer.clusterOf(nrCell(9001))
        clusterer.clusterOf(nrCell(9002))
        val stats = clusterer.stats()
        assertThat(stats.evictedNrCells).isEqualTo(1)
        assertThat(stats.nrCellsWithSite).isEqualTo(2)
        assertThat(stats.nrSites).isEqualTo(2)
    }

    @Test
    fun `a full site sends the next close cell to a new site`() {
        val source = MapFixSource(
            mapOf(
                nrKey(9100) to listOf(fixNorth(0.0)),
                nrKey(9101) to listOf(fixNorth(1.0)),
                nrKey(9102) to listOf(fixNorth(2.0)),
            ),
        )
        val clusterer = TowerClusterer(source, ClusterConfig(maxCellsPerSite = 2))
        assertThat(clusterer.clusterOf(nrCell(9100))).isEqualTo("nr:001-01:site:9100")
        assertThat(clusterer.clusterOf(nrCell(9101))).isEqualTo("nr:001-01:site:9100")
        assertThat(clusterer.clusterOf(nrCell(9102))).isEqualTo("nr:001-01:site:9102")
    }

    @Test
    fun `the same calls in the same order give the same keys`() {
        val fixes = mapOf(
            nrKey(1) to listOf(fixNorth(0.0)),
            nrKey(2) to listOf(fixNorth(20.0)),
            nrKey(3) to listOf(fixNorth(45.0)),
            nrKey(4) to listOf(fixNorth(200.0)),
        )
        fun run(): List<String?> {
            val clusterer = TowerClusterer(MapFixSource(fixes))
            return listOf(3L, 1L, 4L, 2L, 3L).map { clusterer.clusterOf(nrCell(it)) }
        }
        assertThat(run()).isEqualTo(run())
        assertThat(run()).containsExactly(
            "nr:001-01:site:3",
            "nr:001-01:site:3",
            "nr:001-01:site:4",
            "nr:001-01:site:3",
            "nr:001-01:site:3",
        ).inOrder()
    }

    @Test
    fun `distance is about 111 m per thousandth of a degree of latitude`() {
        val d = TowerClusterer.distanceM(PositionFix(0.0, 0.0, 1.0), PositionFix(0.001, 0.0, 1.0))
        assertThat(d).isWithin(0.5).of(111.2)
    }

    @Test
    fun `config rejects bad limits`() {
        assertFailsWith<IllegalArgumentException> { ClusterConfig(siteRadiusM = 0.0) }
        assertFailsWith<IllegalArgumentException> { ClusterConfig(siteRadiusM = Double.NaN) }
        assertFailsWith<IllegalArgumentException> { ClusterConfig(maxNrCells = 0) }
        assertFailsWith<IllegalArgumentException> { ClusterConfig(maxCellsPerSite = 0) }
        assertFailsWith<IllegalArgumentException> { ClusterConfig(maxFixesPerCell = 0) }
    }
}
