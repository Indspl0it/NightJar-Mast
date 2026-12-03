package dev.nightjar.mast.app.wiring.export

import dev.nightjar.mast.core.api.model.detection.IncidentId
import dev.nightjar.mast.core.api.service.platform.ExportBundle
import dev.nightjar.mast.core.api.service.platform.ExportFormat
import dev.nightjar.mast.core.api.service.platform.ExportRequest
import dev.nightjar.mast.core.api.service.platform.ExportResult
import dev.nightjar.mast.dal.api.plugin.SimSlot
import dev.nightjar.mast.store.export.bundle.ExportOutcome
import dev.nightjar.mast.store.export.bundle.FailReason
import dev.nightjar.mast.store.export.bundle.RawFileSource
import dev.nightjar.mast.store.export.collect.ExportSelection
import dev.nightjar.mast.store.export.redact.RedactionProfile
import dev.nightjar.mast.ui.incident.export.ExportFormatIds
import dev.nightjar.mast.ui.incident.export.ExportProgress
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayInputStream
import java.io.File
import java.io.OutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import dev.nightjar.mast.store.export.bundle.ExportRequest as BundleRequest

class StoreExporterTest {

    private val asked = mutableListOf<BundleRequest>()
    private val file = File("bundle.zip")
    private var outcome: ExportOutcome = ExportOutcome.Ready(
        exportId = 4,
        file = file,
        sizeBytes = 1_234,
        sha256 = "aa",
        chainHead = "bb",
        recordCount = 12,
        redaction = RedactionProfile.DEFAULT,
    )

    private fun exporter(locationOf: (File) -> String = { "content://dev.nightjar.mast.exports/${it.name}" }) =
        StoreExporter(assemble = { asked += it; outcome }, locationOf = locationOf)

    @Test
    fun aWindowGivesARangeWithMaskingByDefaultAndTheBundleIsWritten() = runTest {
        val result = exporter().export(ExportRequest(fromMs = 1_000, toMs = 2_000))

        assertEquals(ExportResult.Written("content://dev.nightjar.mast.exports/bundle.zip", 12, "bb", 1_234), result)
        assertEquals(BundleRequest(ExportSelection.Range(1_000, 2_000), includeIdentifiers = false), asked.single().copy(onRecords = null))
    }

    @Test
    fun incidentIdsGiveAnIncidentSelectionAndMaskingOffAsksForIdentifiers() = runTest {
        exporter().export(ExportRequest(fromMs = 0, toMs = 5, incidentIds = setOf(IncidentId(7), IncidentId(9)), redact = false))

        assertEquals(
            BundleRequest(ExportSelection.Incidents(setOf(7L, 9L)), includeIdentifiers = true),
            asked.single().copy(onRecords = null),
        )
    }

    @Test
    fun theLocationChoiceGoesToTheBundleAndIsOffByDefault() = runTest {
        exporter().export(ExportRequest(fromMs = 1_000, toMs = 2_000, includeLocation = true))
        exporter().export(ExportRequest(fromMs = 1_000, toMs = 2_000))

        assertEquals(true, asked.first().includeLocation)
        assertEquals(false, asked.last().includeLocation)
    }

    @Test
    fun invalidRequestsAreRefusedAndNothingIsAssembled() = runTest {
        val exporter = exporter()
        assertEquals(
            ExportResult.Refused(StoreExporter.REFUSED_FORMAT),
            exporter.export(ExportRequest(fromMs = 0, toMs = 5, formatId = "other/1")),
        )
        assertEquals(
            ExportResult.Refused(StoreExporter.REFUSED_SIMS),
            exporter.export(ExportRequest(fromMs = 0, toMs = 5, sims = setOf(SimSlot(0)))),
        )
        assertEquals(ExportResult.Refused(StoreExporter.REFUSED_SELECTION), exporter.export(ExportRequest(fromMs = 5, toMs = 5)))
        assertEquals(
            ExportResult.Refused(StoreExporter.REFUSED_SELECTION),
            exporter.export(ExportRequest(fromMs = 9, toMs = 5, incidentIds = setOf(IncidentId(1)))),
        )
        assertEquals(
            ExportResult.Refused(StoreExporter.REFUSED_SELECTION),
            exporter.export(ExportRequest(fromMs = 0, toMs = 5, incidentIds = setOf(IncidentId(0)))),
        )
        assertTrue(asked.isEmpty())
    }

    @Test
    fun outcomesMapToResultsWithFixedTexts() = runTest {
        outcome = ExportOutcome.AuthenticationRequired
        assertEquals(ExportResult.Refused(StoreExporter.REFUSED_AUTH), exporter().export(ExportRequest(0, 5)))

        outcome = ExportOutcome.Failed(FailReason.STORAGE)
        assertEquals(ExportResult.Failed("export_failed_storage"), exporter().export(ExportRequest(0, 5)))
    }

    @Test
    fun theStepsOfAFinishedBundleAreReadingThenSavingThenSaved() = runTest {
        val steps = mutableListOf<ExportProgress?>()
        val saved = mutableListOf<File>()
        val exporter = StoreExporter(
            assemble = { request -> request.onRecords?.invoke(500L); outcome },
            locationOf = { "content://dev.nightjar.mast.exports/${it.name}" },
            progress = { steps += it },
            saveCopy = { saved += it; true },
        )
        exporter.export(ExportRequest(0, 5))
        val expected: List<ExportProgress?> =
            listOf(ExportProgress.Reading(0L), ExportProgress.Reading(500L), ExportProgress.Saving, ExportProgress.Saved)
        assertEquals(expected, steps)
        assertEquals(listOf(file), saved)
    }

    @Test
    fun aFailedSaveKeepsTheResultAndReportsTheFailure() = runTest {
        val steps = mutableListOf<ExportProgress?>()
        val exporter = StoreExporter(
            assemble = { outcome },
            locationOf = { "content://dev.nightjar.mast.exports/${it.name}" },
            progress = { steps += it },
            saveCopy = { false },
        )
        val result = exporter.export(ExportRequest(0, 5))
        assertTrue(result is ExportResult.Written)
        assertEquals(ExportProgress.SaveFailed, steps.last())
    }

    @Test
    fun aSaveThatThrowsKeepsTheResultAndReportsTheFailure() = runTest {
        val steps = mutableListOf<ExportProgress?>()
        val exporter = StoreExporter(
            assemble = { outcome },
            locationOf = { "content://dev.nightjar.mast.exports/${it.name}" },
            progress = { steps += it },
            saveCopy = { throw IllegalStateException("media store") },
        )
        assertTrue(exporter.export(ExportRequest(0, 5)) is ExportResult.Written)
        assertEquals(ExportProgress.SaveFailed, steps.last())
    }

    @Test
    fun anExportThatFailsEndsItsProgress() = runTest {
        outcome = ExportOutcome.Failed(FailReason.STORAGE)
        val steps = mutableListOf<ExportProgress?>()
        StoreExporter(assemble = { outcome }, locationOf = { "" }, progress = { steps += it }).export(ExportRequest(0, 5))
        assertEquals(null, steps.last())
    }

    @Test
    fun aLocationThatCannotBeMadeIsAFailure() = runTest {
        val result = exporter(locationOf = { throw IllegalArgumentException("outside the export folder") })
            .export(ExportRequest(0, 5))
        assertEquals(ExportResult.Failed(StoreExporter.FAILED_LOCATION), result)
    }

    @Test
    fun anAssemblerThatThrowsIsAFailure() = runTest {
        val failing = StoreExporter(assemble = { throw IllegalStateException("graph") }, locationOf = { "" })
        assertEquals(ExportResult.Failed(StoreExporter.FAILED_INTERNAL), failing.export(ExportRequest(0, 5)))
    }

    @Test
    fun aCancellationFromBelowWhileTheCallerRunsIsAFailure() = runTest {
        // A store commit that ended cancelled must not end the export without an outcome.
        val stray = StoreExporter(assemble = { throw CancellationException("commit") }, locationOf = { "" })
        assertEquals(ExportResult.Failed(StoreExporter.FAILED_INTERNAL), stray.export(ExportRequest(0, 5)))
    }

    @Test
    fun aCancelOfTheCallerPassesThrough() = runTest {
        val waiting = StoreExporter(assemble = { awaitCancellation() }, locationOf = { "" })
        var thrown: Throwable? = null
        val job = launch(start = CoroutineStart.UNDISPATCHED) {
            try {
                waiting.export(ExportRequest(0, 5))
            } catch (e: CancellationException) {
                thrown = e
                throw e
            }
        }
        job.cancel()
        job.join()
        assertTrue(thrown is CancellationException)
    }

    @Test
    fun everyExportLogsOneLineWithItsOutcome() = runTest {
        val lines = mutableListOf<String>()
        val failing = StoreExporter(
            assemble = { throw IllegalStateException("graph") },
            locationOf = { "" },
            log = { lines += it },
        )
        failing.export(ExportRequest(0, 5))
        assertEquals(1, lines.size)
        assertTrue(lines.single().contains("failed"), lines.single())
    }

    private data class RawAsk(val fromMs: Long, val toMs: Long, val ids: Set<Long>, val filtered: Boolean)

    private val rawAsks = mutableListOf<RawAsk>()
    private val slice = RawFileSource("raw/slice-1.qmdl", 1_000, identifiersRemoved = true) { ByteArrayInputStream(byteArrayOf(1)) }

    private fun rawExporter() = StoreExporter(
        assemble = { asked += it; outcome },
        locationOf = { "content://dev.nightjar.mast.exports/${it.name}" },
        rawFiles = { fromMs, toMs, ids, filtered -> rawAsks += RawAsk(fromMs, toMs, ids, filtered); listOf(slice) },
    )

    @Test
    fun rawFilesAskedForWithMaskingAreTheFilteredSlicesOfTheWindow() = runTest {
        rawExporter().export(ExportRequest(fromMs = 1_000, toMs = 2_000, includeRaw = true))

        assertEquals(listOf(RawAsk(1_000, 2_000, emptySet(), filtered = true)), rawAsks)
        assertEquals(listOf(slice), asked.single().rawFiles)
        assertEquals(false, asked.single().includeIdentifiers)
    }

    @Test
    fun rawFilesWithMaskingOffAreAsRecordedAndUseTheIncidentIds() = runTest {
        rawExporter().export(ExportRequest(fromMs = 0, toMs = 5, incidentIds = setOf(IncidentId(7)), includeRaw = true, redact = false))

        assertEquals(listOf(RawAsk(0, 5, setOf(7L), filtered = false)), rawAsks)
    }

    @Test
    fun withoutTheRawRequestNoSliceIsRead() = runTest {
        rawExporter().export(ExportRequest(fromMs = 1_000, toMs = 2_000))

        assertTrue(rawAsks.isEmpty())
        assertTrue(asked.single().rawFiles.isEmpty())
    }

    @Test
    fun aSliceReadFailureIsAFixedFailureAndNothingIsAssembled() = runTest {
        val failing = StoreExporter(
            assemble = { asked += it; outcome },
            locationOf = { "" },
            rawFiles = { _, _, _, _ -> throw java.io.IOException("store") },
        )

        assertEquals(ExportResult.Failed(StoreExporter.FAILED_INTERNAL), failing.export(ExportRequest(0, 5, includeRaw = true)))
        assertTrue(asked.isEmpty())
    }

    @get:Rule
    val temp = TemporaryFolder()

    private val recordLines = listOf(
        """{"data":{"kind":"cell_change","sim":0},"hash":"h1","i":0,"prev":"p0","ts":1000,"type":"event"}""",
        """{"data":{"id":7,"verdict":"likely"},"hash":"h2","i":1,"prev":"h1","ts":2000,"type":"incident"}""",
    )
    private val pdfBytes = "%PDF-1.4 summary".toByteArray()

    /** A finished bundle in a temporary export folder, as the assembler leaves it. */
    private fun bundle(records: List<String> = recordLines, raw: Map<String, ByteArray> = emptyMap()): File {
        val file = File(temp.root, "nightjar-evidence-20261124-1000.zip")
        ZipOutputStream(file.outputStream()).use { zip ->
            zip.putNextEntry(ZipEntry("records.jsonl"))
            records.forEach { zip.write((it + "\n").toByteArray()) }
            zip.closeEntry()
            zip.putNextEntry(ZipEntry("summary.pdf"))
            zip.write(pdfBytes)
            zip.closeEntry()
            raw.forEach { (path, bytes) ->
                zip.putNextEntry(ZipEntry(path))
                zip.write(bytes)
                zip.closeEntry()
            }
            zip.putNextEntry(ZipEntry("manifest.json"))
            zip.write("{}".toByteArray())
            zip.closeEntry()
        }
        return file
    }

    private fun ready(file: File) = ExportOutcome.Ready(4, file, file.length(), "aa", "bb", 2, RedactionProfile.DEFAULT)

    /** A PCAP format that writes the paths and sizes of the raw files it gets. */
    private class ListingFormat : ExportFormat {
        val requests = mutableListOf<ExportRequest>()
        override val id: String = StoreExporter.PCAP
        override val mimeType: String = "application/vnd.tcpdump.pcap"
        override val fileExtension: String = "pcap"
        override suspend fun write(bundle: ExportBundle, sink: OutputStream) {
            requests += bundle.request
            bundle.rawFiles().forEach { raw ->
                val content = raw.open().use { it.readBytes() }
                sink.write("${raw.path}:${raw.size}:${content.size}\n".toByteArray())
            }
        }
    }

    private fun formatExporter(file: File, format: ExportFormat? = null) = StoreExporter(
        assemble = { asked += it; ready(file) },
        locationOf = { "content://dev.nightjar.mast.exports/${it.name}" },
        formats = listOfNotNull(format).associateBy { it.id },
    )

    @Test
    fun theSummaryChoiceSharesThePdfOfTheBundleAndRemovesTheBundle() = runTest {
        val zip = bundle()

        val result = formatExporter(zip).export(ExportRequest(0, 5, formatId = StoreExporter.SUMMARY_PDF)) as ExportResult.Written

        val pdf = File(temp.root, "nightjar-evidence-20261124-1000.pdf")
        assertEquals("content://dev.nightjar.mast.exports/${pdf.name}", result.location)
        assertEquals(pdfBytes.toList(), pdf.readBytes().toList())
        assertEquals(pdf.length(), result.bytes)
        assertFalse(zip.exists())
        assertEquals(false, asked.single().includeIdentifiers)
    }

    @Test
    fun aSingleFileIsRecordedInTheLogInPlaceOfTheBundle() = runTest {
        val zip = bundle()
        val recorded = mutableListOf<Pair<Long, File>>()
        val exporter = StoreExporter(
            assemble = { ready(zip) },
            locationOf = { "content://dev.nightjar.mast.exports/${it.name}" },
            recordFile = { id, file -> recorded += id to file },
        )

        exporter.export(ExportRequest(0, 5, formatId = StoreExporter.SUMMARY_PDF)) as ExportResult.Written

        assertEquals(listOf(4L to File(temp.root, "nightjar-evidence-20261124-1000.pdf")), recorded)
    }

    @Test
    fun aFailedLogUpdateStillSharesTheFile() = runTest {
        val zip = bundle()
        val exporter = StoreExporter(
            assemble = { ready(zip) },
            locationOf = { "content://dev.nightjar.mast.exports/${it.name}" },
            recordFile = { _, _ -> throw IllegalStateException("disk") },
        )

        val result = exporter.export(ExportRequest(0, 5, formatId = StoreExporter.SUMMARY_PDF))

        assertTrue(result is ExportResult.Written)
    }

    @Test
    fun theBundleItselfIsNotRecordedAgain() = runTest {
        val zip = bundle()
        val recorded = mutableListOf<Long>()
        val exporter = StoreExporter(
            assemble = { ready(zip) },
            locationOf = { "content://dev.nightjar.mast.exports/${it.name}" },
            recordFile = { id, _ -> recorded += id },
        )

        exporter.export(ExportRequest(0, 5))

        assertTrue(recorded.isEmpty())
        assertTrue(zip.exists())
    }

    @Test
    fun theFullLogChoiceWritesOneTextLinePerRecord() = runTest {
        val zip = bundle()

        val result = formatExporter(zip).export(ExportRequest(0, 5, formatId = StoreExporter.FULL_LOG_TEXT)) as ExportResult.Written

        val text = File(temp.root, "nightjar-evidence-20261124-1000.txt").readText()
        assertEquals(
            "1970-01-01T00:00:01Z\tevent\t{\"kind\":\"cell_change\",\"sim\":0}\n" +
                "1970-01-01T00:00:02Z\tincident\t{\"id\":7,\"verdict\":\"likely\"}\n",
            text,
        )
        assertTrue(result.location.endsWith(".txt"))
        assertFalse(zip.exists())
    }

    @Test
    fun aFullLogWithNoRecordIsEmptyAndLeavesNoFile() = runTest {
        val zip = bundle(records = emptyList())

        assertEquals(ExportResult.Empty, formatExporter(zip).export(ExportRequest(0, 5, formatId = StoreExporter.FULL_LOG_TEXT)))
        assertEquals(emptyList<String>(), temp.root.list()!!.toList())
    }

    @Test
    fun theEvidencePackChoiceGivesTheRawFilesOfTheBundleToThePcapFormat() = runTest {
        val zip = bundle(raw = mapOf("raw/slice-2.qmdl" to ByteArray(3), "raw/slice-1.qmdl" to ByteArray(5)))
        val format = ListingFormat()
        val request = ExportRequest(0, 5, includeRaw = true, formatId = StoreExporter.PCAP)

        val result = formatExporter(zip, format).export(request) as ExportResult.Written

        val pcap = File(temp.root, "nightjar-evidence-20261124-1000.pcap")
        assertEquals("raw/slice-1.qmdl:5:5\nraw/slice-2.qmdl:3:3\n", pcap.readText())
        assertEquals(request, format.requests.single())
        assertTrue(result.location.endsWith(".pcap"))
        assertFalse(zip.exists())
    }

    @Test
    fun anEvidencePackWithoutAModemLogIsEmpty() = runTest {
        val zip = bundle()

        val result = formatExporter(zip, ListingFormat()).export(ExportRequest(0, 5, includeRaw = true, formatId = StoreExporter.PCAP))

        assertEquals(ExportResult.Empty, result)
        assertEquals(emptyList<String>(), temp.root.list()!!.toList())
    }

    @Test
    fun theEvidencePackIsRefusedWhenNoPcapFormatIsInTheBuild() = runTest {
        val result = formatExporter(bundle()).export(ExportRequest(0, 5, formatId = StoreExporter.PCAP))

        assertEquals(ExportResult.Refused(StoreExporter.REFUSED_FORMAT), result)
        assertTrue(asked.isEmpty())
    }

    @Test
    fun aBrokenBundleIsAFixedFailureAndLeavesNoFile() = runTest {
        val zip = bundle(records = listOf("not json"))

        val result = formatExporter(zip).export(ExportRequest(0, 5, formatId = StoreExporter.FULL_LOG_TEXT))

        assertEquals(ExportResult.Failed(StoreExporter.FAILED_FORMAT), result)
        assertEquals(emptyList<String>(), temp.root.list()!!.toList())
    }

    @Test
    fun theFormatIdsOfTheSheetAreTheFormatIdsOfTheExporter() {
        assertEquals(StoreExporter.SUMMARY_PDF, ExportFormatIds.SUMMARY_PDF)
        assertEquals(StoreExporter.PCAP, ExportFormatIds.EVIDENCE_PCAP)
        assertEquals(StoreExporter.FULL_LOG_TEXT, ExportFormatIds.FULL_LOG_TEXT)
    }
}
