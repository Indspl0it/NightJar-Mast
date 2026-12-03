package dev.nightjar.mast.downloader.leak

import dev.nightjar.mast.downloader.audit.testAllowList
import dev.nightjar.mast.downloader.model.RegionFileJob
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull

class RegionPathCheckTest {

    private val check = RegionPathCheck(testAllowList)
    private val host = "tiles.nightjar-data.invalid"

    private fun jobs(region: String, build: String) =
        ActiveJobs(regionFiles = listOf(requireNotNull(RegionFileJob.of(region, build))))

    @Test
    fun aRequestForTheActiveRegionAndBuildIsActiveAndNamesItsNumbers() {
        val result = check.check(host, "/v1/regions/in-karnataka/20261201.pmtiles", jobs("in-karnataka", "20261201"))

        val active = assertIs<RegionPathCheck.Result.Active>(result)
        assertNotNull(active.allowedTokens)
        assertEquals(true, active.allowedTokens.isNotEmpty())
    }

    @Test
    fun anotherRegionOrAnotherBuildIsNotActive() {
        val running = jobs("aa", "20261201")
        assertEquals(RegionPathCheck.Result.NotActive, check.check(host, "/v1/regions/bb/20261201.pmtiles", running))
        assertEquals(RegionPathCheck.Result.NotActive, check.check(host, "/v1/regions/aa/20261202.pmtiles", running))
        assertEquals(RegionPathCheck.Result.NotActive, check.check(host, "/v1/regions/aa/20261201.pmtiles", ActiveJobs.NONE))
    }

    @Test
    fun aPathThatHasNoRegionTemplateOrAnotherHostIsNotARegionFileRequest() {
        val running = jobs("aa", "20261201")
        assertEquals(RegionPathCheck.Result.NotRegionFile, check.check(host, "/v1/manifest.json", running))
        assertEquals(RegionPathCheck.Result.NotRegionFile, check.check(host, "/v1/regions/aa/20261201.zip", running))
        assertEquals(RegionPathCheck.Result.NotRegionFile, check.check("other.invalid", "/v1/regions/aa/20261201.pmtiles", running))
    }

    @Test
    fun aTileShapedPathOfAnOldVersionIsNeverActive() {
        // The old tile paths do not name a region, so no region file job can make them active.
        assertEquals(RegionPathCheck.Result.NotActive, check.check(host, "/tiles/12/2100/1400.pbf", jobs("aa", "20261201")))
    }

    @Test
    fun theHostIsComparedWithoutCase() {
        val running = jobs("aa", "20261201")
        assertIs<RegionPathCheck.Result.Active>(check.check(host.uppercase(), "/v1/regions/aa/20261201.pmtiles", running))
    }
}
