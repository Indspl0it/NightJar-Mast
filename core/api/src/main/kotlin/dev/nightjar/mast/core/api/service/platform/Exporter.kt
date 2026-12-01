package dev.nightjar.mast.core.api.service.platform

import dev.nightjar.mast.core.api.model.detection.IncidentId
import dev.nightjar.mast.dal.api.plugin.SimSlot
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream

/**
 * What to export.
 *
 * @property fromMs The start of the time window, in wall-clock milliseconds, inclusive.
 * @property toMs The end of the time window, in wall-clock milliseconds, exclusive.
 * @property sims The SIM slots to export. An empty set means all SIM slots.
 * @property incidentIds The incidents to export. An empty set means every incident in the window.
 * @property includeRaw True to add the raw modem files of the window.
 * @property redact True to mask identifiers and coarsen locations. It is true by default. The user
 *   must turn it off for each export.
 * @property includeLocation True to add the stored location of the records: the position fixes and
 *   the learned place of an incident. It is false by default. Redaction still decides how exact the
 *   location is: [redact] rounds it to 0.01 degree.
 * @property formatId The [ExportFormat.id] to write.
 * @since apiLevel 1
 */
public data class ExportRequest(
    public val fromMs: Long,
    public val toMs: Long,
    public val sims: Set<SimSlot> = emptySet(),
    public val incidentIds: Set<IncidentId> = emptySet(),
    public val includeRaw: Boolean = false,
    public val redact: Boolean = true,
    public val includeLocation: Boolean = false,
    public val formatId: String = DEFAULT_FORMAT_ID,
) {
    public companion object {
        /** The ID of the signed export bundle format. */
        public const val DEFAULT_FORMAT_ID: String = "nightjar-export/1"
    }
}

/**
 * The result of an export.
 *
 * @since apiLevel 1
 */
public sealed interface ExportResult {
    /**
     * The bundle is written.
     *
     * @property location Where the bundle is, as the storage access framework reports it.
     * @property recordCount The number of records in the bundle.
     * @property chainHead The lower-case hex hash of the last record.
     * @property bytes The bundle size.
     */
    public data class Written(
        public val location: String,
        public val recordCount: Long,
        public val chainHead: String,
        public val bytes: Long,
    ) : ExportResult

    /** The window has no records. No bundle is written. */
    public data object Empty : ExportResult

    /**
     * The request is not valid, for example the window ends before it starts or the format is not
     * known. No bundle is written.
     *
     * @property detail A short technical description.
     */
    public data class Refused(public val detail: String) : ExportResult

    /**
     * The export did not complete. No partial bundle is left.
     *
     * @property error A short technical description. It never contains an identifier.
     */
    public data class Failed(public val error: String) : ExportResult
}

/**
 * Exports records to a signed bundle.
 *
 * @since apiLevel 1
 */
public interface Exporter {
    /** Writes the bundle for [request]. It serves the export and share of evidence. */
    public suspend fun export(request: ExportRequest): ExportResult
}

/**
 * One record of a bundle, in the canonical JSON form that the hash chain covers.
 *
 * @property type The record type, for example `incident`.
 * @property ts The record time, in wall-clock milliseconds.
 * @property canonicalJson The canonical JSON text of the record, without a line feed.
 * @since apiLevel 1
 */
public data class ExportedRecord(
    public val type: String,
    public val ts: Long,
    public val canonicalJson: String,
)

/**
 * One raw file of a bundle.
 *
 * @property path The path in the bundle, under `raw/`.
 * @property size The file size.
 * @property open Opens the file content. The caller closes the stream.
 * @since apiLevel 1
 */
public class ExportedRawFile(
    public val path: String,
    public val size: Long,
    public val open: () -> InputStream,
) {
    override fun toString(): String = "ExportedRawFile(path=$path, size=$size)"
}

/**
 * The content of a bundle that an [ExportFormat] writes.
 *
 * @since apiLevel 1
 */
public interface ExportBundle {
    /** The request that made the bundle. */
    public val request: ExportRequest

    /** When the bundle was made, in wall-clock milliseconds. */
    public val createdMs: Long

    /** The records in chain order. Each call starts at the first record. */
    public fun records(): Sequence<ExportedRecord>

    /** The raw files. Each call starts at the first file. */
    public fun rawFiles(): Sequence<ExportedRawFile>
}

/**
 * A file format for exports. A module contributes a format through a Hilt `@IntoSet` binding.
 *
 * @since apiLevel 1
 */
public interface ExportFormat {
    /** The format ID, for example [ExportRequest.DEFAULT_FORMAT_ID]. */
    public val id: String

    /** The media type of the written file, for example `application/zip`. */
    public val mimeType: String

    /** The file name extension without the dot, for example `zip`. */
    public val fileExtension: String

    /**
     * Writes [bundle] to [sink]. It does not close [sink].
     *
     * @throws IOException when the sink cannot be written.
     */
    public suspend fun write(bundle: ExportBundle, sink: OutputStream)
}
