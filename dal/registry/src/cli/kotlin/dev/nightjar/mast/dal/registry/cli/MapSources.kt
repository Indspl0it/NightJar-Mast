package dev.nightjar.mast.dal.registry.cli

import dev.nightjar.mast.dal.registry.lint.LintSource
import java.io.File
import java.io.IOException
import java.util.jar.JarFile

/** Where the F3 maps for the lint come from. */
object MapSources {
    /** The folder of the maps inside the jar and in the profiles assets. */
    const val FOLDER: String = "f3maps"

    /** The largest map file that is read: 1 MiB, the limit of the map loader. */
    const val MAX_MAP_BYTES: Long = 1024L * 1024L

    /** The most map files that are read. */
    const val MAX_MAPS: Int = 256

    /** The maps in [dir] (every `*.json` file, sorted by name), or the problem in words. */
    fun fromDir(dir: File): Result<List<LintSource>> {
        if (!dir.isDirectory) return Result.failure(IOException("The map folder does not exist: $dir"))
        val files = dir.listFiles { f -> f.isFile && f.name.endsWith(".json") }?.sortedBy { it.name }
            ?: return Result.failure(IOException("The map folder cannot be read: $dir"))
        if (files.size > MAX_MAPS) return Result.failure(IOException("The map folder has more than $MAX_MAPS files."))
        return runCatching {
            files.map { f ->
                if (f.length() > MAX_MAP_BYTES) throw IOException("The map ${f.name} is larger than 1 MiB.")
                LintSource("$FOLDER/${f.name}", f.readBytes())
            }
        }
    }

    /**
     * The maps packed with the CLI: the `f3maps/` entries of the jar that holds this class, or of
     * the class folder in a test run. Empty when there are none.
     */
    fun bundled(): Result<List<LintSource>> = runCatching {
        val location = MapSources::class.java.protectionDomain?.codeSource?.location
            ?: return@runCatching emptyList()
        val path = File(location.toURI())
        if (path.isDirectory) {
            val dir = File(path, FOLDER)
            return@runCatching if (dir.isDirectory) fromDir(dir).getOrThrow() else emptyList()
        }
        JarFile(path).use { jar ->
            jar.entries().asSequence()
                .filter { !it.isDirectory && it.name.startsWith("$FOLDER/") && it.name.endsWith(".json") }
                .filter { it.name.count { c -> c == '/' } == 1 }
                .sortedBy { it.name }
                .take(MAX_MAPS + 1)
                .toList()
                .also { if (it.size > MAX_MAPS) throw IOException("The jar has more than $MAX_MAPS maps.") }
                .map { entry ->
                    // The entry size can be unknown (-1), so the read itself is bounded.
                    val bytes = jar.getInputStream(entry).use { it.readNBytes(MAX_MAP_BYTES.toInt() + 1) }
                    if (bytes.size > MAX_MAP_BYTES) throw IOException("The map ${entry.name} is larger than 1 MiB.")
                    LintSource(entry.name, bytes)
                }
        }
    }
}
