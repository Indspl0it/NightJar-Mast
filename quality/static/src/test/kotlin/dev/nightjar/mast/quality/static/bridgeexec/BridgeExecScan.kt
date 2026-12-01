package dev.nightjar.mast.quality.static.bridgeexec

/** One finding of the bridge no-exec check. [path] is relative to the bridge directory. */
internal data class ExecFinding(val path: String, val line: Int, val what: String) {
    override fun toString(): String = "$path:$line: $what"
}

/**
 * The rules that keep process execution inside the typed command runner crate.
 *
 * Process start-up (`std::process::Command`, `libc` exec, system, fork and spawn calls, their
 * `nix` and raw syscall forms) may appear only under [EXEC_CRATE]. The clippy configuration must
 * ban each of them, and only the runner crate may switch the ban off for exec use.
 */
internal object BridgeExecScan {

    /** The only crate that may start processes, relative to the bridge directory. */
    const val EXEC_CRATE = "crates/nj-exec/"

    /** Paths that `bridge/clippy.toml` must list under `disallowed-methods`. */
    val REQUIRED_DISALLOWED_METHODS: List<String> = listOf(
        "std::process::Command::new",
        "libc::execv",
        "libc::execve",
        "libc::execvp",
        "libc::execvpe",
        "libc::execl",
        "libc::execle",
        "libc::execlp",
        "libc::fexecve",
        "libc::system",
        "libc::fork",
        "libc::vfork",
        "libc::posix_spawn",
        "libc::posix_spawnp",
    )

    /**
     * Places outside [EXEC_CRATE] that switch off `clippy::disallowed_methods` for a reason other
     * than process start-up. The text scan still bans every exec form in them, so the allow
     * cannot open a way to run a command. A new allow outside this list fails the check, so a
     * reviewer sees it.
     */
    val NON_EXEC_ALLOWS: Map<String, String> = mapOf(
        "crates/nj-proto/src/lib.rs" to "generated protobuf code is not linted",
        "crates/nj-qmi/tests/writer_key.rs" to "the test checks the QMI writer key claim rule",
        "crates/nj-writer/src/gate/key.rs" to "the guarded writer claims the QMI writer key (banned elsewhere), not an exec call",
    )

    private const val EXEC_NAMES = "exec[a-z]*|fexecve|system|fork|vfork|posix_spawnp?"

    private val CODE_PATTERNS: List<Pair<Regex, String>> = listOf(
        Regex("""\bprocess\s*::\s*Command\b""") to "std::process::Command",
        Regex("""\bprocess\s*::\s*\{[^}]*\bCommand\b""") to "std::process::Command import",
        Regex("""\bCommand\s*::\s*new\b""") to "Command::new",
        Regex("""\blibc\s*::\s*($EXEC_NAMES)\b""") to "libc exec, system or fork call",
        Regex("""\blibc\s*::\s*\{[^}]*\b($EXEC_NAMES)\b""") to "libc exec, system or fork import",
        Regex("""\blibc\s*::\s*\*""") to "glob import of libc (hides exec calls)",
        Regex("""\bnix\s*::\s*unistd\s*::\s*($EXEC_NAMES)\b""") to "nix exec or fork call",
        Regex("""\bnix\s*::\s*unistd\s*::\s*\{[^}]*\b($EXEC_NAMES)\b""") to "nix exec or fork import",
        Regex("""\bnix\s*::\s*unistd\s*::\s*\*""") to "glob import of nix::unistd (hides exec calls)",
        Regex("""\bSYS_(execve|execveat|fork|vfork)\b""") to "raw exec or fork syscall",
    )

    private val ALLOW_DISALLOWED_METHODS =
        Regex("""#\s*!?\s*\[\s*(allow|expect)\s*\([^\]]*\bclippy\s*::\s*disallowed_methods\b""")

    private val CRATE_LEVEL_ALLOW =
        Regex("""#\s*!\s*\[\s*(allow|expect)\s*\([^\]]*\bclippy\s*::\s*disallowed_methods\b""")

    /** True when [path] (relative to the bridge directory) is inside the runner crate. */
    fun inExecCrate(path: String): Boolean = normalise(path).startsWith(EXEC_CRATE)

    /** Exec uses in one Rust file. Files inside the runner crate have none by definition. */
    fun execUses(path: String, source: String): List<ExecFinding> {
        if (inExecCrate(path)) return emptyList()
        val code = RustSource.codeOnly(source)
        return CODE_PATTERNS.flatMap { (pattern, what) ->
            pattern.findAll(code).map { ExecFinding(normalise(path), RustSource.lineOf(code, it.range.first), what) }
                .toList()
        }.distinctBy { it.path to it.line }.sortedBy { it.line }
    }

    /**
     * Allows of `clippy::disallowed_methods` that break the scope rule: any allow outside the
     * runner crate that is not in [NON_EXEC_ALLOWS], and any crate-wide (`#![allow]`) allow inside
     * the runner crate, because the ban must be switched off one fixed command at a time.
     */
    fun badAllows(path: String, source: String): List<ExecFinding> {
        val rel = normalise(path)
        val code = RustSource.codeOnly(source)
        return if (inExecCrate(rel)) {
            CRATE_LEVEL_ALLOW.findAll(code).map {
                ExecFinding(rel, RustSource.lineOf(code, it.range.first), "crate-wide allow of disallowed_methods")
            }.toList()
        } else if (rel in NON_EXEC_ALLOWS) {
            emptyList()
        } else {
            ALLOW_DISALLOWED_METHODS.findAll(code).map {
                ExecFinding(rel, RustSource.lineOf(code, it.range.first), "allow of disallowed_methods outside nj-exec")
            }.toList()
        }
    }

    /** Required paths that the clippy configuration does not ban. */
    fun missingClippyBans(clippyToml: String): List<String> {
        val listed = disallowedMethodPaths(clippyToml).toSet()
        return REQUIRED_DISALLOWED_METHODS.filterNot { it in listed }
    }

    /**
     * The `path` values of the `disallowed-methods` array in a clippy TOML file. Lines that are
     * comments are skipped. Returns an empty list when the array is absent or not closed.
     */
    fun disallowedMethodPaths(clippyToml: String): List<String> {
        val text = clippyToml.lines().joinToString("\n") { stripTomlComment(it) }
        val start = Regex("""(?m)^\s*disallowed-methods\s*=\s*\[""").find(text) ?: return emptyList()
        val end = closingBracket(text, start.range.last) ?: return emptyList()
        val body = text.substring(start.range.last + 1, end)
        return Regex("""\bpath\s*=\s*"([^"]+)"""").findAll(body).map { it.groupValues[1] }.toList()
    }

    /** One TOML line without its comment. A `#` inside a basic string is kept. */
    fun stripTomlComment(line: String): String {
        var inString = false
        var i = 0
        while (i < line.length) {
            val c = line[i]
            when {
                inString && c == '\\' -> i++
                c == '"' -> inString = !inString
                !inString && c == '#' -> return line.substring(0, i).trimEnd()
            }
            i++
        }
        return line.trimEnd()
    }

    /**
     * True when the workspace manifest denies `disallowed_methods` in `[workspace.lints.clippy]`.
     * A "warn" level does not count: CI must fail, not print.
     */
    fun workspaceDeniesDisallowedMethods(cargoToml: String): Boolean {
        val section = tomlSection(cargoToml, "workspace.lints.clippy") ?: return false
        return Regex("""(?m)^\s*disallowed_methods\s*=\s*"(deny|forbid)"""").containsMatchIn(section)
    }

    /** True when a crate manifest takes the workspace lints (`[lints]` with `workspace = true`). */
    fun crateInheritsWorkspaceLints(cargoToml: String): Boolean {
        val section = tomlSection(cargoToml, "lints") ?: return false
        return Regex("""(?m)^\s*workspace\s*=\s*true\s*$""").containsMatchIn(section)
    }

    private fun tomlSection(toml: String, name: String): String? {
        val lines = toml.lines().map { stripTomlComment(it) }
        val header = "[$name]"
        val from = lines.indexOfFirst { it.trim() == header }
        if (from < 0) return null
        val rest = lines.drop(from + 1)
        val to = rest.indexOfFirst { it.trimStart().startsWith("[") }
        return (if (to < 0) rest else rest.take(to)).joinToString("\n")
    }

    private fun closingBracket(text: String, open: Int): Int? {
        var depth = 0
        var inString = false
        var i = open
        while (i < text.length) {
            val c = text[i]
            when {
                inString && c == '\\' -> i++
                c == '"' -> inString = !inString
                inString -> Unit
                c == '[' -> depth++
                c == ']' -> {
                    depth--
                    if (depth == 0) return i
                }
            }
            i++
        }
        return null
    }

    private fun normalise(path: String): String = path.replace('\\', '/').removePrefix("./")
}
