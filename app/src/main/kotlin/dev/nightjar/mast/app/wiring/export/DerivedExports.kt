package dev.nightjar.mast.app.wiring.export

import dev.nightjar.mast.core.api.service.platform.ExportBundle
import dev.nightjar.mast.core.api.service.platform.ExportFormat
import dev.nightjar.mast.core.api.service.platform.ExportRequest
import dev.nightjar.mast.core.api.service.platform.ExportedRawFile
import dev.nightjar.mast.core.api.service.platform.ExportedRecord
import dev.nightjar.mast.store.export.bundle.EvidenceBundleWriter
import dev.nightjar.mast.store.export.chain.Jcs
import dev.nightjar.mast.store.export.chain.JsonInt
import dev.nightjar.mast.store.export.chain.JsonObject
import dev.nightjar.mast.store.export.chain.JsonParser
import dev.nightjar.mast.store.export.chain.JsonString
import java.io.File
import java.io.IOException
import java.io.OutputStream
import java.time.Instant
import java.util.zip.ZipEntry
import java.util.zip.ZipFile

/**
 * Makes the single-file exports of the export sheet from a finished evidence bundle. The bundle
 * holds the records after the redaction, the readable summary and the chosen raw files, so each
 * file below carries the same redaction as the bundle.
 *
 * - The summary PDF is the bundle's `summary.pdf`.
 * - The full log is one line per record of `records.jsonl`: the UTC time, the record type and the
 *   record data as canonical JSON, separated by tabs.
 * - The PCAP is written by the PCAP export format from the QMDL files under `raw/`.
 */
object DerivedExports {

    /** The record lines of the bundle that a full log or a format can read. */
    data class BundleLine(val type: String, val ts: Long, val data: JsonObject)

    /** Copies the summary PDF of [bundle] to [out]. */
    @Throws(IOException::class)
    fun summaryPdf(bundle: File, out: OutputStream) {
        ZipFile(bundle).use { zip ->
            val entry = zip.getEntry(EvidenceBundleWriter.SUMMARY_PDF) ?: throw IOException("The bundle has no summary.")
            zip.getInputStream(entry).use { it.copyTo(out) }
        }
    }

    /** Writes the full log of [bundle] to [out]. Returns the number of records written. */
    @Throws(IOException::class)
    fun fullLog(bundle: File, out: OutputStream): Long {
        var count = 0L
        ZipFile(bundle).use { zip ->
            forEachLine(zip) { line ->
                out.write(textLine(line).toByteArray(Charsets.UTF_8))
                count++
            }
        }
        return count
    }

    /**
     * Writes the PCAP of [bundle] with [format] to [out]. Returns false, and writes nothing, when
     * the bundle has no QMDL file: there is no radio message to convert.
     */
    @Throws(IOException::class)
    suspend fun pcap(bundle: File, request: ExportRequest, createdMs: Long, format: ExportFormat, out: OutputStream): Boolean =
        ZipFile(bundle).use { zip ->
            val raw = zip.entries().asSequence()
                .filter { !it.isDirectory && it.name.startsWith(RAW_PREFIX) }
                .sortedBy { it.name }
                .toList()
            if (raw.none { it.name.endsWith(QMDL_SUFFIX, ignoreCase = true) }) return@use false
            format.write(ZipExportBundle(zip, raw, request, createdMs), out)
            true
        }

    /** One line of the full log, with its line feed. */
    fun textLine(line: BundleLine): String =
        Instant.ofEpochMilli(line.ts).toString() + '\t' + line.type + '\t' + Jcs.serialize(line.data) + '\n'

    /** The type, time and data of one `records.jsonl` line. */
    @Throws(IOException::class)
    fun parseLine(text: String): BundleLine {
        val json = try {
            JsonParser.parse(text)
        } catch (@Suppress("TooGenericExceptionCaught") e: Exception) {
            throw IOException("A record line of the bundle is not valid JSON.", e)
        }
        val fields = (json as? JsonObject)?.fields ?: throw IOException("A record line of the bundle is not an object.")
        val type = (fields["type"] as? JsonString)?.value ?: throw IOException("A record line has no type.")
        val ts = (fields["ts"] as? JsonInt)?.value ?: throw IOException("A record line has no time.")
        val data = fields["data"] as? JsonObject ?: throw IOException("A record line has no data.")
        return BundleLine(type, ts, data)
    }

    private inline fun forEachLine(zip: ZipFile, action: (BundleLine) -> Unit) {
        val entry = zip.getEntry(EvidenceBundleWriter.RECORDS) ?: throw IOException("The bundle has no records.")
        zip.getInputStream(entry).bufferedReader(Charsets.UTF_8).useLines { lines ->
            lines.filter { it.isNotBlank() }.forEach { action(parseLine(it)) }
        }
    }

    /** The bundle content that an [ExportFormat] reads, over an open bundle zip. */
    private class ZipExportBundle(
        private val zip: ZipFile,
        private val raw: List<ZipEntry>,
        override val request: ExportRequest,
        override val createdMs: Long,
    ) : ExportBundle {
        override fun records(): Sequence<ExportedRecord> = sequence {
            val entry = zip.getEntry(EvidenceBundleWriter.RECORDS) ?: return@sequence
            zip.getInputStream(entry).bufferedReader(Charsets.UTF_8).use { reader ->
                for (text in reader.lineSequence()) {
                    if (text.isBlank()) continue
                    val line = parseLine(text)
                    yield(ExportedRecord(line.type, line.ts, Jcs.serialize(line.data)))
                }
            }
        }

        override fun rawFiles(): Sequence<ExportedRawFile> = raw.asSequence().map { entry ->
            ExportedRawFile(entry.name, entry.size.coerceAtLeast(0L)) { zip.getInputStream(entry) }
        }
    }

    private const val RAW_PREFIX = "raw/"
    private const val QMDL_SUFFIX = ".qmdl"
}
