package dev.nightjar.mast.downloader.audit

import dev.nightjar.mast.downloader.model.DownloadTarget
import dev.nightjar.mast.downloader.model.JobKind
import dev.nightjar.mast.downloader.model.JobUrls
import dev.nightjar.mast.downloader.model.RegionFileJob
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull

class AuditedRequestsTest {

    private fun tileTarget(): DownloadTarget =
        requireNotNull(JobUrls(testAllowList).targetsFor(requireNotNull(RegionFileJob.of("in-karnataka", "20261201"))).singleOrNull())

    @Test
    fun targetBecomesAnHttpsGetWithTheAuditTagAndNoBody() {
        val request = AuditedRequests.forTarget(tileTarget())
        assertEquals("https://$REGION_HOST/v1/regions/in-karnataka/20261201.pmtiles", request.url.toString())
        assertEquals("GET", request.method)
        assertNull(request.body)
        assertNull(request.header("Range"))
        val tag = requireNotNull(request.tag(AuditTag::class.java))
        assertEquals(JobKind.RegionFile, tag.kind)
        assertEquals("in-karnataka", tag.regionId)
    }

    @Test
    fun resumeOffsetAddsAnOpenEndedRange() {
        assertEquals("bytes=2048-", AuditedRequests.forTarget(tileTarget(), resumeFromByte = 2048).header("Range"))
        assertNull(AuditedRequests.forTarget(tileTarget(), resumeFromByte = 0).header("Range"))
    }

    @Test
    fun regionFileRequestsAskForTheBytesAsTheyAreStored() {
        assertEquals("identity", AuditedRequests.forTarget(tileTarget()).header("Accept-Encoding"))
    }

    @Test
    fun validatorsAreSentOnlyWhenGiven() {
        val plain = AuditedRequests.forTarget(tileTarget(), resumeFromByte = 10)
        assertNull(plain.header("If-Range"))
        val request = AuditedRequests.forTarget(tileTarget(), resumeFromByte = 10, ifRangeEtag = "\"abc\"")
        assertEquals("\"abc\"", request.header("If-Range"))
        assertEquals("bytes=10-", request.header("Range"))
    }

    @Test
    fun negativeResumeOffsetIsRejected() {
        assertFailsWith<IllegalArgumentException> { AuditedRequests.forTarget(tileTarget(), resumeFromByte = -1) }
    }
}
