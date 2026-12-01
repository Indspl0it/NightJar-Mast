package dev.nightjar.mast.enforcement.actions.root_toggle

import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileNotFoundException
import java.io.FileOutputStream
import java.io.IOException
import java.nio.file.Files
import java.nio.file.StandardCopyOption

/**
 * What a toggle action enforces on one target, and the values that it found before its first change.
 *
 * @property config The enforced configuration: 0 for none, else its number (1 is the first).
 * @property held The value of each setting (by [dev.nightjar.mast.enforcement.mechanisms.rootbinder.RootToggle.code])
 *   before NightJar first changed it. Turning the action off puts back only these values.
 */
data class ToggleEntry(val config: Int, val held: Map<Int, Boolean>) {
    init {
        require(config in 0..MAX_CONFIG) { "Not a valid configuration: $config" }
    }

    companion object {
        /** The highest configuration number. */
        const val MAX_CONFIG: Int = 255

        /** Nothing enforced and nothing held. */
        val NONE: ToggleEntry = ToggleEntry(0, emptyMap())
    }
}

/** The memory of one toggle action: one entry per target key. */
data class ToggleMemory(val entries: Map<String, ToggleEntry> = emptyMap()) {
    /** The entry of [key], or [ToggleEntry.NONE]. */
    fun entry(key: String): ToggleEntry = entries[key] ?: ToggleEntry.NONE

    /** This memory with [entry] for [key]. An entry with nothing enforced and nothing held is removed. */
    fun with(key: String, entry: ToggleEntry): ToggleMemory =
        if (entry.config == 0 && entry.held.isEmpty()) copy(entries = entries - key) else copy(entries = entries + (key to entry))
}

/** The store of one toggle action's memory. */
interface ToggleMemoryStore {
    /** The memory, or null when it cannot be read or is not valid. A missing file is an empty memory. */
    suspend fun load(): ToggleMemory?

    /** Stores [memory]. False when it was not stored. */
    suspend fun save(memory: ToggleMemory): Boolean
}

/**
 * The text form of [ToggleMemory]: one line per entry, `key config code=0|1,code=0|1`. A key has
 * no space. It never throws.
 */
object ToggleMemoryCodec {
    private val KEY = Regex("[a-z0-9_@]{1,80}")
    private const val MAX_LINES = 64

    fun encode(memory: ToggleMemory): String = memory.entries.entries
        .sortedBy { it.key }
        .joinToString("") { (key, entry) ->
            val held = entry.held.entries.sortedBy { it.key }.joinToString(",") { "${it.key}=${if (it.value) 1 else 0}" }
            "$key ${entry.config} $held\n"
        }

    /** The memory of [text], or null when any line is not valid. */
    fun decode(text: String): ToggleMemory? {
        val lines = text.lines().filter { it.isNotBlank() }
        if (lines.size > MAX_LINES) return null
        val entries = LinkedHashMap<String, ToggleEntry>()
        for (line in lines) {
            val parts = line.split(' ')
            if (parts.size != 3 || !KEY.matches(parts[0])) return null
            val config = parts[1].toIntOrNull()?.takeIf { it in 0..ToggleEntry.MAX_CONFIG } ?: return null
            val held = LinkedHashMap<Int, Boolean>()
            if (parts[2].isNotEmpty()) {
                for (item in parts[2].split(',')) {
                    val code = item.substringBefore('=', "").toIntOrNull() ?: return null
                    held[code] = when (item.substringAfter('=', "")) {
                        "1" -> true
                        "0" -> false
                        else -> return null
                    }
                }
            }
            entries[parts[0]] = ToggleEntry(config, held)
        }
        return ToggleMemory(entries)
    }

    /** True when [key] can be stored. */
    fun isKey(key: String): Boolean = KEY.matches(key)
}

/** [ToggleMemoryStore] in one file, written to a temporary file and moved over the old one. */
class FileToggleMemoryStore(
    private val file: File,
    private val io: CoroutineDispatcher,
) : ToggleMemoryStore {
    override suspend fun load(): ToggleMemory? = withContext(io) {
        try {
            ToggleMemoryCodec.decode(file.readText(Charsets.UTF_8))
        } catch (e: FileNotFoundException) {
            if (file.exists()) null else ToggleMemory()
        } catch (e: IOException) {
            null
        } catch (e: SecurityException) {
            null
        }
    }

    override suspend fun save(memory: ToggleMemory): Boolean = withContext(io) {
        val temp = File(file.parentFile, file.name + ".tmp")
        try {
            file.parentFile?.mkdirs()
            FileOutputStream(temp).use { out ->
                out.write(ToggleMemoryCodec.encode(memory).toByteArray(Charsets.UTF_8))
                out.flush()
                out.fd.sync()
            }
            Files.move(temp.toPath(), file.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
            true
        } catch (e: IOException) {
            false
        } catch (e: SecurityException) {
            false
        }
    }
}
