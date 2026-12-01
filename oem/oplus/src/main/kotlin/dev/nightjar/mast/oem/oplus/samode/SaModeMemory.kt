package dev.nightjar.mast.oem.oplus.samode

import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException

/**
 * The 5G mode of each SIM slot before NightJar first changed it. A slot is in the memory while
 * NightJar enforces its mode, and leaves it when the recorded mode is back.
 */
interface SaModeMemoryStore {
    /** The recorded mode of each slot, or null when the memory cannot be read. */
    suspend fun load(): Map<Int, Int>?

    /** Stores [recorded]. False when it was not stored. */
    suspend fun save(recorded: Map<Int, Int>): Boolean
}

/** The text form of the memory: one `slot=mode` line per slot. */
object SaModeMemoryCodec {
    private val LINE = Regex("^([0-9])=([0-9]{1,2})$")

    fun encode(recorded: Map<Int, Int>): String =
        recorded.entries.sortedBy { it.key }.joinToString("") { "${it.key}=${it.value}\n" }

    /** The memory in [text], or null when a line is not valid. */
    fun decode(text: String): Map<Int, Int>? {
        val out = LinkedHashMap<Int, Int>()
        for (line in text.lineSequence().map { it.trim() }.filter { it.isNotEmpty() }) {
            val match = LINE.matchEntire(line) ?: return null
            out[match.groupValues[1].toInt()] = match.groupValues[2].toInt()
        }
        return out
    }
}

/** [SaModeMemoryStore] in one file, written to a temporary file and moved over the old one. */
class FileSaModeMemoryStore(
    private val file: File,
    private val io: CoroutineDispatcher,
) : SaModeMemoryStore {
    override suspend fun load(): Map<Int, Int>? = withContext(io) {
        try {
            if (!file.exists()) emptyMap() else SaModeMemoryCodec.decode(file.readText())
        } catch (e: IOException) {
            null
        } catch (e: SecurityException) {
            null
        }
    }

    override suspend fun save(recorded: Map<Int, Int>): Boolean = withContext(io) {
        try {
            file.parentFile?.mkdirs()
            val temp = File(file.parentFile, file.name + ".tmp")
            temp.writeText(SaModeMemoryCodec.encode(recorded))
            temp.renameTo(file) || run {
                file.delete()
                temp.renameTo(file)
            }
        } catch (e: IOException) {
            false
        } catch (e: SecurityException) {
            false
        }
    }
}
