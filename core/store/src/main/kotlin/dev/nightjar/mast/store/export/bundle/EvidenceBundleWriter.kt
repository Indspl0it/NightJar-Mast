package dev.nightjar.mast.store.export.bundle

import dev.nightjar.mast.store.export.chain.ChainBuilder
import dev.nightjar.mast.store.export.chain.ChainHash
import dev.nightjar.mast.store.export.chain.ChainVerifier
import dev.nightjar.mast.store.export.chain.Jcs
import dev.nightjar.mast.store.export.chain.JsonInt
import dev.nightjar.mast.store.export.chain.JsonObject
import dev.nightjar.mast.store.export.chain.JsonString
import dev.nightjar.mast.store.export.collect.CollectedRecord
import dev.nightjar.mast.store.export.collect.RecordType
import dev.nightjar.mast.store.export.html.SummaryModel
import dev.nightjar.mast.store.export.html.SummaryModelBuilder
import dev.nightjar.mast.store.export.redact.RedactionEngine
import dev.nightjar.mast.store.export.redact.RedactionProfile
import dev.nightjar.mast.store.export.redact.RedactionResult
import kotlinx.coroutines.flow.Flow
import java.io.FilterOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.security.MessageDigest
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/**
 * Size limits of one bundle. The records themselves are streamed and only bounded by the
 * collector; these limits keep the parts that the writer holds in memory bounded.
 *
 * @property maxSummaryEvents the most event records that the summary model gets. The summary
 *   charts need no more; every record still goes into `records.jsonl`.
 * @property maxSummaryRecords the most incident and finding records that the summary model gets.
 * @property maxAnalyzers the most analyzer versions that the manifest lists.
 * @property maxIncidentIds the most incident ids that the manifest lists.
 * @property maxRawFiles the most files under `raw/`.
 */
data class BundleLimits(
    val maxSummaryEvents: Int = 50_000,
    val maxSummaryRecords: Int = 50_000,
    val maxAnalyzers: Int = 1_000,
    val maxIncidentIds: Int = 10_000,
    val maxRawFiles: Int = 10_000,
) {
    init {
        require(maxSummaryEvents >= 0 && maxSummaryRecords >= 0) { "Summary limits must not be negative" }
        require(maxAnalyzers >= 0 && maxIncidentIds >= 0 && maxRawFiles >= 0) { "Limits must not be negative" }
    }
}

/** What one bundle holds. */
data class BundleInput(
    val records: Flow<CollectedRecord>,
    val engine: RedactionEngine,
    val nonce: String,
    val createdMs: Long,
    val device: ExportDeviceInfo,
    val fromMs: Long?,
    val toMs: Long?,
    val rawFiles: List<RawFileSource> = emptyList(),
)

/** What the writer wrote. */
data class BundleWriteResult(
    val recordCount: Long,
    val chainHead: String,
    val recordsDropped: Long,
    val maskedValues: Long,
    val roundedLocations: Long,
    val incidentIds: List<Long>,
    val rawFiles: Int,
    val manifest: JsonObject,
)

/**
 * Writes an evidence bundle as a zip:
 * - `records.jsonl`: every collected record that the redaction keeps, one canonical JSON object
 *   per line, linked in the hash chain;
 * - `summary.html` and `summary.pdf`: the readable summary of the same redacted records;
 * - `verify/verify_chain.py`: the verification script;
 * - `raw/...`: the chosen raw files, each with a `raw_file` record that carries its SHA-256. The
 *   default redaction keeps only the filtered QMDL captures ([RawFileSource.identifiersRemoved]):
 *   their SIM card and SIM manager frames are removed. Without redaction every chosen file goes in;
 * - `manifest.json`: the signed manifest, written last because it holds the chain head.
 *
 * Records are streamed: only the parts that the summary needs stay in memory, within [limits].
 */
class EvidenceBundleWriter(
    private val summaryHtml: (SummaryModel) -> String,
    private val summaryPdf: (SummaryModel, OutputStream) -> Unit,
    private val verifyScript: () -> ByteArray,
    private val signer: ExportSigner,
    private val limits: BundleLimits = BundleLimits(),
) {
    /**
     * Writes the bundle of [input] to [out]. [out] stays open; the zip is finished.
     *
     * @throws IOException when a file cannot be read or [out] cannot be written, or when a raw file
     *   changed between its hash and its copy.
     * @throws ExportSigningException when the export key cannot sign.
     * @throws IllegalArgumentException for a raw file path outside `raw/` or a repeated one.
     */
    @Throws(IOException::class, ExportSigningException::class)
    suspend fun write(out: OutputStream, input: BundleInput): BundleWriteResult {
        val raw = checkedRawFiles(input)
        val zip = ZipOutputStream(NonClosingOutputStream(out))
        try {
            return writeEntries(zip, input, raw)
        } finally {
            // Frees the deflater. [out] stays open; after a failure the caller deletes the file.
            try {
                zip.close()
            } catch (_: IOException) {
                // The first failure is the one that the caller sees.
            }
        }
    }

    @Throws(IOException::class, ExportSigningException::class)
    private suspend fun writeEntries(zip: ZipOutputStream, input: BundleInput, raw: List<RawFileSource>): BundleWriteResult {
        val chain = ChainBuilder(input.nonce)
        val tally = Tally(limits)

        // 1. The records, then the raw file records, in one chain.
        zip.putNextEntry(ZipEntry(RECORDS))
        input.records.collect { record ->
            when (val result = input.engine.redact(record)) {
                is RedactionResult.Kept -> {
                    val kept = result.record
                    zip.write(chain.append(kept.type, kept.ts, kept.data).toLine().toByteArray(Charsets.UTF_8))
                    zip.write(NEWLINE)
                    tally.kept(kept, result)
                }
                is RedactionResult.Dropped -> tally.dropped()
            }
        }
        val included = ArrayList<Pair<RawFileSource, String>>()
        for (source in raw) {
            val sha256 = hashOf(source)
            val record = CollectedRecord(
                RAW_FILE_TYPE,
                source.ts,
                JsonObject(mapOf("path" to JsonString(source.path), "sha256" to JsonString(sha256))),
            )
            // A filtered capture has no identifier frames, and its record holds only the path and
            // the hash. The default redaction keeps it. Every other raw file goes through the engine.
            val keep = source.identifiersRemoved || input.engine.redact(record) is RedactionResult.Kept
            if (keep) {
                // The record keeps its path and hash: the verifier finds the file by them.
                zip.write(chain.append(RAW_FILE_TYPE, source.ts, record.data).toLine().toByteArray(Charsets.UTF_8))
                zip.write(NEWLINE)
                included += source to sha256
            } else {
                tally.dropped()
            }
        }
        zip.closeEntry()

        // 2. The summary of the same redacted records.
        val profile = input.engine.profile
        val model = SummaryModelBuilder.build(
            records = tally.summaryRecords,
            redaction = profile,
            createdMs = input.createdMs,
            fromMs = input.fromMs,
            toMs = input.toMs,
            chainHead = chain.head,
            // The same count as the manifest: it includes the journal and the incident rows.
            recordCount = chain.count,
            deviceModel = input.device.deviceModel,
        )
        zip.putNextEntry(ZipEntry(SUMMARY_HTML))
        zip.write(summaryHtml(model).toByteArray(Charsets.UTF_8))
        zip.closeEntry()
        zip.putNextEntry(ZipEntry(SUMMARY_PDF))
        summaryPdf(model, NonClosingOutputStream(zip))
        zip.closeEntry()

        // 3. The verification script and the raw files.
        zip.putNextEntry(ZipEntry(VERIFY_SCRIPT))
        zip.write(verifyScript())
        zip.closeEntry()
        for ((source, sha256) in included) {
            zip.putNextEntry(ZipEntry(source.path))
            val copied = copy(source, zip)
            zip.closeEntry()
            if (copied != sha256) throw IOException("The raw file ${source.path} changed while the bundle was written")
        }

        // 4. The signed manifest.
        val facts = ManifestFacts(
            nonce = input.nonce,
            createdMs = input.createdMs,
            device = input.device,
            fromMs = input.fromMs,
            toMs = input.toMs,
            incidentIds = tally.incidentIds(),
            analyzers = tally.analyzers(),
            redaction = profile,
            recordCount = chain.count,
            chainHead = chain.head,
            recordsDropped = tally.dropped,
            ownIdentifiersUnknown = input.engine.ownIdentifiersUnknown,
            includesRaw = included.isNotEmpty(),
            includesLocation = input.engine.includeLocation,
        )
        val manifest = BundleManifest.signed(facts, signer)
        zip.putNextEntry(ZipEntry(MANIFEST))
        zip.write(Jcs.serializeToBytes(manifest))
        zip.closeEntry()
        zip.finish()

        return BundleWriteResult(
            recordCount = chain.count,
            chainHead = chain.head,
            recordsDropped = tally.dropped,
            maskedValues = tally.masked,
            roundedLocations = tally.rounded,
            incidentIds = facts.incidentIds,
            rawFiles = included.size,
            manifest = manifest,
        )
    }

    private fun checkedRawFiles(input: BundleInput): List<RawFileSource> {
        val raw = input.rawFiles
        require(raw.size <= limits.maxRawFiles) { "More than ${limits.maxRawFiles} raw files" }
        val seen = HashSet<String>()
        for (source in raw) {
            require(ChainVerifier.isSafeRawPath(source.path)) { "Not a safe raw file path: ${source.path}" }
            require(seen.add(source.path)) { "The raw file path ${source.path} is listed more than one time" }
        }
        // The default profile keeps only the filtered captures (the identifier frames are removed).
        // It leaves every other raw file out without reading it.
        return if (input.engine.profile == RedactionProfile.UNREDACTED) raw else raw.filter { it.identifiersRemoved }
    }

    private fun hashOf(source: RawFileSource): String = source.openStream().use { input ->
        val digest = MessageDigest.getInstance(SHA_256)
        val buffer = ByteArray(BUFFER_BYTES)
        while (true) {
            val read = input.read(buffer)
            if (read < 0) break
            digest.update(buffer, 0, read)
        }
        ChainHash.toHex(digest.digest())
    }

    private fun copy(source: RawFileSource, out: OutputStream): String = source.openStream().use { input: InputStream ->
        val digest = MessageDigest.getInstance(SHA_256)
        val buffer = ByteArray(BUFFER_BYTES)
        while (true) {
            val read = input.read(buffer)
            if (read < 0) break
            digest.update(buffer, 0, read)
            out.write(buffer, 0, read)
        }
        ChainHash.toHex(digest.digest())
    }

    /** The counts and the bounded summary input of one bundle. */
    private class Tally(private val limits: BundleLimits) {
        val summaryRecords = ArrayList<CollectedRecord>()
        private var summaryEvents = 0
        private var summaryOthers = 0
        private val incidents = sortedSetOf<Long>()
        private val analyzers = sortedMapOf<String, MutableSet<Long>>()
        private var analyzerCount = 0
        var dropped = 0L
            private set
        var masked = 0L
            private set
        var rounded = 0L
            private set

        fun dropped() {
            dropped = saturatingInc(dropped)
        }

        fun kept(record: CollectedRecord, result: RedactionResult.Kept) {
            masked = saturatingAdd(masked, result.maskedValues.toLong())
            rounded = saturatingAdd(rounded, result.roundedLocations.toLong())
            when (record.type) {
                RecordType.EVENT -> if (summaryEvents < limits.maxSummaryEvents) {
                    summaryRecords += record
                    summaryEvents++
                }
                RecordType.INCIDENT, RecordType.FINDING -> if (summaryOthers < limits.maxSummaryRecords) {
                    summaryRecords += record
                    summaryOthers++
                }
            }
            if (record.type == RecordType.INCIDENT && incidents.size < limits.maxIncidentIds) {
                (record.data.fields["id"] as? JsonInt)?.let { incidents += it.value }
            }
            if (record.type == RecordType.FINDING) {
                val id = (record.data.fields["analyzer_id"] as? JsonString)?.value
                val version = (record.data.fields["analyzer_version"] as? JsonInt)?.value
                if (id != null && version != null && analyzerCount < limits.maxAnalyzers) {
                    if (analyzers.getOrPut(id) { mutableSetOf() }.add(version)) analyzerCount++
                }
            }
        }

        fun incidentIds(): List<Long> = incidents.toList()

        fun analyzers(): List<AnalyzerVersion> =
            analyzers.flatMap { (id, versions) -> versions.sorted().map { AnalyzerVersion(id, it) } }

        private fun saturatingInc(value: Long): Long = if (value == Long.MAX_VALUE) value else value + 1

        private fun saturatingAdd(a: Long, b: Long): Long = if (b > 0 && a > Long.MAX_VALUE - b) Long.MAX_VALUE else a + b
    }

    /** Passes writes on but never closes the stream below, so a renderer cannot end the zip. */
    private class NonClosingOutputStream(out: OutputStream) : FilterOutputStream(out) {
        override fun write(b: ByteArray, off: Int, len: Int) {
            out.write(b, off, len)
        }

        override fun close() {
            flush()
        }
    }

    companion object {
        const val RECORDS: String = "records.jsonl"
        const val SUMMARY_HTML: String = "summary.html"
        const val SUMMARY_PDF: String = "summary.pdf"
        const val VERIFY_SCRIPT: String = "verify/verify_chain.py"
        const val MANIFEST: String = "manifest.json"
        const val RAW_FILE_TYPE: String = "raw_file"

        private val NEWLINE = byteArrayOf('\n'.code.toByte())
        private const val SHA_256 = "SHA-256"
        private const val BUFFER_BYTES = 64 * 1024
    }
}
