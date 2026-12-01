package dev.nightjar.mast.downloader.tiles.auto.work

import androidx.work.NetworkType
import dev.nightjar.mast.downloader.model.AllowList
import dev.nightjar.mast.downloader.model.JobUrls
import dev.nightjar.mast.downloader.tiles.auto.plan.LocationFix
import dev.nightjar.mast.downloader.tiles.auto.plan.PlaceDecision
import dev.nightjar.mast.downloader.tiles.auto.plan.VisibleArea
import dev.nightjar.mast.downloader.tiles.auto.plan.VisibleDecision
import dev.nightjar.mast.downloader.tiles.fetch.TileFetchJob
import dev.nightjar.mast.downloader.tiles.plan.GeoBox
import dev.nightjar.mast.downloader.tiles.plan.TileMath
import dev.nightjar.mast.downloader.tiles.provide.OfflineTileProvider
import dev.nightjar.mast.store.api.TileBoxRow
import dev.nightjar.mast.store.api.fake.FakeDataPackDao
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.yield
import okhttp3.Interceptor
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.io.File
import java.nio.file.Files
import kotlin.random.Random
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Synthetic fixes on a made-up grid area, No real place. */
@RunWith(RobolectricTestRunner::class)
class AutoMapControllerTest {

    private lateinit var dir: File
    private val dao = FakeDataPackDao()
    private var enqueued = 0
    private var batchEnds = 0
    private val logs = mutableListOf<String>()
    private val requests = mutableListOf<String>()
    private var answer: (Request, Int) -> Response = { r, _ -> ok(r) }
    private var now = 400L * DAY

    private val allowList = requireNotNull(AllowList.parse(File("src/main/assets/allowlist.json").readText()))

    @Before
    fun setUp() {
        dir = Files.createTempDirectory("tiles").toFile()
    }

    @After
    fun tearDown() {
        dir.deleteRecursively()
    }

    private var batchStarts = 0
    private var onStart: () -> Unit = { batchStarts++ }

    private fun controller(cap: Long = AutoMapController.CAP_BYTES): AutoMapController {
        val client = OkHttpClient.Builder().addInterceptor(
            Interceptor { chain ->
                requests += chain.request().url.encodedPath
                answer(chain.request(), requests.size)
            },
        ).build()
        val job = TileFetchJob(
            client = client,
            urls = JobUrls(allowList),
            dao = dao,
            tilesDir = dir,
            sleep = { yield() },
            clock = { now },
            random = Random(3),
            io = Dispatchers.Unconfined,
        )
        return AutoMapController(
            dao = dao,
            fetchJob = job,
            provider = OfflineTileProvider(dao, dir) { now },
            enqueuer = { enqueued++ },
            clock = { now },
            capBytes = cap,
            onBatchStart = { onStart() },
            onBatchEnd = { batchEnds++ },
            log = { logs += it },
        )
    }

    // Near the equator the whole circle is one download within the tile host's limit.
    private val fix = LocationFix(lat = 12.9, lon = 40.5, accuracyMeters = 25.0)

    @Test
    fun aNewPlaceRegistersTheCircleAsAnAutomaticBoxAndQueuesTheWorkOnce() = runTest {
        val controller = controller()

        val first = assertIs<PlaceDecision.Fetch>(controller.onFix(fix))
        val second = controller.onFix(fix.copy(lat = 12.92))

        // The registered circle already holds the second fix, so it plans nothing.
        assertEquals(PlaceDecision.Covered, second)
        assertEquals(1, enqueued)
        val row = dao.observeBoxes().first().single()
        assertEquals("auto", row.kind)
        assertEquals(0..14, row.zmin..row.zmax)
        assertEquals(first.parts.single().box, GeoBox(row.south, row.west, row.north, row.east))
        assertEquals(AutoMapStatus.Waiting, controller.status.value)
    }

    @Test
    fun theCircleHoldsFewerTilesThanItsBoundingBox() = runTest {
        val controller = controller()
        controller.onFix(fix)

        val row = dao.observeBoxes().first().single()
        val rectangle = TileMath.countFor(GeoBox(row.south, row.west, row.north, row.east), row.zmin..row.zmax)
        assertTrue(row.tileCount < rectangle, "${row.tileCount} tiles of the circle, $rectangle in the box")
        assertTrue(row.tileCount > rectangle * 7 / 10, "a circle holds about 78 percent of its box")
    }

    @Test
    fun aFixOutsideTheCoveredAreaPlansANewCircleOnce() = runTest {
        val controller = controller()
        controller.onFix(fix)

        // About 130 km east: outside the first circle.
        val far = fix.copy(lon = 41.7)
        assertIs<PlaceDecision.Fetch>(controller.onFix(far))
        assertEquals(PlaceDecision.Covered, controller.onFix(far))
        assertEquals(2, dao.observeBoxes().first().size)
        assertEquals(2, enqueued)
    }

    @Test
    fun aMockPositionWithoutAccuracyThroughTheMapInputPlansACircle() = runTest {
        val controller = controller()

        // The map input passes an unknown accuracy as 0: the position is on screen, so it counts.
        assertIs<PlaceDecision.Fetch>(controller.onFix(LocationFix(lat = -33.9, lon = 151.2, accuracyMeters = 0.0)))
        assertEquals(1, dao.observeBoxes().first().map { it.kind }.toSet().size)
    }

    @Test
    fun theAreaOnScreenPlansABlockOnceAndThenIsCovered() = runTest {
        val controller = controller()
        val area = VisibleArea(south = 40.0, west = 8.0, north = 40.05, east = 8.05, zoom = 12)

        val first = assertIs<VisibleDecision.Fetch>(controller.onVisibleArea(area))
        assertEquals(VisibleDecision.Covered, controller.onVisibleArea(area))

        assertEquals(10..12, first.zooms)
        val row = dao.observeBoxes().first().single()
        assertEquals("auto", row.kind)
        assertEquals(10..12, row.zmin..row.zmax)
        assertTrue(row.tileCount <= 3 * 16 * 4, "a block of 4 x 4 tiles with its lower zooms, got ${row.tileCount}")
        assertEquals(1, enqueued)
    }

    @Test
    fun anAreaInsideAStoredCircleNeedsNoNewTiles() = runTest {
        val controller = controller()
        controller.onFix(fix)

        val inside = VisibleArea(south = 12.88, west = 40.48, north = 12.92, east = 40.52, zoom = 13)

        assertEquals(VisibleDecision.Covered, controller.onVisibleArea(inside))
        assertEquals(1, dao.observeBoxes().first().size)
    }

    @Test
    fun aPoorFixPlansNothing() = runTest {
        val controller = controller()
        assertEquals(PlaceDecision.Ignored, controller.onFix(fix.copy(accuracyMeters = 5_000.0)))
        assertEquals(0, enqueued)
        assertTrue(dao.observeBoxes().first().isEmpty())
    }

    @Test
    fun runPendingDownloadsTheBoxAsAnAutoPack() = runTest {
        val controller = controller()
        controller.onFix(fix)

        assertEquals(RunOutcome.Done, controller.runPending())

        val row = dao.observeBoxes().first().single()
        assertEquals(TileFetchJob.STATE_COMPLETE, row.state)
        assertEquals(row.tileCount, requests.size)
        assertEquals("auto_box", assertNotNull(dao.activePack(TileFetchJob.packKey(row.id))).kind)
        assertEquals(AutoMapStatus.Idle, controller.status.value)
        assertEquals(PlaceDecision.Covered, controller.onFix(LocationFix(12.95, 40.5, 25.0)))
    }

    @Test
    fun theBatchEndHookRunsAfterADoneRunAndAfterAFailedRun() = runTest {
        val controller = controller()
        controller.onFix(fix)
        answer = { r, _ -> status(r, 503) }

        assertEquals(RunOutcome.Retry, controller.runPending())
        assertEquals(1, batchEnds)

        answer = { r, _ -> ok(r) }
        assertEquals(RunOutcome.Done, controller.runPending())
        assertEquals(2, batchEnds)
        assertEquals(2, batchStarts, "Each batch starts once and ends once")
    }

    @Test
    fun theBatchStartHookRunsBeforeTheFirstRequest() = runTest {
        val controller = controller()
        controller.onFix(fix)
        var requestsAtStart = -1
        onStart = { requestsAtStart = requests.size }

        assertEquals(RunOutcome.Done, controller.runPending())

        assertEquals(0, requestsAtStart)
        assertTrue(requests.isNotEmpty())
    }

    @Test
    fun aFailedStartHookStillRunsTheBatchAndSkipsTheEndHook() = runTest {
        val controller = controller()
        controller.onFix(fix)
        onStart = { error("no allow-list") }

        assertEquals(RunOutcome.Done, controller.runPending())

        assertEquals(0, batchEnds, "An end without its start could end a count that another batch holds")
        assertTrue(requests.isNotEmpty())
        assertTrue(logs.contains("Map batch start hook failed: IllegalStateException"))
    }

    @Test
    fun aNetworkFailureAsksForARetry() = runTest {
        val controller = controller()
        controller.onFix(fix)
        answer = { r, _ -> status(r, 503) }

        assertEquals(RunOutcome.Retry, controller.runPending())
        assertEquals(AutoMapStatus.Waiting, controller.status.value)
    }

    @Test
    fun theCapRemovesTheLeastRecentlyUsedAutomaticBoxesOnly() = runTest {
        val controller = controller(cap = 250)
        val old = complete("auto", bytes = 100, lastUsed = now - 30 * DAY)
        val middle = complete("auto", bytes = 100, lastUsed = now - 20 * DAY, south = 20.0)
        val user = complete("wide", bytes = 10_000, lastUsed = now - 300 * DAY, south = 40.0)
        val newest = complete("auto", bytes = 100, lastUsed = now, south = 50.0)

        controller.enforceCap(keep = newest)

        assertNull(dao.box(old))
        assertNotNull(dao.box(middle))
        assertNotNull(dao.box(user))
        assertNotNull(dao.box(newest))
    }

    @Test
    fun cleanUpRemovesAutomaticBoxesUnusedFor180Days() = runTest {
        val controller = controller()
        val stale = complete("auto", bytes = 10, lastUsed = now - 181 * DAY)
        val fresh = complete("auto", bytes = 10, lastUsed = now - 10 * DAY, south = 20.0)
        val user = complete("wide", bytes = 10, lastUsed = now - 300 * DAY, south = 40.0)

        assertEquals(1, controller.cleanUp())

        assertNull(dao.box(stale))
        assertNotNull(dao.box(fresh))
        assertNotNull(dao.box(user))
    }

    @Test
    fun theWorkNeedsOnlyAConnection() {
        val constraints = AutoMapScheduler.request().workSpec.constraints
        assertEquals(NetworkType.CONNECTED, constraints.requiredNetworkType)
        assertFalse(constraints.requiresCharging())
        assertFalse(constraints.requiresBatteryNotLow())
        assertFalse(constraints.requiresStorageNotLow())
        assertFalse(constraints.requiresDeviceIdle())
    }

    @Test
    fun gridLabelsHoldGridCornersOnly() {
        val (sw, ne) = GridLabel.corners(GeoBox(south = -2.0, west = 76.0, north = 0.0, east = 78.0))
        assertEquals("2°S 76°E", sw)
        assertEquals("0°N 78°E", ne)
    }

    @Test
    fun aCancelledRunLeavesTheStatusOnWaitingAndShowsProgressBefore() = runTest {
        val controller = controller()
        controller.onFix(fix)
        var seen: AutoMapStatus? = null
        val run = launch(Dispatchers.Unconfined, start = CoroutineStart.LAZY) { controller.runPending() }
        answer = { r, n ->
            if (n == 60) {
                seen = controller.status.value
                run.cancel()
            }
            ok(r)
        }

        run.start()
        run.join()

        assertTrue(run.isCancelled)
        assertEquals(AutoMapStatus.Waiting, controller.status.value)
        assertEquals(1, batchEnds)
        val downloading = assertIs<AutoMapStatus.Downloading>(seen)
        assertEquals(TileFetchJob.PROGRESS_EVERY, downloading.doneTiles)
        assertTrue(downloading.totalTiles > downloading.doneTiles)
    }

    @Test
    fun oneRunClosesTheGrantOnceAndAFailedRunDoesNotQueueTheWorkAgain() = runTest {
        val controller = controller()
        controller.onFix(fix)
        assertEquals(1, enqueued)
        answer = { r, n -> if (n == 5) status(r, 503) else ok(r) }

        val outcome = controller.runPending()

        assertEquals(RunOutcome.Retry, outcome)
        assertEquals(1, batchEnds, "The grant closes once for the run")
        assertEquals(1, enqueued, "A failed run waits for the next event; it does not queue itself")
        assertEquals(AutoMapStatus.Waiting, controller.status.value)
        assertEquals(1, logs.count { it == "Map batch start" })
        assertEquals(1, logs.count { it.startsWith("Map batch end") })
        assertTrue(logs.contains("Map batch result: Retry"))
    }

    @Test
    fun aWrongTilePathSetsTheSourceUnavailableStatusAndRetriesNothing() = runTest {
        val controller = controller()
        controller.onFix(fix)
        answer = { r, _ -> status(r, 404) }

        val outcome = controller.runPending()

        assertEquals(RunOutcome.Retry, outcome)
        assertEquals(AutoMapStatus.SourceUnavailable, controller.status.value)
        assertTrue(requests.size <= 2)
    }

    private suspend fun complete(kind: String, bytes: Long, lastUsed: Long, south: Double = 10.0): Long {
        val id = dao.insertBox(
            TileBoxRow(
                west = 20.0, south = south, east = 22.0, north = south + 2.0, zmin = 0, zmax = 12, kind = kind,
                tileCount = 1, doneCount = 1, bytes = bytes, state = TileFetchJob.STATE_COMPLETE,
                createdMs = lastUsed, lastUsedMs = lastUsed,
            ),
        )
        File(dir, "box-$id.mbtiles").writeBytes(ByteArray(1))
        return id
    }

    private fun ok(r: Request): Response = Response.Builder()
        .request(r).protocol(Protocol.HTTP_1_1).code(200).message("OK")
        .body("tile".toByteArray().toResponseBody(null))
        .build()

    private fun status(r: Request, code: Int): Response = Response.Builder()
        .request(r).protocol(Protocol.HTTP_1_1).code(code).message("status")
        .body(ByteArray(0).toResponseBody(null))
        .build()

    private companion object {
        const val DAY = 24L * 60 * 60 * 1000
    }
}
