package dev.nightjar.mast.downloader.tiles.auto.work

import android.app.Notification
import android.app.NotificationManager
import android.content.Context
import android.content.pm.ServiceInfo
import androidx.test.core.app.ApplicationProvider
import androidx.work.ListenableWorker
import androidx.work.WorkerFactory
import androidx.work.WorkerParameters
import androidx.work.testing.TestListenableWorkerBuilder
import dev.nightjar.mast.downloader.model.AllowList
import dev.nightjar.mast.downloader.model.JobUrls
import dev.nightjar.mast.downloader.tiles.auto.plan.LocationFix
import dev.nightjar.mast.downloader.tiles.fetch.TileFetchJob
import dev.nightjar.mast.downloader.tiles.provide.OfflineTileProvider
import dev.nightjar.mast.store.api.fake.FakeDataPackDao
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.test.runTest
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
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

@RunWith(RobolectricTestRunner::class)
class AutoMapWorkerTest {

    private val context: Context = ApplicationProvider.getApplicationContext()
    private val dao = FakeDataPackDao()
    private lateinit var dir: File
    private val logs = mutableListOf<String>()

    @Before
    fun setUp() {
        dir = Files.createTempDirectory("tiles").toFile()
    }

    @After
    fun tearDown() {
        dir.deleteRecursively()
    }

    private fun controller(client: OkHttpClient = OkHttpClient()): AutoMapController {
        val allowList = requireNotNull(AllowList.parse(File("src/main/assets/allowlist.json").readText()))
        val job = TileFetchJob(
            client = client,
            urls = JobUrls(allowList),
            dao = dao,
            tilesDir = dir,
            io = Dispatchers.Unconfined,
        )
        return AutoMapController(dao, job, OfflineTileProvider(dao, dir), enqueuer = {})
    }

    private fun worker(controller: AutoMapController): AutoMapWorker =
        TestListenableWorkerBuilder<AutoMapWorker>(context)
            .setWorkerFactory(object : WorkerFactory() {
                override fun createWorker(
                    appContext: Context,
                    workerClassName: String,
                    workerParameters: WorkerParameters,
                ): ListenableWorker = AutoMapWorker(appContext, workerParameters, controller) { logs += it }
            })
            .build()

    @Test
    fun withNothingPendingTheWorkSucceedsAndLogsItsSteps() = runTest {
        val result = worker(controller()).doWork()

        assertEquals(ListenableWorker.Result.success(), result)
        assertTrue(logs.any { it.startsWith("Map download work started") })
        assertTrue(logs.any { it.startsWith("Map download work ended") })
    }

    @Test
    fun aFailedRunEndsWithFailureNotWithRetryAndQueuesNothingAgain() = runTest {
        var queued = 0
        val failing = OkHttpClient.Builder().addInterceptor { chain ->
            Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(503).message("down")
                .body(ByteArray(0).toResponseBody(null)).build()
        }.build()
        val allowList = requireNotNull(AllowList.parse(File("src/main/assets/allowlist.json").readText()))
        val controller = AutoMapController(
            dao = dao,
            fetchJob = TileFetchJob(failing, JobUrls(allowList), dao, dir, io = Dispatchers.Unconfined, sleep = {}),
            provider = OfflineTileProvider(dao, dir),
            enqueuer = { queued++ },
        )
        controller.onFix(LocationFix(lat = 12.9, lon = 40.5, accuracyMeters = 25.0))
        assertEquals(1, queued)

        val result = worker(controller).doWork()

        // Failure, not retry: WorkManager sets no backoff. The next event queues the work again.
        assertEquals(ListenableWorker.Result.failure(), result)
        assertEquals(1, queued)
    }

    @Test
    fun theForegroundInfoIsADataSyncNoticeOnASilentLowChannel() = runTest {
        val info = worker(controller()).getForegroundInfo()

        assertEquals(ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC, info.foregroundServiceType)
        assertEquals(MapDownloadNotice.CHANNEL_ID, info.notification.channelId)
        val channel = assertNotNull(
            context.getSystemService(NotificationManager::class.java).getNotificationChannel(MapDownloadNotice.CHANNEL_ID),
        )
        assertEquals(NotificationManager.IMPORTANCE_LOW, channel.importance)
        assertEquals(null, channel.sound)
    }

    @Test
    fun theNoticeShowsTheProgressOfTheCurrentBox() {
        val notice = MapDownloadNotice(context)

        val info = notice.foregroundInfo(AutoMapStatus.Downloading(boxId = 1, doneTiles = 150, totalTiles = 600))

        val extras = info.notification.extras
        assertEquals(600, extras.getInt(Notification.EXTRA_PROGRESS_MAX))
        assertEquals(150, extras.getInt(Notification.EXTRA_PROGRESS))
        assertEquals("150 of 600 tiles", extras.getCharSequence(Notification.EXTRA_TEXT).toString())
    }

    @Test
    fun theNoticeSaysThatTheDownloadWaitsWhenItWaits() {
        val notice = MapDownloadNotice(context)

        val info = notice.foregroundInfo(AutoMapStatus.Waiting)

        assertEquals(
            context.getString(dev.nightjar.mast.downloader.R.string.map_download_waiting),
            info.notification.extras.getCharSequence(Notification.EXTRA_TEXT).toString(),
        )
    }
}
