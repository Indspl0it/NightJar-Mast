package dev.nightjar.mast.enforcement.actions.support

import android.content.Context
import java.io.File

/** The files of the action memories. */
object ActionFiles {
    private const val NO_BACKUP_DIR: String = "no_backup"

    /**
     * The memory file [name] in the action folder under the no-backup folder, so it never leaves the
     * phone in a backup. Only the path is built: `noBackupFilesDir` creates the folder on disk, and
     * the providers can run on the main thread. The store creates the folder at its first write, on
     * its I/O dispatcher.
     */
    fun file(context: Context, name: String): File =
        File(File(File(context.dataDir, NO_BACKUP_DIR), JsonActionMemoryStore.DIR), name)
}
