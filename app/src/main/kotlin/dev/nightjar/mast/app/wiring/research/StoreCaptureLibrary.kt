package dev.nightjar.mast.app.wiring.research

import dev.nightjar.mast.app.wiring.recorder3.EncryptedSliceFiles
import dev.nightjar.mast.core.api.security.NjLog
import dev.nightjar.mast.research.captures.CaptureKind
import dev.nightjar.mast.research.captures.CaptureLibrary
import dev.nightjar.mast.research.captures.SavedCapture
import dev.nightjar.mast.research.replay.data.ImportedCapture
import dev.nightjar.mast.research.replay.data.CaptureFormat
import dev.nightjar.mast.research.replay.data.StoredImport
import dev.nightjar.mast.store.api.RawSliceRow
import dev.nightjar.mast.store.api.RawSliceState
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone

/**
 * [CaptureLibrary] over the capture store of this phone.
 *
 * - Live log captures are the finished on-demand rows of `raw_slices`. Each file stays encrypted in
 *   the slice folder. A share decrypts it into the export folder and hands that location out.
 * - Imported captures are the files that the importer copied for Replay: the stored copies in the
 *   import folder ([stored]), read again at each change of this process's import list and after each
 *   delete, so they show after a restart of the app too. A file imported in this process uses its
 *   import facts. A stored copy without its side file (an older import) lists without a Replay
 *   source, so the user can still see and delete it.
 *
 * A capture ID is `slice-<file name>` for a slice and the importer ID for an imported file.
 *
 * @param slices The rows of `raw_slices`, newest first.
 * @param deleteRow Deletes one `raw_slices` row by its ID.
 * @param sliceFile The slice file for a file name, or null for a name that is not valid.
 * @param openSlice The plain bytes of a slice file.
 * @param imported The files imported in this process.
 * @param stored The stored copies in the import folder. It reads the disk, so it runs on [io].
 * @param deleteImported Deletes the stored copy of an imported file, and takes it off the list.
 * @param exportDir The export folder that the share sheet reads.
 * @param locationOf The content location of a file in [exportDir].
 */
class StoreCaptureLibrary(
    private val slices: Flow<List<RawSliceRow>>,
    private val deleteRow: suspend (Long) -> Boolean,
    private val sliceFile: (String) -> File?,
    private val openSlice: (File) -> InputStream,
    private val imported: Flow<List<ImportedCapture>>,
    private val stored: () -> List<StoredImport>,
    private val deleteImported: (String) -> Boolean,
    private val exportDir: () -> File,
    private val locationOf: (File) -> String,
    private val io: CoroutineDispatcher,
) : CaptureLibrary {

    /** Moves on each delete of an imported file, so the folder is read again. */
    private val importDeletes = MutableStateFlow(0L)

    override fun captures(): Flow<List<SavedCapture>> =
        combine(slices, imported, importDeletes) { rows, files, _ ->
            val fromSlices = rows.filter(::isLiveLogSlice).map(::savedOf)
            val inProcess = files.associateBy { it.id }
            val onDisk = storedOrEmpty().filter { it.id !in inProcess }
            val fromImports = files.map(::importedOf) + onDisk.map { copy ->
                copy.capture?.let(::importedOf) ?: SavedCapture(
                    id = copy.id,
                    name = IMPORT_NAME_PREFIX + copy.id.take(IMPORT_NAME_CHARS),
                    kind = CaptureKind.IMPORTED,
                    savedAtMs = copy.savedAtMs,
                    bytes = copy.bytes.coerceAtLeast(0L),
                    replay = null,
                )
            }
            (fromSlices + fromImports).sortedWith(compareByDescending<SavedCapture> { it.savedAtMs }.thenBy { it.id })
        }.flowOn(io)

    private fun importedOf(file: ImportedCapture) = SavedCapture(
        id = file.id,
        name = file.displayName,
        kind = CaptureKind.IMPORTED,
        savedAtMs = file.importedAtMs,
        bytes = file.bytes.coerceAtLeast(0L),
        replay = file,
    )

    /** The stored copies; a failed folder read logs once and lists only this process's imports. */
    private fun storedOrEmpty(): List<StoredImport> = try {
        stored()
    } catch (error: SecurityException) {
        NjLog.w(LOG_TAG, "The import folder read failed (${error.javaClass.simpleName}).", error)
        emptyList()
    }

    override suspend fun delete(id: String): Boolean = withContext(io) {
        val fileName = fileNameOf(id)
        if (fileName == null) {
            val gone = deleteImported(id)
            importDeletes.update { it + 1 }
            return@withContext gone
        }
        val row = slices.first().firstOrNull { isLiveLogSlice(it) && it.fileName == fileName } ?: return@withContext false
        val file = sliceFile(fileName)
        // The row goes first: a file without a row is swept by retention, a row without a file shows as a capture that cannot be read.
        val rowGone = deleteRow(row.id)
        val fileGone = file == null || !file.exists() || file.delete()
        rowGone && fileGone
    }

    override suspend fun shareLocation(id: String): String? = withContext(io) {
        val fileName = fileNameOf(id) ?: return@withContext null
        val row = slices.first().firstOrNull { isLiveLogSlice(it) && it.fileName == fileName } ?: return@withContext null
        val source = sliceFile(fileName)?.takeIf { it.isFile } ?: return@withContext null
        val dir = exportDir()
        if (!dir.isDirectory && !dir.mkdirs() && !dir.isDirectory) return@withContext null
        val target = File(dir, nameOf(row))
        try {
            openSlice(source).use { input -> target.outputStream().use { out -> input.copyTo(out) } }
            locationOf(target)
        } catch (error: CancellationException) {
            target.delete()
            throw error
        } catch (_: IOException) {
            target.delete()
            null
        } catch (_: java.security.GeneralSecurityException) {
            target.delete()
            null
        } catch (_: IllegalArgumentException) {
            target.delete()
            null
        }
    }

    private fun savedOf(row: RawSliceRow): SavedCapture {
        val name = nameOf(row)
        return SavedCapture(
            id = SLICE_PREFIX + row.fileName,
            name = name,
            kind = CaptureKind.LIVE_LOG,
            savedAtMs = row.toMs,
            bytes = row.sizeBytes.coerceAtLeast(0L),
            replay = ImportedCapture(
                id = SLICE_PREFIX + row.fileName,
                displayName = name,
                format = CaptureFormat.QMDL,
                bytes = row.sizeBytes.coerceAtLeast(0L),
                sha256 = row.sha256,
                importedAtMs = row.fromMs,
            ),
        )
    }

    companion object {
        /** The ID prefix of a slice capture. */
        const val SLICE_PREFIX: String = "slice-"

        /** The file name behind a slice capture ID, or null when [id] is not a slice ID. */
        fun fileNameOf(id: String): String? =
            id.removePrefix(SLICE_PREFIX).takeIf { id.startsWith(SLICE_PREFIX) && EncryptedSliceFiles.validName(it) }

        /** True for a finished slice that "Save last 5 minutes" made. */
        fun isLiveLogSlice(row: RawSliceRow): Boolean =
            row.reason == ON_DEMAND && row.state == RawSliceState.COMPLETE && row.kind == QMDL

        /** The list name and share file name of a slice: the end time in UTC. */
        fun nameOf(row: RawSliceRow): String {
            val format = SimpleDateFormat("yyyyMMdd-HHmmss", Locale.ROOT).apply { timeZone = TimeZone.getTimeZone("UTC") }
            return "live-log-" + format.format(Date(row.toMs)) + ".qmdl"
        }

        private const val ON_DEMAND = "on_demand"
        private const val QMDL = "qmdl"
        private const val LOG_TAG = "NightJarResearch"

        /** The list name of a stored copy whose name is not known: a file-like name from its ID. */
        private const val IMPORT_NAME_PREFIX = "import-"
        private const val IMPORT_NAME_CHARS = 8
    }
}
