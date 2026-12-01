package dev.nightjar.mast.ui.incident.export

import dev.nightjar.mast.core.api.service.platform.ExportRequest
import dev.nightjar.mast.ui.design.component.sheet.ExportFormat

/**
 * The format IDs of the export sheet's choices. The app's exporter knows the same IDs.
 *
 * - Summary: one PDF file with the readable summary.
 * - Evidence pack: one pcap file with the radio messages of the modem log.
 * - Full log: one text file with every record.
 */
object ExportFormatIds {
    const val SUMMARY_PDF: String = "summary-pdf/1"
    const val EVIDENCE_PCAP: String = "pcap-gsmtap/1"
    const val FULL_LOG_TEXT: String = "log-text/1"

    /** The format ID of the sheet choice [format]. */
    fun of(format: ExportFormat): String = when (format) {
        ExportFormat.Summary -> SUMMARY_PDF
        ExportFormat.EvidencePack -> EVIDENCE_PCAP
        ExportFormat.FullLog -> FULL_LOG_TEXT
    }
}

/**
 * The size of a file before it is made.
 *
 * @property bytes the size in bytes. 0 means that the file would hold nothing.
 * @property upperBound true when only the largest size is known (the file can be smaller).
 */
data class ExportSizeEstimate(val bytes: Long, val upperBound: Boolean) {
    init {
        require(bytes >= 0) { "A size cannot be negative: $bytes" }
    }
}

/**
 * Estimates the size of an export from the stored data, without making a file. The app binds it;
 * until then the optional binding is empty and the sheet says that the size is not known yet.
 */
fun interface ExportSizeEstimator {
    /** The size of the file of [request], or null when it cannot be estimated. */
    suspend fun estimate(request: ExportRequest): ExportSizeEstimate?
}
