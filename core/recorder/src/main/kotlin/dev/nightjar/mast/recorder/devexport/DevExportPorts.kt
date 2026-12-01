package dev.nightjar.mast.recorder.devexport

import java.io.File
import java.io.InputStream

/**
 * One developer export request.
 *
 * @property fromMs the start of the range, wall clock, inclusive.
 * @property toMs the end of the range, inclusive.
 * @property unmasked true to keep IMSI, IMEI, MSISDN and ICCID. Frames of the SIM manager are
 *   removed even then.
 * @property unmaskedConfirmed true when the user confirmed the unmasked export in its own step.
 */
data class DevExportRequest(
    val fromMs: Long,
    val toMs: Long,
    val unmasked: Boolean = false,
    val unmaskedConfirmed: Boolean = false,
) {
    init {
        require(fromMs in 0..toMs) { "A range starts at or before its end, at 0 or later." }
    }

    companion object {
        /** The default range: the last 7 days. */
        const val DEFAULT_RANGE_MS: Long = 7L * 24L * 60L * 60L * 1000L

        /** The request of the default range, ending at [nowMs], masked. */
        fun lastWeek(nowMs: Long): DevExportRequest = DevExportRequest((nowMs - DEFAULT_RANGE_MS).coerceAtLeast(0L), nowMs)
    }
}

/**
 * The recorder tables of the store, as a plaintext SQLite copy. The app binds it to the store: the
 * copy uses `sqlcipher_export` into an empty plaintext database, and the redaction uses the export
 * redaction engine.
 */
interface RecorderTables {
    /**
     * Writes a plaintext SQLite database to [target] that holds the recorder tables, with the rows
     * of the range only. Returns the rows copied per table.
     *
     * @throws java.io.IOException when the copy fails.
     */
    suspend fun copyPlain(target: File, fromMs: Long, toMs: Long): Map<String, Long>

    /**
     * Masks IMSI, IMEI, MSISDN and ICCID in every column of [target] when [maskIdentifiers] is
     * true, and always deletes the rows of frames flagged as SIM manager or identifier-bearing.
     *
     * @throws java.io.IOException when the database cannot be changed.
     */
    suspend fun redact(target: File, maskIdentifiers: Boolean): RedactionCounts
}

/**
 * What the redaction pass changed.
 *
 * @property maskedValues identifier values that were masked.
 * @property removedFrames frame rows removed because they can hold SIM card content.
 */
data class RedactionCounts(val maskedValues: Long, val removedFrames: Long)

/**
 * One QMDL slice of the range, decrypted and filtered: the frames of the SIM card interface and
 * the SIM manager are removed and the CRCs are recomputed.
 *
 * @property name a plain file name, for example `slice-12.qmdl`.
 * @property open opens the filtered content. Each call starts at the first byte.
 */
class DevSlice(val name: String, val fromMs: Long, val open: () -> InputStream) {
    override fun toString(): String = "DevSlice(name=$name, fromMs=$fromMs)"
}

/** The QMDL slices of a range. The app binds it to the QMDL slice exporter of the store. */
fun interface DevSliceSource {
    suspend fun slices(fromMs: Long, toMs: Long): List<DevSlice>
}

/**
 * What the manifest names besides the range and the redaction.
 *
 * @property analyzers the analyzer versions, by ID.
 */
data class DevExportInfo(
    val schemaVersion: Int,
    val appVersion: String,
    val deviceModel: String,
    val modemBuild: String?,
    val profileId: String?,
    val profileVersion: Int?,
    val analyzers: Map<String, Int>,
)

/** Reads [DevExportInfo] when the export starts. */
fun interface DevExportInfoSource {
    suspend fun info(): DevExportInfo
}

/** The app lock. An unmasked export asks for it when it is on. */
interface DevExportLock {
    /** True when the app lock is on. */
    suspend fun enabled(): Boolean

    /** Asks the user to unlock. Returns true when the user did. */
    suspend fun authenticate(): Boolean
}

/**
 * The record of each export in the `exports` table, with the kind [KIND_DEVELOPER]. Nothing is
 * sent anywhere: the file only goes to the share sheet, where the user picks the target.
 */
fun interface DevExportLog {
    suspend fun record(entry: DevExportLogEntry)

    companion object {
        const val KIND_DEVELOPER: String = "developer"
    }
}

/** One `exports` row of a developer export. */
data class DevExportLogEntry(
    val kind: String,
    val atMs: Long,
    val fromMs: Long,
    val toMs: Long,
    val fileName: String,
    val bytes: Long,
    val sha256: String,
    val redacted: Boolean,
)

/** Hands the finished zip to the Android share sheet. The app binds it to the export share helper. */
fun interface DevExportShare {
    fun share(file: File)
}
