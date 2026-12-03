package dev.nightjar.mast.downloader.e2e

import dev.nightjar.mast.downloader.audit.AuditTag
import dev.nightjar.mast.downloader.audit.AuditedHttpClient
import dev.nightjar.mast.downloader.audit.AuditedRequests
import dev.nightjar.mast.downloader.audit.BlockReason
import dev.nightjar.mast.downloader.audit.RequestAuditor
import dev.nightjar.mast.downloader.audit.RequestBlockedException
import dev.nightjar.mast.downloader.audit.RequestLog
import dev.nightjar.mast.downloader.http.DownloaderHttpClient
import dev.nightjar.mast.downloader.http.HeaderPolicy
import dev.nightjar.mast.downloader.leak.RunningRegionJobs
import dev.nightjar.mast.downloader.leak.DeviceIdentifierValues
import dev.nightjar.mast.downloader.leak.DeviceIdentifiers
import dev.nightjar.mast.downloader.leak.LeakKind
import dev.nightjar.mast.downloader.leak.SensitiveLeakScanner
import dev.nightjar.mast.downloader.leak.SensitiveValuesProvider
import dev.nightjar.mast.downloader.model.AllowList
import dev.nightjar.mast.downloader.model.JobKind
import dev.nightjar.mast.downloader.model.JobUrls
import dev.nightjar.mast.downloader.model.RegionFileJob
import dev.nightjar.mast.downloader.regions.RegionDownloadResult
import dev.nightjar.mast.downloader.regions.RegionFileDownload
import dev.nightjar.mast.downloader.regions.RegionFiles
import dev.nightjar.mast.downloader.regions.RegionManifestFetch
import dev.nightjar.mast.store.api.fake.FakeCellDao
import dev.nightjar.mast.store.api.MapRegionRow
import dev.nightjar.mast.store.api.fake.FakeMapRegionDao
import dev.nightjar.mast.store.api.fake.FakeDownloadLogDao
import dev.nightjar.mast.store.api.fake.FakeLocationDao
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import mockwebserver3.Dispatcher
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import mockwebserver3.RecordedRequest
import okhttp3.ConnectionSpec
import okhttp3.Interceptor
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.io.File
import java.nio.file.Files
import java.util.concurrent.CopyOnWriteArrayList
import javax.net.SocketFactory
import java.security.MessageDigest
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.minutes

/**
 * Runs every job type through the real downloader stack against [MockWebServer], with a seeded
 * set of sensitive values in the store and the SIM, and checks what reached the server:
 * - no request holds a seeded value (identifier, cell identity, area code, cell key, a (PCI,
 *   channel) pair, or a coordinate within 0.1 degree of a fix), in the path, the query or a header;
 * - every request is a GET with an empty body and only the allowed headers.
 *
 * The stack is the production one: header policy, request auditor with the sensitive values
 * provider and the leak scanner, the production allow-list, the real manifest fetch and the real region file download. Only the
 * last hop differs: an interceptor after the auditor sends each audited `https` request to the
 * local server instead of the allow-listed host. It also keeps the audited request, so the test
 * checks both what the auditor let out and what the server got.
 */
@RunWith(RobolectricTestRunner::class)
class NoLeakEndToEndTest {

    private lateinit var server: MockWebServer
    private lateinit var tilesDir: File
    private val received = CopyOnWriteArrayList<RecordedRequest>()
    private val logDao = FakeDownloadLogDao()
    private val allowList: AllowList =
        requireNotNull(AllowList.parse(File("src/main/assets/allowlist.json").readText()))

    private val running = RunningRegionJobs()

    @Before
    fun setUp() {
        tilesDir = Files.createTempDirectory("e2e-tiles").toFile()
        server = MockWebServer()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                received += request
                return MockResponse.Builder().code(HTTP_OK).body(BODY).build()
            }
        }
        server.start()
    }

    @After
    fun tearDown() {
        server.close()
        tilesDir.deleteRecursively()
    }

    /** Sends each audited request to the local server, and keeps the audited request. */
    private class ToLocalServer(private val server: MockWebServer) : Interceptor {
        val audited: MutableList<Request> = CopyOnWriteArrayList()

        override fun intercept(chain: Interceptor.Chain): Response {
            val request = chain.request()
            audited += request
            val local = server.url(request.url.encodedPath).newBuilder()
                .encodedQuery(request.url.encodedQuery)
                .build()
            return chain.proceed(request.newBuilder().url(local).build())
        }
    }

    private class Stack(
        val client: OkHttpClient,
        val toServer: ToLocalServer,
        val provider: SensitiveValuesProvider,
        val log: RequestLog,
    )

    /** The production stack with the seeded store and SIM. */
    private suspend fun stack(): Stack {
        val cells = FakeCellDao()
        SeededValues.cellRows().forEach { cells.upsertCell(it) }
        val locations = FakeLocationDao()
        locations.insertFixes(SeededValues.fixRows())
        val provider = SensitiveValuesProvider(
            cells = cells,
            locations = locations,
            identifiers = object : DeviceIdentifiers {
                override suspend fun current(): DeviceIdentifierValues = SeededValues.identifiers
            },
            wallMs = { SeededValues.NOW_MS },
            monoMs = { MONO_MS },
        )
        provider.refresh()
        val requestLog = RequestLog(logDao)
        val auditor = RequestAuditor(
            allowList = allowList,
            log = requestLog,
            extraScanners = listOf(SensitiveLeakScanner(provider, running, allowList)),
            sensitiveValues = provider,
            wallMs = { SeededValues.NOW_MS },
        )
        val toServer = ToLocalServer(server)
        // Cleartext is added only so the local server can answer; the auditor still requires https
        // on the audited request, before this test hop rewrites it.
        val base = DownloaderHttpClient.build(
            socketFactory = SocketFactory.getDefault(),
            connectionSpecs = listOf(ConnectionSpec.RESTRICTED_TLS, ConnectionSpec.CLEARTEXT),
        )
        val client = AuditedHttpClient.attach(base, auditor).newBuilder().addInterceptor(toServer).build()
        return Stack(client, toServer, provider, requestLog)
    }

    private val body: ByteArray = BODY.toByteArray()

    private val row = MapRegionRow(
        id = "in-karnataka",
        build = "20261201",
        name = "Karnataka",
        country = "IN",
        west = 74.0,
        south = 11.5,
        east = 78.6,
        north = 18.5,
        bytes = body.size.toLong(),
        sha256 = MessageDigest.getInstance("SHA-256").digest(body).joinToString("") { "%02x".format(it) },
        state = MapRegionRow.STATE_PENDING,
        createdMs = SeededValues.NOW_MS,
        fileName = "20261201.pmtiles",
    )

    /** Runs the manifest fetch, a region file download, and one resumed request. Returns the request count. */
    private suspend fun runEveryJobType(stack: Stack): Int {
        val urls = JobUrls(allowList)
        val files = RegionFiles(tilesDir)

        // Manifest: the real fetch. The test server answers with bytes that no key signed, so it is refused,
        // after the manifest and its signature were requested.
        val fetch = RegionManifestFetch(stack.client, urls, files, key = null, flushLog = { stack.log.flush() })
        fetch.fetch(stored = null)

        // Region file: the real download job, which adds its own active job.
        val store = FakeMapRegionDao()
        store.upsert(row)
        val download = RegionFileDownload(
            client = stack.client,
            urls = urls,
            store = store,
            files = files,
            running = running,
            flushLog = { stack.log.flush() },
            clock = { SeededValues.NOW_MS },
        )
        val result = download.download(row)
        assertIs<RegionDownloadResult.Complete>(result, "the region file download finished")

        // One request again, resumed with a validator, as a second try of the same region would send it.
        val job = requireNotNull(RegionFileJob.of(row.id, row.build))
        val target = urls.targetsFor(job).single()
        val token = running.add(job)
        try {
            val request = AuditedRequests.forTarget(target, RESUME_FROM_BYTE, ifRangeEtag = "\"v1\"")
            stack.client.newCall(request).execute().use { response ->
                assertEquals(HTTP_OK, response.code)
                response.body.string()
            }
        } finally {
            running.remove(token)
        }
        stack.log.flush()
        return MANIFEST_REQUESTS + 1 + 1
    }

    @Test
    fun noRequestOfAnyJobTypeHoldsASeededValueAndEveryRequestIsAnEmptyGet() = runTest(timeout = 5.minutes) {
        val stack = stack()

        val requestCount = runEveryJobType(stack)

        // Every job type ran and reached the server.
        val kinds = stack.toServer.audited.mapNotNull { it.tag(AuditTag::class.java)?.kind }.toSet()
        assertEquals(JobKind.entries.toSet(), kinds, "every job type sent requests")
        assertEquals(requestCount, received.size, "manifest, signature, region file and the resumed request")
        assertEquals(stack.toServer.audited.size, received.size)

        for (request in received) {
            assertEquals("GET", request.method, "method of ${request.url.encodedPath}")
            assertEquals(0L, request.bodySize, "body of ${request.url.encodedPath}")
            val names = request.headers.names().map { it.lowercase() }.toSet()
            assertTrue(HeaderPolicy.ALLOWED.containsAll(names), "headers $names")
            // The Host header names the local test server (its port is random), so it is checked on
            // the audited request below instead.
            val texts = buildList {
                add(request.url.encodedPath)
                add(request.url.encodedQuery.orEmpty())
                for ((name, value) in request.headers) if (!name.equals("Host", ignoreCase = true)) add("$name: $value")
            }
            for (text in texts) {
                assertEquals(emptyList(), SeededValues.foundIn(text), "seeded value in a received request: $text")
            }
        }
        for (request in stack.toServer.audited) {
            assertEquals("GET", request.method)
            assertEquals(null, request.body)
            assertTrue(request.url.isHttps)
            val texts = listOf(request.url.toString()) + request.headers.map { (name, value) -> "$name: $value" }
            for (text in texts) {
                assertEquals(emptyList(), SeededValues.foundIn(text), "seeded value in an audited request: $text")
            }
        }

        // The request log holds no seeded value either.
        val rows = runBlocking { logDao.between(0, Long.MAX_VALUE) }
        assertEquals(received.size, rows.size)
        for (row in rows) {
            assertEquals(null, row.blockedReason)
            assertEquals(
                emptyList(),
                SeededValues.foundIn("${row.host} ${row.path} ${row.regionBox}"),
                "log row ${row.path}",
            )
        }
    }

    @Test
    fun theStackIsLiveARequestWithASeededValueIsBlockedAndNeverReachesTheServer() = runTest(timeout = 5.minutes) {
        val stack = stack()
        // A region file whose id holds a seeded area code, and that no job has: the id is a leak.
        val leakyId = "area-${SeededValues.cells.first().areaCode}"
        val leaky = requireNotNull(RegionFileJob.of(leakyId, "20261201"))
        val target = JobUrls(allowList).targetsFor(leaky).single()
        // The checker of this test sees the value too, so it would have caught it on the server.
        assertTrue(SeededValues.foundIn(target.path).isNotEmpty())

        val blocked = assertFailsWith<RequestBlockedException> {
            stack.client.newCall(AuditedRequests.forTarget(target)).execute().close()
        }

        // The built-in known-value check or the leak scanner may catch it first; both are leak blocks.
        assertTrue(blocked.reason.startsWith(BlockReason.LEAK_PREFIX), "reason ${blocked.reason}")
        assertTrue(received.isEmpty(), "the blocked request never reached the server")
        assertTrue(stack.toServer.audited.isEmpty())
    }

    @Test
    fun aRegionFileThatNoActiveJobHasIsBlocked() = runTest(timeout = 5.minutes) {
        val stack = stack()
        val other = requireNotNull(RegionFileJob.of("lu", "20261201"))
        val target = JobUrls(allowList).targetsFor(other).single()

        val blocked = assertFailsWith<RequestBlockedException> {
            stack.client.newCall(AuditedRequests.forTarget(target)).execute().close()
        }

        assertEquals(BlockReason.leak(LeakKind.RegionNotActive.code), blocked.reason)
        assertTrue(received.isEmpty())
    }

    @Test
    fun withoutLoadedSensitiveValuesNothingIsSent() = runTest(timeout = 5.minutes) {
        val stack = stack()
        // Values older than the provider limit count as unknown, and unknown is not safe.
        val stale = SensitiveValuesProvider(
            cells = FakeCellDao(),
            locations = FakeLocationDao(),
            identifiers = object : DeviceIdentifiers {
                override suspend fun current(): DeviceIdentifierValues = SeededValues.identifiers
            },
        )
        val auditor = RequestAuditor(
            allowList = allowList,
            log = RequestLog(logDao),
            extraScanners = listOf(SensitiveLeakScanner(stale, running, allowList)),
            sensitiveValues = stale,
        )
        val client = AuditedHttpClient.attach(
            DownloaderHttpClient.build(
                SocketFactory.getDefault(),
                listOf(ConnectionSpec.RESTRICTED_TLS, ConnectionSpec.CLEARTEXT),
            ),
            auditor,
        ).newBuilder().addInterceptor(stack.toServer).build()
        val job = requireNotNull(RegionFileJob.of(row.id, row.build))
        running.add(job)
        val target = JobUrls(allowList).targetsFor(job).single()

        assertFailsWith<RequestBlockedException> { client.newCall(AuditedRequests.forTarget(target)).execute().close() }

        assertTrue(received.isEmpty())
    }

    @Test
    fun theTestCheckerFindsEveryKindOfSeededValue() {
        val lte = SeededValues.cells.first()
        assertTrue(SeededValues.foundIn("/x/${SeededValues.IMSI}").isNotEmpty())
        assertTrue(SeededValues.foundIn("/x/${SeededValues.IMEI.take(14)}").isNotEmpty())
        assertTrue(SeededValues.foundIn("/x/${lte.cid}").isNotEmpty())
        assertTrue(SeededValues.foundIn("/x/${lte.cid.toString(16).uppercase()}").isNotEmpty())
        assertTrue(SeededValues.foundIn("/x/${lte.areaCode}").isNotEmpty())
        assertTrue(SeededValues.foundIn("/x/${lte.pci}/${lte.arfcn}").isNotEmpty())
        assertTrue(SeededValues.foundIn("/x/${lte.key}").isNotEmpty())
        assertTrue(SeededValues.foundIn("/x/10.1").isNotEmpty())
        assertTrue(SeededValues.foundIn("/x/-30.45/").isNotEmpty())
        assertEquals(emptyList(), SeededValues.foundIn("/v1/regions/in-karnataka/20261201.pmtiles"))
        assertEquals(emptyList(), SeededValues.foundIn("/x/${lte.pci}"))
        assertEquals(emptyList(), SeededValues.foundIn("User-Agent: ${HeaderPolicy.USER_AGENT}"))
    }

    private companion object {
        const val HTTP_OK = 200
        const val BODY = "region-bytes"
        const val MANIFEST_REQUESTS = 2
        const val MONO_MS = 50_000L
        const val RESUME_FROM_BYTE = 4096L
    }
}
