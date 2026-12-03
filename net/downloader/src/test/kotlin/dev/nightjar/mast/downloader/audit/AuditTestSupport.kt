package dev.nightjar.mast.downloader.audit

import dev.nightjar.mast.downloader.http.DownloaderHttpClient
import dev.nightjar.mast.downloader.http.HeaderPolicy
import dev.nightjar.mast.downloader.model.AllowList
import dev.nightjar.mast.downloader.model.JobKind
import dev.nightjar.mast.store.api.DownloadLogDao
import dev.nightjar.mast.store.api.DownloadRow
import dev.nightjar.mast.store.api.fake.FakeDownloadLogDao
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.runBlocking
import okhttp3.ConnectionSpec
import okhttp3.Interceptor
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import java.io.IOException
import java.util.concurrent.CopyOnWriteArrayList
import javax.net.SocketFactory

internal const val REGION_HOST = "tiles.nightjar-data.invalid"
internal const val SECOND_HOST = "second.nightjar-data.invalid"

/** Synthetic IMSI from the test PLMN 001-01. Never a real identifier. */
internal const val TEST_IMSI = "001010000000001"

/** The production allow-list shape, plus a second tile host that has one secret query key. */
internal val testAllowList: AllowList = requireNotNull(
    AllowList.parse(
        """
        {
          "schema": 1,
          "hosts": [
            {
              "host": "tiles.nightjar-data.invalid",
              "secretQueryKeys": [],
              "templates": [
                { "job": "region_file", "path": "/v1/regions/{region:slug}/{build:digits}.pmtiles" },
                { "job": "manifest", "path": "/v1/manifest.json" },
                { "job": "region_file", "path": "/tiles/{zoom:digits}/{x:digits}/{y:digits}.pbf" }
              ]
            },
            {
              "host": "second.nightjar-data.invalid",
              "secretQueryKeys": ["token"],
              "templates": [
                { "job": "region_file", "path": "/second/{zoom:digits}/{x:digits}/{y:digits}.pbf" }
              ]
            }
          ]
        }
        """.trimIndent(),
    ),
)

/** A manual clock. Tests move it by hand. */
internal class TestTime {
    var wallMs: Long = 1_700_000_000_000L
    var nanos: Long = 5_000_000_000L

    fun advanceMs(ms: Long) {
        wallMs += ms
        nanos += ms * 1_000_000L
    }
}

/**
 * The last application interceptor in a test client. It stands in for the network: it records each
 * request that got past the auditor and answers without opening a socket.
 */
internal class FakeNetwork(
    var status: Int = 200,
    var body: String = "tile-bytes",
    var failWith: IOException? = null,
    private val time: TestTime? = null,
    private val latencyMs: Long = 0,
) : Interceptor {
    val reached: MutableList<Request> = CopyOnWriteArrayList()

    override fun intercept(chain: Interceptor.Chain): Response {
        val request = chain.request()
        reached += request
        time?.advanceMs(latencyMs)
        failWith?.let { throw it }
        return Response.Builder()
            .request(request)
            .protocol(Protocol.HTTP_1_1)
            .code(status)
            .message("status")
            .body(body.toResponseBody())
            .build()
    }
}

/** A log store that always fails, to prove a broken log never breaks the auditor. */
internal class FailingDownloadLogDao : DownloadLogDao {
    var attempts: Int = 0

    override suspend fun insert(row: DownloadRow): Long {
        attempts++
        throw IOException("disk full")
    }

    override suspend fun between(fromMs: Long, toMs: Long): List<DownloadRow> = emptyList()

    override fun observeRecent(limit: Int): Flow<List<DownloadRow>> = emptyFlow()
}

/** Everything one test needs: the auditor, its log, the fake network and the clients. */
internal class AuditHarness(
    val dao: DownloadLogDao = FakeDownloadLogDao(),
    val sensitiveValues: SensitiveValues = SensitiveValues.NONE,
    val extraScanners: List<RequestLeakScanner> = emptyList(),
    val allowList: AllowList = testAllowList,
    blockedRowsPerHour: Int = RequestLog.DEFAULT_BLOCKED_ROWS_PER_HOUR,
    latencyMs: Long = 0,
) {
    val time = TestTime()
    val network = FakeNetwork(time = time, latencyMs = latencyMs)
    val log = RequestLog(
        dao = dao,
        blockedRowsPerHour = blockedRowsPerHour,
        monoNanos = { time.nanos },
    )
    val auditor = RequestAuditor(
        allowList = allowList,
        log = log,
        extraScanners = extraScanners,
        sensitiveValues = sensitiveValues,
        wallMs = { time.wallMs },
        monoNanos = { time.nanos },
    )

    /** The production client (header policy first, then the auditor), with the fake network last. */
    val client: OkHttpClient = AuditedHttpClient.attach(
        DownloaderHttpClient.build(
            socketFactory = SocketFactory.getDefault(),
            connectionSpecs = listOf(ConnectionSpec.RESTRICTED_TLS),
        ),
        auditor,
    ).newBuilder().addInterceptor(network).build()

    /** A client with only the auditor, so a test can send headers the header policy would remove. */
    val bareClient: OkHttpClient = OkHttpClient.Builder()
        .addInterceptor(auditor)
        .addInterceptor(network)
        .build()

    /** Writes the queued rows, as the caller of a request does after the response is closed. */
    fun flush(): Int = runBlocking { log.flush() }

    fun rows(): List<DownloadRow> {
        flush()
        return runBlocking { dao.between(0, Long.MAX_VALUE) }
    }
}

/** A request with the audit tag for [kind], as a job would build it, but from a raw URL for tests. */
internal fun taggedRequest(url: String, kind: JobKind = JobKind.RegionFile, regionId: String? = null): Request.Builder =
    Request.Builder()
        .url(url)
        .header("User-Agent", HeaderPolicy.USER_AGENT)
        .tag(AuditTag::class.java, AuditTag(kind, regionId))
