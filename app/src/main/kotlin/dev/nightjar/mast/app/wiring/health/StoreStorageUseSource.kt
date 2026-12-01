package dev.nightjar.mast.app.wiring.health

import dev.nightjar.mast.core.api.security.NjLog
import dev.nightjar.mast.ui.health.vm.StorageUseSource
import java.io.File
import kotlin.coroutines.CoroutineContext
import kotlinx.coroutines.withContext

/**
 * The disk space that NightJar uses, for the cost rows of the Monitoring screen: the store database
 * with its side files, plus the encrypted modem log slices of the recorder.
 *
 * The value is null (not known) when neither can be seen. A folder that does not exist yet counts as
 * 0 bytes only when the database is seen; a failed read is never shown as 0.
 *
 * @param database the size of the store database, null when not known.
 * @param slicesFolder gives the folder of the recorder slices. It is called on [io], because the
 *   platform can touch the disk to find the folder.
 */
class StoreStorageUseSource(
    private val database: suspend () -> Long?,
    private val slicesFolder: () -> File,
    private val io: CoroutineContext,
) : StorageUseSource {
    override suspend fun bytes(): Long? {
        val db = database()
        val slices = withContext(io) { sliceBytes(slicesFolder()) }
        return when {
            db == null && slices == null -> null
            else -> saturatingSum(db ?: 0L, slices ?: 0L)
        }
    }

    private fun sliceBytes(folder: File): Long? = try {
        folder.listFiles()?.filter { it.isFile }?.fold(0L) { total, file -> saturatingSum(total, file.length()) }
    } catch (error: SecurityException) {
        NjLog.w(LOG_TAG, "The modem log slice folder read failed (${error.javaClass.simpleName}).", error)
        null
    }

    private fun saturatingSum(a: Long, b: Long): Long = if (b > Long.MAX_VALUE - a) Long.MAX_VALUE else a + b

    private companion object {
        const val LOG_TAG: String = "NightJarHealth"
    }
}
