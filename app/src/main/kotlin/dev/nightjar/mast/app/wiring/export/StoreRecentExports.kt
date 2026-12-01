package dev.nightjar.mast.app.wiring.export

import dev.nightjar.mast.store.api.ExportRow
import dev.nightjar.mast.store.export.bundle.ExportBundleAssembler
import dev.nightjar.mast.store.export.chain.ChainHash
import dev.nightjar.mast.ui.incident.export.RecentExport
import dev.nightjar.mast.ui.incident.export.RecentExports
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException
import java.security.MessageDigest
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.EmptyCoroutineContext

/**
 * The recent evidence exports of the export log, each with the real state of its file.
 *
 * The log stores no file name, only the SHA-256 and size of the kept file. The file of a row is the
 * file in the export folder with the same size and SHA-256. Only files with the size of a listed
 * row are hashed, so a folder of other files costs nothing. A row without such a file was removed
 * (the folder keeps files for 24 hours, and a wipe empties it).
 *
 * @param rows every export log row, newest first.
 * @param dir gives the export folder. It runs on [io], because the folder lookup touches the disk.
 * @param locationOf the content URI of a file. It may throw; the file then counts as removed.
 * @param io the context of the disk work.
 */
class StoreRecentExports(
    private val rows: suspend () -> List<ExportRow>,
    private val dir: () -> File,
    private val locationOf: (File) -> String,
    private val io: CoroutineContext = EmptyCoroutineContext,
) : RecentExports {

    override suspend fun recent(limit: Int): List<RecentExport> {
        if (limit <= 0) return emptyList()
        val newest = rows().filter { it.kind == ExportBundleAssembler.KIND_EVIDENCE }.take(limit)
        if (newest.isEmpty()) return emptyList()
        return withContext(io) {
            val sizes = newest.mapTo(HashSet()) { it.sizeBytes }
            val bySha = HashMap<String, File>()
            val files = dir().listFiles()?.filter { it.isFile && !it.name.endsWith(PART_SUFFIX) }.orEmpty()
            for (file in files) {
                if (file.length() !in sizes) continue
                sha256Hex(file)?.let { bySha.putIfAbsent(it, file) }
            }
            newest.map { row -> entryOf(row, bySha[row.fileSha256]) }
        }
    }

    private fun entryOf(row: ExportRow, file: File?): RecentExport {
        val location = file?.let {
            try {
                locationOf(it)
            } catch (ignored: RuntimeException) {
                null
            }
        }
        return RecentExport(
            id = row.id,
            atMs = row.tsMs,
            bytes = row.sizeBytes,
            extension = file?.extension?.lowercase()?.takeIf { location != null },
            location = location,
        )
    }

    companion object {
        private const val PART_SUFFIX = ".part"
        private const val BUFFER_BYTES = 64 * 1024

        /** The lower-case hex SHA-256 of [file], the form of the export log, or null when it cannot be read. */
        fun sha256Hex(file: File): String? = try {
            val digest = MessageDigest.getInstance("SHA-256")
            file.inputStream().use { input ->
                val buffer = ByteArray(BUFFER_BYTES)
                while (true) {
                    val read = input.read(buffer)
                    if (read < 0) break
                    digest.update(buffer, 0, read)
                }
            }
            ChainHash.toHex(digest.digest())
        } catch (ignored: IOException) {
            null
        }
    }
}
