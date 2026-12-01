package dev.nightjar.mast.downloader.tiles.fetch

import dev.nightjar.mast.downloader.audit.RequestBlockedException
import dev.nightjar.mast.downloader.leak.RunningTileJobs
import dev.nightjar.mast.downloader.model.AllowList
import dev.nightjar.mast.downloader.model.JobUrls
import dev.nightjar.mast.downloader.tiles.plan.BoxKind
import dev.nightjar.mast.downloader.tiles.plan.BoxPlanner
import dev.nightjar.mast.downloader.tiles.plan.GeoBox
import dev.nightjar.mast.downloader.tiles.plan.TileCoord
import dev.nightjar.mast.downloader.tiles.plan.TileMath
import dev.nightjar.mast.store.api.fake.FakeDataPackDao
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.test.runTest
import okhttp3.Interceptor
import okhttp3.MediaType.Companion.toMediaType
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
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

@RunWith(RobolectricTestRunner::class)
class TileFetchJobTest {

    private lateinit var dir: File
    private val dao = FakeDataPackDao()
    private val sleeps = mutableListOf<Long>()
    private val requests = mutableListOf<String>()
    private var answer: (Request, Int) -> Response = { r, _ -> ok(r, tileBytes(r)) }

    private val allowList = requireNotNull(AllowList.parse(File("src/main/assets/allowlist.json").readText()))
    private val box = GeoBox(south = 0.0, west = 0.0, north = 1.0, east = 1.0)
    private val zooms = 0..4
    private val plan = BoxPlanner.planSnapped(BoxKind.TilesBox, box, zooms, Random(7))
    private val total = TileMath.countFor(box, zooms).toInt()

    @Before
    fun setUp() {
        dir = Files.createTempDirectory("tiles").toFile()
    }

    @After
    fun tearDown() {
        dir.deleteRecursively()
    }

    private fun client(): OkHttpClient = OkHttpClient.Builder().addInterceptor(
        Interceptor { chain ->
            val request = chain.request()
            requests += request.url.encodedPath
            answer(request, requests.size)
        },
    ).build()

    private fun job(list: AllowList = allowList) = TileFetchJob(
        client = client(),
        urls = JobUrls(list),
        dao = dao,
        tilesDir = dir,
        sleep = { sleeps += it },
        clock = { 1_000L },
        random = Random(11),
        io = Dispatchers.Unconfined,
    )

    @Test
    fun fetchesEveryTileOnceAndInstallsThePack() = runTest {
        val job = job()
        val id = job.register(plan)

        val result = job.run(id)

        val complete = assertIs<TileFetchResult.Complete>(result)
        assertEquals(total, complete.storedTiles)
        assertEquals(total, requests.size)
        assertEquals(total, requests.toSet().size)
        assertTrue(requests.all { Regex("/planet/latest/\\d+/\\d+/\\d+\\.pbf").matches(it) })
        val row = assertNotNull(dao.box(id))
        assertEquals(TileFetchJob.STATE_COMPLETE, row.state)
        assertEquals(total, row.doneCount)
        val pack = assertNotNull(dao.activePack(TileFetchJob.packKey(id)))
        assertEquals("tiles_box", pack.kind)
        assertEquals(1, pack.version)
        assertEquals(64, pack.sha256.length)
        assertEquals(job.fileFor(id).length(), pack.sizeBytes)
    }

    @Test
    fun storesTilesInTheTmsSchemeWithMetadata() = runTest {
        val job = job()
        val id = job.register(plan)
        job.run(id)

        MbTilesFile.open(job.fileFor(id)).use { file ->
            assertEquals("0.0,0.0,1.0,1.0", file.metadata("bounds"))
            assertEquals("0", file.metadata("minzoom"))
            assertEquals("4", file.metadata("maxzoom"))
            assertEquals("pbf", file.metadata("format"))
            val tile = plan.tiles.first { it.z == 4 }
            assertContentEquals(bytesFor(tile), file.tile(tile))
        }
        assertEquals(15, MbTilesFile.tmsRow(TileCoord(4, 0, 0)))
    }

    @Test
    fun resumesFromTheStoredTilesAfterAFailure() = runTest {
        val job = job()
        val id = job.register(plan)
        val stopAt = total / 2
        answer = { r, n -> if (n == stopAt) status(r, 403) else ok(r, tileBytes(r)) }

        val first = assertIs<TileFetchResult.Failed>(job.run(id))
        assertEquals(FailReason.Network, first.reason)
        assertEquals(stopAt - 1, first.doneTiles)
        assertEquals(TileFetchJob.STATE_FAILED, assertNotNull(dao.box(id)).state)
        assertNull(dao.activePack(TileFetchJob.packKey(id)))

        requests.clear()
        answer = { r, _ -> ok(r, tileBytes(r)) }
        val second = assertIs<TileFetchResult.Complete>(job.run(id))

        assertEquals(total - (stopAt - 1), requests.size)
        assertEquals(total, second.storedTiles)
    }

    @Test
    fun emptyTilesCountAsDoneButAreNotStored() = runTest {
        val job = job()
        val id = job.register(plan)
        var withData = 0
        answer = { r, n ->
            // The world tile must exist: a missing one stops the box as a wrong tile path.
            if (r.url.encodedPath.endsWith("/0/0/0.pbf")) {
                withData++
                ok(r, tileBytes(r))
            } else if (n % 3 == 0) {
                status(r, 404)
            } else if (n % 3 == 1) {
                status(r, 204)
            } else {
                withData++
                ok(r, tileBytes(r))
            }
        }

        val result = assertIs<TileFetchResult.Complete>(job.run(id))

        assertEquals(withData, result.storedTiles)
        assertEquals(total, assertNotNull(dao.box(id)).doneCount)
    }

    @Test
    fun aWrongTilePathThatAnswersNotFoundEverywhereFailsTheBox() = runTest {
        val job = job()
        val id = job.register(plan)
        answer = { r, _ -> status(r, 404) }

        val result = assertIs<TileFetchResult.Failed>(job.run(id))

        assertEquals(FailReason.SourceMissing, result.reason)
        assertTrue(requests.size <= 2, "One tile and one probe at most, not the whole box: ${requests.size}")
        assertEquals(TileFetchJob.STATE_FAILED, assertNotNull(dao.box(id)).state)
        assertNull(dao.activePack(TileFetchJob.packKey(id)))
    }

    @Test
    fun aNotFoundWorldTileFailsTheBoxEvenWhenOtherTilesExist() = runTest {
        val job = job()
        val id = job.register(plan)
        answer = { r, _ -> if (r.url.encodedPath.endsWith("/0/0/0.pbf")) status(r, 404) else ok(r, tileBytes(r)) }

        val result = assertIs<TileFetchResult.Failed>(job.run(id))

        assertEquals(FailReason.SourceMissing, result.reason)
        assertNull(dao.activePack(TileFetchJob.packKey(id)))
    }

    @Test
    fun notFoundTilesCountAsEmptyWhenTheHostAnswersTheWorldTile() = runTest {
        val job = job()
        val id = job.register(plan)
        answer = { r, _ -> if (r.url.encodedPath.endsWith("/0/0/0.pbf")) ok(r, tileBytes(r)) else status(r, 404) }

        val result = assertIs<TileFetchResult.Complete>(job.run(id))

        assertEquals(1, result.storedTiles)
        assertEquals(total, assertNotNull(dao.box(id)).doneCount)
        assertTrue(requests.size <= total + 1, "The probe adds one request at most")
    }

    @Test
    fun theTilesAreReadableByAnotherConnectionWhileTheBoxIsWritten() {
        val file = File(dir, "partial.mbtiles")
        val tile = TileCoord(3, 2, 1)
        MbTilesFile.open(file).use { writer ->
            writer.put(tile, "tile-3-2-1".toByteArray())
            // The map opens the file read-only, on its own connection, while the writer is open.
            val reader = android.database.sqlite.SQLiteDatabase.openDatabase(
                file.path,
                null,
                android.database.sqlite.SQLiteDatabase.OPEN_READONLY,
            )
            reader.use { db ->
                val count = db.rawQuery("SELECT COUNT(*) FROM tiles", null).use { it.moveToFirst(); it.getInt(0) }
                assertEquals(1, count)
            }
            writer.put(TileCoord(3, 3, 1), "second".toByteArray())
            assertEquals(2, writer.tileCount())
            assertTrue(MbTilesFile.sizeOnDisk(file) >= file.length())
        }
    }

    @Test
    fun theSizeAndTheHashOfTheInstalledPackCoverEveryTile() = runTest {
        val job = job()
        val id = job.register(plan)

        job.run(id)

        val pack = assertNotNull(dao.activePack(TileFetchJob.packKey(id)))
        assertEquals(job.fileFor(id).length(), pack.sizeBytes)
        assertEquals(pack.sizeBytes, assertNotNull(dao.box(id)).bytes)
        MbTilesFile.open(job.fileFor(id)).use { assertEquals(total, it.tileCount()) }
    }

    @Test
    fun reportsTheProgressWhenItIsSaved() = runTest {
        val job = job()
        // The progress is saved after each block of tiles: the box needs more than two blocks.
        val bigPlan = BoxPlanner.planSnapped(BoxKind.TilesBox, GeoBox(0.0, 0.0, 20.0, 20.0), 0..8, Random(7))
        assertTrue(bigPlan.tiles.size > 2 * TileFetchJob.PROGRESS_EVERY)
        val id = job.register(bigPlan)
        val seen = mutableListOf<Int>()

        job.run(id) { seen += it }

        assertTrue(seen.isNotEmpty() && seen.zip(seen.drop(1)).all { (a, b) -> b > a })
        assertTrue(seen.all { it % TileFetchJob.PROGRESS_EVERY == 0 })
    }

    @Test
    fun aServerErrorStopsTheBoxAtOnceAndTheNextRunContinues() = runTest {
        val job = job()
        val id = job.register(plan)
        answer = { r, n -> if (n <= 1) status(r, 503) else ok(r, tileBytes(r)) }

        val failed = assertIs<TileFetchResult.Failed>(job.run(id))

        // One request, no retry and no backoff wait.
        assertEquals(FailReason.Network, failed.reason)
        assertEquals(1, requests.size)
        assertEquals(TileFetchJob.STATE_FAILED, assertNotNull(dao.box(id)).state)

        // The next run of the box goes on and completes.
        assertIs<TileFetchResult.Complete>(job.run(id))
    }

    @Test
    fun aTooManyRequestsAnswerStopsTheBoxAtOnce() = runTest {
        val job = job()
        val id = job.register(plan)
        answer = { r, _ -> status(r, 429) }

        val result = assertIs<TileFetchResult.Failed>(job.run(id))

        assertEquals(FailReason.Network, result.reason)
        assertEquals(1, requests.size)
    }

    @Test
    fun refusesATileThatIsTooLarge() = runTest {
        val job = job()
        val id = job.register(plan)
        answer = { r, _ -> ok(r, ByteArray(TileFetchJob.MAX_TILE_BYTES + 1)) }

        val result = assertIs<TileFetchResult.Failed>(job.run(id))

        assertEquals(FailReason.TileTooLarge, result.reason)
    }

    @Test
    fun storesALargeLowZoomTileOfAPlanetSource() = runTest {
        val job = job()
        val id = job.register(plan)
        // A zoom 2 tile of the OpenFreeMap planet is about 1.5 MB after the transfer compression.
        val planetTileBytes = 1_561_084
        answer = { r, _ -> ok(r, ByteArray(planetTileBytes) { 1 }) }

        assertIs<TileFetchResult.Complete>(job.run(id))
    }

    @Test
    fun keepsToTheRequestPace() = runTest {
        val job = job()
        job.run(job.register(plan))

        val gaps = sleeps
        assertEquals(total - 1, gaps.size)
        assertTrue(gaps.all { it >= 50L })
        val starts = gaps.runningFold(0L) { acc, gap -> acc + gap }
        for (i in 4 until starts.size) assertTrue(starts[i] - starts[i - 4] >= 1_000L, "five starts within one second")
    }

    @Test
    fun aNewFetchReplacesTheActivePack() = runTest {
        val job = job()
        val id = job.register(plan)
        job.run(id)
        job.run(id)

        val packs = dao.packs(TileFetchJob.packKey(id))
        assertEquals(listOf(2, 1), packs.map { it.version })
        assertEquals(listOf("active", "previous"), packs.map { it.state })
    }

    @Test
    fun anAllowListWhoseTemplateCannotBuildATileUrlFetchesNothing() = runTest {
        val list = requireNotNull(
            AllowList.parse(
                """{"schema":1,"hosts":[{"host":"tiles.nightjar-data.invalid","secretQueryKeys":[],
                "templates":[{"job":"tile_box","path":"/tiles/{zoom:digits}/{x:digits}.pbf"}]}]}""",
            ),
        )
        val job = job(list)
        val id = job.register(plan)

        val result = assertIs<TileFetchResult.Failed>(job.run(id))

        assertEquals(FailReason.NotAllowed, result.reason)
        assertTrue(requests.isEmpty())
    }

    @Test
    fun aRequestTheAuditorBlocksStopsTheBoxWithoutARetry() = runTest {
        answer = { _, _ -> throw RequestBlockedException("leak_scanner_failed") }
        val job = job()
        val id = job.register(plan)

        val result = assertIs<TileFetchResult.Failed>(job.run(id))

        assertEquals(FailReason.NotAllowed, result.reason)
        assertEquals(1, requests.size, "A blocked request is not sent again")
        assertTrue(sleeps.isEmpty(), "No back-off after a block")
    }

    @Test
    fun aRunListsItsBoxForTheLeakScannerOnlyWhileItRuns() = runTest {
        val running = RunningTileJobs()
        val seen = mutableListOf<Int>()
        answer = { r, _ ->
            seen += running.current().tileBoxes.size
            ok(r, tileBytes(r))
        }
        val job = TileFetchJob(
            client = client(),
            urls = JobUrls(allowList),
            dao = dao,
            tilesDir = dir,
            sleep = {},
            clock = { 1_000L },
            random = Random(11),
            io = Dispatchers.Unconfined,
            running = running,
        )

        assertIs<TileFetchResult.Complete>(job.run(job.register(plan)))

        assertTrue(seen.isNotEmpty() && seen.all { it > 0 }, "Every request saw the running box")
        assertTrue(running.current().tileBoxes.isEmpty(), "The box is removed after the run")
    }

    @Test
    fun theWorldTileProbeIsListedForTheLeakScannerWhileTheRunLasts() = runTest {
        val running = RunningTileJobs()
        val deepPlan = BoxPlanner.planSnapped(BoxKind.TilesBox, box, 3..4, Random(7))
        var probeSawWorldTile = false
        answer = { r, _ ->
            if (r.url.encodedPath.endsWith("/0/0/0.pbf")) {
                probeSawWorldTile = running.current().tileBoxes.any { it.zoom == 0 && 0 in it.xRange && 0 in it.yRange }
            }
            status(r, 404)
        }
        val job = TileFetchJob(
            client = client(),
            urls = JobUrls(allowList),
            dao = dao,
            tilesDir = dir,
            sleep = {},
            clock = { 1_000L },
            random = Random(11),
            io = Dispatchers.Unconfined,
            running = running,
        )

        val result = assertIs<TileFetchResult.Failed>(job.run(job.register(deepPlan)))

        assertEquals(FailReason.SourceMissing, result.reason)
        assertTrue(probeSawWorldTile, "The probe request was inside a listed box")
        assertTrue(running.current().tileBoxes.isEmpty(), "Both entries are removed after the run")
    }

    @Test
    fun theRunningBoxesHoldEveryTileOfThePlan() {
        val jobs = RunningTileJobs.jobsOf(plan)
        for (tile in plan.tiles) {
            assertTrue(jobs.any { it.zoom == tile.z && tile.x in it.xRange && tile.y in it.yRange }, "$tile is listed")
        }
    }

    @Test
    fun anUnknownBoxIsRefused() = runTest {
        val result = assertIs<TileFetchResult.Failed>(job().run(99))
        assertEquals(FailReason.NoSuchBox, result.reason)
    }

    private fun tileBytes(r: Request): ByteArray {
        val parts = r.url.encodedPath.removePrefix("/planet/latest/").removeSuffix(".pbf").split('/').map { it.toInt() }
        return bytesFor(TileCoord(parts[0], parts[1], parts[2]))
    }

    private fun bytesFor(tile: TileCoord): ByteArray = "tile-${tile.z}-${tile.x}-${tile.y}".toByteArray()

    private fun ok(r: Request, body: ByteArray): Response = Response.Builder()
        .request(r).protocol(Protocol.HTTP_1_1).code(200).message("OK")
        .body(body.toResponseBody("application/x-protobuf".toMediaType()))
        .build()

    private fun status(r: Request, code: Int): Response = Response.Builder()
        .request(r).protocol(Protocol.HTTP_1_1).code(code).message("status")
        .body(ByteArray(0).toResponseBody(null))
        .build()
}
