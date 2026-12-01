package dev.nightjar.mast.quality.static.transparency

import java.io.File
import java.util.concurrent.TimeUnit

/**
 * Read-only access to the merge base of the working tree through the git command line.
 *
 * The base branch comes from the environment variable [BASE_ENV] when it is set, otherwise from
 * the first of [DEFAULT_BASES] that exists and shares history with HEAD. The merge base is
 * `git merge-base HEAD <branch>`.
 * Only read commands run (`rev-parse`, `merge-base`, `cat-file`, `show`, `diff`), each with a
 * timeout. Every failure is an error with the git output: the check never passes because git
 * could not answer.
 */
internal class GitBase private constructor(private val root: File, val commit: String) {

    /** The text of [path] at the merge base, or null when the file did not exist there. */
    fun textAt(path: String): String? {
        val spec = "$commit:$path"
        if (run(root, "cat-file", "-e", spec, allowFailure = true) == null) return null
        return run(root, "show", spec) ?: error("git show $spec failed.")
    }

    /**
     * True when any file under [folder] differs between the merge base and the working tree.
     * Changes of only spaces, indents or blank lines (a formatter run) are not logic changes and
     * do not count.
     */
    fun changedUnder(folder: String): Boolean {
        val out = run(root, "diff", "--numstat", "--ignore-all-space", "--ignore-blank-lines", commit, "--", folder)
            ?: error("git diff $folder failed.")
        // Each line is "<added>\t<deleted>\t<path>"; a binary file shows "-". Some git versions
        // list a whitespace-only change as "0\t0", which is not a change.
        return out.lineSequence().any { line ->
            val counts = line.split('\t')
            counts.size >= 3 && !(counts[0] == "0" && counts[1] == "0")
        }
    }

    companion object {
        /** The environment variable that names the base branch. */
        const val BASE_ENV: String = "NIGHTJAR_TRANSPARENCY_BASE"

        /** The branches tried in order when [BASE_ENV] is not set. */
        val DEFAULT_BASES: List<String> = listOf("origin/main", "main", "dev-integration")

        private const val TIMEOUT_SECONDS = 60L
        private const val MAX_OUTPUT_BYTES = 8 * 1024 * 1024

        /** Opens the merge base of HEAD and the base branch in the repository at [root]. */
        fun open(root: File, env: Map<String, String> = System.getenv()): GitBase {
            val wanted = env[BASE_ENV]?.trim()?.takeIf { it.isNotEmpty() }
            val candidates = if (wanted != null) listOf(wanted) else DEFAULT_BASES
            // The first candidate that exists and shares history with HEAD. A branch with no common
            // ancestor (for example a separately rooted public branch) is skipped, not an error.
            val base = candidates.firstNotNullOfOrNull { ref ->
                val exists = run(root, "rev-parse", "--verify", "--quiet", "$ref^{commit}", allowFailure = true) != null
                if (exists) run(root, "merge-base", "HEAD", ref, allowFailure = true)?.trim() else null
            } ?: error(
                "No base branch with a common ancestor found (tried ${candidates.joinToString()}). " +
                    "Set $BASE_ENV to the branch that this change merges into.",
            )
            require(Regex("^[0-9a-f]{40,64}$").matches(base)) { "git merge-base gave \"$base\"." }
            return GitBase(root, base)
        }

        // Runs one git read command in [dir]. Returns stdout, or null on a non-zero exit when
        // [allowFailure] is true. Any other failure is an error that holds the git output.
        private fun run(dir: File, vararg args: String, allowFailure: Boolean = false): String? {
            val process = ProcessBuilder(listOf("git", "-c", "core.quotepath=off") + args)
                .directory(dir)
                .redirectErrorStream(false)
                .start()
            process.outputStream.close()
            val stdout = StringBuilder()
            var overflow = false
            val reader = Thread {
                process.inputStream.bufferedReader().use { input ->
                    val buffer = CharArray(8192)
                    while (true) {
                        val n = input.read(buffer)
                        if (n < 0) break
                        if (stdout.length + n <= MAX_OUTPUT_BYTES) stdout.appendRange(buffer, 0, n) else overflow = true
                    }
                }
            }
            val stderr = StringBuilder()
            val errReader = Thread {
                process.errorStream.bufferedReader().use { input ->
                    input.lineSequence().take(50).forEach { stderr.appendLine(it) }
                    input.readText()
                }
            }
            reader.start()
            errReader.start()
            if (!process.waitFor(TIMEOUT_SECONDS, TimeUnit.SECONDS)) {
                process.destroyForcibly()
                error("git ${args.joinToString(" ")} took more than $TIMEOUT_SECONDS s.")
            }
            reader.join(TimeUnit.SECONDS.toMillis(TIMEOUT_SECONDS))
            errReader.join(TimeUnit.SECONDS.toMillis(TIMEOUT_SECONDS))
            check(!overflow) { "git ${args.joinToString(" ")} gave too much output." }
            return when {
                process.exitValue() == 0 -> stdout.toString()
                allowFailure -> null
                else -> error("git ${args.joinToString(" ")} failed: ${stderr.toString().trim()}")
            }
        }
    }
}
