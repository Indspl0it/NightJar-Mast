package dev.nightjar.mast.store.recovery

import java.io.File
import java.io.IOException

/**
 * Moves a corrupt database out of the way: `<name>` becomes `<name>.corrupt-<ts>`, and its
 * `-wal`, `-shm` and `-journal` files move with it under the same stamp.
 *
 * Rules:
 * - A file is never deleted. The rotated files keep the old data for salvage and for a later
 *   manual check.
 * - When the stamp is already in use, a counter is added (`.corrupt-<ts>-1`, `-2`, ...), up to
 *   [MAX_SUFFIX].
 * - The side files move first and the main file last, so a main file without its side files is
 *   never opened as a fresh database with an old log.
 * - A failed move throws [IOException] and leaves the main file in place.
 */
class CorruptFileRotator {

    /** Rotates [databaseFile] at the time [nowMs] and returns the rotated main file. */
    @Throws(IOException::class)
    fun rotate(databaseFile: File, nowMs: Long): File {
        val target = target(databaseFile, nowMs)
        moveTo(databaseFile, target)
        return target
    }

    /**
     * The rotated main file that [rotate] would use at the time [nowMs]: the first stamp that no
     * main or side file uses yet. Nothing is moved.
     */
    @Throws(IOException::class)
    fun target(databaseFile: File, nowMs: Long): File {
        val dir = folderOf(databaseFile)
        return File(dir, databaseFile.name + freeStamp(dir, databaseFile.name, nowMs))
    }

    /**
     * Moves [databaseFile] and its side files to [target] (a name from [target]) and the side
     * names that go with it. The side files move first, the main file last.
     */
    @Throws(IOException::class)
    fun moveTo(databaseFile: File, target: File) {
        val dir = folderOf(databaseFile)
        for (suffix in SIDE_SUFFIXES) {
            val side = File(dir, databaseFile.name + suffix)
            if (side.exists()) move(side, File(dir, target.name + suffix))
        }
        if (databaseFile.exists()) move(databaseFile, File(dir, target.name))
    }

    private fun folderOf(databaseFile: File): File =
        databaseFile.absoluteFile.parentFile ?: throw IOException("The database file has no folder")

    private fun freeStamp(dir: File, name: String, nowMs: Long): String {
        val base = "$CORRUPT_MARK${nowMs.coerceAtLeast(0L)}"
        for (counter in 0..MAX_SUFFIX) {
            val stamp = if (counter == 0) base else "$base-$counter"
            val taken = (listOf("") + SIDE_SUFFIXES).any { File(dir, name + stamp + it).exists() }
            if (!taken) return stamp
        }
        throw IOException("No free name for the corrupt database")
    }

    private fun move(from: File, to: File) {
        if (!from.renameTo(to)) throw IOException("Could not move ${from.name} to ${to.name}")
    }

    companion object {
        /** The mark between the database name and the time stamp. */
        const val CORRUPT_MARK: String = ".corrupt-"

        /** The highest counter added to a stamp that is in use. */
        const val MAX_SUFFIX: Int = 99

        /** The side files of a SQLite database. */
        val SIDE_SUFFIXES: List<String> = listOf("-wal", "-shm", "-journal")
    }
}
