package dev.nightjar.mast.app.wiring.bringup

import dev.nightjar.mast.backend.aosp.carrier.CarrierConfigBaseline
import dev.nightjar.mast.backend.aosp.carrier.CarrierConfigBaselineStore
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.StandardCopyOption

/**
 * Keeps the carrier config baselines of the framework backend in one private text file, so that
 * the first carrier config change after an app start is compared too. The file holds only the
 * privacy-safe text of each key (flags, numbers and short hashes), never a raw text value, and
 * lives in the no-backup folder: it belongs to this install.
 *
 * One line per key: `slot|carrier|key|value`, an empty carrier when it was not known. [load] skips
 * a line it cannot read, keeps the carrier of the first line of each slot, and reads at most
 * [MAX_LINES] lines and [MAX_SLOTS] slots. The collector checks every key and value again. [save]
 * writes a temporary file and then renames it, so a crash never leaves a half-written file.
 */
class FileCarrierConfigBaselineStore(private val file: File) : CarrierConfigBaselineStore {
    override fun load(): Map<Int, CarrierConfigBaseline> {
        if (!file.isFile) return emptyMap()
        val carriers = LinkedHashMap<Int, Int?>()
        val values = LinkedHashMap<Int, LinkedHashMap<String, String>>()
        file.bufferedReader().useLines { lines ->
            for (line in lines.take(MAX_LINES)) {
                val parts = line.split('|')
                if (parts.size != FIELDS) continue
                val slot = parts[0].toIntOrNull()?.takeIf { it in 0 until MAX_SLOTS } ?: continue
                val carrier = if (parts[1].isEmpty()) null else parts[1].toIntOrNull() ?: continue
                val key = parts[2]
                if (key.isEmpty() || key.length > MAX_TEXT_CHARS || parts[3].length > MAX_TEXT_CHARS) continue
                if (slot !in carriers) carriers[slot] = carrier
                values.getOrPut(slot) { LinkedHashMap() }[key] = parts[3]
            }
        }
        return values.mapValues { (slot, map) -> CarrierConfigBaseline(carriers[slot], map) }
    }

    override fun save(baselines: Map<Int, CarrierConfigBaseline>) {
        val text = StringBuilder()
        for ((slot, baseline) in baselines.entries.filter { it.key in 0 until MAX_SLOTS }.sortedBy { it.key }) {
            val carrier = baseline.carrierId?.toString().orEmpty()
            for ((key, value) in baseline.values) {
                // A key or value with a separator or a line break cannot be read back, so it is left out.
                if (SEPARATORS.any { it in key || it in value }) continue
                text.append(slot).append('|').append(carrier).append('|').append(key).append('|').append(value).append('\n')
            }
        }
        val parent = file.parentFile
        if (parent != null && !parent.isDirectory && !parent.mkdirs()) throw IOException("cannot create folder")
        val temp = File(file.path + ".tmp")
        temp.writeText(text.toString())
        try {
            Files.move(temp.toPath(), file.toPath(), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
        } catch (e: IOException) {
            temp.delete()
            throw e
        }
    }

    companion object {
        const val FILE_NAME: String = "carrier_config_baselines.txt"
        const val MAX_SLOTS: Int = 4
        const val MAX_LINES: Int = MAX_SLOTS * 2_048
        private const val FIELDS = 4
        private const val MAX_TEXT_CHARS = 128
        private val SEPARATORS = listOf('|', '\n', '\r')
    }
}
