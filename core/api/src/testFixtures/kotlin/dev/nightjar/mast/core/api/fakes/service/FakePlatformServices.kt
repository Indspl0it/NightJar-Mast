package dev.nightjar.mast.core.api.fakes.service

import dev.nightjar.mast.core.api.service.platform.Clock
import dev.nightjar.mast.core.api.service.platform.ExportBundle
import dev.nightjar.mast.core.api.service.platform.ExportFormat
import dev.nightjar.mast.core.api.service.platform.ExportRequest
import dev.nightjar.mast.core.api.service.platform.ExportResult
import dev.nightjar.mast.core.api.service.platform.ExportedRawFile
import dev.nightjar.mast.core.api.service.platform.ExportedRecord
import dev.nightjar.mast.core.api.service.platform.Exporter
import dev.nightjar.mast.core.api.service.platform.PrefKey
import dev.nightjar.mast.core.api.service.platform.PreferenceStore
import dev.nightjar.mast.core.api.service.platform.SignedDataVerifier
import dev.nightjar.mast.core.api.service.platform.Verification
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.io.OutputStream
import java.security.MessageDigest

/**
 * An in-memory [PreferenceStore]. Values are kept as text, as a real store keeps them, so a
 * corrupt stored text (see [setRaw]) reads as the key default.
 */
public class FakePreferenceStore : PreferenceStore {
    private val texts = MutableStateFlow<Map<String, String>>(emptyMap())

    /** The stored text of every key, without a store call. */
    public val stored: Map<String, String>
        get() = texts.value

    /** Stores [text] for the key [name] as it is, for example a value that no codec accepts. */
    public fun setRaw(name: String, text: String?) {
        texts.value = if (text == null) texts.value - name else texts.value + (name to text)
    }

    override fun <T> get(key: PrefKey<T>): Flow<T> = texts.map { key.read(it[key.name]) }.distinctUntilChanged()

    override suspend fun <T> set(key: PrefKey<T>, value: T) {
        setRaw(key.name, key.codec.encode(value))
    }
}

/**
 * A [SignedDataVerifier] that answers from a table. It keeps the "unknown is never valid" rule:
 * - A file or signature that does not exist gives [Verification.Unreadable].
 * - A file without a [register] entry gives [Verification.Invalid].
 * - A registered file is [Verification.Valid] only while its content and signature are byte for
 *   byte the registered ones, so a changed file or signature is [Verification.Invalid].
 */
public class FakeSignedDataVerifier : SignedDataVerifier {
    private class Entry(val fileSha: String, val sigSha: String, val keyId: String)

    private val lock = Any()
    private val entries = HashMap<String, Entry>()

    /** The number of verify calls. */
    @Volatile public var calls: Int = 0
        private set

    /** Marks the current content of [file] with the signature [sig] as signed by [keyId]. */
    public fun register(file: File, sig: File, keyId: String = "release") {
        require(keyId.isNotBlank()) { "A key ID cannot be blank" }
        val entry = Entry(sha256(file.readBytes()), sha256(sig.readBytes()), keyId)
        synchronized(lock) { entries[file.absolutePath] = entry }
    }

    override suspend fun verify(file: File, sig: File): Verification {
        synchronized(lock) { calls += 1 }
        val fileBytes = read(file) ?: return Verification.Unreadable("cannot read the data file")
        val sigBytes = read(sig) ?: return Verification.Unreadable("cannot read the signature file")
        val entry = synchronized(lock) { entries[file.absolutePath] } ?: return Verification.Invalid("no trusted key signed this file")
        return when {
            sha256(fileBytes) != entry.fileSha -> Verification.Invalid("the file content does not match the signature")
            sha256(sigBytes) != entry.sigSha -> Verification.Invalid("the signature does not match a trusted key")
            else -> Verification.Valid(entry.keyId)
        }
    }

    private fun read(file: File): ByteArray? = try {
        if (file.isFile) file.readBytes() else null
    } catch (e: IOException) {
        null
    }
}

/**
 * An [ExportFormat] that writes one line per record: the record type, a tab and the canonical JSON.
 * Raw files follow as `raw\t<path>\t<size>` lines. [failWrites] makes [write] throw [IOException].
 */
public class FakeExportFormat(
    override val id: String = ExportRequest.DEFAULT_FORMAT_ID,
    override val mimeType: String = "text/plain",
    override val fileExtension: String = "txt",
) : ExportFormat {
    /** True to make every write fail. */
    @Volatile public var failWrites: Boolean = false

    override suspend fun write(bundle: ExportBundle, sink: OutputStream) {
        if (failWrites) throw IOException("the fake format cannot write")
        val out = sink.bufferedWriter(Charsets.UTF_8)
        for (record in bundle.records()) out.write("${record.type}\t${record.canonicalJson}\n")
        for (raw in bundle.rawFiles()) out.write("raw\t${raw.path}\t${raw.size}\n")
        out.flush()
    }
}

/**
 * An in-memory [Exporter].
 *
 * The test sets the records with [records]. For each request the fake:
 * - refuses a window that ends before it starts, and a format ID that [formats] does not know;
 * - keeps the records with a time in the window (start inclusive, end exclusive), in time order;
 * - returns [ExportResult.Empty] when none is left;
 * - writes them with the matching [ExportFormat] into memory ([lastBundleBytes]) and returns
 *   [ExportResult.Written] with a SHA-256 hash chain over the canonical JSON of the records;
 * - returns [ExportResult.Failed] when the format throws.
 *
 * [requests] records each request, so a test can check that a caller kept the redaction default.
 * The fake does not redact: callers give it records that are already in their export form.
 */
public class FakeExporter(
    formats: Set<ExportFormat> = setOf(FakeExportFormat()),
    private val clock: Clock = FakeClock(),
) : Exporter {
    private val lock = Any()
    private val byId: Map<String, ExportFormat> = formats.associateBy { it.id }
    private val requestLog = ArrayList<ExportRequest>()
    private var count = 0
    private var lastBytes: ByteArray? = null

    init {
        require(byId.size == formats.size) { "Two export formats have the same ID" }
    }

    /** The records that an export can contain. */
    @Volatile public var records: List<ExportedRecord> = emptyList()

    /** The raw files that an export with raw data contains. */
    @Volatile public var rawFiles: List<ExportedRawFile> = emptyList()

    /** Every request, oldest first. */
    public val requests: List<ExportRequest>
        get() = synchronized(lock) { requestLog.toList() }

    /** The bytes of the last written bundle, or null. */
    public val lastBundleBytes: ByteArray?
        get() = synchronized(lock) { lastBytes?.copyOf() }

    override suspend fun export(request: ExportRequest): ExportResult {
        synchronized(lock) { requestLog.add(request) }
        if (request.toMs < request.fromMs) return ExportResult.Refused("the window ends before it starts")
        val format = byId[request.formatId] ?: return ExportResult.Refused("the format is not known: ${request.formatId}")
        val selected = records.filter { it.ts >= request.fromMs && it.ts < request.toMs }.sortedBy { it.ts }
        if (selected.isEmpty()) return ExportResult.Empty
        val raw = if (request.includeRaw) rawFiles.toList() else emptyList()
        val bundle = object : ExportBundle {
            override val request: ExportRequest = request
            override val createdMs: Long = clock.wallMs()
            override fun records(): Sequence<ExportedRecord> = selected.asSequence()
            override fun rawFiles(): Sequence<ExportedRawFile> = raw.asSequence()
        }
        val out = ByteArrayOutputStream()
        try {
            format.write(bundle, out)
        } catch (e: IOException) {
            return ExportResult.Failed("the format could not write the bundle")
        }
        val bytes = out.toByteArray()
        val location = synchronized(lock) {
            count += 1
            lastBytes = bytes
            "fake://exports/$count.${format.fileExtension}"
        }
        return ExportResult.Written(location, selected.size.toLong(), chainHead(selected), bytes.size.toLong())
    }

    public companion object {
        /** The hash chain head of [records]: each link is SHA-256 of the previous hash and the JSON. */
        public fun chainHead(records: List<ExportedRecord>): String {
            var previous = ByteArray(0)
            for (record in records) {
                val digest = MessageDigest.getInstance("SHA-256")
                digest.update(previous)
                digest.update(record.canonicalJson.toByteArray(Charsets.UTF_8))
                previous = digest.digest()
            }
            return previous.joinToString("") { "%02x".format(it) }
        }
    }
}

private fun sha256(bytes: ByteArray): String =
    MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
