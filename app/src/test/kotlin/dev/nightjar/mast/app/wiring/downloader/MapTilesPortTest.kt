package dev.nightjar.mast.app.wiring.downloader

import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.downloader.tiles.auto.work.MapPlanResult
import dev.nightjar.mast.ui.map.basemap.MapTilesPlan
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import org.junit.Test

class MapTilesPortTest {

    private class FakePlanner(var answer: MapPlanResult = MapPlanResult.Queued) : MapTilePlanner {
        val running = MutableStateFlow(false)
        override val downloading: Flow<Boolean> = running
        val noSource = MutableStateFlow(false)
        override val sourceUnavailable: Flow<Boolean> = noSource
        val fixes = mutableListOf<Triple<Double, Double, Double?>>()
        val areas = mutableListOf<List<Number>>()

        override suspend fun aroundFix(lat: Double, lon: Double, accuracyMetres: Double?): MapPlanResult {
            fixes += Triple(lat, lon, accuracyMetres)
            return answer
        }

        override suspend fun visibleArea(south: Double, west: Double, north: Double, east: Double, zoom: Int): MapPlanResult {
            areas += listOf(south, west, north, east, zoom)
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
    fun theAreaOnScreenReachesThePlanner() = runTest {
        val planner = FakePlanner(MapPlanResult.Covered)
        val port = DownloaderMapTilesPort(planner, io = kotlinx.coroutines.Dispatchers.Unconfined)

        val result = port.planVisibleArea(1.0, 2.0, 3.0, 4.0, 12)

        assertThat(result).isEqualTo(MapTilesPlan.COVERED)
        assertThat(planner.areas.single()).containsExactly(1.0, 2.0, 3.0, 4.0, 12).inOrder()
    }

    @Test
    fun everyDownloaderAnswerHasAMapAnswer() {
        assertThat(planOf(MapPlanResult.Queued)).isEqualTo(MapTilesPlan.QUEUED)
        assertThat(planOf(MapPlanResult.Covered)).isEqualTo(MapTilesPlan.COVERED)
        assertThat(planOf(MapPlanResult.Ignored)).isEqualTo(MapTilesPlan.IGNORED)
        assertThat(planOf(MapPlanResult.HostNotSet)).isEqualTo(MapTilesPlan.HOST_NOT_SET)
    }

    @Test
    fun theDownloadingFlagComesFromThePlanner() = runTest {
        val planner = FakePlanner()
        val port = DownloaderMapTilesPort(planner)

        planner.running.value = true

        assertThat(port.downloading.first()).isTrue()
    }
}
