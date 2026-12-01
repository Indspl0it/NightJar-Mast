package dev.nightjar.mast.downloader.tiles.fetch

import dev.nightjar.mast.downloader.model.AllowList
import dev.nightjar.mast.downloader.model.JobUrls
import dev.nightjar.mast.downloader.tiles.plan.BoxKind
import dev.nightjar.mast.downloader.tiles.plan.BoxPlanner
import dev.nightjar.mast.downloader.tiles.plan.GeoBox
import dev.nightjar.mast.downloader.tiles.plan.TileMath
import dev.nightjar.mast.store.api.fake.FakeDataPackDao
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.test.runTest
import okhttp3.Interceptor
import okhttp3.OkHttpClient
import okhttp3.Protocol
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
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/** The size limit of one download, and the split of a larger area. Synthetic grid boxes only. */
@RunWith(RobolectricTestRunner::class)
class TileSizeLimitTest {

    private lateinit var dir: File
    private val dao = FakeDataPackDao()
    private var requests = 0

    private val allowList = requireNotNull(AllowList.parse(File("src/main/assets/allowlist.json").readText()))
    private val box = GeoBox(south = 0.0, west = 0.0, north = 2.0, east = 2.0)
    private val zooms = 0..10

    @Before
    fun setUp() {
        dir = Files.createTempDirectory("limit").toFile()
    }

    @After
    fun tearDown() {
        dir.deleteRecursively()
    }

    private fun job(maxBytes: Long) = TileFetchJob(
        client = OkHttpClient.Builder().addInterceptor(
            Interceptor { chain ->
                requests++
                Response.Builder()
                    .request(chain.request())
                    .protocol(Protocol.HTTP_1_1)
                    .code(200)
                    .message("OK")
                    .body(ByteArray(TILE_BYTES) { 7 }.toResponseBody())
                    .build()
            },
        ).build(),
        urls = JobUrls(allowList),
        dao = dao,
        tilesDir = dir,
        sleep = { },
        clock = { 1_000L },
        random = Random(5),
        io = Dispatchers.Unconfined,
        maxBytes = maxBytes,
    )

    @Test
    fun aBoxStopsAndIsPartialAtTheSizeLimit() = runTest {
        val total = TileMath.countFor(box, zooms).toInt()
        val job = job(maxBytes = 10L * TILE_BYTES)
        val id = job.register(BoxPlanner.planSnapped(BoxKind.TilesBox, box, zooms, Random(1)))

        val result = assertIs<TileFetchResult.Failed>(job.run(id))

        assertEquals(FailReason.SizeLimit, result.reason)
        val row = assertNotNull(dao.box(id))
        assertEquals(TileFetchJob.STATE_PARTIAL, row.state)
        assertTrue(row.doneCount < total)
        // No tile is stored past the limit; at most one more body was received to see it.
        assertTrue(requests <= 11)
    }

    @Test
    fun aLargeAreaIsSplitIntoPartsWithinTheLimits() {
        val wide = GeoBox(south = 10.0, west = 20.0, north = 12.0, east = 22.0)
        val parts = BoxPlanner.splitForDownload(wide, 0..14, maxTiles = 1_000)
        assertTrue(parts.size > 1)
        parts.forEach { assertTrue(TileMath.countFor(it.box, it.zooms) <= 1_000, "$it") }
        // The parts together hold every tile of the area (a tile on a split line is in both halves).
        assertTrue(parts.sumOf { TileMath.countFor(it.box, it.zooms) } >= TileMath.countFor(wide, 0..14))
        // Every zoom of the area is in some part.
        assertEquals((0..14).toSet(), parts.flatMap { it.zooms }.toSet())
        // The low zooms keep the whole box.
        assertEquals(wide, parts.first().box)
        assertEquals(0, parts.first().zooms.first)
    }

    @Test
    fun aSmallAreaIsOneDownload() {
        val wide = GeoBox(south = 10.0, west = 20.0, north = 12.0, east = 22.0)
        assertEquals(listOf(BoxPlanner.Part(wide, 0..12)), BoxPlanner.splitForDownload(wide, 0..12))
    }

    private companion object {
        const val TILE_BYTES = 4_000
    }
}
