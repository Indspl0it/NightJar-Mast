package dev.nightjar.mast.research.plugins

import android.content.Context
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.onStart
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import dev.nightjar.mast.research.home.ResearchIo
import java.io.File
import java.io.IOException
import javax.inject.Inject
import javax.inject.Singleton

/** The origin that every local plug-in carries. */
const val LOCAL_PLUGIN_ORIGIN: String = "local_plugin"

/** The folder under the app files folder that holds the local plug-ins. */
const val PLUGIN_DIR: String = "analyzers-local"

/**
 * One stored plug-in file.
 *
 * @property id The analyzer ID, also the file name without `.yaml`.
 * @property yaml The file text as imported.
 * @property disabled True when the user turned the plug-in off.
 */
data class StoredPlugin(val id: String, val yaml: String, val disabled: Boolean)

/** The local plug-in files. */
interface PluginStore {
    /** Every stored plug-in, sorted by ID. Emits again after each change. */
    fun plugins(): Flow<List<StoredPlugin>>

    /** Writes [yaml] as plug-in [id], and turns it on. Replaces an older file with the same ID. */
    suspend fun put(id: String, yaml: String)

    /** Removes plug-in [id]. False when it was not stored. */
    suspend fun remove(id: String): Boolean

    /** Turns plug-in [id] off or on. */
    suspend fun setDisabled(id: String, disabled: Boolean)
}

/**
 * [PluginStore] in `filesDir/analyzers-local/`: one `<id>.yaml` per plug-in and a `disabled.list`
 * file with one disabled ID per line. Each write goes to a temporary file first, then replaces the
 * old file, so that a crash never leaves half a file. A file with a name that is not a plug-in ID
 * is ignored.
 */
class FilePluginStore internal constructor(
    private val dir: () -> File,
    private val io: CoroutineDispatcher,
) : PluginStore {
    private val state = MutableStateFlow<List<StoredPlugin>?>(null)
    private val lock = Mutex()

    override fun plugins(): Flow<List<StoredPlugin>> = state.filterNotNull().onStart { load() }

    override suspend fun put(id: String, yaml: String) {
        require(PLUGIN_ID.matches(id)) { "Not a plug-in ID" }
        lock.withLock {
            withContext(io) {
                val folder = folder()
                write(File(folder, "$id$EXT"), yaml)
                val disabled = readDisabled(folder) - id
                write(File(folder, DISABLED), disabled.sorted().joinToString("\n"))
            }
            state.value = withContext(io) { scan() }
        }
    }

    override suspend fun remove(id: String): Boolean {
        if (!PLUGIN_ID.matches(id)) return false
        return lock.withLock {
            val removed = withContext(io) {
                val folder = folder()
                val file = File(folder, "$id$EXT")
                val gone = file.exists() && file.delete()
                val disabled = readDisabled(folder)
                if (id in disabled) write(File(folder, DISABLED), (disabled - id).sorted().joinToString("\n"))
                gone
            }
            state.value = withContext(io) { scan() }
            removed
        }
    }

    override suspend fun setDisabled(id: String, disabled: Boolean) {
        if (!PLUGIN_ID.matches(id)) return
        lock.withLock {
            withContext(io) {
                val folder = folder()
                val now = readDisabled(folder)
                val next = if (disabled) now + id else now - id
                if (next != now) write(File(folder, DISABLED), next.sorted().joinToString("\n"))
            }
            state.value = withContext(io) { scan() }
        }
    }

    private suspend fun load() {
        if (state.value != null) return
        lock.withLock {
            if (state.value == null) state.value = withContext(io) { scan() }
        }
    }

    private fun folder(): File {
        val folder = dir()
        if (!folder.isDirectory && !folder.mkdirs()) throw IOException("Cannot create the plug-in folder")
        return folder
    }

    private fun scan(): List<StoredPlugin> {
        val folder = dir()
        if (!folder.isDirectory) return emptyList()
        val disabled = readDisabled(folder)
        return (folder.listFiles() ?: emptyArray())
            .filter { it.isFile && it.name.endsWith(EXT) && PLUGIN_ID.matches(it.name.removeSuffix(EXT)) }
            .filter { it.length() <= MAX_PLUGIN_CHARS * 4L }
            .mapNotNull { file ->
                val id = file.name.removeSuffix(EXT)
                runCatching { StoredPlugin(id, file.readText(), id in disabled) }.getOrNull()
            }
            .sortedBy { it.id }
    }

    private fun readDisabled(folder: File): Set<String> = runCatching {
        File(folder, DISABLED).takeIf { it.isFile }?.readLines()
            ?.map { it.trim() }?.filter { PLUGIN_ID.matches(it) }?.toSet()
    }.getOrNull().orEmpty()

    private fun write(target: File, text: String) {
        val temp = File(target.parentFile, target.name + ".tmp")
        temp.writeText(text)
        if (!temp.renameTo(target)) {
            // Some file systems do not replace on rename.
            target.delete()
            if (!temp.renameTo(target)) {
                temp.delete()
                throw IOException("Cannot write ${target.name}")
            }
        }
    }

    companion object {
        private const val EXT = ".yaml"
        private const val DISABLED = "disabled.list"

        /** The analyzer ID rule of the descriptor: lower snake case. */
        val PLUGIN_ID: Regex = Regex("^[a-z][a-z0-9_]{0,63}$")
    }
}

/** The app binding of [FilePluginStore]. */
@Singleton
class AppPluginStore @Inject constructor(
    @ApplicationContext context: Context,
    @ResearchIo io: CoroutineDispatcher,
) : PluginStore by FilePluginStore({ File(context.filesDir, PLUGIN_DIR) }, io)
