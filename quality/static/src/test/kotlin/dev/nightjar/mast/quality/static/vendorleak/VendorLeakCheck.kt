package dev.nightjar.mast.quality.static.vendorleak

import dev.nightjar.mast.quality.static.hardban.SourceText
import java.io.File

/** One source file, with its path relative to the repository root and `/` separators. */
internal data class LeakSource(val path: String, val text: String)

/** One allow-list entry: the vendor [word] may appear in files that match [pathPattern]. */
internal data class LeakAllowance(val pathPattern: String, val word: String, val reason: String, val line: Int) {
    private val pathRegex: Regex = globToRegex(pathPattern)

    /** True when this entry allows [word] in the file at [path]. */
    fun allows(path: String, word: String): Boolean = word == this.word && pathRegex.matches(path)

    private companion object {
        // "**/" matches zero or more folders, "**" any characters, "*" any characters except "/".
        fun globToRegex(glob: String): Regex {
            val out = StringBuilder("^")
            var i = 0
            while (i < glob.length) {
                when {
                    glob.startsWith("**/", i) -> {
                        out.append("(?:.*/)?")
                        i += 3
                    }
                    glob.startsWith("**", i) -> {
                        out.append(".*")
                        i += 2
                    }
                    glob[i] == '*' -> {
                        out.append("[^/]*")
                        i++
                    }
                    else -> {
                        out.append(Regex.escape(glob[i].toString()))
                        i++
                    }
                }
            }
            return Regex(out.append('$').toString())
        }
    }
}

/** One vendor word in vendor-neutral code. */
internal data class Leak(val path: String, val line: Int, val word: String, val token: String) {
    override fun toString(): String = "$path:$line: \"$token\" contains the vendor word \"$word\""
}

/** The result of one scan. */
internal data class LeakScan(val leaks: List<Leak>, val unusedAllowances: List<LeakAllowance>) {
    val clean: Boolean
        get() = leaks.isEmpty() && unusedAllowances.isEmpty()
}

/**
 * The vendor-leak check: no identifier or string literal in vendor-neutral code contains a vendor
 * word, unless the allow-list names the file and the word with a reason.
 *
 * Vendor-neutral code is the main sources of every `:core` module except `:core:api`, and of
 * every `:ui` module:
 * - Kotlin and Java files;
 * - asset files in YAML or JSON (analyzer descriptors, action and preset files);
 * - resource XML files in a `res/values*` folder (string and plurals values, and their names).
 *
 * Comments are not scanned: they may name a vendor to explain a rule. That is `//` and block
 * comments in code, `#` comments in YAML and `<!-- -->` comments in XML. Test sources are not
 * scanned: they may hold vendor fixtures.
 */
internal object VendorLeakCheck {

    /** The vendor words, as the check pattern gives them. */
    val VENDOR_WORDS: List<String> = listOf(
        "oplus", "oneplus", "cph2649", "qualcomm", "qcom", "sm8750", "snapdragon",
        "mpss", "qdb", "shannon", "mediatek", "exynos", "pixel",
    )

    /** The check pattern: every vendor word, any case, also inside a longer word. */
    val PATTERN: Regex = Regex("(?i)" + VENDOR_WORDS.joinToString("|") { Regex.escape(it) })

    /** The resource that holds the allow-list. */
    const val ALLOWLIST_RESOURCE: String = "/vendor-leak-allowlist.txt"

    // An identifier, or a string literal (with escapes, on one line).
    private val TOKEN = Regex(""""(?:\\.|[^"\\\n])*"|[A-Za-z_][A-Za-z0-9_]*""")

    private val SKIPPED_FOLDERS = setOf("build", ".gradle", "test", "androidTest", "testFixtures", "screenshotTest")

    /** Scans [sources] with [allowances] and returns every leak, in path and line order. */
    fun scan(sources: List<LeakSource>, allowances: List<LeakAllowance>): LeakScan {
        val leaks = mutableListOf<Leak>()
        val used = mutableSetOf<LeakAllowance>()
        for (source in sources.sortedBy { it.path }) {
            val code = scannedText(source)
            var line = 1
            var lineStart = 0
            for (token in TOKEN.findAll(code)) {
                while (lineStart < token.range.first) {
                    if (code[lineStart] == '\n') line++
                    lineStart++
                }
                for (match in PATTERN.findAll(token.value)) {
                    val word = match.value.lowercase()
                    val allowance = allowances.firstOrNull { it.allows(source.path, word) }
                    if (allowance != null) {
                        used += allowance
                    } else {
                        leaks += Leak(source.path, line, word, token.value)
                    }
                }
            }
        }
        return LeakScan(leaks, allowances.filter { it !in used })
    }

    /**
     * Parses the allow-list text. Every entry needs a path pattern, a vendor word of the check
     * and a reason. A bad line fails with its line number.
     */
    fun parseAllowList(text: String): List<LeakAllowance> {
        val entries = mutableListOf<LeakAllowance>()
        for ((index, raw) in text.lines().withIndex()) {
            val line = raw.trim()
            if (line.isEmpty() || line.startsWith("#")) continue
            val parts = line.split("|", limit = 3).map { it.trim() }
            require(parts.size == 3) { "Allow-list line ${index + 1}: use <path pattern> | <vendor word> | <reason>." }
            val (path, word, reason) = parts
            require(path.isNotEmpty()) { "Allow-list line ${index + 1}: the path pattern is empty." }
            require(word in VENDOR_WORDS) {
                "Allow-list line ${index + 1}: \"$word\" is not a vendor word of the check."
            }
            require(reason.isNotEmpty()) { "Allow-list line ${index + 1}: the reason is empty." }
            entries += LeakAllowance(path, word, reason, index + 1)
        }
        return entries
    }

    /** Reads the allow-list resource. */
    fun loadAllowList(): List<LeakAllowance> {
        val stream = VendorLeakCheck::class.java.getResourceAsStream(ALLOWLIST_RESOURCE)
            ?: error("The resource $ALLOWLIST_RESOURCE is missing.")
        return parseAllowList(stream.bufferedReader().use { it.readText() })
    }

    /**
     * The text of [source] without its comments, by file type. Each comment becomes spaces with
     * its line breaks kept, so line numbers stay right.
     */
    fun scannedText(source: LeakSource): String = when (source.path.substringAfterLast('.').lowercase()) {
        "yaml", "yml" -> withoutYamlComments(source.text)
        "xml" -> withoutXmlComments(source.text)
        "json" -> source.text
        else -> SourceText.stripComments(source.text)
    }

    // A YAML comment starts with "#" at the line start or after a space, outside quotes.
    // A doubled single quote inside a single-quoted text is an escape and keeps the quote open.
    internal fun withoutYamlComments(text: String): String = text.lines().joinToString("\n") { line ->
        var single = false
        var double = false
        var cut = line.length
        var i = 0
        while (i < line.length) {
            val c = line[i]
            when {
                double && c == '\\' -> i++
                !single && c == '"' -> double = !double
                !double && c == '\'' -> single = !single
                !single && !double && c == '#' && (i == 0 || line[i - 1].isWhitespace()) -> {
                    cut = i
                    break
                }
            }
            i++
        }
        line.substring(0, cut)
    }

    private val XML_COMMENT = Regex("""<!--[\s\S]*?-->""")

    internal fun withoutXmlComments(text: String): String =
        XML_COMMENT.replace(text) { match -> match.value.replace(Regex("[^\n]"), " ") }

    private val ASSET_EXTENSIONS = setOf("yaml", "yml", "json")

    // True when the file at [rel] (relative, `/` separators) is a scanned main source.
    private fun isScanned(rel: String, extension: String): Boolean {
        val parts = rel.split('/')
        val main = parts.indexOf("main")
        if (main < 1 || parts[main - 1] != "src") return false
        val area = parts.getOrNull(main + 1) ?: return false
        return when {
            extension == "kt" || extension == "java" -> true
            area == "assets" -> extension in ASSET_EXTENSIONS
            area == "res" -> extension == "xml" && parts.getOrNull(main + 2)?.startsWith("values") == true
            else -> false
        }
    }

    /** Reads the main sources of the vendor-neutral modules: code, YAML and JSON assets, value resources. */
    fun readSources(root: File): List<LeakSource> {
        val sources = mutableListOf<LeakSource>()
        for (top in listOf("core", "ui")) {
            val dir = File(root, top)
            require(dir.isDirectory) { "The folder $top is missing under $root." }
            dir.walkTopDown()
                .onEnter { folder ->
                    val rel = folder.relativeTo(root).invariantSeparatorsPath
                    folder.name !in SKIPPED_FOLDERS && rel != "core/api" && !rel.startsWith("core/api/")
                }
                .filter { it.isFile && isScanned(it.relativeTo(root).invariantSeparatorsPath, it.extension.lowercase()) }
                .forEach { sources += LeakSource(it.relativeTo(root).invariantSeparatorsPath, it.readText()) }
        }
        return sources
    }

    /** Finds the repository root: the first folder at or above the working folder with settings.gradle.kts. */
    fun repositoryRoot(): File {
        var dir: File? = File(System.getProperty("user.dir")).absoluteFile
        while (dir != null) {
            if (File(dir, "settings.gradle.kts").isFile && File(dir, "core").isDirectory) return dir
            dir = dir.parentFile
        }
        error("No repository root above ${System.getProperty("user.dir")}.")
    }
}
