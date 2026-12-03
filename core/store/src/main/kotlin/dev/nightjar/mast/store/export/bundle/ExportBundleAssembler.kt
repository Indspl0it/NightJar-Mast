package dev.nightjar.mast.store.export.bundle

import dev.nightjar.mast.store.api.ExportLogDao
import dev.nightjar.mast.store.api.ExportRow
import dev.nightjar.mast.store.export.chain.ChainHash
import dev.nightjar.mast.store.export.collect.CollectedRecord
import dev.nightjar.mast.store.export.collect.ExportSelection
import dev.nightjar.mast.store.export.redact.OwnIdentifiers
import dev.nightjar.mast.store.export.redact.RedactionEngine
import dev.nightjar.mast.store.export.redact.RedactionProfile
import dev.nightjar.mast.store.lock.SensitiveOperation
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.withContext
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.security.DigestOutputStream
import java.security.MessageDigest
import java.security.SecureRandom
import java.time.ZoneId

/**
 * One export request from the export sheet.
 *
 * @property includeIdentifiers true when the user chose "Include identifiers". It needs a fresh
 *   authentication when the app lock is on. False (the default) exports with the default redaction.
 * @property includeLocation true when the user chose "Include location": the position fixes and the
 *   learned place of an incident go into the bundle. False (the default) leaves them out.
 * @property rawFiles the raw files that the user chose. With identifiers included they all go into
 *   the bundle. The default redaction keeps only the filtered QMDL captures
 *   ([RawFileSource.identifiersRemoved]) and leaves the other raw files out.
 * @property onRecords called with the number of records read so far, after every
 *   [RECORD_PROGRESS_STEP] records. It runs on the export thread and must return at once.
 */
data class ExportRequest(
    val selection: ExportSelection,
    val includeIdentifiers: Boolean = false,
    val includeLocation: Boolean = false,
    val rawFiles: List<RawFileSource> = emptyList(),
    val onRecords: ((Long) -> Unit)? = null,
)

/** The number of records between two calls of [ExportRequest.onRecords]. */
const val RECORD_PROGRESS_STEP: Long = 500L

/** The end of one export. */
sealed interface ExportOutcome {
    /**
     * The bundle is in the export folder and recorded in the export log.
     *
     * @property exportId the row id in the export log.
     * @property file the bundle. Hand it to [ShareHelper]; it is deleted after 24 h.
     */
    data class Ready(
        val exportId: Long,
        val file: File,
        val sizeBytes: Long,
        val sha256: String,
        val chainHead: String,
        val recordCount: Long,
        val redaction: RedactionProfile,
    ) : ExportOutcome

    /** "Include identifiers" was chosen and the fresh authentication failed or was cancelled. Nothing was written. */
    data object AuthenticationRequired : ExportOutcome

    /** The bundle could not be written. No file and no log row are left. */
    data class Failed(val reason: FailReason) : ExportOutcome
}

/** Why an export failed. */
enum class FailReason {
    /** The export key could not sign. */
    SIGNING,

    /** A file could not be read or written, for example because the storage is full. */
    STORAGE,

    /** The request was not valid, for example a raw file path outside `raw/`. */
    INVALID_REQUEST,

    /** An unexpected fault while the bundle was made. */
    INTERNAL,
}

/**
 * Makes one evidence bundle: collect, redact, chain, summarise, sign, zip, record.
 *
 * The default is the default redaction. Identifiers are included only when the request asks for it
 * and the fresh authentication passes. The bundle is written to a temporary file and renamed when
 * complete, so a failed export never leaves a partial bundle that could be shared. The bundle stays
 * in the export folder: it leaves the app only through [ShareHelper] and the share sheet.
 *
 * No timer deletes old bundles. The assembler deletes the expired files at the start of each
 * export, and the app deletes them at each cold start ([ExportFiles.deleteExpired]).
 */
class ExportBundleAssembler(
    private val records: (ExportSelection, Long) -> Flow<CollectedRecord>,
    private val context: ExportContextSource,
    private val freshAuth: suspend (SensitiveOperation) -> Boolean,
    private val writer: EvidenceBundleWriter,
    private val files: ExportFiles,
    private val exportLog: ExportLogDao,
    private val wallMs: () -> Long,
    private val zone: () -> ZoneId,
    private val random: SecureRandom,
    private val ioDispatcher: CoroutineDispatcher,
) {
    /** Makes the bundle of [request]. Only cancellation is thrown; every failure is an outcome. */
    suspend fun assemble(request: ExportRequest): ExportOutcome {
        val profile = if (request.includeIdentifiers) {
            if (!freshAuth(SensitiveOperation.UNREDACTED_EXPORT)) return ExportOutcome.AuthenticationRequired
            RedactionProfile.UNREDACTED
        } else {
            RedactionProfile.DEFAULT
        }
        val requestedMs = wallMs()
        // The identifiers are read only for the default profile, which removes them.
        // When they cannot be read, the engine runs without them, nulls every byte field and the
        // manifest states that the own identifiers were unknown.
        val own = if (profile == RedactionProfile.DEFAULT) orNull { context.ownIdentifiers() } ?: OwnIdentifiers.NONE else OwnIdentifiers.NONE
        val device = orNull { context.deviceInfo() } ?: return ExportOutcome.Failed(FailReason.INTERNAL)
        val engine = RedactionEngine(profile, own, request.includeLocation)
        val nonce = newNonce()
        val selection = request.selection
        val range = selection as? ExportSelection.Range

        return withContext(ioDispatcher) {
            files.deleteExpired(requestedMs)
            var part: File? = null
            try {
                val target = files.newFile(requestedMs, zone())
                val tmp = files.partFor(target)
                part = tmp
                val digest = MessageDigest.getInstance(SHA_256)
                val written = DigestOutputStream(BufferedOutputStream(FileOutputStream(tmp)), digest).use { out ->
                    val result = writer.write(
                        out,
                        BundleInput(
                            records = counted(records(selection, requestedMs), request.onRecords),
                            engine = engine,
                            nonce = nonce,
                            createdMs = requestedMs,
                            device = device,
                            fromMs = range?.fromMs,
                            toMs = range?.toMs,
                            rawFiles = request.rawFiles,
                        ),
                    )
                    out.flush()
                    result
                }
                if (!tmp.renameTo(target)) throw IOException("The finished bundle cannot be renamed")
                part = null
                val sha256 = ChainHash.toHex(digest.digest())
                val size = target.length()
                val exportId = try {
                    exportLog.insertExport(
                        ExportRow(
                            tsMs = requestedMs,
                            kind = KIND_EVIDENCE,
                            incidentIds = incidentIdsJson(selection, written.incidentIds),
                            fromMs = range?.fromMs,
                            toMs = range?.toMs,
                            redaction = profile.manifestValue,
                            includesRaw = written.rawFiles > 0,
                            chainHead = written.chainHead,
                            fileSha256 = sha256,
                            sizeBytes = size,
                        ),
                    )
                } catch (e: CancellationException) {
                    target.delete()
                    throw e
                } catch (e: Exception) {
                    // An export that is not in the log must not stay on disk.
                    target.delete()
                    throw IOException("The export cannot be recorded", e)
                }
                ExportOutcome.Ready(exportId, target, size, sha256, written.chainHead, written.recordCount, profile)
            } catch (e: CancellationException) {
                part?.delete()
                throw e
            } catch (e: ExportSigningException) {
                part?.delete()
                ExportOutcome.Failed(FailReason.SIGNING)
            } catch (e: IOException) {
                part?.delete()
                ExportOutcome.Failed(FailReason.STORAGE)
            } catch (e: IllegalArgumentException) {
                part?.delete()
                ExportOutcome.Failed(FailReason.INVALID_REQUEST)
            } catch (e: RuntimeException) {
                // A fault in a renderer or in the data: no partial bundle may stay.
                part?.delete()
                ExportOutcome.Failed(FailReason.INTERNAL)
            }
        }
    }

    /** [source] that reports its running count to [onRecords] after every [RECORD_PROGRESS_STEP] records. */
    private fun counted(source: Flow<CollectedRecord>, onRecords: ((Long) -> Unit)?): Flow<CollectedRecord> {
        if (onRecords == null) return source
        return flow {
            var count = 0L
            source.collect { record ->
                emit(record)
                count++
                if (count % RECORD_PROGRESS_STEP == 0L) onRecords(count)
            }
            onRecords(count)
        }
    }

    private suspend fun <T : Any> orNull(block: suspend () -> T): T? = try {
        block()
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        null
    }

    private fun newNonce(): String {
        val bytes = ByteArray(NONCE_BYTES)
        random.nextBytes(bytes)
        return ChainHash.toHex(bytes)
    }

    /** The incident ids for the export log: the selected ones, or the ones that a range held. */
    private fun incidentIdsJson(selection: ExportSelection, inBundle: List<Long>): String? {
        val ids = when (selection) {
            is ExportSelection.Incidents -> selection.incidentIds.sorted()
            is ExportSelection.Range -> inBundle
        }
        return if (ids.isEmpty()) null else ids.joinToString(prefix = "[", postfix = "]", separator = ",")
    }

    companion object {
        /** The export log kind of an evidence bundle. */
        const val KIND_EVIDENCE: String = "evidence"

        private const val NONCE_BYTES = 32
        private const val SHA_256 = "SHA-256"
    }
}
