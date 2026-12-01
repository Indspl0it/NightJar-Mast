package dev.nightjar.mast.app.wiring.export

import dev.nightjar.mast.core.api.model.detection.IncidentId
import dev.nightjar.mast.core.api.service.platform.ExportRequest
import dev.nightjar.mast.store.api.RawSliceRow
import dev.nightjar.mast.store.api.RawSliceState
import dev.nightjar.mast.store.export.chain.JsonInt
import dev.nightjar.mast.store.export.chain.JsonObject
import dev.nightjar.mast.store.export.chain.JsonString
import dev.nightjar.mast.store.export.collect.CollectedRecord
import dev.nightjar.mast.store.export.collect.ExportSelection
import dev.nightjar.mast.store.export.collect.RecordType
import dev.nightjar.mast.store.export.html.SummaryModel
import dev.nightjar.mast.store.export.redact.RedactionEngine
import dev.nightjar.mast.store.export.redact.RedactionProfile
import dev.nightjar.mast.store.export.redact.RedactionResult
import dev.nightjar.mast.ui.incident.export.ExportSizeEstimate
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.runTest
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class StoreExportSizeEstimatorTest {

    private val records = listOf(
        CollectedRecord(RecordType.EVENT, 1_000, JsonObject("kind" to JsonString("cell_change"), "sim" to JsonInt(0))),
        CollectedRecord(RecordType.INCIDENT, 2_000, JsonObject("id" to JsonInt(7), "verdict" to JsonString("likely"))),
    )
    private val selections = mutableListOf<ExportSelection>()
    private val models = mutableListOf<SummaryModel>()
    private val qmdlAsks = mutableListOf<Triple<Long, Long, Set<Long>>>()

    private fun estimator(
        source: (ExportSelection, Long) -> Flow<CollectedRecord> = { selection, _ -> selections += selection; flowOf(*records.toTypedArray()) },
    ) = StoreExportSizeEstimator(
        records = source,
        qmdlSizes = { from, to, ids -> qmdlAsks += Triple(from, to, ids); 50_000L },
        summaryPdf = { model, out ->
            models += model
            out.write(ByteArray(1_234))
        },
        wallMs = { 10_000L },
    )

    /** The full log size of [records] as the exporter writes it after [profile]. */
    private fun textBytes(profile: RedactionProfile): Long {
        val engine = RedactionEngine(profile)
        return records.sumOf { record ->
            val kept = (engine.redact(record) as? RedactionResult.Kept)?.record ?: return@sumOf 0L
            DerivedExports.textLine(DerivedExports.BundleLine(kept.type, kept.ts, kept.data)).toByteArray().size.toLong()
        }
    }

    @Test
    fun theFullLogEstimateIsTheSizeOfTheTextLinesAfterTheRedaction() = runTest {
        val masked = estimator().estimate(ExportRequest(0, 5_000, formatId = StoreExporter.FULL_LOG_TEXT))
        val unmasked = estimator().estimate(ExportRequest(0, 5_000, redact = false, formatId = StoreExporter.FULL_LOG_TEXT))

        assertEquals(ExportSizeEstimate(textBytes(RedactionProfile.DEFAULT), upperBound = false), masked)
        assertEquals(ExportSizeEstimate(textBytes(RedactionProfile.UNREDACTED), upperBound = false), unmasked)
        assertEquals(ExportSelection.Range(0, 5_000), selections.first())
    }

    @Test
    fun theSummaryEstimateIsTheSizeOfTheRenderedPdf() = runTest {
        val estimate = estimator().estimate(ExportRequest(0, 5_000, formatId = StoreExporter.SUMMARY_PDF))

        assertEquals(ExportSizeEstimate(1_234, upperBound = false), estimate)
        assertEquals(1, models.size)
    }

    @Test
    fun theEvidencePackEstimateIsTheLargestSizeFromTheModemLogOfTheIncidents() = runTest {
        val estimate = estimator().estimate(
            ExportRequest(100, 5_000, incidentIds = setOf(IncidentId(7)), includeRaw = true, formatId = StoreExporter.PCAP),
        )

        assertEquals(ExportSizeEstimate(50_000, upperBound = true), estimate)
        assertEquals(Triple(100L, 5_000L, setOf(7L)), qmdlAsks.single())
        assertTrue(selections.isEmpty())
    }

    @Test
    fun theBundleARefusedRequestAndAFailureHaveNoEstimate() = runTest {
        assertNull(estimator().estimate(ExportRequest(0, 5_000)))
        assertNull(estimator().estimate(ExportRequest(9, 5, incidentIds = setOf(IncidentId(1)), formatId = StoreExporter.SUMMARY_PDF)))
        val failing = estimator(source = { _, _ -> flow { error("store") } })
        assertNull(failing.estimate(ExportRequest(0, 5_000, formatId = StoreExporter.FULL_LOG_TEXT)))
    }

    @Test
    fun qmdlBytesCountEachCompleteQmdlSliceOnce() {
        fun slice(id: Long, kind: String = "qmdl", state: String = RawSliceState.COMPLETE, size: Long = 100) = RawSliceRow(
            id = id, kind = kind, fromMs = id, toMs = id + 1, fileName = "s$id", sizeBytes = size, sha256 = "",
            reason = "incident", state = state, createdMs = 0,
        )
        val rows = listOf(
            slice(1),
            slice(1),
            slice(2, size = 250),
            slice(3, kind = "pcap"),
            slice(4, state = RawSliceState.WRITING),
            slice(5, size = 0),
        )

        assertEquals(350L, StoreExportSizeEstimator.qmdlBytes(rows))
    }
}
