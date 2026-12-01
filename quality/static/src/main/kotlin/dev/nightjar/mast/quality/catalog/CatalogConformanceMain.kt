package dev.nightjar.mast.quality.catalog

import java.io.File
import java.io.IOException
import kotlin.system.exitProcess

/**
 * Finds every analyzer descriptor in a source tree and checks it with [CatalogConformance].
 *
 * A descriptor is a `.yaml` file directly inside a folder `src/<source set>/assets/analyzers/`.
 * Build output, Git data and hidden folders are skipped, and symbolic links are not followed.
 */
object CatalogConformanceScan {
    private val SKIPPED_DIRS = setOf("build", ".git", ".gradle", ".idea", "node_modules", "target")
    private const val MAX_FILES = 10_000
    private const val MAX_DEPTH = 32

    /** Descriptor files below [root], sorted by path. */
    fun descriptorFiles(root: File): List<File> {
        val found = mutableListOf<File>()
        walk(root, 0, found)
        return found.sortedBy { it.invariantSeparatorsPath }
    }

    private fun walk(dir: File, depth: Int, found: MutableList<File>) {
        if (depth > MAX_DEPTH || found.size >= MAX_FILES) return
        val children = dir.listFiles() ?: return
        for (child in children.sortedBy { it.name }) {
            if (java.nio.file.Files.isSymbolicLink(child.toPath())) continue
            if (child.isDirectory) {
                if (child.name !in SKIPPED_DIRS && !child.name.startsWith(".")) walk(child, depth + 1, found)
            } else if (isDescriptor(child) && found.size < MAX_FILES) {
                found += child
            }
        }
    }

    /** True for `<...>/src/<set>/assets/analyzers/<name>.yaml`. */
    fun isDescriptor(file: File): Boolean {
        if (file.extension != "yaml") return false
        val parts = file.invariantSeparatorsPath.split('/')
        val n = parts.size
        return n >= 5 && parts[n - 2] == "analyzers" && parts[n - 3] == "assets" && parts[n - 5] == "src"
    }

    /** All findings for the descriptors below [root] and the optional design-label files. */
    fun check(root: File, labelFiles: List<File>, checker: CatalogConformance): List<CatalogViolation> {
        val out = mutableListOf<CatalogViolation>()
        for (file in descriptorFiles(root)) {
            val name = file.relativeTo(root).invariantSeparatorsPath
            out += readOrNull(file)?.let { checker.checkDescriptor(name, it) }
                ?: listOf(CatalogViolation(name, 0, name, CatalogProblem.UNREADABLE, "cannot read the file"))
        }
        for (file in labelFiles) {
            out += readOrNull(file)?.let { checker.checkLabels(file.path, it) }
                ?: listOf(CatalogViolation(file.path, 0, file.path, CatalogProblem.UNREADABLE, "cannot read the file"))
        }
        return out
    }

    /** The file text, or null when it cannot be read or is far too large to be a descriptor. */
    private fun readOrNull(file: File): String? = try {
        if (file.length() > CatalogConformance.MAX_DESCRIPTOR_CHARS * 4L) null else file.readText(Charsets.UTF_8)
    } catch (e: IOException) {
        null
    } catch (e: SecurityException) {
        null
    }
}

/**
 * Command line: `CatalogConformanceMainKt <source root> [--labels <file>]...`.
 * Prints each finding and exits with 1 when there is one, 2 for bad arguments, 0 when clean.
 * It is meant to run from `nightjarStaticChecks`, so that a descriptor or label with an ID outside
 * the catalog fails the build.
 */
fun main(args: Array<String>) {
    val root = args.firstOrNull()?.let(::File)
    val labels = mutableListOf<File>()
    var index = 1
    while (index < args.size) {
        if (args[index] == "--labels" && index + 1 < args.size) {
            labels += File(args[index + 1])
            index += 2
        } else {
            System.err.println("Unknown argument: ${args[index]}")
            exitProcess(2)
        }
    }
    if (root == null || !root.isDirectory) {
        System.err.println("Usage: <source root> [--labels <file>]...")
        exitProcess(2)
    }
    val descriptors = CatalogConformanceScan.descriptorFiles(root)
    if (descriptors.isEmpty()) {
        // No descriptor found means the scan looked in the wrong place: never a pass.
        System.err.println("No analyzer descriptor found below ${root.path}.")
        exitProcess(2)
    }
    val findings = CatalogConformanceScan.check(root, labels, CatalogConformance.fromCatalog())
    findings.forEach { println(it) }
    if (findings.isNotEmpty()) {
        println("${findings.size} capability label problem(s) in ${descriptors.size} descriptors.")
        exitProcess(1)
    }
    println("OK: ${descriptors.size} descriptors use catalog IDs only.")
}
