package dev.nightjar.mast.quality.static.structure

import java.io.File
import java.io.IOException
import java.nio.file.Files

/**
 * The files that the structural gates look at. Paths are relative to the repository root, use
 * `/` separators and are sorted. The real tree reads the disk. Tests use [MapTree] with seeded
 * files.
 */
internal interface SourceTree {
    /** Every file path, sorted. */
    val paths: List<String>

    /** The text of [path], or null when the file is missing, too large or cannot be read. */
    fun read(path: String): String?

    /** True when [path] is a file of this tree. */
    fun exists(path: String): Boolean
}

/** A tree of seeded files, for tests. */
internal class MapTree(private val files: Map<String, String>) : SourceTree {
    override val paths: List<String> = files.keys.sorted()

    override fun read(path: String): String? = files[path]

    override fun exists(path: String): Boolean = path in files
}

/**
 * The repository on disk. Build output, Git data, hidden folders and symbolic links are skipped.
 * The walk stops at [MAX_FILES] files and [MAX_DEPTH] folders deep. When it stops early,
 * [truncated] is true and the gates fail, so a cut walk never reads as a clean tree.
 */
internal class FileTree(private val root: File) : SourceTree {
    var truncated: Boolean = false
        private set

    override val paths: List<String> by lazy {
        val found = mutableListOf<String>()
        walk(root, "", 0, found)
        found.sorted()
    }

    private val pathSet: Set<String> by lazy { paths.toHashSet() }

    private fun walk(dir: File, prefix: String, depth: Int, found: MutableList<String>) {
        if (depth > MAX_DEPTH) {
            truncated = true
            return
        }
        val children = dir.listFiles() ?: return
        for (child in children.sortedBy { it.name }) {
            if (found.size >= MAX_FILES) {
                truncated = true
                return
            }
            if (Files.isSymbolicLink(child.toPath())) continue
            val path = prefix + child.name
            if (child.isDirectory) {
                if (child.name !in SKIPPED_DIRS && !child.name.startsWith(".")) {
                    walk(child, "$path/", depth + 1, found)
                }
            } else if (child.isFile) {
                found += path
            }
        }
    }

    override fun read(path: String): String? {
        if (path !in pathSet) return null
        val file = File(root, path)
        return try {
            if (file.length() > MAX_READ_BYTES) null else file.readText(Charsets.UTF_8)
        } catch (_: IOException) {
            null
        }
    }

    override fun exists(path: String): Boolean = path in pathSet

    companion object {
        val SKIPPED_DIRS: Set<String> = setOf("build", "node_modules", "target")
        const val MAX_FILES: Int = 300_000
        const val MAX_DEPTH: Int = 40
        const val MAX_READ_BYTES: Long = 4L * 1024 * 1024
    }
}

/** One gate finding. [message] names the missing or wrong file. */
internal data class StructureFinding(val path: String, val message: String) {
    override fun toString(): String = "$path: $message"
}

internal object Repository {
    /** The repository root: the first folder above the working folder with settings.gradle.kts and core/. */
    fun root(): File {
        var dir: File? = File(System.getProperty("user.dir")).absoluteFile
        while (dir != null) {
            if (File(dir, "settings.gradle.kts").isFile && File(dir, "core").isDirectory) return dir
            dir = dir.parentFile
        }
        error("No repository root above ${System.getProperty("user.dir")}.")
    }

    /** The module folder of [path]: the part before the first `/src/`, or null. */
    fun moduleOf(path: String): String? {
        val index = path.indexOf("/src/")
        return if (index > 0) path.substring(0, index) else null
    }
}
