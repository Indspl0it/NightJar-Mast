package dev.nightjar.mast.downloader.regions

import dev.nightjar.mast.downloader.audit.AuditHarness
import dev.nightjar.mast.downloader.leak.RunningRegionJobs
import dev.nightjar.mast.store.api.MapRegionRow
import dev.nightjar.mast.store.api.fake.FakeMapRegionDao
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.IOException
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class RegionFileDownloadTest {
    @get:Rule
    val folder = TemporaryFolder()

    private val size = 300 * 1024
    private val bytes = ByteArray(size) { (it * 31 % 251).toByte() }
    private val region = TestRegion("aa", listOf(0.0, 0.0, 1.0, 1.0), bytes)
    private val harness = AuditHarness()
    private val dao = FakeMapRegionDao()
    private val running = RunningRegionJobs()
    private var freeSpace = Long.MAX_VALUE
    private val files by lazy { RegionFiles(folder.newFolder("regions"), usableSpace = { freeSpace }) }

    private fun download(
        host: RegionTestHost,
        saveEveryBytes: Long = RegionFileDownload.SAVE_EVERY_BYTES,
    ) = RegionFileDownload(
        client = regionClient(harness, host),
        urls = regionUrls(),
        store = dao,
        files = files,
        running = running,
        flushLog = { harness.log.flush() },
        saveEveryBytes = saveEveryBytes,
        log = {},
    )

    private fun partWith(content: ByteArray): File {
        files.prepare(region.id, region.build)
        return files.partFile(region.id, region.build)!!.also { it.writeBytes(content) }
    }

    @Test
    fun aWholeFileDownloadsInOneRequestAndTakesItsFinalNameWhenTheHashMatches() = runBlocking {
        val host = RegionTestHost(bytes)
        dao.upsert(pendingRow(region))
        val progress = mutableListOf<Long>()

        val result = download(host).download(pendingRow(region)) { done, _ -> progress += done }

        assertIs<RegionDownloadResult.Complete>(result)
        assertEquals(1, host.requests.size)
        assertEquals(null, host.requests.single().header("Range"))
        assertEquals("identity", host.requests.single().header("Accept-Encoding"))
        assertTrue(files.file("aa", region.build)!!.readBytes().contentEquals(bytes))
        assertFalse(files.partFile("aa", region.build)!!.exists())
        assertEquals(MapRegionRow.STATE_COMPLETE, dao.get("aa", region.build)?.state)
        assertEquals(size.toLong(), progress.last())
        assertTrue(progress.zipWithNext().all { (a, b) -> a <= b })
        assertEquals(0, running.current().regionFiles.size)
    }

    @Test
    fun aPartialFileResumesWithRangeAndIfRangeAndTheHashCoversTheOldAndNewBytes() = runBlocking {
        val host = RegionTestHost(bytes)
        val half = size / 2
        partWith(bytes.copyOf(half))
        val row = pendingRow(region, etag = "\"v1\"", done = half.toLong()).also { dao.upsert(it) }

        val result = download(host).download(row)

        assertIs<RegionDownloadResult.Complete>(result)
        val request = host.requests.single()
        assertEquals("bytes=$half-", request.header("Range"))
        assertEquals("\"v1\"", request.header("If-Range"))
        assertTrue(files.file("aa", region.build)!!.readBytes().contentEquals(bytes))
    }

    @Test
    fun aServerThatIgnoresTheRangeSendsTheWholeFileAndTheDownloadStartsAgain() = runBlocking {
        val host = RegionTestHost(bytes, supportsRange = false)
        // The old part holds wrong bytes: appending to it would fail the hash.
        partWith(ByteArray(size / 2) { 9 })
        val row = pendingRow(region, etag = "\"v1\"", done = (size / 2).toLong()).also { dao.upsert(it) }

        val result = download(host).download(row)

        assertIs<RegionDownloadResult.Complete>(result)
        assertEquals("bytes=${size / 2}-", host.requests.single().header("Range"))
        assertTrue(files.file("aa", region.build)!!.readBytes().contentEquals(bytes))
    }

    @Test
    fun aChangedEntityTagMakesTheServerSendTheWholeFileAndTheOldPartIsDropped() = runBlocking {
        val host = RegionTestHost(bytes, etag = "\"v2\"")
        partWith(ByteArray(size / 2) { 9 })
        val row = pendingRow(region, etag = "\"v1\"", done = (size / 2).toLong()).also { dao.upsert(it) }

        val result = download(host).download(row)

        assertIs<RegionDownloadResult.Complete>(result)
        assertEquals("\"v1\"", host.requests.single().header("If-Range"))
        assertTrue(files.file("aa", region.build)!!.readBytes().contentEquals(bytes))
    }

    @Test
    fun aPartialFileWithNoSavedEntityTagStartsAgainWithoutARange() = runBlocking {
        val host = RegionTestHost(bytes)
        partWith(ByteArray(1000) { 9 })
        val row = pendingRow(region, etag = null, done = 1000L).also { dao.upsert(it) }

        val result = download(host).download(row)

        assertIs<RegionDownloadResult.Complete>(result)
        assertEquals(null, host.requests.single().header("Range"))
        assertEquals(null, host.requests.single().header("If-Range"))
    }

    @Test
    fun aFileThatDoesNotMatchItsHashIsDeletedAndTheRowIsMarkedCorrupt() = runBlocking {
        val wrong = bytes.copyOf().also { it[100] = (it[100] + 1).toByte() }
        val host = RegionTestHost(wrong)
        val row = pendingRow(region).also { dao.upsert(it) }

        val result = download(host).download(row)

        assertEquals(RegionDownloadResult.Corrupt, result)
        assertFalse(files.file("aa", region.build)!!.exists())
        assertFalse(files.partFile("aa", region.build)!!.exists())
        assertEquals(MapRegionRow.STATE_CORRUPT, dao.get("aa", region.build)?.state)
        assertEquals(0L, dao.get("aa", region.build)?.doneBytes)
    }

    @Test
    fun tooLittleFreeStorageStopsBeforeTheRequestAndNamesTheNeed() = runBlocking {
        val host = RegionTestHost(bytes)
        freeSpace = size.toLong()
        val row = pendingRow(region).also { dao.upsert(it) }

        val result = download(host).download(row)

        val need = assertIs<RegionDownloadResult.NeedsStorage>(result)
        assertEquals(size + size / 10L, need.bytes)
        assertTrue(host.requests.isEmpty())
    }

    @Test
    fun aFullStorageErrorIsFoundByItsTextAndOtherErrorsAreNot() {
        assertTrue(RegionFileDownload.isStorageFull(IOException("write failed: ENOSPC (No space left on device)")))
        assertTrue(RegionFileDownload.isStorageFull(IOException("outer", IOException("No space left on device"))))
        assertFalse(RegionFileDownload.isStorageFull(IOException("connection reset")))
        assertFalse(RegionFileDownload.isStorageFull(null))
    }

    @Test
    fun aContentRangeIsReadOnlyWhenItIsWellFormed() {
        assertEquals(Triple(10L, 99L, 100L), RegionFileDownload.parseContentRange("bytes 10-99/100"))
        assertEquals(null, RegionFileDownload.parseContentRange("bytes 10-99/*"))
        assertEquals(null, RegionFileDownload.parseContentRange("bytes 99-10/100"))
        assertEquals(null, RegionFileDownload.parseContentRange("bytes 10-100/100"))
        assertEquals(null, RegionFileDownload.parseContentRange("items 1-2/3"))
        assertEquals(null, RegionFileDownload.parseContentRange(null))
    }

    @Test
    fun aCancelKeepsThePartialFileAndItsSavedProgressForTheNextEvent() = runBlocking {
        val host = RegionTestHost(bytes)
        val row = pendingRow(region).also { dao.upsert(it) }
        lateinit var job: Job
        host.onRead = { total -> if (total >= 100_000) job.cancel() }
        var cancelled = false

        job = launch(Dispatchers.Default) {
            try {
                download(host, saveEveryBytes = 1).download(row)
            } catch (e: CancellationException) {
                cancelled = true
                throw e
            } catch (e: IOException) {
                cancelled = true
            }
        }
        job.join()

        assertTrue(cancelled || job.isCancelled)
        val part = files.partFile("aa", region.build)!!
        assertTrue(part.isFile && part.length() > 0, "the part stays")
        assertFalse(files.file("aa", region.build)!!.exists())
        val saved = assertNotNull(dao.get("aa", region.build))
        assertEquals(part.length(), saved.doneBytes)
        assertEquals("\"v1\"", saved.etag)
        assertEquals(MapRegionRow.STATE_PENDING, saved.state)
        assertEquals(0, running.current().regionFiles.size)

        // The next event resumes from the saved byte and finishes.
        val next = RegionTestHost(bytes)
        val result = download(next).download(saved)
        assertIs<RegionDownloadResult.Complete>(result)
        assertEquals("bytes=${saved.doneBytes}-", next.requests.single().header("Range"))
        assertTrue(files.file("aa", region.build)!!.readBytes().contentEquals(bytes))
    }

    @Test
    fun aRegionThatTheUserRemovedMidDownloadStopsAndKeepsNothing() = runBlocking {
        val host = RegionTestHost(bytes)
        // The row is not in the store: the first progress save finds it gone.
        val result = download(host, saveEveryBytes = 1).download(pendingRow(region))

        assertEquals(RegionDownloadResult.Failed(RegionDownloadFailure.Removed), result)
        assertFalse(files.partFile("aa", region.build)!!.exists())
        assertFalse(files.file("aa", region.build)!!.exists())
    }

    @Test
    fun anErrorStatusANetworkErrorAndABadLengthEachGiveOneResultAndNoRetry() = runBlocking {
        val row = pendingRow(region).also { dao.upsert(it) }

        val notFound = RegionTestHost(bytes).apply { status = 404 }
        assertEquals(RegionDownloadResult.Failed(RegionDownloadFailure.Server), download(notFound).download(row))
        assertEquals(1, notFound.requests.size)

        val broken = RegionTestHost(bytes).apply { failWith = IOException("connection reset") }
        assertEquals(RegionDownloadResult.Failed(RegionDownloadFailure.Network), download(broken).download(row))
        assertEquals(1, broken.requests.size)

        val shorter = RegionTestHost(bytes).apply { announcedLength = bytes.size - 1L }
        assertEquals(RegionDownloadResult.Failed(RegionDownloadFailure.BadResponse), download(shorter).download(row))
        assertEquals(1, shorter.requests.size)
    }

    @Test
    fun aHostThatSendsMoreBytesThanTheManifestSaysIsStoppedAndTheFileIsDropped() = runBlocking {
        val row = pendingRow(region).also { dao.upsert(it) }
        val host = RegionTestHost(bytes + ByteArray(5000)).apply { announcedLength = -1L }

        val result = download(host).download(row)

        assertEquals(RegionDownloadResult.Failed(RegionDownloadFailure.TooLarge), result)
        assertFalse(files.partFile("aa", region.build)!!.exists())
    }

    @Test
    fun aHostThatClosesEarlyLeavesTheBytesThatArrivedForTheNextResume() = runBlocking {
        val row = pendingRow(region).also { dao.upsert(it) }
        val host = RegionTestHost(bytes.copyOf(size / 3)).apply { announcedLength = -1L }

        val result = download(host).download(row)

        assertEquals(RegionDownloadResult.Failed(RegionDownloadFailure.Network), result)
        assertEquals((size / 3).toLong(), files.partFile("aa", region.build)!!.length())
        assertEquals((size / 3).toLong(), dao.get("aa", region.build)?.doneBytes)
    }

    @Test
    fun aRowWithAnInvalidRegionIdIsNotAllowedAndNoRequestIsSent() = runBlocking {
        val host = RegionTestHost(bytes)
        val result = download(host).download(pendingRow(region).copy(id = "../x"))
        assertEquals(RegionDownloadResult.Failed(RegionDownloadFailure.NotAllowed), result)
        assertTrue(host.requests.isEmpty())
    }

    @Test
    fun theRequestLogHoldsOneRowForTheRequestAndNoRowIsLostWhenTheDownloadEnds() = runBlocking {
        val host = RegionTestHost(bytes)
        val row = pendingRow(region).also { dao.upsert(it) }

        download(host).download(row)

        val rows = harness.rows()
        assertEquals(1, rows.size)
        assertEquals(200, rows.single().status)
        assertEquals(size.toLong(), rows.single().bytesIn)
    }
}
