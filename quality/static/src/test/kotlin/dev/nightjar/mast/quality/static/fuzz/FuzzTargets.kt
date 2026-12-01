package dev.nightjar.mast.quality.static.fuzz

import java.io.File

/** Whether a listed fuzz target must exist in the bridge now. */
internal enum class TargetState {
    /** The target must exist. */
    REQUIRED,

    /** The parser has no target yet. The target must not exist, so that its line changes to required. */
    PLANNED,
}

/**
 * One line of `quality/fuzz-corpus/TARGETS.txt`.
 *
 * @property name The cargo-fuzz target name.
 * @property crate The bridge crate that holds the target, for example `nj-diag`.
 * @property state Whether the target must exist now.
 * @property parser What the target covers.
 * @property line The line number in the file, for messages.
 */
internal data class ListedTarget(
    val name: String,
    val crate: String,
    val state: TargetState,
    val parser: String,
    val line: Int,
)

/** A target that the bridge defines: a `[[bin]]` entry of `crates/<crate>/fuzz/Cargo.toml`. */
internal data class BridgeTarget(val name: String, val crate: String)

/** The target list and the problems found while reading it. */
internal data class TargetList(val targets: List<ListedTarget>, val problems: List<String>)

/**
 * Reads the fuzz target list, finds the targets that the bridge defines, compares the two, and
 * finds open reproducers. Pure functions on text and files, so the unit tests can use small
 * inputs.
 */
internal object FuzzTargets {

    /** The longest list file that is read, in bytes. */
    const val MAX_LIST_BYTES: Long = 64 * 1024

    /** The most files that the open-reproducer walk counts before it stops. */
    const val MAX_OPEN_FILES: Int = 1_000

    private val NAME = Regex("^[a-z][a-z0-9_]*$")
    private val CRATE = Regex("^nj-[a-z0-9-]+$")
    private val BIN_NAME = Regex("""^name\s*=\s*"([^"]+)"\s*(#.*)?$""")
    private val SECTION = Regex("""^\[\[?([^\]]+)\]\]?\s*(#.*)?$""")

    /**
     * Parses the list text. Blank lines and lines that start with `#` are skipped. Each other line
     * is `<target> <crate> <state> <parser>`. A bad line, an unknown state, an empty parser text
     * or a target listed two times is a problem. A bad line is left out of the result.
     */
    fun parseList(text: String): TargetList {
        val targets = mutableListOf<ListedTarget>()
        val problems = mutableListOf<String>()
        val seen = mutableMapOf<String, Int>()
        text.lineSequence().forEachIndexed { index, raw ->
            val lineNo = index + 1
            val line = raw.trim()
            if (line.isEmpty() || line.startsWith("#")) return@forEachIndexed
            val parts = line.split(Regex("\\s+"), limit = 4)
            if (parts.size < 4 || parts[3].isBlank()) {
                problems += "line $lineNo: expected <target> <crate> <state> <parser>"
                return@forEachIndexed
            }
            val (name, crate, stateText, parser) = parts
            val state = when (stateText) {
                "required" -> TargetState.REQUIRED
                "planned" -> TargetState.PLANNED
                else -> null
            }
            when {
                !NAME.matches(name) -> problems += "line $lineNo: \"$name\" is not a target name"
                !CRATE.matches(crate) -> problems += "line $lineNo: \"$crate\" is not a bridge crate name"
                state == null -> problems += "line $lineNo: state \"$stateText\" is not required or planned"
                name in seen -> problems += "line $lineNo: $name is already listed on line ${seen.getValue(name)}"
                else -> {
                    seen[name] = lineNo
                    targets += ListedTarget(name, crate, state, parser.trim(), lineNo)
                }
            }
        }
        return TargetList(targets, problems)
    }

    /**
     * The `[[bin]]` names of one fuzz `Cargo.toml`. These are the names that `cargo fuzz list`
     * prints. A `name` key outside a `[[bin]]` table (for example the package name) is ignored.
     */
    fun binNames(cargoToml: String): List<String> {
        val names = mutableListOf<String>()
        var inBin = false
        for (raw in cargoToml.lineSequence()) {
            val line = raw.trim()
            val section = SECTION.find(line)
            if (section != null && line.startsWith("[")) {
                inBin = line.startsWith("[[") && section.groupValues[1].trim() == "bin"
                continue
            }
            if (inBin) BIN_NAME.find(line)?.let { names += it.groupValues[1] }
        }
        return names
    }

    /** Every target in `bridge/crates/<crate>/fuzz/Cargo.toml`, sorted by crate and name. */
    fun bridgeTargets(bridge: File): List<BridgeTarget> =
        File(bridge, "crates").listFiles().orEmpty()
            .filter { it.isDirectory }
            .sortedBy { it.name }
            .flatMap { crateDir ->
                val manifest = File(crateDir, "fuzz/Cargo.toml")
                if (!manifest.isFile) {
                    emptyList()
                } else {
                    binNames(manifest.readText()).sorted().map { BridgeTarget(it, crateDir.name) }
                }
            }

    /**
     * The differences between the list and the bridge, one message for each:
     * - a required target that the bridge does not have (the message names it),
     * - a required target in a different crate than the list says,
     * - a planned target that the bridge has now,
     * - a bridge target that the list does not name,
     * - a target name that two crates define.
     */
    fun compare(listed: List<ListedTarget>, bridge: List<BridgeTarget>): List<String> {
        val problems = mutableListOf<String>()
        val byName = bridge.groupBy { it.name }
        byName.filterValues { it.size > 1 }.forEach { (name, defs) ->
            problems += "fuzz target $name is defined in more than one crate: ${defs.joinToString { it.crate }}"
        }
        for (target in listed) {
            val defs = byName[target.name].orEmpty()
            when (target.state) {
                TargetState.REQUIRED -> when {
                    defs.isEmpty() ->
                        problems += "missing fuzz target ${target.name} (${target.parser}) in ${target.crate}"
                    defs.none { it.crate == target.crate } ->
                        problems += "fuzz target ${target.name} is in ${defs.joinToString { it.crate }}, " +
                            "but TARGETS.txt line ${target.line} says ${target.crate}"
                }
                TargetState.PLANNED -> if (defs.isNotEmpty()) {
                    problems += "fuzz target ${target.name} exists now: change line ${target.line} of TARGETS.txt to required"
                }
            }
        }
        val listedNames = listed.map { it.name }.toSet()
        bridge.filter { it.name !in listedNames }.forEach {
            problems += "fuzz target ${it.name} in ${it.crate} has no line in TARGETS.txt"
        }
        return problems
    }

    /**
     * Files in `<corpusRoot>/<target>/open/`, as paths relative to [corpusRoot]. Hidden files (for
     * example `.gitkeep`) do not count. The walk stops after [MAX_OPEN_FILES] files and does not
     * follow symbolic links.
     */
    fun openReproducers(corpusRoot: File): List<String> {
        val found = mutableListOf<String>()
        val targets = corpusRoot.listFiles().orEmpty().filter { it.isDirectory }.sortedBy { it.name }
        for (target in targets) {
            val open = File(target, "open")
            if (!open.isDirectory) continue
            open.walkTopDown()
                .onEnter { it == open || (!it.name.startsWith(".") && !java.nio.file.Files.isSymbolicLink(it.toPath())) }
                .filter { it.isFile && !it.name.startsWith(".") }
                .take(MAX_OPEN_FILES - found.size)
                .forEach { file -> found += file.relativeTo(corpusRoot).invariantSeparatorsPath }
            if (found.size >= MAX_OPEN_FILES) break
        }
        return found.sorted()
    }
}
