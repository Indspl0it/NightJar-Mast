package dev.nightjar.mast.app.wiring.recorder3

import dev.nightjar.mast.recorder.slice.SliceFiles
import dev.nightjar.mast.store.api.EncryptedFiles
import java.io.File
import java.io.IOException
import java.io.OutputStream

/**
 * The slice writer's file port: encrypted files in the slice folder (filesDir/slices/).
 *
 * - Each file is written through the store's encrypted files, so the plaintext never touches the
 *   disk.
 * - A file name is one plain name: letters, digits, dot, dash and underscore, at most
 *   [MAX_NAME_LENGTH] characters, not "." or "..". Any other name is refused, so no file outside
 *   the slice folder is ever made or deleted.
 * - [create] never replaces a file that exists: a slice of an incident is never overwritten.
 *
 * @param folder The slice folder.
 * @param files The store's encrypted files.
 */
class EncryptedSliceFiles(
    private val folder: File,
    private val files: EncryptedFiles,
) : SliceFiles {

    override fun create(fileName: String): OutputStream {
        val file = fileOf(fileName) ?: throw IOException("A slice file name is not valid.")
        if (!folder.isDirectory && !folder.mkdirs() && !folder.isDirectory) {
            throw IOException("The slice folder cannot be made.")
        }
        if (!file.createNewFile()) throw IOException("A slice file with this name exists.")
        return try {
            files.sink(file)
        } catch (e: IOException) {
            file.delete()
            throw e
        } catch (@Suppress("TooGenericExceptionCaught") e: RuntimeException) {
            file.delete()
            throw IOException("The slice file cannot be opened.", e)
        }
    }

    override fun delete(fileName: String): Boolean {
        val file = fileOf(fileName) ?: return false
        return file.isFile && file.delete()
    }

    private fun fileOf(fileName: String): File? = if (validName(fileName)) File(folder, fileName) else null

    companion object {
        /** The folder name under the app files folder. */
        const val FOLDER: String = "slices"

        /** The longest file name. */
        const val MAX_NAME_LENGTH: Int = 128

        private val NAME = Regex("^[A-Za-z0-9._-]+$")

        /** True when [fileName] is one plain file name. */
        fun validName(fileName: String): Boolean =
            fileName.length in 1..MAX_NAME_LENGTH && fileName != "." && fileName != ".." && NAME.matches(fileName)
    }
}
