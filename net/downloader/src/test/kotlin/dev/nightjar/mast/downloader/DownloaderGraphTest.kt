package dev.nightjar.mast.downloader

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import androidx.work.Configuration
import androidx.work.WorkManager
import androidx.work.testing.SynchronousExecutor
import androidx.work.testing.WorkManagerTestInitHelper
import dev.nightjar.mast.downloader.leak.DeviceIdentifierValues
import dev.nightjar.mast.downloader.leak.DeviceIdentifiers
import dev.nightjar.mast.downloader.model.AllowList
import dev.nightjar.mast.downloader.model.JobKind
import dev.nightjar.mast.downloader.tiles.auto.work.AutoMapScheduler
import dev.nightjar.mast.downloader.tiles.auto.work.AutoMapWorker
import dev.nightjar.mast.downloader.tiles.auto.work.MapPlanResult
import dev.nightjar.mast.store.api.LocationFixRow
import dev.nightjar.mast.store.api.fake.FakeCellDao
import dev.nightjar.mast.store.api.fake.FakeDataPackDao
import dev.nightjar.mast.store.api.fake.FakeDownloadLogDao
import dev.nightjar.mast.store.api.fake.FakeLocationDao
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.io.File
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

@RunWith(RobolectricTestRunner::class)
class DownloaderGraphTest {

    private val context: Context = ApplicationProvider.getApplicationContext()
    private val locations = FakeLocationDao()
    private val packs = FakeDataPackDao()
    private var allowListReads = 0

    private val graph = DownloaderGraph(
        context = context,
        cells = FakeCellDao(),
        locations = locations,
        packs = packs,
        logs = FakeDownloadLogDao(),
        identifiers = object : DeviceIdentifiers {
            override suspend fun current(): DeviceIdentifierValues = DeviceIdentifierValues.NONE
        },
        allowListText = {
            allowListReads++
            File("src/main/assets/allowlist.json").readText()
        },
    )

    @Before
    fun setUp() {
        WorkManagerTestInitHelper.initializeTestWorkManager(
            context,
            Configuration.Builder().setExecutor(SynchronousExecutor()).build(),
        )
    }

    @Test
    fun theGraphAndItsWorkerFactoryBuildNothingUntilUsed() {
        graph.workerFactory
        graph.running
        assertEquals(0, allowListReads, "No allow-list, client or store access before a worker or the map asks")
        assertEquals(setOf(AutoMapWorker::class.java.name), DownloaderGraph.WORKER_CLASS_NAMES)
    }

    @Test
    fun aStoredFixInANewPlacePlansTheCircleAndQueuesTheAutomaticWork() = runTest {
        graph.start(backgroundScope)
        runCurrent()

        locations.insertFixes(
            listOf(
                LocationFixRow(tsMs = 1_000L, lat = 12.9, lon = 40.5, accM = 25.0, provider = "gps", moving = false),
            ),
        )
        runCurrent()

        // The plan runs on a real IO thread, so it comes after the read and not at once in virtual time.
        val boxes = withContext(Dispatchers.Default) {
            withTimeout(SETTINGS_READ_TIMEOUT_MS) { packs.observeBoxes().first { it.isNotEmpty() } }
        }
        assertEquals(1, boxes.size, "One automatic circle is planned near the equator")
        assertEquals(0..14, boxes.single().zmin..boxes.single().zmax)
        val work = WorkManager.getInstance(context).getWorkInfosForUniqueWork(AutoMapScheduler.UNIQUE_NAME).get()
        assertFalse(work.isEmpty(), "The automatic map work is queued")
    }

    @Test
    fun theMapInputPlansTheCircleOfAMockPositionThatTheRecorderNeverStored() = runTest {
        // The recorder keeps no mock fix, so the store is empty. The map screen still has the position.
        val result = graph.planAroundMapFix(lat = 12.9, lon = 40.5, accuracyMetres = null)

        assertEquals(MapPlanResult.Queued, result)
        assertEquals(1, packs.observeBoxes().first().size)
        assertTrue(locations.observeLatestFix().first() == null, "The map input stores no fix")
        assertEquals(MapPlanResult.Covered, graph.planAroundMapFix(lat = 12.91, lon = 40.5, accuracyMetres = 5.0))
    }

    @Test
    fun theMapInputPlansTheTilesOfTheAreaOnScreenOncePerEvent() = runTest {
        val first = graph.planVisibleMapArea(south = 40.0, west = 8.0, north = 40.05, east = 8.05, zoom = 12)
        val again = graph.planVisibleMapArea(south = 40.0, west = 8.0, north = 40.05, east = 8.05, zoom = 12)

        assertEquals(MapPlanResult.Queued, first)
        assertEquals(MapPlanResult.Covered, again)
        assertEquals(1, packs.observeBoxes().first().size)
    }

    @Test
    fun aFixWithoutAnAccuracyIsIgnored() = runTest {
        graph.start(backgroundScope)
        runCurrent()

        locations.insertFixes(
            listOf(LocationFixRow(tsMs = 1_000L, lat = 30.9, lon = 40.5, provider = "passive", moving = false)),
        )
        runCurrent()

        assertTrue(packs.observeBoxes().first().isEmpty(), "A fix of unknown accuracy plans no box")
    }

    @Test
    fun withNoAllowedTileHostNoBoxIsPlannedAndTheReasonIsLoggedOnce() = runTest {
        val placeholderPacks = FakeDataPackDao()
        val placeholderLocations = FakeLocationDao()
        val lines = mutableListOf<String>()
        val placeholder = DownloaderGraph(
            context = context,
            cells = FakeCellDao(),
            locations = placeholderLocations,
            packs = placeholderPacks,
            logs = FakeDownloadLogDao(),
            identifiers = object : DeviceIdentifiers {
                override suspend fun current(): DeviceIdentifierValues = DeviceIdentifierValues.NONE
            },
            allowListText = {
                File("src/main/assets/allowlist.json").readText()
                    .replace("tiles.openfreemap.org", "tiles.nightjar-data.invalid")
            },
            log = { lines += it },
        )
        placeholder.start(backgroundScope)
        runCurrent()

        placeholderLocations.insertFixes(
            listOf(LocationFixRow(tsMs = 1_000L, lat = 30.9, lon = 40.5, accM = 25.0, provider = "gps", moving = false)),
        )
        runCurrent()
        placeholderLocations.insertFixes(
            listOf(LocationFixRow(tsMs = 2_000L, lat = 12.9, lon = 77.5, accM = 25.0, provider = "gps", moving = false)),
        )
        runCurrent()

        assertTrue(placeholderPacks.observeBoxes().first().isEmpty(), "No box is planned without a tile host")
        assertEquals(listOf(DownloaderGraph.NO_TILE_HOST_REASON), lines, "The reason is logged once")
    }

    @Test
    fun withNoAllowedTileHostTheMapInputPlansNothingAndSaysSo() = runTest {
        val placeholderPacks = FakeDataPackDao()
        val placeholder = DownloaderGraph(
            context = context,
            cells = FakeCellDao(),
            locations = FakeLocationDao(),
            packs = placeholderPacks,
            logs = FakeDownloadLogDao(),
            identifiers = object : DeviceIdentifiers {
                override suspend fun current(): DeviceIdentifierValues = DeviceIdentifierValues.NONE
            },
            allowListText = {
                File("src/main/assets/allowlist.json").readText()
                    .replace("tiles.openfreemap.org", "tiles.nightjar-data.invalid")
            },
        )

        assertEquals(MapPlanResult.HostNotSet, placeholder.planAroundMapFix(12.9, 40.5, null))
        assertEquals(MapPlanResult.HostNotSet, placeholder.planVisibleMapArea(40.0, 8.0, 40.05, 8.05, 12))
        assertTrue(placeholderPacks.observeBoxes().first().isEmpty())
    }

    @Test
    fun aMapBatchHoldsTheTileHostOfTheAllowListOnTheGrants() {
        val allowList = requireNotNull(AllowList.parse(File("src/main/assets/allowlist.json").readText()))
        val expected = requireNotNull(allowList.hostFor(JobKind.TileBox)).host.trim().trimEnd('.').lowercase()

        assertEquals(setOf(expected), DownloaderGraph.batchHosts(allowList, JobKind.TileBox))
    }

    private companion object {
        const val SETTINGS_READ_TIMEOUT_MS: Long = 10_000L
    }
}
