package dev.nightjar.mast.downloader.regions

import dev.nightjar.mast.downloader.audit.AuditHarness
import dev.nightjar.mast.downloader.leak.RunningRegionJobs
import dev.nightjar.mast.downloader.legacy.LegacyTileBoxes
import dev.nightjar.mast.store.api.MapRegionDao
import dev.nightjar.mast.store.api.MapRegionRow
import dev.nightjar.mast.store.api.TileBoxRow
import dev.nightjar.mast.store.api.fake.FakeDataPackDao
import dev.nightjar.mast.store.api.fake.FakeMapRegionDao
import kotlinx.coroutines.runBlocking
import okhttp3.Interceptor
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.IOException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class RegionMapControllerTest {
    @get:Rule
    val folder = TemporaryFolder()

    private fun content(id: String) = ByteArray(1000) { (it + id.hashCode()).toByte() }

    private val a = TestRegion("aa", listOf(0.0, 0.0, 1.0, 1.0), content("aa"))
    private val b = TestRegion("bb", listOf(2.0, 2.0, 3.0, 3.0), content("bb"))
    private val c = TestRegion("cc", listOf(4.0, 4.0, 5.0, 5.0), content("cc"))

    private val harness = AuditHarness(allowList = regionAllowList)
    private val dao = FakeMapRegionDao()
    private val site = RegionTestSite()
    private val enqueued = AtomicInteger()
    private var tick = 1_000L
    private val files by lazy { RegionFiles(folder.newFolder("regions"), usableSpace = { Long.MAX_VALUE }) }
    private val tilesDir by lazy { folder.newFolder("tiles") }
    private val legacyDao = FakeDataPackDao()

    private fun controller(
        store: MapRegionDao = dao,
        cap: Long = RegionMapController.DEFAULT_CAP_BYTES,
        hostSet: Boolean = true,
        legacy: Boolean = false,
        host: Interceptor = site,
        running: RunningRegionJobs = RunningRegionJobs(),
    ): RegionMapController {
        val client = regionClient(harness, host)
        val urls = regionUrls(regionAllowList)
        val flush: suspend () -> Unit = { harness.log.flush() }
        return RegionMapController(
            store = store,
            files = files,
            manifests = RegionManifestFetch(client, urls, files, TestManifests.keyPair.public, flush, log = {}),
            downloads = RegionFileDownload(client, urls, store, files, running, flush, log = {}),
            enqueuer = WorkEnqueuer { enqueued.incrementAndGet() },
            legacy = if (legacy) LegacyTileBoxes(legacyDao, tilesDir) else null,
            hostSet = { hostSet },
            clock = { tick++ },
            capBytes = cap,
            isDownloading = running::isRunning,
            log = {},
        )
    }

    private fun manifestOf(regions: List<TestRegion>, build: String = "20261201") =
        TestManifests.signed(TestManifests.manifestJson(regions, build))

    /** The host holds [regions] and the manifest that lists them. */
    private fun publish(regions: List<TestRegion>, build: String = "20261201") {
        val (bytes, signature) = manifestOf(regions, build)
        site.publish(bytes, signature)
        regions.forEach { site.publish(it) }
    }

    /** The phone holds the manifest already, as after an earlier run. */
    private fun store(regions: List<TestRegion>, build: String = "20261201") {
        val (bytes, signature) = manifestOf(regions, build)
        files.manifestFile.writeBytes(bytes)
        files.signatureFile.writeBytes(signature)
    }

    private suspend fun complete(region: TestRegion, lastUsed: Long, pinned: Boolean = false) {
        files.prepare(region.id, region.build)
        files.file(region.id, region.build)!!.writeBytes(region.content)
        dao.upsert(
            pendingRow(region).copy(
                state = MapRegionRow.STATE_COMPLETE,
                doneBytes = region.bytes,
                lastUsedMs = lastUsed,
                pinned = pinned,
            ),
        )
    }

    private fun exists(region: TestRegion) = files.file(region.id, region.build)!!.isFile

    @Test
    fun aFixWithNoManifestQueuesTheRunAndTheRunFetchesTheManifestThenTheFile(): Unit = runBlocking {
        publish(listOf(a, b, c))
        val controller = controller()

        assertEquals(RegionPlanResult.Queued, controller.onFix(4.5, 4.5, 10.0))
        assertEquals(1, enqueued.get())
        assertTrue(dao.all().isEmpty())

        assertEquals(RegionRunOutcome.Done, controller.runPending())

        assertEquals(listOf("cc"), dao.all().map { it.id })
        assertEquals(MapRegionRow.STATE_COMPLETE, dao.all().single().state)
        assertTrue(exists(c))
        assertEquals(
            listOf("/v1/manifest.json", "/v1/manifest.json.sig", "/v1/regions/cc/20261201.pmtiles"),
            site.paths,
        )
        assertEquals(RegionStatus.Idle, controller.status.value)
        assertEquals("cc", controller.currentRegionId.value)
        assertEquals(3, harness.rows().size)
    }

    @Test
    fun aFixInsideARegionAddsOnePendingRowAndAnotherFixNeverResetsItsProgress(): Unit = runBlocking {
        store(listOf(a, b, c))
        val controller = controller()

        assertEquals(RegionPlanResult.Queued, controller.onFix(4.5, 4.5, 10.0))
        assertEquals(MapRegionRow.STATE_PENDING, dao.get("cc", c.build)?.state)
        dao.updateProgress("cc", c.build, 500L, "\"v1\"")

        assertEquals(RegionPlanResult.Queued, controller.onFix(4.6, 4.6, 10.0))

        val row = assertNotNull(dao.get("cc", c.build))
        assertEquals(500L, row.doneBytes)
        assertEquals("\"v1\"", row.etag)
        assertEquals(1, dao.all().size)
        assertEquals(2, enqueued.get())
        assertTrue(site.requests.isEmpty(), "an event only writes rows and queues work")
    }

    @Test
    fun aCompleteFileOfTheCurrentBuildIsCoveredAndQueuesNothing(): Unit = runBlocking {
        store(listOf(a))
        complete(a, lastUsed = 1L)
        val controller = controller()

        assertEquals(RegionPlanResult.Covered, controller.onFix(0.5, 0.5, 10.0))

        assertEquals(0, enqueued.get())
        assertTrue((dao.get("aa", a.build)?.lastUsedMs ?: 0L) > 1L)
    }

    @Test
    fun aPositionWithABadAccuracyIsIgnoredAndOneFarFromEveryRegionHasNoRegion(): Unit = runBlocking {
        store(listOf(a, b))
        val controller = controller()

        assertEquals(RegionPlanResult.Ignored, controller.onFix(0.5, 0.5, 2_500.0))
        assertEquals(RegionPlanResult.Ignored, controller.onFix(Double.NaN, 0.5, 10.0))
        assertEquals(RegionPlanResult.NoRegion, controller.onFix(-40.0, 100.0, 10.0))

        assertTrue(dao.all().isEmpty())
        assertEquals(0, enqueued.get())
    }

    @Test
    fun withoutAHostNothingIsQueuedOrRequested(): Unit = runBlocking {
        store(listOf(a))
        val controller = controller(hostSet = false)

        assertEquals(RegionPlanResult.HostNotSet, controller.onFix(0.5, 0.5, 10.0))
        assertEquals(RegionPlanResult.HostNotSet, controller.addRegion("aa"))
        controller.onAppStart()
        assertEquals(RegionRunOutcome.Done, controller.runPending())

        assertEquals(RegionStatus.Unavailable, controller.status.value)
        assertEquals(0, enqueued.get())
        assertTrue(site.requests.isEmpty())
        assertTrue(dao.all().isEmpty())
    }

    @Test
    fun aNewBuildDownloadsBesideTheOldOneAndTheOldGoesOnlyWhenTheNewIsComplete(): Unit = runBlocking {
        val newer = TestRegion("aa", a.box, content("aa-new"), build = "20261202")
        store(listOf(a))
        complete(a, lastUsed = 1L)
        publish(listOf(newer), build = "20261202")
        val controller = controller()

        assertEquals(RegionRunOutcome.Done, controller.runPending())

        assertEquals(listOf("20261202"), dao.all().map { it.build })
        assertEquals(MapRegionRow.STATE_COMPLETE, dao.all().single().state)
        assertFalse(exists(a), "the old build is deleted after the new build is complete")
        assertTrue(exists(newer))
    }

    @Test
    fun theOldBuildStaysWhileTheNewBuildFails(): Unit = runBlocking {
        val newer = TestRegion("aa", a.box, content("aa-new"), build = "20261202")
        store(listOf(a))
        complete(a, lastUsed = 1L)
        val (bytes, signature) = manifestOf(listOf(newer), "20261202")
        site.publish(bytes, signature) // the manifest is there, the file of the new build is not
        val controller = controller()

        assertEquals(RegionRunOutcome.Stopped, controller.runPending())

        assertTrue(exists(a))
        assertEquals(MapRegionRow.STATE_COMPLETE, runBlocking { dao.get("aa", a.build) }?.state)
        assertEquals(MapRegionRow.STATE_PENDING, dao.get("aa", newer.build)?.state)
    }

    private suspend fun cappedRig(pinnedA: Boolean = false, pinnedB: Boolean = false): RegionMapController {
        store(listOf(a, b, c))
        publish(listOf(a, b, c))
        complete(a, lastUsed = 10L, pinned = pinnedA)
        complete(b, lastUsed = 20L, pinned = pinnedB)
        return controller(cap = 2_500L)
    }

    @Test
    fun theSizeLimitRemovesTheLeastRecentlyShownRegionFirst(): Unit = runBlocking {
        val controller = cappedRig()
        controller.onFix(4.5, 4.5, 10.0)

        assertEquals(RegionRunOutcome.Done, controller.runPending())

        assertFalse(exists(a))
        assertNull(dao.get("aa", a.build))
        assertTrue(exists(b))
        assertTrue(exists(c))
    }

    @Test
    fun theSizeLimitNeverRemovesTheCurrentRegion(): Unit = runBlocking {
        val controller = cappedRig()
        // The position is in "aa", the oldest region. "cc" is added by the user, so "aa" stays current.
        controller.onFix(0.5, 0.5, 10.0)
        controller.addRegion("cc")

        assertEquals(RegionRunOutcome.Done, controller.runPending())

        assertTrue(exists(a))
        assertFalse(exists(b))
        assertTrue(exists(c))
    }

    @Test
    fun theSizeLimitNeverRemovesARegionTheUserAdded(): Unit = runBlocking {
        val controller = cappedRig(pinnedA = true)
        controller.addRegion("cc")

        assertEquals(RegionRunOutcome.Done, controller.runPending())

        assertTrue(exists(a), "the oldest region was added by the user")
        assertFalse(exists(b), "the newer region goes instead")
        assertTrue(exists(c))
    }

    @Test
    fun whenNothingCanGoTheDownloadWaitsAndTheStatusNamesTheSize(): Unit = runBlocking {
        val controller = cappedRig(pinnedA = true, pinnedB = true)
        controller.addRegion("cc")

        assertEquals(RegionRunOutcome.Stopped, controller.runPending())

        assertEquals(RegionStatus.OverLimit(c.bytes), controller.status.value)
        assertTrue(exists(a) && exists(b))
        assertFalse(site.paths.any { it.contains("/regions/cc/") }, "no request for a file that cannot fit")
    }

    @Test
    fun removingARegionDeletesEveryBuildItsFilesAndTheCurrentMark(): Unit = runBlocking {
        store(listOf(a))
        complete(a, lastUsed = 1L)
        val controller = controller()
        controller.onFix(0.5, 0.5, 10.0)
        assertEquals("aa", controller.currentRegionId.value)

        controller.removeRegion("aa")

        assertTrue(dao.all().isEmpty())
        assertFalse(exists(a))
        assertNull(controller.currentRegionId.value)
    }

    @Test
    fun aFailedRunStopsAndNothingRetriesIt(): Unit = runBlocking {
        val (bytes, signature) = manifestOf(listOf(c))
        site.publish(bytes, signature) // the file is missing on the host: 404
        val controller = controller()
        controller.onFix(4.5, 4.5, 10.0)
        val queued = enqueued.get()

        assertEquals(RegionRunOutcome.Stopped, controller.runPending())

        assertEquals(RegionStatus.Waiting, controller.status.value)
        assertEquals(MapRegionRow.STATE_PENDING, dao.get("cc", c.build)?.state)
        assertEquals(queued, enqueued.get(), "the controller never queues itself again")
        assertEquals(3, site.requests.size, "one try for the manifest, one for the signature, one for the file")
    }

    @Test
    fun aNetworkFailureKeepsTheStoredManifestAndTheRowsAndWaitsForTheNextEvent(): Unit = runBlocking {
        store(listOf(c))
        val controller = controller()
        controller.onFix(4.5, 4.5, 10.0)
        site.failWith = IOException("offline")

        assertEquals(RegionRunOutcome.Stopped, controller.runPending())

        assertEquals(RegionStatus.Waiting, controller.status.value)
        assertEquals(MapRegionRow.STATE_PENDING, dao.get("cc", c.build)?.state)
        assertNotNull(controller.manifest.value)
    }

    @Test
    fun theStartOfTheAppMakesRowsAndFilesAgree(): Unit = runBlocking {
        store(listOf(a, b, c))
        // A complete row with no file, a file with no row, and a partial file next to a complete row.
        dao.upsert(pendingRow(a).copy(state = MapRegionRow.STATE_COMPLETE, doneBytes = a.bytes))
        files.prepare("bb", b.build)
        files.file("bb", b.build)!!.writeBytes(b.content)
        complete(c, lastUsed = 1L)
        files.partFile("cc", c.build)!!.writeBytes(ByteArray(10))

        controller().onAppStart()

        assertNull(dao.get("aa", a.build))
        assertFalse(exists(b))
        assertTrue(exists(c))
        assertFalse(files.partFile("cc", c.build)!!.exists())
        assertEquals(1, enqueued.get())
    }

    @Test
    fun anOldBoxIsDeletedInTheSameEventInWhichACompleteRegionCoversIt(): Unit = runBlocking {
        publish(listOf(c))
        fun box(west: Double, south: Double, east: Double, north: Double) = TileBoxRow(
            west = west, south = south, east = east, north = north, zmin = 6, zmax = 14, kind = "wide",
            tileCount = 10, doneCount = 10, bytes = 100L, state = "complete", createdMs = 1L,
        )
        val inside = legacyDao.insertBox(box(4.2, 4.2, 4.8, 4.8))
        val outside = legacyDao.insertBox(box(10.0, 10.0, 11.0, 11.0))
        File(tilesDir, "box-$inside.mbtiles").writeBytes(ByteArray(10))
        File(tilesDir, "box-$outside.mbtiles").writeBytes(ByteArray(10))
        val controller = controller(legacy = true)
        controller.onFix(4.5, 4.5, 10.0)

        assertTrue(legacyDao.box(inside) != null, "the box stays until the region file is complete")
        assertEquals(RegionRunOutcome.Done, controller.runPending())

        assertNull(legacyDao.box(inside))
        assertFalse(File(tilesDir, "box-$inside.mbtiles").exists())
        assertNotNull(legacyDao.box(outside))
        assertTrue(File(tilesDir, "box-$outside.mbtiles").exists())
    }

    /** A store that holds the first read of the rows until the test lets it go, to make two events overlap. */
    private class GatedDao(
        private val inner: FakeMapRegionDao,
        private val firstReadDone: CountDownLatch,
        private val release: CountDownLatch,
    ) : MapRegionDao by inner {
        private val reads = AtomicInteger()

        override suspend fun all(): List<MapRegionRow> {
            val snapshot = inner.all()
            if (reads.incrementAndGet() == 1) {
                firstReadDone.countDown()
                check(release.await(10, TimeUnit.SECONDS)) { "the second event never finished" }
            }
            return snapshot
        }
    }

    @Test
    fun twoFixesAtTheSameTimeNeverResetTheProgressOfTheRowThatTheFirstOneIsAboutToInsert() {
        store(listOf(a, b, c))
        val firstReadDone = CountDownLatch(1)
        val release = CountDownLatch(1)
        val controller = controller(store = GatedDao(dao, firstReadDone, release))
        val failure = AtomicInteger()

        // Event one reads the rows (none yet) and stops. Event two inserts the row and saves progress.
        val one = thread {
            try {
                runBlocking { controller.onFix(4.5, 4.5, 10.0) }
            } catch (e: Throwable) {
                failure.incrementAndGet()
            }
        }
        assertTrue(firstReadDone.await(10, TimeUnit.SECONDS))
        runBlocking {
            assertEquals(RegionPlanResult.Queued, controller.onFix(4.6, 4.6, 10.0))
            dao.updateProgress("cc", c.build, 500L, "\"v1\"")
        }
        release.countDown()
        one.join(10_000)

        assertFalse(one.isAlive)
        assertEquals(0, failure.get())
        val rows = runBlocking { dao.all() }
        assertEquals(1, rows.size)
        assertEquals(500L, rows.single().doneBytes, "the late insert changes nothing when the row exists")
        assertEquals("\"v1\"", rows.single().etag)
    }

    @Test
    fun aRegionAddedWhileAFileDownloadsIsDownloadedInTheSameRun(): Unit = runBlocking {
        publish(listOf(a, b))
        store(listOf(a, b))
        lateinit var controller: RegionMapController
        val added = AtomicInteger()
        val host = Interceptor { chain ->
            // The user adds the second region while the file of the first one downloads.
            if (chain.request().url.encodedPath.contains("/aa/") && added.getAndIncrement() == 0) {
                runBlocking { controller.addRegion("bb") }
            }
            site.intercept(chain)
        }
        controller = controller(host = host)
        assertEquals(RegionPlanResult.Queued, controller.addRegion("aa"))

        assertEquals(RegionRunOutcome.Done, controller.runPending())

        assertEquals(setOf("aa", "bb"), dao.all().map { it.id }.toSet())
        assertTrue(dao.all().all { it.state == MapRegionRow.STATE_COMPLETE }, "both rows are complete after one run")
        assertTrue(exists(a))
        assertTrue(exists(b))
        assertEquals(RegionStatus.Idle, controller.status.value)
    }

    @Test
    fun anAppStartBetweenTheMoveOfTheFileAndTheCompleteRowLeavesTheFileAlone() {
        publish(listOf(a))
        store(listOf(a))
        val committed = CountDownLatch(1)
        val release = CountDownLatch(1)
        // Holds the download after files.commit and before the row is complete.
        val holding = object : MapRegionDao by dao {
            override suspend fun promote(id: String, build: String, atMs: Long): List<MapRegionRow>? {
                committed.countDown()
                check(release.await(10, TimeUnit.SECONDS)) { "the test did not release the download" }
                return dao.promote(id, build, atMs)
            }
        }
        val running = RunningRegionJobs()
        val controller = controller(store = holding, running = running)
        runBlocking { dao.upsert(pendingRow(a)) }
        val failure = java.util.concurrent.atomic.AtomicReference<Throwable?>()
        val worker = thread {
            try {
                runBlocking { controller.runPending() }
            } catch (e: Throwable) {
                failure.set(e)
            }
        }

        assertTrue(committed.await(10, TimeUnit.SECONDS), "the file was moved")
        assertTrue(exists(a), "the final file is there while its row is pending")
        assertEquals(MapRegionRow.STATE_PENDING, runBlocking { dao.get("aa", a.build) }?.state)

        runBlocking { controller.onAppStart() }

        assertTrue(exists(a), "an app start between the move and the row does not delete the file")
        release.countDown()
        worker.join(10_000)
        assertNull(failure.get())
        assertEquals(MapRegionRow.STATE_COMPLETE, runBlocking { dao.get("aa", a.build) }?.state)
        assertTrue(exists(a))
        assertTrue(files.file("aa", a.build)!!.readBytes().contentEquals(a.content))
    }

    @Test
    fun aFileThatFailedItsHashCheckShowsAsFailedAndDownloadAgainResetsItToPendingAndFinishes(): Unit = runBlocking {
        publish(listOf(a))
        val path = "/v1/regions/aa/${a.build}.pmtiles"
        site.files[path] = a.content.copyOf().also { it[0] = (it[0] + 1).toByte() }
        val controller = controller()
        controller.onFix(0.5, 0.5, 10.0)

        controller.runPending()

        assertEquals(MapRegionRow.STATE_CORRUPT, dao.get("aa", a.build)?.state)
        assertEquals(RegionPlanResult.FailedCheck, controller.onFix(0.5, 0.5, 10.0), "the plan names the failed file")
        assertFalse(exists(a))
        val queued = enqueued.get()

        site.files[path] = a.content
        assertEquals(RegionPlanResult.Queued, controller.downloadAgain("aa"))

        val reset = assertNotNull(dao.get("aa", a.build))
        assertEquals(MapRegionRow.STATE_PENDING, reset.state)
        assertEquals(0L, reset.doneBytes)
        assertNull(reset.etag)
        assertEquals(queued + 1, enqueued.get(), "download again queues the work")
        assertEquals(RegionRunOutcome.Done, controller.runPending())
        assertEquals(MapRegionRow.STATE_COMPLETE, runBlocking { dao.get("aa", a.build) }?.state)
        assertTrue(exists(a))
    }

    @Test
    fun downloadAgainDoesNothingForARegionWithNoFailedFileOrWithNoHost(): Unit = runBlocking {
        store(listOf(a))
        complete(a, lastUsed = 1L)

        assertEquals(RegionPlanResult.NoRegion, controller().downloadAgain("aa"))
        assertEquals(RegionPlanResult.NoRegion, controller().downloadAgain("zz"))
        assertEquals(RegionPlanResult.HostNotSet, controller(hostSet = false).downloadAgain("aa"))
        assertEquals(MapRegionRow.STATE_COMPLETE, runBlocking { dao.get("aa", a.build) }?.state)
        assertEquals(0, enqueued.get())
    }
}
