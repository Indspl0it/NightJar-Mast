package dev.nightjar.mast.app.wiring.export

import dev.nightjar.mast.core.api.service.platform.ExportFormat
import dev.nightjar.mast.core.api.service.platform.ExportRequest
import dev.nightjar.mast.core.api.service.platform.ExportResult
import dev.nightjar.mast.core.api.service.platform.Exporter
import dev.nightjar.mast.store.export.bundle.ExportOutcome
import dev.nightjar.mast.store.export.bundle.RawFileSource
import dev.nightjar.mast.store.export.collect.ExportSelection
import dev.nightjar.mast.store.export.pcap.PcapGsmtapFormat
import dev.nightjar.mast.ui.incident.export.ExportProgress
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.EmptyCoroutineContext
import dev.nightjar.mast.store.export.bundle.ExportRequest as BundleRequest

/**
 * The [Exporter] of the app over the store's evidence bundle assembler.
 *
 * Formats ([ExportRequest.formatId]):
 * - [BUNDLE] ([ExportRequest.DEFAULT_FORMAT_ID]): the signed evidence bundle (zip).
 * - [SUMMARY_PDF]: the readable summary of the bundle as one PDF file.
 * - [FULL_LOG_TEXT]: every record of the bundle as one line of a text file.
 * - [PCAP]: the radio messages of the bundle's QMDL files as a pcap file, through the PCAP export
 *   format of [formats]. Without that format, or without QMDL files, there is nothing to export.
 * - Another format is refused.
 *
 * Every format first makes the bundle, so it gets the same redaction, the same fresh
 * authentication for masking off, and the same export log entry. A single-file format is then made
 * from the bundle next to it, the bundle is deleted, and the log entry is changed to describe the
 * file that is kept ([recordFile]).
 *
 * Mapping of a request:
 * - Incident IDs give an incident selection. Without IDs, the window gives a range selection.
 * - A window that does not end after it starts, more incidents than one bundle holds, or an
 *   incident ID that is not positive is refused.
 * - A SIM filter is refused: the bundle cannot filter by SIM, and exporting more than was asked
 *   for is not safe.
 * - Masking off asks for identifiers, which needs a fresh authentication when the app lock is on.
 * - With raw files asked for, the QMDL slices of the selection are added. With masking on (the
 *   default) they are filtered: the SIM card and SIM manager frames are removed. With masking off
 *   they go out as recorded. Without the request no raw file is added.
 *
 * A finished file is also copied into the Documents folder ([saveCopy]). The steps of the work go to
 * [progress]: the records read, the file made, the copy, and its end.
 *
 * Mapping of the outcome: a ready file is written, and its location is the content URI that the
 * share sheet opens. A failed authentication is refused. Every failure is a failure with a fixed
 * text that holds no identifier or path. Only a cancel of the caller is thrown.
 *
 * Threads: the assembler runs on the caller's context, because the fresh authentication can show
 * a prompt; it moves its own file work to an I/O thread. The content URI and the single-file
 * formats touch the disk, so they run on [io].
 *
 * @param assemble makes the bundle.
 * @param locationOf gives the content URI of a ready file. It may throw.
 * @param rawFiles gives the QMDL slices of a selection: the window, the incident IDs, and true
 *   for filtered slices. It may throw.
 * @param formats the export formats that other modules contribute, by format ID.
 * @param io the context of the disk work.
 * @param wallMs the wall clock, for the creation time that a format reads.
 * @param recordFile makes the export log entry of an export ID describe a kept single file. It runs
 *   on [io] and may throw: the file is still shared, and the entry keeps describing the bundle.
 */
class StoreExporter(
    private val assemble: suspend (BundleRequest) -> ExportOutcome,
    private val locationOf: (File) -> String,
    private val rawFiles: suspend (fromMs: Long, toMs: Long, incidentIds: Set<Long>, filtered: Boolean) -> List<RawFileSource> =
        { _, _, _, _ -> emptyList() },
    private val formats: Map<String, ExportFormat> = emptyMap(),
    private val io: CoroutineContext = EmptyCoroutineContext,
    private val wallMs: () -> Long = System::currentTimeMillis,
    private val recordFile: suspend (exportId: Long, file: File) -> Unit = { _, _ -> },
    private val log: (String) -> Unit = {},
    private val progress: (ExportProgress?) -> Unit = {},
    private val saveCopy: (File) -> Boolean = { true },
) : Exporter {

    /**
     * Makes the file of [request] and logs one line with the format and the outcome, never an
     * identifier or a path. A cancel of the caller ends the export and is thrown. A cancellation
     * that comes from below while the caller still runs (for example a store commit that was
     * cancelled) is a failed export, so the caller always gets an outcome.
     */
    override suspend fun export(request: ExportRequest): ExportResult {
        progress(ExportProgress.Reading(0L))
        val result = try {
            build(request)
        } catch (e: CancellationException) {
            currentCoroutineContext().ensureActive()
            ExportResult.Failed(FAILED_INTERNAL)
        }
        // The save steps ended the progress of a written file. Anything else ends it here.
        if (result !is ExportResult.Written) progress(null)
        log("Export ${request.formatId}: ${describe(result)}")
        return result
    }

    private fun describe(result: ExportResult): String = when (result) {
        is ExportResult.Written -> "written, ${result.recordCount} records, ${result.bytes} bytes"
        ExportResult.Empty -> "empty"
        is ExportResult.Refused -> "refused, ${result.detail}"
        is ExportResult.Failed -> "failed, ${result.error}"
    }

    private suspend fun build(request: ExportRequest): ExportResult {
        val known = request.formatId in LOCAL_FORMATS || (request.formatId == PCAP && formats[PCAP] != null)
        if (!known) return ExportResult.Refused(REFUSED_FORMAT)
        if (request.sims.isNotEmpty()) return ExportResult.Refused(REFUSED_SIMS)
        val selection = try {
            if (request.incidentIds.isEmpty()) {
                ExportSelection.Range(request.fromMs, request.toMs)
            } else {
                if (request.fromMs >= request.toMs) return ExportResult.Refused(REFUSED_SELECTION)
                ExportSelection.Incidents(request.incidentIds.mapTo(HashSet()) { it.value })
            }
        } catch (e: IllegalArgumentException) {
            return ExportResult.Refused(REFUSED_SELECTION)
        }
        val outcome = try {
            val raw = if (request.includeRaw) {
                val ids = (selection as? ExportSelection.Incidents)?.incidentIds ?: emptySet()
                rawFiles(request.fromMs, request.toMs, ids, request.redact)
            } else {
                emptyList()
            }
            assemble(
                BundleRequest(
                    selection = selection,
                    includeIdentifiers = !request.redact,
                    includeLocation = request.includeLocation,
                    rawFiles = raw,
                    onRecords = { count -> progress(ExportProgress.Reading(count)) },
                ),
            )
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            return ExportResult.Failed(FAILED_INTERNAL)
        }
        return when (outcome) {
            is ExportOutcome.Ready -> withContext(io) { ready(request, outcome) }
            ExportOutcome.AuthenticationRequired -> ExportResult.Refused(REFUSED_AUTH)
            is ExportOutcome.Failed -> ExportResult.Failed("export_failed_" + outcome.reason.name.lowercase())
        }
    }

    /** The result of a ready bundle: the bundle itself, or the single file made from it. */
    private suspend fun ready(request: ExportRequest, outcome: ExportOutcome.Ready): ExportResult {
        if (request.formatId == BUNDLE) {
            keep(outcome.file)
            return written(outcome.file, outcome.recordCount, outcome.chainHead, outcome.sizeBytes)
        }
        progress(ExportProgress.Writing)
        val bundle = outcome.file
        val target = File(bundle.parentFile, bundle.name.removeSuffix(ZIP_SUFFIX) + "." + extensionOf(request.formatId))
        val part = File(target.parentFile, target.name + PART_SUFFIX)
        // The part file is deleted on every way out except a finished rename, an Error included.
        var renamed = false
        try {
            val made = BufferedOutputStream(FileOutputStream(part)).use { out ->
                val wrote = when (request.formatId) {
                    SUMMARY_PDF -> {
                        DerivedExports.summaryPdf(bundle, out)
                        true
                    }
                    FULL_LOG_TEXT -> DerivedExports.fullLog(bundle, out) > 0
                    else -> {
                        val format = formats[request.formatId] ?: throw IOException("The format is not in this build.")
                        DerivedExports.pcap(bundle, request, wallMs(), format, out)
                    }
                }
                out.flush()
                wrote
            }
            if (!made) return ExportResult.Empty
            if (!part.renameTo(target)) throw IOException("The finished file cannot be renamed.")
            renamed = true
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            return ExportResult.Failed(FAILED_FORMAT)
        } finally {
            if (!renamed) part.delete()
            // The single file holds what the user asked for; the bundle is not shared.
            bundle.delete()
        }
        try {
            recordFile(outcome.exportId, target)
        } catch (e: CancellationException) {
            throw e
        } catch (ignored: Exception) {
            // The file is ready and still shared. Only its log entry keeps describing the bundle.
        }
        keep(target)
        return written(target, outcome.recordCount, outcome.chainHead, target.length())
    }

    /**
     * Copies the finished [file] into the Documents folder and reports the end. A failed copy does
     * not fail the export: the file is ready and the user can still share it.
     */
    private fun keep(file: File) {
        progress(ExportProgress.Saving)
        val saved = try {
            saveCopy(file)
        } catch (e: RuntimeException) {
            false
        }
        progress(if (saved) ExportProgress.Saved else ExportProgress.SaveFailed)
    }

    private fun written(file: File, records: Long, chainHead: String, bytes: Long): ExportResult {
        val location = try {
            locationOf(file)
        } catch (e: RuntimeException) {
            return ExportResult.Failed(FAILED_LOCATION)
        }
        return ExportResult.Written(location = location, recordCount = records, chainHead = chainHead, bytes = bytes)
    }

    companion object {
        /** The signed evidence bundle (zip). */
        const val BUNDLE: String = ExportRequest.DEFAULT_FORMAT_ID

        /** The readable summary as one PDF file. */
        const val SUMMARY_PDF: String = "summary-pdf/1"

        /** Every record as one line of a text file. */
        const val FULL_LOG_TEXT: String = "log-text/1"

        /** The radio messages as a pcap file. */
        const val PCAP: String = PcapGsmtapFormat.FORMAT_ID

        const val REFUSED_FORMAT: String = "unknown_format"
        const val REFUSED_SIMS: String = "sim_filter_not_supported"
        const val REFUSED_SELECTION: String = "invalid_selection"
        const val REFUSED_AUTH: String = "authentication_required"
        const val FAILED_INTERNAL: String = "export_failed_internal"
        const val FAILED_LOCATION: String = "export_location_unavailable"
        const val FAILED_FORMAT: String = "export_failed_format"

        private val LOCAL_FORMATS = setOf(BUNDLE, SUMMARY_PDF, FULL_LOG_TEXT)
        private const val ZIP_SUFFIX = ".zip"
        private const val PART_SUFFIX = ".part"

        /** The file name extension of [formatId], without the dot. */
        fun extensionOf(formatId: String): String = when (formatId) {
            SUMMARY_PDF -> "pdf"
            FULL_LOG_TEXT -> "txt"
            PCAP -> PcapGsmtapFormat.FILE_EXTENSION
            else -> "zip"
        }
    }
}
