package dev.nightjar.mast.app.wiring.downloader

import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.core.api.read.MapDataStatus
import dev.nightjar.mast.downloader.regions.RegionStatus
import dev.nightjar.mast.store.api.MapRegionRow
import org.junit.Test

class DownloaderMapDataStatusFeedTest {

    private fun row(id: String, state: String) = MapRegionRow(
        id = id, build = "1", name = id, country = "XX", west = 0.0, south = 0.0, east = 1.0, north = 1.0,
        bytes = 1_000L, sha256 = "0".repeat(64), state = state, createdMs = 1L, fileName = "1.pmtiles",
    )

    private val complete = listOf(row("aa", MapRegionRow.STATE_COMPLETE))
    private val pending = listOf(row("aa", MapRegionRow.STATE_PENDING))

    @Test
    fun aRunningDownloadNamesItsRegionWithItsProgress() {
        val status = RegionStatus.Downloading("aa", "Aa Region", doneBytes = 250L, totalBytes = 1_000L)
        assertThat(mapDataStatusOf(status, pending, "aa", false, true))
            .isEqualTo(MapDataStatus.Downloading("Aa Region", 25))
    }

    @Test
    fun aBlankRegionNameFallsBackToTheRegionId() {
        val status = RegionStatus.Downloading("aa", " ", doneBytes = 0L, totalBytes = 0L)
        assertThat(mapDataStatusOf(status, pending, "aa", false, true))
            .isEqualTo(MapDataStatus.Downloading("aa", 0))
    }

    @Test
    fun progressStaysInZeroToOneHundred() {
        assertThat(percentOf(5L, 0L)).isEqualTo(0)
        assertThat(percentOf(-5L, 100L)).isEqualTo(0)
        assertThat(percentOf(500L, 100L)).isEqualTo(100)
        assertThat(percentOf(8_000_000_000L, 8_000_000_000L)).isEqualTo(100)
    }

    @Test
    fun storageNeedAndTheSizeLimitBothReportStorage() {
        assertThat(mapDataStatusOf(RegionStatus.NeedsStorage(5_000L), pending, "aa", false, true))
            .isEqualTo(MapDataStatus.NeedsStorage(5_000L))
        assertThat(mapDataStatusOf(RegionStatus.OverLimit(7_000L), pending, "aa", false, true))
            .isEqualTo(MapDataStatus.NeedsStorage(7_000L))
    }

    @Test
    fun aListThatFailedItsChecksIsUnavailableOnlyWhenThePhoneHoldsNoData() {
        assertThat(mapDataStatusOf(RegionStatus.Unavailable, emptyList(), null, false, true))
            .isEqualTo(MapDataStatus.Unavailable)
        assertThat(mapDataStatusOf(RegionStatus.Unavailable, complete, "aa", false, true)).isEqualTo(MapDataStatus.Ready)
        assertThat(mapDataStatusOf(RegionStatus.Unavailable, emptyList(), null, true, true)).isEqualTo(MapDataStatus.Ready)
    }

    @Test
    fun waitingWorkIsNotDownloadedAndTheConnectionDecidesTheLine() {
        assertThat(mapDataStatusOf(RegionStatus.Waiting, pending, "aa", false, false))
            .isEqualTo(MapDataStatus.NotDownloaded(false))
        assertThat(mapDataStatusOf(RegionStatus.Waiting, pending, "aa", false, true))
            .isEqualTo(MapDataStatus.NotDownloaded(true))
        // A complete current region stays ready while another file waits.
        assertThat(mapDataStatusOf(RegionStatus.Waiting, complete, "aa", false, false)).isEqualTo(MapDataStatus.Ready)
    }

    @Test
    fun withNoWorkTheDataIsReadyWhenTheCurrentRegionIsComplete() {
        assertThat(mapDataStatusOf(RegionStatus.Idle, complete, "aa", false, true)).isEqualTo(MapDataStatus.Ready)
        assertThat(mapDataStatusOf(RegionStatus.Idle, pending, "aa", false, true))
            .isEqualTo(MapDataStatus.NotDownloaded(true))
        assertThat(mapDataStatusOf(RegionStatus.Idle, complete, "bb", false, true))
            .isEqualTo(MapDataStatus.NotDownloaded(true))
    }

    @Test
    fun withNoCurrentRegionAnyDataOnThePhoneIsReady() {
        assertThat(mapDataStatusOf(RegionStatus.Idle, complete, null, false, true)).isEqualTo(MapDataStatus.Ready)
        assertThat(mapDataStatusOf(RegionStatus.Idle, emptyList(), null, true, true)).isEqualTo(MapDataStatus.Ready)
        assertThat(mapDataStatusOf(RegionStatus.Idle, emptyList(), null, false, false))
            .isEqualTo(MapDataStatus.NotDownloaded(false))
    }
}
