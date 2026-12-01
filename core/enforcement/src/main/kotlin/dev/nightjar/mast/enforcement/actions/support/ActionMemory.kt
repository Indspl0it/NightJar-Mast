package dev.nightjar.mast.enforcement.actions.support

import dev.nightjar.mast.core.api.security.NjLog
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.withContext
import kotlinx.serialization.KSerializer
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.StandardCopyOption

/**
 * The small memory of one action: what it must know to undo its own change after a restart, for
 * example the value before its first change. The action writes it before it changes the phone.
 */
interface ActionMemoryStore<T : Any> {
    /** The stored state, [empty] when nothing is stored, or null when it cannot be read. */
    suspend fun load(): T?

    /** Stores [state]. True when it is on disk. */
    suspend fun save(state: T): Boolean
}

/**
 * [ActionMemoryStore] in one JSON file, written through a temporary file and an atomic move, so a
 * crash leaves the old or the new state and never half a file. A file that is too large or not
 * valid reads as not known (null). The action then treats the memory as empty and goes on with its
 * change: a change is never refused because the memory cannot be read.
 *
 * @param file the memory file.
 * @param serializer the serializer of the state.
 * @param empty the state when no file exists yet.
 * @param io the dispatcher of the file work.
 * @param tag the log tag.
 */
class JsonActionMemoryStore<T : Any>(
    private val file: File,
    private val serializer: KSerializer<T>,
    private val empty: T,
    private val io: CoroutineDispatcher,
    private val tag: String,
) : ActionMemoryStore<T> {
    override suspend fun load(): T? = withContext(io) {
        try {
            when {
                !file.exists() -> empty
                file.length() > MAX_FILE_BYTES -> null.also { NjLog.w(tag, "The memory file is too large.") }
                else -> JSON.decodeFromString(serializer, file.readText())
            }
        } catch (e: IOException) {
            NjLog.w(tag, "The memory file cannot be read.", e)
            null
        } catch (e: SerializationException) {
            NjLog.w(tag, "The memory file is not valid.", e)
            null
        } catch (e: IllegalArgumentException) {
            NjLog.w(tag, "The memory file is not valid.", e)
            null
        }
    }

    override suspend fun save(state: T): Boolean = withContext(io) {
        try {
            val text = JSON.encodeToString(serializer, state)
            if (text.length > MAX_FILE_BYTES) return@withContext false
            file.parentFile?.mkdirs()
            val temp = File(file.path + TEMP_SUFFIX)
            temp.writeText(text)
            // File.renameTo does not replace an existing file on every platform. Files.move does.
            try {
                Files.move(temp.toPath(), file.toPath(), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
                true
            } catch (e: IOException) {
                temp.delete()
                throw e
            }
        } catch (e: IOException) {
            NjLog.w(tag, "The memory file cannot be written.", e)
            false
        } catch (e: SecurityException) {
            NjLog.w(tag, "The memory file cannot be written.", e)
            false
        }
    }

    companion object {
        /** The largest memory file. A real one is far smaller. */
        const val MAX_FILE_BYTES: Long = 64 * 1024L

        /** The folder of the action memory files, under the no-backup folder of the app. */
        const val DIR: String = "actions"

        private const val TEMP_SUFFIX = ".tmp"
        private val JSON = Json { ignoreUnknownKeys = true }
    }
}

/** [ActionMemoryStore] in memory, for tests and for a phone where no file can be written. */
class InMemoryActionMemoryStore<T : Any>(initial: T) : ActionMemoryStore<T> {
    /** The stored state. Null makes [load] fail, as an unreadable file does. */
    @Volatile
    var state: T? = initial

    /** False makes [save] fail, as a full disk does. */
    @Volatile
    var writable: Boolean = true

    override suspend fun load(): T? = state

    override suspend fun save(state: T): Boolean {
        if (!writable) return false
        this.state = state
        return true
    }
}
