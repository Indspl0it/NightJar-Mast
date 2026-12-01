package dev.nightjar.mast.store.recovery

import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.nio.file.Files
import java.nio.file.StandardCopyOption

/**
 * The marker file of a deferred recovery: `<database>.recovery-pending`, next to the database.
 *
 * - An empty marker means: the database file is corrupt and was not moved yet.
 * - A marker that holds a file name means: the corrupt database was moved to that file (a rotated
 *   name in the same folder), and the main path holds no file or a newer file.
 *
 * Only the file name is stored, never a path, and a name is used only when it is a rotated name of
 * the database file in the same folder and that file still exists.
 */
internal object PendingRecoveryMarker {

    /** The suffix of the marker file. */
    const val SUFFIX: String = ".recovery-pending"

    /** The largest marker that is read. A rotated file name is far shorter. */
    private const val MAX_BYTES: Long = 512L

    private const val TEMP_SUFFIX: String = ".tmp"

    /** The marker file of [databaseFile]. */
    fun of(databaseFile: File): File = File(databaseFile.absolutePath + SUFFIX)

    /**
     * The rotated file that the marker of [databaseFile] names, or null when the marker is absent,
     * empty, too large, unreadable or names a file that is not a rotated name of [databaseFile] or
     * does not exist.
     */
    fun recordedRotation(databaseFile: File): File? = recordedName(databaseFile)?.takeIf { it.isFile }

    /**
     * The rotated file that the marker of [databaseFile] names, whether or not it exists yet, or
     * null when the marker is absent, empty, too large, unreadable or does not hold a rotated name
     * of [databaseFile] in the same folder. A name whose file is missing means a process stop
     * after the marker was written and before the move ended.
     */
    fun recordedName(databaseFile: File): File? = try {
        val marker = of(databaseFile)
        if (!marker.isFile || marker.length() !in 1..MAX_BYTES) {
            null
        } else {
            val name = marker.readText().trim()
            val db = databaseFile.absoluteFile
            val valid = name.length > db.name.length + CorruptFileRotator.CORRUPT_MARK.length &&
                name.startsWith(db.name + CorruptFileRotator.CORRUPT_MARK) &&
                name.none { it == '/' || it == '\\' }
            if (valid) db.parentFile?.let { File(it, name) } else null
        }
    } catch (e: IOException) {
        null
    } catch (e: SecurityException) {
        null
    }

    /**
     * Writes [rotated] (its name only) into the marker of [databaseFile]. The text goes to a
     * temporary file first, is synced to disk, and then replaces the marker in one rename, so a
     * process stop or a power loss never leaves a half-written name.
     */
    @Throws(IOException::class)
    fun record(databaseFile: File, rotated: File) {
        val marker = of(databaseFile)
        val temp = File(marker.absolutePath + TEMP_SUFFIX)
        try {
            FileOutputStream(temp).use { out ->
                out.write(rotated.name.toByteArray(Charsets.UTF_8))
                out.flush()
                out.fd.sync()
            }
            // Replace an existing empty marker too: File.renameTo fails over an existing file on Windows.
            Files.move(
                temp.toPath(),
                marker.toPath(),
                StandardCopyOption.ATOMIC_MOVE,
                StandardCopyOption.REPLACE_EXISTING,
            )
        } catch (e: SecurityException) {
            throw IOException("Could not write the recovery marker", e)
        } finally {
            if (temp.exists()) temp.delete()
        }
    }
}

/**
 * Moves a corrupt database out of the way before the store builds its database, when an earlier
 * process left an empty recovery marker (the database was in use then and could not be moved).
 *
 * The store calls [run] in its database provider, before the database object exists. At that
 * moment nothing in the process holds the file open, so the move is always possible. Then the
 * first reader, for example a deep link that opens before the store start task, opens a fresh
 * database and never the corrupt one, and [StoreRecovery.recoverPending] salvages the moved file
 * into the fresh database even when the fresh database is already open.
 *
 * Steps:
 * 1. No marker, or a marker that already names a moved file: do nothing ([Result.NONE] or
 *    [Result.ALREADY_MOVED]). A main file next to a recorded move is the newer database and stays.
 * 2. No main file: nothing to move ([Result.NONE]); recovery later finds no history to salvage.
 * 3. A marker that names a rotated file that does not exist yet: a process stop after the name was
 *    recorded and before the move ended (some side files may be moved already). The move finishes
 *    to that same name, never to a new stamp, so the main file and its side files stay together
 *    ([Result.MOVED]).
 * 4. Otherwise pick the rotated name, record it in the marker, then move the files there
 *    ([Result.MOVED]). The name is recorded first, so a stop in between ends in step 3.
 * 5. A failed write or move gives [Result.FAILED] and leaves the marker as it was or empty. Then
 *    the database opens on the corrupt file, as before, and recovery runs when the database is
 *    closed. It never throws, so the database provider never fails because of it.
 */
class PreOpenRotation(
    private val databaseFile: File,
    private val nowMs: () -> Long = System::currentTimeMillis,
    private val rotator: CorruptFileRotator = CorruptFileRotator(),
) {
    /** What [run] did. */
    enum class Result { NONE, ALREADY_MOVED, MOVED, FAILED }

    /** Moves the corrupt database aside when a deferred recovery waits. See the class steps. */
    fun run(): Result = try {
        val marker = PendingRecoveryMarker.of(databaseFile)
        val recorded = if (marker.isFile) PendingRecoveryMarker.recordedName(databaseFile) else null
        when {
            !marker.isFile -> Result.NONE
            recorded?.isFile == true -> Result.ALREADY_MOVED
            !databaseFile.exists() -> Result.NONE
            recorded != null -> {
                // A stop interrupted an earlier move: finish it to the recorded name.
                rotator.moveTo(databaseFile, recorded)
                Result.MOVED
            }
            else -> {
                val target = rotator.target(databaseFile, nowMs())
                PendingRecoveryMarker.record(databaseFile, target)
                rotator.moveTo(databaseFile, target)
                Result.MOVED
            }
        }
    } catch (e: IOException) {
        Result.FAILED
    } catch (e: SecurityException) {
        Result.FAILED
    }
}
