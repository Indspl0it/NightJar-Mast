package dev.nightjar.mast.app.wiring.export

import dev.nightjar.mast.core.api.service.platform.ExportRequest
import dev.nightjar.mast.store.api.RawSliceRow
import dev.nightjar.mast.store.api.RawSliceState
import dev.nightjar.mast.store.export.bundle.BundleLimits
import dev.nightjar.mast.store.export.collect.CollectedRecord
import dev.nightjar.mast.store.export.collect.ExportSelection
import dev.nightjar.mast.store.export.collect.RecordType
import dev.nightjar.mast.store.export.html.SummaryModel
import dev.nightjar.mast.store.export.html.SummaryModelBuilder
import dev.nightjar.mast.store.export.qmdl.QmdlSliceExporter
import dev.nightjar.mast.store.export.redact.RedactionEngine
import dev.nightjar.mast.store.export.redact.RedactionProfile
import dev.nightjar.mast.store.export.redact.RedactionResult
import dev.nightjar.mast.ui.incident.export.ExportSizeEstimate
import dev.nightjar.mast.ui.incident.export.ExportSizeEstimator
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.withContext
import java.io.OutputStream
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.EmptyCoroutineContext

/**
 * Estimates the size of an export of the export sheet from the store, without writing a file.
 *
 * - Full log: the exact size of the text lines of the records that the redaction keeps.
 * - Summary PDF: the size of the summary PDF of the same records, rendered to a counter.
 * - Evidence pack (PCAP): the size of the complete QMDL slices of the selection, at most as many
 *   as one export holds. The pcap keeps only some of their messages, so this is the largest size.
 * - The signed bundle and unknown formats have no estimate.
 *
 * The estimate reads the same records as the export, with the same redaction profile, so it never
 * needs the fresh authentication: nothing leaves the memory. Any failure gives no estimate.
 *
 * @param records the records of a selection, as the collector gives them for an export.
 * @param qmdlSizes the bytes of the complete QMDL slices of a window and incident IDs.
 * @param summaryPdf renders the summary PDF of a model to a stream.
 * @param io the context of the store reads.
 * @param wallMs the wall clock.
 */
class StoreExportSizeEstimator(
    private val records: (ExportSelection, Long) -> Flow<CollectedRecord>,
    private val qmdlSizes: suspend (fromMs: Long, toMs: Long, incidentIds: Set<Long>) -> Long,
    private val summaryPdf: (SummaryModel, OutputStream) -> Unit,
    private val io: CoroutineContext = EmptyCoroutineContext,
    private val wallMs: () -> Long = System::currentTimeMillis,
    private val limits: BundleLimits = BundleLimits(),
) : ExportSizeEstimator {

    override suspend fun estimate(request: ExportRequest): ExportSizeEstimate? {
        if (request.sims.isNotEmpty()) return null
        val selection = selectionOf(request) ?: return null
        return try {
            withContext(io) {
                when (request.formatId) {
                    StoreExporter.FULL_LOG_TEXT -> ExportSizeEstimate(fullLogBytes(selection, request.redact, request.includeLocation), upperBound = false)
                    StoreExporter.SUMMARY_PDF -> ExportSizeEstimate(summaryBytes(selection, request), upperBound = false)
                    StoreExporter.PCAP -> {
                        val ids = (selection as? ExportSelection.Incidents)?.incidentIds ?: emptySet()
                        ExportSizeEstimate(qmdlSizes(request.fromMs, request.toMs, ids).coerceAtLeast(0L), upperBound = true)
                    }
                    else -> null
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            null
        }
    }

    private suspend fun fullLogBytes(selection: ExportSelection, redact: Boolean, location: Boolean): Long {
        val engine = engineFor(redact, location)
        var bytes = 0L
        records(selection, wallMs()).collect { record ->
            val kept = (engine.redact(record) as? RedactionResult.Kept)?.record ?: return@collect
            val line = DerivedExports.textLine(DerivedExports.BundleLine(kept.type, kept.ts, kept.data))
            bytes = saturatingAdd(bytes, line.toByteArray(Charsets.UTF_8).size.toLong())
        }
        return bytes
    }

    private suspend fun summaryBytes(selection: ExportSelection, request: ExportRequest): Long {
        val engine = engineFor(request.redact, request.includeLocation)
        val kept = ArrayList<CollectedRecord>()
        var events = 0
        var others = 0
        val now = wallMs()
        records(selection, now).collect { record ->
            val result = engine.redact(record) as? RedactionResult.Kept ?: return@collect
            when (result.record.type) {
                RecordType.EVENT -> if (events < limits.maxSummaryEvents) {
                    kept += result.record
                    events++
                }
                RecordType.INCIDENT, RecordType.FINDING -> if (others < limits.maxSummaryRecords) {
                    kept += result.record
                    others++
                }
            }
        }
        val range = selection as? ExportSelection.Range
        val model = SummaryModelBuilder.build(
            records = kept,
            redaction = engine.profile,
            createdMs = now,
            fromMs = range?.fromMs,
            toMs = range?.toMs,
        )
        val counter = CountingOutputStream()
        summaryPdf(model, counter)
        return counter.count
    }

    private fun engineFor(redact: Boolean, location: Boolean) = RedactionEngine(
        if (redact) RedactionProfile.DEFAULT else RedactionProfile.UNREDACTED,
        includeLocation = location,
    )

    /** Counts the bytes written to it and keeps none. */
    private class CountingOutputStream : OutputStream() {
        var count: Long = 0L
            private set

        override fun write(b: Int) {
            count = saturatingAdd(count, 1L)
        }

        override fun write(b: ByteArray, off: Int, len: Int) {
            count = saturatingAdd(count, len.toLong())
        }
    }

    companion object {
        /** The selection of [request], as the exporter makes it, or null when the exporter refuses it. */
        fun selectionOf(request: ExportRequest): ExportSelection? = try {
            if (request.incidentIds.isEmpty()) {
                ExportSelection.Range(request.fromMs, request.toMs)
            } else if (request.fromMs >= request.toMs) {
                null
            } else {
                ExportSelection.Incidents(request.incidentIds.mapTo(HashSet()) { it.value })
            }
        } catch (e: IllegalArgumentException) {
            null
        }

        /**
         * The bytes of the complete QMDL slices in [rows], each slice once, at most as many slices as
         * one export holds, in the order that the slice exporter picks them.
         */
        fun qmdlBytes(rows: List<RawSliceRow>): Long = rows
            .filter { it.kind == QmdlSliceExporter.KIND_QMDL && it.state == RawSliceState.COMPLETE && it.sizeBytes > 0 }
            .distinctBy { it.id }
            .sortedWith(compareBy({ it.fromMs }, { it.id }))
            .take(QmdlSliceExporter.DEFAULT_MAX_SLICES)
            .fold(0L) { total, row -> saturatingAdd(total, row.sizeBytes) }

        private fun saturatingAdd(a: Long, b: Long): Long = if (b > Long.MAX_VALUE - a) Long.MAX_VALUE else a + b
    }
}
