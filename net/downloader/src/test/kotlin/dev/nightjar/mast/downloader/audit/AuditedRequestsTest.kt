package dev.nightjar.mast.downloader.audit

import dev.nightjar.mast.downloader.model.DownloadTarget
import dev.nightjar.mast.downloader.model.GridBox
import dev.nightjar.mast.downloader.model.JobKind
import dev.nightjar.mast.downloader.model.JobUrls
import dev.nightjar.mast.downloader.model.TileBoxJob
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull

class AuditedRequestsTest {

    private fun tileTarget(): DownloadTarget =
        requireNotNull(JobUrls(testAllowList).targetsFor(requireNotNull(TileBoxJob.of(4, 11..11, 7..7))).singleOrNull())

    @Test
    fun targetBecomesAnHttpsGetWithTheAuditTagAndNoBody() {
        val request = AuditedRequests.forTarget(tileTarget())
        assertEquals("https://$TILE_HOST/tiles/4/11/7.pbf", request.url.toString())
        assertEquals("GET", request.method)
        assertNull(request.body)
        assertNull(request.header("Range"))
        val tag = requireNotNull(request.tag(AuditTag::class.java))
        assertEquals(JobKind.TileBox, tag.kind)
        assertEquals(GridBox(7, 11), tag.regionBox)
    }

    @Test
    fun resumeOffsetAddsAnOpenEndedRange() {
        assertEquals("bytes=2048-", AuditedRequests.forTarget(tileTarget(), resumeFromByte = 2048).header("Range"))
        assertNull(AuditedRequests.forTarget(tileTarget(), resumeFromByte = 0).header("Range"))
    }

    @Test
    fun negativeResumeOffsetIsRejected() {
        assertFailsWith<IllegalArgumentException> { AuditedRequests.forTarget(tileTarget(), resumeFromByte = -1) }
    }
}
