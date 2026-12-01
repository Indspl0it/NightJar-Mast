package dev.nightjar.mast.app.wiring.contextbus

import dev.nightjar.mast.context.state.ContextRecords
import dev.nightjar.mast.context.state.ContextSnapshot
import dev.nightjar.mast.context.state.ContextSnapshotStore
import dev.nightjar.mast.dal.api.plugin.SimSlot
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.util.concurrent.atomic.AtomicLong

/**
 * Keeps one context snapshot file for each SIM slot in [folder].
 *
 * The app gives a folder in device-protected storage, so the context can come back before the
 * first unlock after a restart. The snapshot never holds the home network, and the file format
 * has no field for it (see [ContextSnapshotCodec]).
 *
 * - A save writes a temporary file, syncs it to the disk and renames it over the old file, so a
 *   crash leaves the old file or the new file, never a part of one.
 * - A load reads at most [ContextSnapshotCodec.MAX_BYTES]. A missing, too large, damaged or
 *   unreadable file gives null: that SIM starts with an empty record.
 * - Neither call throws for a file error. Failed saves are counted in [failedSaves].
 *
 * @param folder the folder of the snapshot files. It is made on the first save.
 * @param ioDispatcher the dispatcher for file I/O.
 */
internal class FileContextSnapshotStore(
    private val folder: File,
    private val ioDispatcher: CoroutineDispatcher,
) : ContextSnapshotStore {

    private val mutex = Mutex()
    private val failed = AtomicLong()

    /** Saves that did not reach the disk. */
    val failedSaves: Long get() = failed.get()

    override suspend fun load(sim: SimSlot): ContextSnapshot? {
        val file = fileFor(sim) ?: return null
        return withContext(ioDispatcher) {
            mutex.withLock { read(file) }
        }?.takeIf { it.record.sim == sim }
    }

    override suspend fun save(snapshot: ContextSnapshot) {
        val file = fileFor(snapshot.record.sim) ?: return
        val bytes = try {
            ContextSnapshotCodec.encode(snapshot)
        } catch (_: Exception) {
            failed.incrementAndGet()
            return
        }
        if (bytes.size > ContextSnapshotCodec.MAX_BYTES) {
            failed.incrementAndGet()
            return
        }
        val written = withContext(ioDispatcher) {
            mutex.withLock { write(file, bytes) }
        }
        if (!written) failed.incrementAndGet()
    }

    private fun fileFor(sim: SimSlot): File? {
        if (sim.isDevice || sim.index >= ContextRecords.MAX_SLOTS) return null
        return File(folder, "$FILE_PREFIX${sim.index}$FILE_SUFFIX")
    }

    private fun read(file: File): ContextSnapshot? = try {
        if (!file.isFile || file.length() > ContextSnapshotCodec.MAX_BYTES) {
            null
        } else {
            val bytes = file.inputStream().use { input ->
                // One byte more than the cap shows a file that grew after the length check.
                val buffer = ByteArray(ContextSnapshotCodec.MAX_BYTES + 1)
                var total = 0
                while (total < buffer.size) {
                    val n = input.read(buffer, total, buffer.size - total)
                    if (n < 0) break
                    total += n
                }
                if (total > ContextSnapshotCodec.MAX_BYTES) null else buffer.copyOf(total)
            }
            bytes?.let(ContextSnapshotCodec::decode)
        }
    } catch (_: IOException) {
        null
    } catch (_: SecurityException) {
        null
    }

    private fun write(file: File, bytes: ByteArray): Boolean {
        val temp = File(folder, file.name + TEMP_SUFFIX)
        return try {
            if (!folder.isDirectory && !folder.mkdirs() && !folder.isDirectory) return false
            FileOutputStream(temp).use { out ->
                out.write(bytes)
                out.flush()
                out.fd.sync()
            }
            // Replaces the old file in one step. File.renameTo does not replace an existing file
            // on every file system, so a second save could fail.
            Files.move(temp.toPath(), file.toPath(), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
            true
        } catch (_: IOException) {
            temp.delete()
            false
        } catch (_: UnsupportedOperationException) {
            temp.delete()
            false
        } catch (_: SecurityException) {
            false
        }
    }

    private companion object {
        const val FILE_PREFIX = "sim"
        const val FILE_SUFFIX = ".ctx"
        const val TEMP_SUFFIX = ".tmp"
    }
}
