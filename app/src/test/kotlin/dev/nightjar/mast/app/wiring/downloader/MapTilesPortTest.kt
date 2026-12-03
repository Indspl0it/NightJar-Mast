package dev.nightjar.mast.app.wiring.downloader

import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.downloader.regions.RegionPlanResult
import dev.nightjar.mast.ui.map.basemap.MapTilesPlan
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import org.junit.Test

class MapTilesPortTest {

    private class FakePlanner(var answer: RegionPlanResult = RegionPlanResult.Queued) : MapTilePlanner {
        val running = MutableStateFlow(false)
        override val downloading: Flow<Boolean> = running
        val noSource = MutableStateFlow(false)
        override val sourceUnavailable: Flow<Boolean> = noSource
        val failed = MutableStateFlow(false)
        override val fileFailed: Flow<Boolean> = failed
        val fixes = mutableListOf<Triple<Double, Double, Double?>>()

        override suspend fun aroundFix(lat: Double, lon: Double, accuracyMetres: Double?): RegionPlanResult {
            fixes += Triple(lat, lon, accuracyMetres)
            return answer
        }
    }

    @Test
    fun aMockPositionWithNoAccuracyReachesThePlanner() = runTest {
        val planner = FakePlanner()
        val port = DownloaderMapTilesPort(planner, io = kotlinx.coroutines.Dispatchers.Unconfined)

        val result = port.planAroundFix(latitude = -33.9, longitude = 151.2, accuracyMetres = null)

        assertThat(result).isEqualTo(MapTilesPlan.QUEUED)
        assertThat(planner.fixes).containsExactly(Triple(-33.9, 151.2, null))
    }

    @Test
    fun theSourceUnavailableStateReachesTheMap() = runTest {
        val planner = FakePlanner()
        val port = DownloaderMapTilesPort(planner)

        assertThat(port.sourceUnavailable.first()).isFalse()
        planner.noSource.value = true
        assertThat(port.sourceUnavailable.first()).isTrue()
    }

    @Test
    fun theFailedFileStateReachesTheMap() = runTest {
        val planner = FakePlanner()
        val port = DownloaderMapTilesPort(planner)

        assertThat(port.fileFailed.first()).isFalse()
        planner.failed.value = true
        assertThat(port.fileFailed.first()).isTrue()
    }

    @Test
    fun everyDownloaderAnswerHasAMapAnswer() {
        assertThat(planOf(RegionPlanResult.Queued)).isEqualTo(MapTilesPlan.QUEUED)
        assertThat(planOf(RegionPlanResult.Covered)).isEqualTo(MapTilesPlan.COVERED)
        assertThat(planOf(RegionPlanResult.Ignored)).isEqualTo(MapTilesPlan.IGNORED)
        assertThat(planOf(RegionPlanResult.HostNotSet)).isEqualTo(MapTilesPlan.HOST_NOT_SET)
        assertThat(planOf(RegionPlanResult.NoRegion)).isEqualTo(MapTilesPlan.NO_REGION)
        assertThat(planOf(RegionPlanResult.FailedCheck)).isEqualTo(MapTilesPlan.FAILED_CHECK)
        assertThat(RegionPlanResult.entries.map(::planOf)).hasSize(RegionPlanResult.entries.size)
    }

    @Test
    fun theDownloadingFlagComesFromThePlanner() = runTest {
        val planner = FakePlanner()
        val port = DownloaderMapTilesPort(planner)

        planner.running.value = true

        assertThat(port.downloading.first()).isTrue()
    }

    @Test
    fun aRegionFileGetsAStableNumberAboveEveryOldBoxNumber() {
        val a = RegionAreaIds.of("in-karnataka")
        assertThat(RegionAreaIds.of("in-karnataka")).isEqualTo(a)
        assertThat(RegionAreaIds.of("in-kerala")).isNotEqualTo(a)
        assertThat(a).isAtLeast(1L shl 40)
        assertThat(a).isLessThan(1L shl 47)
    }
}
