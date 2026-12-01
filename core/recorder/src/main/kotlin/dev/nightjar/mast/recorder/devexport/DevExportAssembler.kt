package dev.nightjar.mast.recorder.devexport

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.security.DigestOutputStream
import java.security.MessageDigest
import java.time.Instant
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/** The result of one developer export. */
sealed interface DevExportResult {
    /**
     * The zip is written, recorded and handed to the share sheet.
     *
     * @property shared false when the share sheet could not be opened. The file stays in the
     *   export folder and the user can share it again.
     * @property slicesLeftOut slices left out: above the limit, or with a name that is not plain or
     *   that came before.
     */
    data class Written(
        val file: File,
        val bytes: Long,
        val sha256: String,
        val tables: Map<String, Long>,
        val redaction: RedactionCounts,
        val slices: Int,
        val slicesLeftOut: Int,
        val shared: Boolean,
    ) : DevExportResult

    /** The export did not start. */
    data class Refused(val reason: RefuseReason) : DevExportResult

    /**
     * The export did not complete. No zip and no plaintext database are left.
     *
     * @property error a short technical description. It never holds an identifier.
     */
    data class Failed(val error: String) : DevExportResult
}

/** Why an export did not start. */
enum class RefuseReason {
    /** An unmasked export needs the user's explicit confirmation. */
    CONFIRMATION_NEEDED,

    /** The app lock is on and the user did not unlock. */
    LOCK_NOT_PASSED,
}

/**
 * Builds the developer export: one zip for analysis on a PC, handed to the Android share sheet.
 *
 * The zip holds:
 * - `recorder.sqlite`: a plaintext SQLite copy of the recorder tables for the range (the last 7
 *   days by default), made in the no-backup folder and redacted there;
 * - `slices/<name>.qmdl`: the QMDL slices of the range, decrypted, with the SIM card frames removed;
 * - `manifest.json`: format `nightjar-devexport/1`, schema version, app version, device model,
 *   modem build, profile ID and version, analyzer versions, range, redaction profile, and the size
 *   and SHA-256 of each file.
 *
 * Privacy:
 * - By default IMSI, IMEI, MSISDN and ICCID are masked in every column, and the rows of frames of
 *   the SIM manager are removed. Then the database is scanned for values that still look like an
 *   IMSI, IMEI or ICCID. A hit stops the export.
 * - An unmasked export needs an explicit confirmation, and the app lock when it is on. The SIM
 *   manager frames are removed even then.
 * - The plaintext database is deleted on success and on failure, also a copy that a killed process
 *   left. A partial zip is deleted. Nothing is sent anywhere: the user picks the target in the
 *   share sheet. Each export is recorded with the kind "developer".
 *
 * One export runs at a time.
 *
 * @param tempDir the no-backup folder of the app, for the plaintext copy.
 * @param exportDir the export folder that the share helper shares.
 */
class DevExportAssembler(
    private val tables: RecorderTables,
    private val slices: DevSliceSource,
    private val info: DevExportInfoSource,
    private val lock: DevExportLock,
    private val log: DevExportLog,
    private val share: DevExportShare,
    private val tempDir: File,
    private val exportDir: File,
    private val nowMs: () -> Long = System::currentTimeMillis,
) {
    private val running = Mutex()

    /** Runs [request]. Never throws for an I/O or store problem: it returns [DevExportResult.Failed]. */
    suspend fun export(request: DevExportRequest): DevExportResult = running.withLock {
        if (request.unmasked) {
            if (!request.unmaskedConfirmed) return@withLock DevExportResult.Refused(RefuseReason.CONFIRMATION_NEEDED)
            if (lock.enabled() && !lock.authenticate()) return@withLock DevExportResult.Refused(RefuseReason.LOCK_NOT_PASSED)
        }
        val now = nowMs()
        val stamp = STAMP.format(Instant.ofEpochMilli(now))
        // Two exports in one second get different names, so an earlier zip is never replaced.
        val name = (0 until MAX_NAME_TRIES).asSequence()
            .map { n -> if (n == 0) "$ZIP_PREFIX$stamp.zip" else "$ZIP_PREFIX$stamp-$n.zip" }
            .firstOrNull { !File(exportDir, it).exists() }
            ?: return@withLock DevExportResult.Failed("Too many exports in one second.")
        val temp = File(tempDir, "$TEMP_PREFIX$now$TEMP_SUFFIX")
        val part = File(exportDir, "$name$PART_SUFFIX")
        val target = File(exportDir, name)
        try {
            makeDir(tempDir)
            makeDir(exportDir)
            removeLeftovers()
            build(request, now, temp, part, target)
        } catch (e: CancellationException) {
            part.delete()
            target.delete()
            throw e
        } catch (e: IOException) {
            part.delete()
            target.delete()
            DevExportResult.Failed(e.message ?: "I/O error")
        } catch (@Suppress("TooGenericExceptionCaught") e: RuntimeException) {
            part.delete()
            target.delete()
            DevExportResult.Failed(e.javaClass.simpleName)
        } finally {
            deleteDatabase(temp)
        }
    }

    private suspend fun build(request: DevExportRequest, now: Long, temp: File, part: File, target: File): DevExportResult {
        val masked = !request.unmasked
        val copied = tables.copyPlain(temp, request.fromMs, request.toMs)
        if (!temp.isFile) throw IOException("The plaintext copy was not made.")
        val redaction = tables.redact(temp, maskIdentifiers = masked)
        if (masked) {
            val left = IdentifierScan.count(temp)
            if (left > 0) return DevExportResult.Failed("$left values still look like an identifier. The export stopped.")
        }
        val about = info.info()
        val all = slices.slices(request.fromMs, request.toMs)
        val names = HashSet<String>()
        val chosen = all.filter { SLICE_NAME.matches(it.name) && names.add(it.name) }.take(MAX_SLICES)

        val files = ArrayList<FileEntry>()
        val digest = MessageDigest.getInstance(SHA_256)
        DigestOutputStream(part.outputStream().buffered(), digest).use { counted ->
            ZipOutputStream(counted).use { zip ->
                files += putFile(zip, DATABASE_ENTRY, now) { temp.inputStream() }
                for (slice in chosen) files += putFile(zip, "$SLICE_DIR${slice.name}", now, slice.open)
                val manifest = DevExportManifest.json(about, request, masked, now, copied, redaction, files)
                putFile(zip, MANIFEST_ENTRY, now) { manifest.toByteArray(Charsets.UTF_8).inputStream() }
            }
        }
        val sha = hex(digest.digest())
        if (!part.renameTo(target)) throw IOException("The export file cannot be finished.")
        val bytes = target.length()
        log.record(
            DevExportLogEntry(DevExportLog.KIND_DEVELOPER, now, request.fromMs, request.toMs, target.name, bytes, sha, masked),
        )
        val shared = try {
            share.share(target)
            true
        } catch (@Suppress("TooGenericExceptionCaught") e: RuntimeException) {
            false
        }
        return DevExportResult.Written(target, bytes, sha, copied, redaction, chosen.size, all.size - chosen.size, shared)
    }

    /** Writes one zip entry from [open] and returns its size and SHA-256. */
    private fun putFile(zip: ZipOutputStream, path: String, timeMs: Long, open: () -> InputStream): FileEntry {
        val entry = ZipEntry(path).apply { time = timeMs }
        zip.putNextEntry(entry)
        val digest = MessageDigest.getInstance(SHA_256)
        var size = 0L
        open().use { input ->
            val buffer = ByteArray(BUFFER_BYTES)
            while (true) {
                val read = input.read(buffer)
                if (read < 0) break
                digest.update(buffer, 0, read)
                zip.write(buffer, 0, read)
                size += read
            }
        }
        zip.closeEntry()
        return FileEntry(path, size, hex(digest.digest()))
    }

    private fun makeDir(dir: File) {
        if (!dir.isDirectory && !dir.mkdirs() && !dir.isDirectory) throw IOException("A folder of the export cannot be made.")
    }

    /** Deletes plaintext copies and partial zips that a killed process left. Only this assembler's own files. */
    private fun removeLeftovers() {
        tempDir.listFiles()?.filter { it.isFile && it.name.startsWith(TEMP_PREFIX) && isDatabaseFile(it.name) }?.forEach { it.delete() }
        exportDir.listFiles()?.filter { it.isFile && it.name.startsWith(ZIP_PREFIX) && it.name.endsWith(PART_SUFFIX) }?.forEach { it.delete() }
    }

    private fun isDatabaseFile(name: String): Boolean = DATABASE_SUFFIXES.any { name.endsWith("$TEMP_SUFFIX$it") }

    /** Deletes the plaintext database and its journal files. */
    private fun deleteDatabase(file: File) {
        for (suffix in DATABASE_SUFFIXES) File(file.path + suffix).delete()
    }

    /** One file of the zip. */
    data class FileEntry(val path: String, val bytes: Long, val sha256: String)

    companion object {
        const val DATABASE_ENTRY: String = "recorder.sqlite"
        const val MANIFEST_ENTRY: String = "manifest.json"
        const val SLICE_DIR: String = "slices/"
        const val MAX_SLICES: Int = 64
        const val ZIP_PREFIX: String = "nightjar-devexport-"
        private const val MAX_NAME_TRIES = 100
        private const val TEMP_PREFIX = "devexport-"
        private const val TEMP_SUFFIX = ".sqlite"
        private const val PART_SUFFIX = ".part"
        private const val SHA_256 = "SHA-256"
        private const val BUFFER_BYTES = 64 * 1024
        private val DATABASE_SUFFIXES = listOf("", "-journal", "-wal", "-shm")
        private val SLICE_NAME = Regex("^[A-Za-z0-9._-]{1,120}\\.qmdl$")
        private val STAMP: DateTimeFormatter = DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss").withZone(ZoneOffset.UTC)
        private const val HEX = "0123456789abcdef"

        internal fun hex(bytes: ByteArray): String {
            val out = StringBuilder(bytes.size * 2)
            for (b in bytes) {
                val v = b.toInt() and 0xFF
                out.append(HEX[v ushr 4]).append(HEX[v and 0x0F])
            }
            return out.toString()
        }
    }
}

/**
 * Counts values in a file that still look like an IMSI or IMEI (a run of exactly 15 digits) or an
 * ICCID (a run of 19 or 20 digits that starts with 89). It reads the file as bytes, in one pass.
 */
internal object IdentifierScan {
    private const val IMSI_DIGITS = 15
    private const val ICCID_MIN = 19
    private const val ICCID_MAX = 20
    private const val ZERO = '0'.code
    private const val NINE = '9'.code
    private const val EIGHT = '8'.code
    private const val BUFFER_BYTES = 64 * 1024

    fun count(file: File): Long = file.inputStream().use { count(it) }

    fun count(input: InputStream): Long {
        var hits = 0L
        var run = 0
        var first = -1
        var second = -1
        val buffer = ByteArray(BUFFER_BYTES)
        fun close() {
            val iccid = run in ICCID_MIN..ICCID_MAX && first == EIGHT && second == NINE
            if (run == IMSI_DIGITS || iccid) hits++
            run = 0
        }
        while (true) {
            val read = input.read(buffer)
            if (read < 0) break
            for (i in 0 until read) {
                val c = buffer[i].toInt() and 0xFF
                if (c in ZERO..NINE) {
                    if (run == 0) first = c
                    if (run == 1) second = c
                    if (run <= ICCID_MAX) run++
                } else if (run > 0) {
                    close()
                }
            }
        }
        if (run > 0) close()
        return hits
    }
}

/** The manifest of a developer export. */
internal object DevExportManifest {
    const val FORMAT: String = "nightjar-devexport/1"

    fun json(
        about: DevExportInfo,
        request: DevExportRequest,
        masked: Boolean,
        createdMs: Long,
        tables: Map<String, Long>,
        redaction: RedactionCounts,
        files: List<DevExportAssembler.FileEntry>,
    ): String = buildString {
        append('{')
        field("format", text(FORMAT)).append(',')
        field("schemaVersion", about.schemaVersion.toString()).append(',')
        field("appVersion", text(about.appVersion)).append(',')
        field("deviceModel", text(about.deviceModel)).append(',')
        field("modemBuild", about.modemBuild?.let(::text) ?: "null").append(',')
        field(
            "profile",
            "{\"id\":${about.profileId?.let(::text) ?: "null"},\"version\":${about.profileVersion?.toString() ?: "null"}}",
        ).append(',')
        field(
            "analyzers",
            about.analyzers.toSortedMap().entries.joinToString(",", "[", "]") { (id, v) -> "{\"id\":${text(id)},\"version\":$v}" },
        ).append(',')
        field("range", "{\"fromMs\":${request.fromMs},\"toMs\":${request.toMs}}").append(',')
        field("redaction", text(if (masked) "masked" else "unmasked")).append(',')
        field("createdMs", createdMs.toString()).append(',')
        field("tables", tables.toSortedMap().entries.joinToString(",", "{", "}") { (k, v) -> "${text(k)}:$v" }).append(',')
        field("maskedValues", redaction.maskedValues.toString()).append(',')
        field("removedFrames", redaction.removedFrames.toString()).append(',')
        field(
            "files",
            files.joinToString(",", "[", "]") { "{\"path\":${text(it.path)},\"bytes\":${it.bytes},\"sha256\":${text(it.sha256)}}" },
        )
        append('}')
    }

    private fun StringBuilder.field(name: String, value: String): StringBuilder = append(text(name)).append(':').append(value)

    /** [value] as a JSON string. */
    fun text(value: String): String = buildString {
        append('"')
        for (c in value) {
            when {
                c == '"' -> append("\\\"")
                c == '\\' -> append("\\\\")
                c == '\n' -> append("\\n")
                c == '\r' -> append("\\r")
                c == '\t' -> append("\\t")
                c.code < CONTROL_LIMIT -> append("\\u").append(String.format(java.util.Locale.ROOT, "%04x", c.code))
                else -> append(c)
            }
        }
        append('"')
    }

    private const val CONTROL_LIMIT = 0x20
}
