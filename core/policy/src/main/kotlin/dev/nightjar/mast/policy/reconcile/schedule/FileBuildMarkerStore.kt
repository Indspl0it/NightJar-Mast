package dev.nightjar.mast.policy.reconcile.schedule

import dev.nightjar.mast.core.api.security.NjLog
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.withContext
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.StandardCopyOption

/**
 * Keeps the [BuildMarker] in one small JSON file in the app's private storage.
 *
 * A write goes to a temporary file in the same folder first and then replaces the file, so a crash
 * during a write leaves the old marker or the new one, never half of one. A missing file, a file
 * larger than [MAX_FILE_BYTES] or a file that is not a valid marker reads as no marker.
 *
 * @param file The marker file. The app gives a path in its private files folder.
 * @param io The dispatcher for file access. The app injects its IO dispatcher.
 */
class FileBuildMarkerStore(
    private val file: File,
    private val io: CoroutineDispatcher,
) : BuildMarkerStore {

    override suspend fun load(): BuildMarker? = withContext(io) {
        try {
            if (!file.isFile) return@withContext null
            if (file.length() > MAX_FILE_BYTES) {
                NjLog.w(TAG, "The build marker file is too large and is ignored.")
                return@withContext null
            }
            JSON.decodeFromString(BuildMarker.serializer(), file.readText(Charsets.UTF_8))
        } catch (e: IOException) {
            NjLog.w(TAG, "The build marker file cannot be read.", e)
            null
        } catch (e: SerializationException) {
            NjLog.w(TAG, "The build marker file is not valid and is ignored.", e)
            null
        } catch (e: IllegalArgumentException) {
            NjLog.w(TAG, "The build marker file is not valid and is ignored.", e)
            null
        }
    }

    override suspend fun save(marker: BuildMarker) {
        withContext(io) {
            val folder = file.absoluteFile.parentFile ?: throw IOException("The build marker file has no folder.")
            if (!folder.isDirectory && !folder.mkdirs()) throw IOException("The build marker folder cannot be made.")
            val temp = File(folder, file.name + TEMP_SUFFIX)
            temp.writeText(JSON.encodeToString(BuildMarker.serializer(), marker), Charsets.UTF_8)
            // File.renameTo does not replace an existing file on every platform. Files.move does.
            try {
                Files.move(temp.toPath(), file.toPath(), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
            } catch (e: IOException) {
                temp.delete()
                throw IOException("The build marker file cannot be replaced.", e)
            }
        }
    }

    companion object {
        /** The largest marker file that is read. Two build IDs of 256 characters fit easily. */
        const val MAX_FILE_BYTES: Long = 4_096

        private const val TEMP_SUFFIX: String = ".tmp"
        private const val TAG: String = "FileBuildMarkerStore"
        private val JSON = Json { ignoreUnknownKeys = true }
    }
}
