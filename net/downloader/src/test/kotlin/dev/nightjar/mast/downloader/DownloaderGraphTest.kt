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
import dev.nightjar.mast.downloader.regions.RegionMapScheduler
import dev.nightjar.mast.downloader.regions.RegionMapWorker
import dev.nightjar.mast.downloader.regions.RegionPlanResult
import dev.nightjar.mast.store.api.LocationFixRow
import dev.nightjar.mast.store.api.fake.FakeCellDao
import dev.nightjar.mast.store.api.fake.FakeDataPackDao
import dev.nightjar.mast.store.api.fake.FakeDownloadLogDao
import dev.nightjar.mast.store.api.fake.FakeLocationDao
import dev.nightjar.mast.store.api.fake.FakeMapRegionDao
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.io.File
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

@RunWith(RobolectricTestRunner::class)
class DownloaderGraphTest {

    private val context: Context = ApplicationProvider.getApplicationContext()
    private val locations = FakeLocationDao()
    private var allowListReads = 0

    private fun graph(allowList: () -> String): DownloaderGraph = DownloaderGraph(
        context = context,
        cells = FakeCellDao(),
        locations = locations,
        packs = FakeDataPackDao(),
        regions = FakeMapRegionDao(),
        logs = FakeDownloadLogDao(),
        identifiers = object : DeviceIdentifiers {
            override suspend fun current(): DeviceIdentifierValues = DeviceIdentifierValues.NONE
        },
        allowListText = {
            allowListReads++
            allowList()
        },
        manifestKeyText = { File("src/main/assets/regions/manifest_key.txt").readText() },
    )

    /** The shipped allow-list names a placeholder host, so nothing downloads. */
    private fun shippedGraph() = graph { File("src/main/assets/allowlist.json").readText() }

    /** The shipped allow-list with a real host, as the owner sets it. */
    private fun configuredGraph() = graph {
        File("src/main/assets/allowlist.json").readText().replace("regions.nightjar-mast.invalid", "regions.nightjar-data.test")
    }

    @Before
    fun setUp() {
        WorkManagerTestInitHelper.initializeTestWorkManager(
            context,
            Configuration.Builder().setExecutor(SynchronousExecutor()).build(),
        )
    }

    private fun queuedWork() =
        WorkManager.getInstance(context).getWorkInfosForUniqueWork(RegionMapScheduler.UNIQUE_NAME).get()

    @Test
    fun theGraphAndItsWorkerFactoryBuildNothingUntilUsed() {
        val graph = shippedGraph()
        graph.workerFactory
        graph.running
        assertEquals(0, allowListReads, "No allow-list, client or store access before a worker or the map asks")
        assertEquals(setOf(RegionMapWorker::class.java.name), DownloaderGraph.WORKER_CLASS_NAMES)
    }

    @Test
    fun theShippedPlaceholderHostMeansNoRegionHostIsSet() {
        val graph = shippedGraph()
        assertFalse(graph.mapRegionsConfigured)
        assertTrue(configuredGraph().mapRegionsConfigured)
    }

    @Test
    fun withoutARegionHostTheMapInputPlansNothingAndQueuesNothing() = runTest {
        val graph = shippedGraph()
        assertEquals(RegionPlanResult.HostNotSet, graph.planAroundMapFix(lat = 12.9, lon = 77.6, accuracyMetres = null))
        assertTrue(queuedWork().isEmpty(), "No work without a host: it could only fail")
    }

    @Test
    fun theMapInputQueuesTheManifestFetchForAPositionThatTheRecorderNeverStored() = runTest {
        // The recorder keeps no mock fix, so the store is empty. The map screen still has the position.
        val graph = configuredGraph()
        val result = graph.planAroundMapFix(lat = 12.9, lon = 77.6, accuracyMetres = 10.0)

        assertEquals(RegionPlanResult.Queued, result)
        assertFalse(queuedWork().isEmpty(), "The region work is queued")
        assertNull(locations.observeLatestFix().first(), "The map input stores no fix")
    }

    @Test
    fun aMapPositionWithNoAccuracyIsIgnoredLikeAStoredFixWithNone() = runTest {
        val graph = configuredGraph()

        assertEquals(RegionPlanResult.Ignored, graph.planAroundMapFix(lat = 12.9, lon = 77.6, accuracyMetres = null))
        assertTrue(queuedWork().isEmpty(), "An unknown accuracy names no region and queues nothing")
    }

    @Test
    fun theAppStartQueuesTheRegionWorkOnceAndAStoredFixDoesNotQueueItTwice() = runTest {
        val graph = configuredGraph()
        graph.start(backgroundScope)
        runCurrent()
        assertEquals(1, queuedWork().size)

        locations.insertFixes(
            listOf(
                LocationFixRow(tsMs = 1_000L, lat = 12.9, lon = 77.6, accM = 25.0, provider = "gps", moving = false),
            ),
        )
        runCurrent()

        assertEquals(1, queuedWork().size, "One unique work: a second request keeps the first")
    }

    @Test
    fun theAppStartQueuesNothingWhileNoRegionHostIsSet() = runTest {
        val graph = shippedGraph()
        graph.start(backgroundScope)
        runCurrent()
        locations.insertFixes(
            listOf(
                LocationFixRow(tsMs = 1_000L, lat = 12.9, lon = 77.6, accM = 25.0, provider = "gps", moving = false),
            ),
        )
        runCurrent()
        assertTrue(queuedWork().isEmpty())
    }

    @Test
    fun theHostOfTheShippedAllowListIsAReservedPlaceholder() {
        val list = checkNotNull(AllowList.parse(File("src/main/assets/allowlist.json").readText()))
        val host = checkNotNull(list.hostFor(JobKind.RegionFile)).host
        assertTrue(host.endsWith(".invalid"))
        assertFalse(DownloaderGraph.regionHostSet(list))
    }
}
