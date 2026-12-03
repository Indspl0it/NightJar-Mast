package dev.nightjar.mast.downloader.audit

import dev.nightjar.mast.downloader.http.DownloaderHttpClient
import dev.nightjar.mast.downloader.model.JobKind
import dev.nightjar.mast.downloader.model.JobUrls
import dev.nightjar.mast.downloader.model.RegionFileJob
import dev.nightjar.mast.store.api.DownloadLogDao
import dev.nightjar.mast.store.api.DownloadRow
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import okhttp3.ConnectionSpec
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.junit.Test
import java.io.IOException
import javax.net.SocketFactory
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class RequestAuditorTest {

    private val regionUrl = "https://$REGION_HOST/tiles/4/11/7.pbf"
    private val packUrl = "https://$SECOND_HOST/second/4/11/7.pbf"

    private fun AuditHarness.send(request: Request, bare: Boolean = false): String {
        val call = (if (bare) bareClient else client).newCall(request)
        return call.execute().use { it.body.string() }
    }

    private fun AuditHarness.assertBlocked(request: Request, reason: String, bare: Boolean = false): DownloadRow {
        val error = assertFailsWith<RequestBlockedException> { send(request, bare) }
        assertEquals(reason, error.reason)
        assertTrue(network.reached.isEmpty(), "a blocked request must never reach the network")
        val row = rows().single()
        assertEquals(reason, row.blockedReason)
        assertNull(row.status)
        assertEquals(0L, row.bytesIn)
        assertEquals(0L, row.bytesOut)
        return row
    }

    // Allowed requests: sent, and logged with every column.

    @Test
    fun allowedTileRequestIsSentAndLoggedOnceWithEveryColumn() {
        val h = AuditHarness(latencyMs = 40)
        val startMs = h.time.wallMs

        val body = h.send(taggedRequest(regionUrl, JobKind.RegionFile, "in-karnataka").build())

        assertEquals("tile-bytes", body)
        assertEquals(1, h.network.reached.size)
        val row = h.rows().single()
        assertEquals(startMs, row.tsMs)
        assertEquals("region_file", row.jobId)
        assertEquals(RequestAuditor.PURPOSE_MAP, row.purpose)
        assertEquals(REGION_HOST, row.host)
        assertEquals("/tiles/4/11/7.pbf", row.path)
        assertEquals("GET", row.method)
        assertEquals("tile-bytes".length.toLong(), row.bytesIn)
        assertEquals(0L, row.bytesOut)
        assertEquals(200, row.status)
        assertEquals(40L, row.durationMs)
        assertEquals("in-karnataka", row.regionBox)
        assertNull(row.blockedReason)
    }

    @Test
    fun requestToTheSecondAllowedHostIsSentAndLoggedWithoutRegionBox() {
        val h = AuditHarness()
        h.send(taggedRequest(packUrl, JobKind.RegionFile).build())
        val row = h.rows().single()
        assertEquals("region_file", row.jobId)
        assertEquals(SECOND_HOST, row.host)
        assertNull(row.regionBox)
        assertNull(row.blockedReason)
    }

    @Test
    fun requestBuiltFromATargetPassesTheAudit() {
        val h = AuditHarness()
        val job = requireNotNull(RegionFileJob.of("in-karnataka", "20261201"))
        val target = requireNotNull(JobUrls(testAllowList).targetsFor(job).singleOrNull())
        h.send(AuditedRequests.forTarget(target))
        val row = h.rows().single()
        assertNull(row.blockedReason)
        assertEquals("in-karnataka", row.regionBox)
    }

    @Test
    fun errorStatusIsLoggedAsSent() {
        val h = AuditHarness()
        h.network.status = 404
        h.network.body = ""
        h.send(taggedRequest(regionUrl).build())
        val row = h.rows().single()
        assertEquals(404, row.status)
        assertEquals(0L, row.bytesIn)
        assertNull(row.blockedReason)
    }

    @Test
    fun networkFailureIsLoggedWithoutStatusAndTheErrorReachesTheCaller() {
        val h = AuditHarness()
        h.network.failWith = IOException("connection reset")
        val error = assertFailsWith<IOException> { h.send(taggedRequest(regionUrl).build()) }
        assertEquals("connection reset", error.message)
        val row = h.rows().single()
        assertNull(row.status)
        assertNull(row.blockedReason)
        assertEquals(0L, row.bytesIn)
    }

    @Test
    fun bodyClosedEarlyLogsTheBytesReadSoFarAndOnlyOneRow() {
        val h = AuditHarness()
        h.network.body = "0123456789"
        val response = h.client.newCall(taggedRequest(regionUrl).build()).execute()
        val firstBytes = response.body.source().readByteArray(4)
        assertEquals(4, firstBytes.size)
        response.close()
        response.close()
        val row = h.rows().single()
        assertTrue(row.bytesIn in 4L..10L, "bytes in counts what the body source pulled: ${row.bytesIn}")
        assertEquals(200, row.status)
    }

    @Test
    fun bodyReadToTheEndThenClosedLogsOneRow() {
        val h = AuditHarness()
        val response = h.client.newCall(taggedRequest(regionUrl).build()).execute()
        assertEquals("tile-bytes", response.body.string())
        response.close()
        assertEquals(1, h.rows().size)
        assertEquals("tile-bytes".length.toLong(), h.rows().single().bytesIn)
    }

    // Host rules.

    @Test
    fun hostNotOnTheAllowListIsBlockedLoggedAndNeverSent() {
        val h = AuditHarness()
        val row = h.assertBlocked(
            taggedRequest("https://tiles.example.org/tiles/4/11/7.pbf").build(),
            BlockReason.HostNotAllowed.dbValue,
        )
        assertEquals("tiles.example.org", row.host)
    }

    @Test
    fun hostCompareIsExactSoASuffixOrPrefixHostIsBlocked() {
        for (host in listOf("$REGION_HOST.example.org", "x$REGION_HOST", "nightjar-data.invalid")) {
            val h = AuditHarness()
            h.assertBlocked(taggedRequest("https://$host/tiles/4/11/7.pbf").build(), BlockReason.HostNotAllowed.dbValue)
        }
    }

    @Test
    fun cleartextHttpIsBlocked() {
        val h = AuditHarness()
        h.assertBlocked(taggedRequest("http://$REGION_HOST/tiles/4/11/7.pbf").build(), BlockReason.NotHttps.dbValue)
    }

    @Test
    fun nonDefaultPortIsBlocked() {
        val h = AuditHarness()
        h.assertBlocked(
            taggedRequest("https://$REGION_HOST:8443/tiles/4/11/7.pbf").build(),
            BlockReason.PortNotAllowed.dbValue,
        )
    }

    @Test
    fun userInfoIsBlocked() {
        val h = AuditHarness()
        h.assertBlocked(taggedRequest("https://me@$REGION_HOST/tiles/4/11/7.pbf").build(), BlockReason.UserInfo.dbValue)
    }

    // Path rules.

    @Test
    fun pathThatMatchesNoTemplateIsBlocked() {
        for (path in listOf(
            "/tiles/4/11/7.png",
            "/tiles/4/11/7.pbf/extra",
            "/tiles/4/a/7.pbf",
            "/",
            "/tiles/4/11/7%2Fx.pbf",
        )) {
            val h = AuditHarness()
            h.assertBlocked(taggedRequest("https://$REGION_HOST$path").build(), BlockReason.PathNotAllowed.dbValue)
        }
    }

    @Test
    fun pathOfAnotherAllowedHostIsBlocked() {
        val h = AuditHarness()
        h.assertBlocked(
            taggedRequest("https://$REGION_HOST/second/4/11/7.pbf", JobKind.RegionFile).build(),
            BlockReason.PathNotAllowed.dbValue,
        )
    }

    @Test
    fun digitRunLongerThanATemplateValueIsBlockedByThePathRule() {
        val h = AuditHarness()
        val row = h.assertBlocked(
            taggedRequest("https://$REGION_HOST/tiles/4/$TEST_IMSI/7.pbf").build(),
            BlockReason.PathNotAllowed.dbValue,
        )
        assertFalse(row.path.contains(TEST_IMSI), "the log never holds an identifier-shaped value")
        assertTrue(row.path.contains(LogText.MASK))
    }

    @Test
    fun fragmentIsBlocked() {
        val h = AuditHarness()
        h.assertBlocked(taggedRequest("$regionUrl#here").build(), BlockReason.FragmentNotAllowed.dbValue)
    }

    // Query rules and masking.

    @Test
    fun queryKeyThatIsNotSecretIsBlockedAndItsValueIsMaskedInTheLog() {
        val h = AuditHarness()
        val row = h.assertBlocked(taggedRequest("$regionUrl?lang=en").build(), BlockReason.QueryNotAllowed.dbValue)
        assertEquals(LogText.MASK, row.path, "a query block stores only the mask as the path")
    }

    @Test
    fun percentEncodedIdentifierInThePathNeverReachesTheLoggedRow() {
        val h = AuditHarness()
        val encoded = TEST_IMSI.map { "%3" + it }.joinToString("")
        val row = h.assertBlocked(
            taggedRequest("https://$REGION_HOST/tiles/4/$encoded/7.pbf").build(),
            BlockReason.PathNotAllowed.dbValue,
        )
        assertEquals(LogText.MASK, row.path)
        assertFalse(row.toString().contains(TEST_IMSI))
        assertFalse(row.toString().contains("%30%30"))
    }

    @Test
    fun checkThatThrowsBlocksTheRequestAsAuditFailedAndLogsIt() {
        val h = AuditHarness()
        h.auditor.checkFault = { throw IllegalStateException("broken check") }
        val row = h.assertBlocked(taggedRequest(regionUrl).build(), BlockReason.AuditFailed.dbValue)
        assertEquals(LogText.MASK, row.path)
        assertEquals("region_file", row.jobId)
    }

    @Test
    fun secretQueryKeyIsAllowedAndItsValueIsMaskedInTheLog() {
        val h = AuditHarness()
        h.send(taggedRequest("$packUrl?token=s3cr3t", JobKind.RegionFile).build())
        val row = h.rows().single()
        assertNull(row.blockedReason)
        assertEquals("/second/4/11/7.pbf?token=${LogText.MASK}", row.path)
        assertFalse(row.path.contains("s3cr3t"))
    }

    @Test
    fun repeatedSecretKeyOrKeyWithoutValueIsBlocked() {
        for (query in listOf("token=a&token=b", "token", "")) {
            val h = AuditHarness()
            h.assertBlocked(
                taggedRequest("$packUrl?$query", JobKind.RegionFile).build(),
                BlockReason.QueryNotAllowed.dbValue,
            )
        }
    }

    // Method and body rules.

    @Test
    fun requestWithABodyIsBlocked() {
        val h = AuditHarness()
        val row = h.assertBlocked(
            taggedRequest(regionUrl).post("payload".toRequestBody()).build(),
            BlockReason.HasBody.dbValue,
        )
        assertEquals(0L, row.bytesOut, "nothing was sent")
        assertEquals("POST", row.method)
    }

    @Test
    fun nonGetMethodWithoutABodyIsBlocked() {
        val h = AuditHarness()
        h.assertBlocked(taggedRequest(regionUrl).head().build(), BlockReason.MethodNotGet.dbValue)
    }

    // Audit tag.

    @Test
    fun requestWithoutAnAuditTagIsBlockedAndLoggedAsUnknownJob() {
        val h = AuditHarness()
        val request = Request.Builder().url(regionUrl).build()
        val row = h.assertBlocked(request, BlockReason.MissingAuditTag.dbValue)
        assertEquals(RequestAuditor.UNKNOWN, row.jobId)
        assertEquals(RequestAuditor.UNKNOWN, row.purpose)
        assertNull(row.regionBox)
    }

    // Header rules.

    @Test
    fun productionClientRemovesForbiddenHeadersBeforeTheAuditSoTheRequestIsSentClean() {
        val h = AuditHarness()
        h.send(
            taggedRequest(regionUrl)
                .header("Cookie", "id=1")
                .header("Referer", "https://example.org/")
                .header("If-Modified-Since", "Sat, 01 Jan 2000 00:00:00 GMT")
                .build(),
        )
        val sent = h.network.reached.single()
        assertNull(sent.header("Cookie"))
        assertNull(sent.header("Referer"))
        assertNull(sent.header("If-Modified-Since"))
        assertNull(h.rows().single().blockedReason)
    }

    @Test
    fun auditorAloneBlocksAForbiddenHeader() {
        for (name in listOf("Cookie", "Authorization", "Referer", "If-Modified-Since", "X-Device")) {
            val h = AuditHarness()
            h.assertBlocked(
                taggedRequest(regionUrl).header(name, "x").build(),
                BlockReason.HeaderNotAllowed.dbValue,
                bare = true,
            )
        }
    }

    @Test
    fun auditorAloneBlocksAChangedOrMissingUserAgent() {
        val changed = AuditHarness()
        changed.assertBlocked(
            taggedRequest(regionUrl).header("User-Agent", "okhttp/5").build(),
            BlockReason.UserAgentChanged.dbValue,
            bare = true,
        )
        val missing = AuditHarness()
        missing.assertBlocked(
            taggedRequest(regionUrl).removeHeader("User-Agent").build(),
            BlockReason.UserAgentChanged.dbValue,
            bare = true,
        )
    }

    @Test
    fun hostHeaderThatDiffersFromTheUrlHostIsBlocked() {
        val h = AuditHarness()
        h.assertBlocked(
            taggedRequest(regionUrl).header("Host", "other.example.org").build(),
            BlockReason.HostHeaderMismatch.dbValue,
            bare = true,
        )
    }

    @Test
    fun resumeRangeIsAllowedButAnyOtherRangeIsBlocked() {
        val ok = AuditHarness()
        ok.send(taggedRequest(regionUrl).header("Range", "bytes=1024-").build())
        assertNull(ok.rows().single().blockedReason)

        for (range in listOf("bytes=0-10,20-30", "bytes=-500", "items=0-", "bytes=$TEST_IMSI$TEST_IMSI-")) {
            val h = AuditHarness()
            h.assertBlocked(taggedRequest(regionUrl).header("Range", range).build(), BlockReason.BadRange.dbValue)
        }
    }

    @Test
    fun ifRangeNeedsARangeAndAStrongEntityTag() {
        val ok = AuditHarness()
        ok.send(taggedRequest(regionUrl).header("Range", "bytes=1024-").header("If-Range", "\"v1-abc\"").build())
        assertNull(ok.rows().single().blockedReason)

        val noRange = AuditHarness()
        noRange.assertBlocked(
            taggedRequest(regionUrl).header("If-Range", "\"v1-abc\"").build(),
            BlockReason.BadValidator.dbValue,
        )
        for (tag in listOf("W/\"weak\"", "abc", "\"a b\"", "\"" + "x".repeat(200) + "\"", "Wed, 21 Oct 2026 07:28:00 GMT")) {
            val h = AuditHarness()
            h.assertBlocked(
                taggedRequest(regionUrl).header("Range", "bytes=1024-").header("If-Range", tag).build(),
                BlockReason.BadValidator.dbValue,
            )
        }
    }

    @Test
    fun ifNoneMatchTakesOneEntityTagAndNothingElse() {
        val ok = AuditHarness()
        ok.send(taggedRequest(regionUrl).header("If-None-Match", "W/\"weak-1\"").build())
        assertNull(ok.rows().single().blockedReason)

        for (value in listOf("*", "\"a\", \"b\"", "unquoted")) {
            val h = AuditHarness()
            h.assertBlocked(taggedRequest(regionUrl).header("If-None-Match", value).build(), BlockReason.BadValidator.dbValue)
        }
    }

    // Identifier checks and the leak scanner hook.

    @Test
    fun identifierShapedQueryValueIsBlockedAndNeverLogged() {
        val h = AuditHarness()
        val row = h.assertBlocked(
            taggedRequest("$packUrl?token=$TEST_IMSI", JobKind.RegionFile).build(),
            BlockReason.leak(IdentifierShapes.SHAPE_CODE),
        )
        assertEquals(LogText.MASK, row.path)
    }

    @Test
    fun coordinateShapedHeaderValueIsBlocked() {
        val h = AuditHarness()
        h.assertBlocked(
            taggedRequest(regionUrl).header("Accept", "13.37160").build(),
            BlockReason.leak(IdentifierShapes.SHAPE_CODE),
        )
    }

    @Test
    fun percentEncodedIdentifierIsFoundAfterDecoding() {
        val h = AuditHarness()
        val encoded = TEST_IMSI.map { "%3" + it }.joinToString("")
        h.assertBlocked(
            taggedRequest("$packUrl?token=$encoded", JobKind.RegionFile).build(),
            BlockReason.leak(IdentifierShapes.SHAPE_CODE),
        )
    }

    @Test
    fun knownSensitiveValueIsBlockedAndMaskedInTheLog() {
        val known = "cellkeyabc"
        val h = AuditHarness(sensitiveValues = SensitiveValues { listOf(known) })
        val row = h.assertBlocked(
            taggedRequest("https://$known.example.org/tiles/4/11/7.pbf").build(),
            BlockReason.HostNotAllowed.dbValue,
        )
        assertFalse(row.host.contains(known), "a known identifier never reaches the log: ${row.host}")

        val h2 = AuditHarness(sensitiveValues = SensitiveValues { listOf(known) })
        h2.assertBlocked(
            taggedRequest("$packUrl?token=X${known.uppercase()}X", JobKind.RegionFile).build(),
            BlockReason.leak(IdentifierShapes.KNOWN_CODE),
        )
    }

    @Test
    fun identifierShapedHostIsMaskedInTheLog() {
        val h = AuditHarness()
        val row = h.assertBlocked(
            taggedRequest("https://u$TEST_IMSI.example.org/tiles/4/11/7.pbf").build(),
            BlockReason.HostNotAllowed.dbValue,
        )
        assertFalse(row.host.contains(TEST_IMSI))
        assertEquals("u${LogText.MASK}.example.org", row.host)
    }

    @Test
    fun extraScannerFindingBlocksTheRequest() {
        val scanner = RequestLeakScanner { view -> if (view.host == REGION_HOST) LeakFinding("test_rule") else null }
        val h = AuditHarness(extraScanners = listOf(scanner))
        h.assertBlocked(taggedRequest(regionUrl).build(), BlockReason.leak("test_rule"))
    }

    @Test
    fun scannerThatFailsBlocksTheRequestBecauseUnknownIsNotSafe() {
        val scanner = RequestLeakScanner { throw IllegalStateException("broken") }
        val h = AuditHarness(extraScanners = listOf(scanner))
        h.assertBlocked(taggedRequest(regionUrl).build(), BlockReason.LeakScannerFailed.dbValue)

        val badCode = RequestLeakScanner { LeakFinding("Not A Code") }
        val h2 = AuditHarness(extraScanners = listOf(badCode))
        h2.assertBlocked(taggedRequest(regionUrl).build(), BlockReason.LeakScannerFailed.dbValue)
    }

    @Test
    fun sensitiveValuesThatCannotBeReadBlockTheRequest() {
        val h = AuditHarness(sensitiveValues = SensitiveValues { throw IllegalStateException("not ready") })
        h.assertBlocked(taggedRequest(regionUrl).build(), BlockReason.LeakScannerFailed.dbValue)
    }

    // Log failures and bounds.

    @Test
    fun logWriteFailureNeverBreaksASentRequestAndIsCounted() {
        val dao = FailingDownloadLogDao()
        val h = AuditHarness(dao = dao)
        assertEquals("tile-bytes", h.send(taggedRequest(regionUrl).build()))
        h.flush()
        assertEquals(1, dao.attempts)
        assertEquals(1L, h.log.droppedRows)
    }

    @Test
    fun logWriteFailureStillBlocksTheRequestAndIsCounted() {
        val dao = FailingDownloadLogDao()
        val h = AuditHarness(dao = dao)
        assertFailsWith<RequestBlockedException> { h.send(taggedRequest("http://$REGION_HOST/tiles/4/11/7.pbf").build()) }
        assertTrue(h.network.reached.isEmpty())
        h.flush()
        assertEquals(1L, h.log.droppedRows)
    }

    @Test
    fun blockedRowsBeyondTheHourlyBudgetAreDroppedAndCountedThenTheBudgetResets() {
        val h = AuditHarness(blockedRowsPerHour = 2)
        val blocked = taggedRequest("http://$REGION_HOST/tiles/4/11/7.pbf").build()
        repeat(3) { assertFailsWith<RequestBlockedException> { h.send(blocked) } }
        assertEquals(2, h.rows().size)
        assertEquals(1L, h.log.droppedRows)

        h.time.advanceMs(RequestLog.BUDGET_WINDOW_MS)
        assertFailsWith<RequestBlockedException> { h.send(blocked) }
        assertEquals(3, h.rows().size)

        // Sent requests are never subject to the budget.
        h.send(taggedRequest(regionUrl).build())
        assertEquals(4, h.rows().size)
    }

    @Test
    fun blockedExceptionMessageHoldsOnlyTheReasonCode() {
        val h = AuditHarness()
        val error = assertFailsWith<RequestBlockedException> {
            h.send(taggedRequest("https://u$TEST_IMSI.example.org/tiles/4/11/7.pbf").build())
        }
        assertFalse(error.message.orEmpty().contains(TEST_IMSI))
        assertTrue(error.message.orEmpty().contains(BlockReason.HostNotAllowed.dbValue))
    }

    @Test
    fun rowsWaitInTheQueueUntilTheCallerFlushesAndDoNotBlockTheRequest() {
        val h = AuditHarness()
        h.send(taggedRequest(regionUrl).build())
        assertEquals(1, h.log.pendingRows)
        assertEquals(1, h.flush())
        assertEquals(0, h.log.pendingRows)
    }

    @Test
    fun fullQueueDropsTheNewRowAndCountsIt() {
        val log = RequestLog(dao = FailingDownloadLogDao(), maxPending = 1)
        assertTrue(log.writeSent(sampleRow()))
        assertFalse(log.writeSent(sampleRow()))
        assertEquals(1L, log.droppedRows)
        assertEquals(1, log.pendingRows)
    }

    @Test
    fun cancelledFlushKeepsTheRowForTheNextFlush() {
        val started = CompletableDeferred<Unit>()
        val dao = object : DownloadLogDao {
            override suspend fun insert(row: DownloadRow): Long {
                started.complete(Unit)
                awaitCancellation()
            }

            override suspend fun between(fromMs: Long, toMs: Long): List<DownloadRow> = emptyList()

            override fun observeRecent(limit: Int): Flow<List<DownloadRow>> = emptyFlow()
        }
        val log = RequestLog(dao = dao, writeTimeoutMs = 60_000)
        log.writeSent(sampleRow())
        runBlocking {
            val job = launch(Dispatchers.Default) { log.flush() }
            started.await()
            job.cancelAndJoin()
        }
        assertEquals(1, log.pendingRows)
        assertEquals(0L, log.droppedRows)
    }

    private fun sampleRow() = DownloadRow(
        tsMs = 1L, jobId = "region_file", purpose = "map", host = REGION_HOST, path = "/x", bytesIn = 0,
    )

    // Client wiring.

    @Test
    fun attachPutsTheAuditorLastAndOnlyOnce() {
        val h = AuditHarness()
        val base = DownloaderHttpClient.build(
            socketFactory = SocketFactory.getDefault(),
            connectionSpecs = listOf(ConnectionSpec.RESTRICTED_TLS),
        )
        val once = AuditedHttpClient.attach(base, h.auditor)
        val twice = AuditedHttpClient.attach(once, h.auditor)
        assertEquals(h.auditor, once.interceptors.last())
        assertEquals(1, twice.interceptors.count { it === h.auditor })
    }
}
