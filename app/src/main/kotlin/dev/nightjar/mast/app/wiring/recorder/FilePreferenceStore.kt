package dev.nightjar.mast.app.wiring.recorder

import dev.nightjar.mast.core.api.service.platform.PrefKey
import dev.nightjar.mast.core.api.service.platform.PreferenceStore
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.onStart
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.util.Properties
import java.util.concurrent.atomic.AtomicLong

/**
 * The app settings, in one properties file.
 *
 * The app gives a file in device-protected storage, so the recorder and the guard can read their
 * settings before the first unlock. Settings hold no identifiers.
 *
 * - [get] emits the value of the key, or its default when the key is not set or its text does
 *   not decode, then each change. It reads the file once, on first use.
 * - [set] changes the value at once for every reader, then writes the whole file: a temporary
 *   file, synced and renamed over the old one. A failed write is counted in [failedWrites], and
 *   the next set writes everything again. A setting is thus never lost in memory, and a write
 *   failure never throws to the screen that changed it.
 * - A file larger than [MAX_FILE_BYTES], or one that cannot be read, reads as empty: every key
 *   has its default.
 * - At most [MAX_KEYS] keys, and values of at most [MAX_VALUE_CHARS] characters. A set over these
 *   limits is refused with [IllegalArgumentException]: the keys and values are fixed by the app.
 *
 * @param file the settings file. Its folder is made on the first write.
 * @param ioDispatcher the dispatcher for file I/O.
 */
class FilePreferenceStore(
    private val file: File,
    private val ioDispatcher: CoroutineDispatcher,
) : PreferenceStore {

    private val values = MutableStateFlow<Map<String, String>?>(null)
    private val mutex = Mutex()
    private val failed = AtomicLong()

    /** Writes that did not reach the disk. */
    val failedWrites: Long get() = failed.get()

    override fun <T> get(key: PrefKey<T>): Flow<T> = values
        .onStart { ensureLoaded() }
        .filterNotNull()
        .map { key.read(it[key.name]) }
        .distinctUntilChanged()

    override suspend fun <T> set(key: PrefKey<T>, value: T) {
        val text = key.codec.encode(value)
        require(text.length <= MAX_VALUE_CHARS) { "The value of ${key.name} is too long" }
        ensureLoaded()
        mutex.withLock {
            val current = values.value.orEmpty()
            require(key.name in current || current.size < MAX_KEYS) { "Too many settings" }
            val next = current + (key.name to text)
            values.value = next
            val written = withContext(ioDispatcher) { write(next) }
            if (!written) failed.incrementAndGet()
        }
    }

    private suspend fun ensureLoaded() {
        if (values.value != null) return
        mutex.withLock {
            if (values.value != null) return
            values.value = withContext(ioDispatcher) { read() }
        }
    }

    private fun read(): Map<String, String> = try {
        if (!file.isFile || file.length() > MAX_FILE_BYTES) {
            emptyMap()
        } else {
            val bytes = file.readBytes()
            if (bytes.size > MAX_FILE_BYTES) {
                emptyMap()
            } else {
                val properties = Properties()
                properties.load(ByteArrayInputStream(bytes))
                properties.stringPropertyNames()
                    .asSequence()
                    .filter { NAME.matches(it) }
                    .take(MAX_KEYS)
                    .mapNotNull { name ->
                        val text = properties.getProperty(name)
                        if (text == null || text.length > MAX_VALUE_CHARS) null else name to text
                    }
                    .toMap()
            }
        }
    } catch (_: IOException) {
        emptyMap()
    } catch (_: IllegalArgumentException) {
        // A malformed escape in the file.
        emptyMap()
    } catch (_: SecurityException) {
        emptyMap()
    }

    private fun write(map: Map<String, String>): Boolean {
        val folder = file.absoluteFile.parentFile ?: return false
        val temp = File(folder, file.name + TEMP_SUFFIX)
        return try {
            if (!folder.isDirectory && !folder.mkdirs() && !folder.isDirectory) return false
            val properties = Properties()
            for ((name, text) in map) properties.setProperty(name, text)
            val bytes = ByteArrayOutputStream().also { properties.store(it, null) }.toByteArray()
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

    companion object {
        const val MAX_KEYS: Int = 512
        const val MAX_VALUE_CHARS: Int = 4096
        const val MAX_FILE_BYTES: Long = 256L * 1024
        private const val TEMP_SUFFIX = ".tmp"

        /** The same rule as [PrefKey] names. Other names in the file are left out. */
        private val NAME = Regex("^[a-z][a-z0-9_.]{0,127}$")
    }
}
