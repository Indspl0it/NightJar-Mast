package dev.nightjar.mast.enforcement.mechanisms.nettype

import android.content.Context
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileNotFoundException
import java.io.FileOutputStream
import java.io.IOException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import javax.inject.Inject

/**
 * Keeps the [NetworkTypeState] across restarts. The baselines must survive a restart: Android
 * keeps the allowed network types after a reboot, so a lost baseline could never be restored.
 */
interface NetworkTypeStore {
    /** Reads the stored state. */
    suspend fun load(): StoreReading

    /** Stores [state] durably. Returns false when the state was not stored. */
    suspend fun save(state: NetworkTypeState): Boolean
}

/** The result of [NetworkTypeStore.load]. */
sealed interface StoreReading {
    /** The stored state. A store that holds nothing yet gives an empty state. */
    data class Loaded(val state: NetworkTypeState) : StoreReading

    /** The store cannot be read or holds invalid data. [reason] is a short text for logs. */
    data class Invalid(val reason: String) : StoreReading
}

/**
 * Stores the state in one text file in the no-backup folder of the app. A save writes a new file,
 * flushes it to the disk and then renames it over the old file, so a crash leaves the old or the
 * new state, never a half file. The folder is not part of a backup, because the masks belong to
 * this phone.
 */
class FileNetworkTypeStore internal constructor(
    private val file: File,
    private val io: CoroutineDispatcher,
) : NetworkTypeStore {
    @Inject
    constructor(@ApplicationContext context: Context) : this(File(context.noBackupFilesDir, FILE_NAME), Dispatchers.IO)

    override suspend fun load(): StoreReading = withContext(io) {
        try {
            val text = file.readText(Charsets.UTF_8)
            NetworkTypeStateCodec.decode(text)?.let { StoreReading.Loaded(it) }
                ?: StoreReading.Invalid("The stored network type state is not valid.")
        } catch (e: FileNotFoundException) {
            // No file yet, or only a temporary file that a crash left before the rename.
            if (file.exists()) {
                StoreReading.Invalid("The stored network type state cannot be read: ${e::class.java.simpleName}")
            } else {
                StoreReading.Loaded(NetworkTypeState())
            }
        } catch (e: IOException) {
            StoreReading.Invalid("The stored network type state cannot be read: ${e::class.java.simpleName}")
        } catch (e: SecurityException) {
            StoreReading.Invalid("The stored network type state cannot be read: ${e::class.java.simpleName}")
        }
    }

    override suspend fun save(state: NetworkTypeState): Boolean = withContext(io) {
        val temp = File(file.parentFile, file.name + TEMP_SUFFIX)
        try {
            file.parentFile?.mkdirs()
            FileOutputStream(temp).use { out ->
                out.write(NetworkTypeStateCodec.encode(state).toByteArray(Charsets.UTF_8))
                out.flush()
                out.fd.sync()
            }
            Files.move(
                temp.toPath(),
                file.toPath(),
                StandardCopyOption.ATOMIC_MOVE,
                StandardCopyOption.REPLACE_EXISTING,
            )
            true
        } catch (e: IOException) {
            false
        } catch (e: SecurityException) {
            false
        }
    }

    companion object {
        /** The name of the state file in the no-backup folder. */
        const val FILE_NAME: String = "network_type_controller.txt"
        private const val TEMP_SUFFIX: String = ".new"
    }
}
