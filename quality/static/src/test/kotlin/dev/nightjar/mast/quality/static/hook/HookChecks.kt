package dev.nightjar.mast.quality.static.hook

import dev.nightjar.mast.quality.static.hardban.SourceText
import java.io.File

/** One hook source file, with its path relative to the repository root and `/` separators. */
internal data class HookSource(val path: String, val text: String) {
    /** The code with comments replaced by spaces. String literals stay. */
    val code: String by lazy { SourceText.stripComments(text) }

    /** The package that the file declares, or an empty text. */
    val packageName: String by lazy { PACKAGE.find(code)?.groupValues?.get(1).orEmpty() }

    /** The imported names, in file order. */
    val imports: List<String> by lazy { IMPORT.findAll(code).map { it.groupValues[1] }.toList() }

    private companion object {
        val PACKAGE = Regex("""(?m)^[ \t]*package[ \t]+([\w.]+)""")
        val IMPORT = Regex("""(?m)^[ \t]*import[ \t]+(?:static[ \t]+)?([\w.]+(?:\.\*)?)""")
    }
}

/** One finding of a hook check. */
internal data class HookFinding(val path: String, val line: Int, val problem: String) {
    override fun toString(): String = "$path:$line: $problem"
}

/**
 * Static checks of the hook module.
 *
 * - Wrapper check: every Xposed callback class (a subclass of `XC_MethodHook` or
 *   `XC_MethodReplacement`) only forwards each callback to a `SafeHook` value, and only the
 *   Xposed backend installs hooks with `XposedBridge` or `XposedHelpers`. So every callback body
 *   runs inside the shared `safeHook` wrapper, which catches every error and lets the original
 *   method run.
 * - Payload check: the code that loads into the phone process (the `payload` and `plugins`
 *   packages, and every hook package that they import) uses only the Android platform, the Java
 *   and Kotlin standard libraries, the contract module, the DAL API constants and the two stub
 *   modules. No coroutines, no Hilt or Dagger, no Room. The app-side `host` package is exempt.
 */
internal object HookChecks {

    /** The hook packages that load into the phone process. */
    private val PAYLOAD_PACKAGES = listOf("dev.nightjar.mast.hook.payload", "dev.nightjar.mast.hook.plugins")

    /** The app-side package, which never loads into the phone process. */
    private const val HOST_PACKAGE = "dev.nightjar.mast.hook.host"

    private const val HOOK_PACKAGE = "dev.nightjar.mast.hook"

    /**
     * The name prefixes that phone-process code may use, with the reason for each. Anything else
     * fails, so a new library needs a reviewed entry here.
     */
    val ALLOWED_PREFIXES: Map<String, String> = linkedMapOf(
        "android." to "Android platform, present in the phone process",
        "com.android." to "Android platform and the hidden API stubs",
        "dalvik." to "Android runtime",
        "java." to "Java standard library",
        "javax." to "Java standard library (javax.inject is banned separately)",
        "kotlin." to "Kotlin standard library",
        "de.robv.android.xposed." to "the Xposed stubs (compile-only)",
        "nightjar.contract.v1." to "the contract module (generated messages)",
        "dev.nightjar.mast.contract." to "the contract module",
        "com.squareup.wire." to "the runtime of the contract messages",
        "okio." to "the runtime of the contract messages",
        "dev.nightjar.mast.dal.api." to "the DAL API constants",
        "$HOOK_PACKAGE." to "the hook module itself; its imported packages are checked too",
    )

    /** Namespaces that phone-process code must never use, also through a full name in code. */
    val BANNED_NAMESPACES: Map<String, String> = linkedMapOf(
        "kotlinx.coroutines" to "coroutines",
        "dagger" to "Hilt or Dagger",
        "javax.inject" to "dependency injection",
        "androidx.room" to "Room",
        "androidx.hilt" to "Hilt",
    )

    /** The files that may install Xposed hooks directly, with the reason. */
    val HOOK_INSTALLERS: Map<String, String> = linkedMapOf(
        "hook/src/main/kotlin/dev/nightjar/mast/hook/core/XposedBackend.kt" to
            "the Xposed backend: it installs only adapters that forward to SafeHook",
    )

    // A Kotlin supertype call (": XC_MethodHook()", ", XC_MethodHook()"), a Java "extends" or a
    // Java anonymous class ("new XC_MethodHook() {"). A parameter type such as
    // "XC_MethodHook.MethodHookParam" is not a match.
    private val CALLBACK_SUPERTYPE = Regex(
        """(?:[:,]|\bnew)\s*(?:de\.robv\.android\.xposed\.)?(XC_MethodHook|XC_MethodReplacement)\s*\(""" +
            """|\bextends\s+(?:de\.robv\.android\.xposed\.)?(XC_MethodHook|XC_MethodReplacement)\b""",
    )
    private val CALLBACK_OVERRIDE = Regex(
        """\b(?:override\s+)?(?:fun|(?:public|protected)\s+(?:final\s+)?(?:void|Object))\s+""" +
            """(beforeHookedMethod|afterHookedMethod|replaceHookedMethod)\s*\(""",
    )
    private val SAFE_HOOK_VALUE = Regex("""(\w+)\s*:\s*SafeHook\b|\bSafeHook\s+(\w+)\s*[,;)=]""")
    private val DIRECT_INSTALL = Regex("""\bXposed(?:Bridge|Helpers)\s*\.\s*(?:hook\w*|findAndHook\w*)\s*\(""")

    /** Reads the Kotlin and Java sources of the hook module (main source set only). */
    fun readHookSources(root: File): List<HookSource> {
        val main = File(root, "hook/src/main")
        require(main.isDirectory) { "The folder hook/src/main is missing under $root." }
        return main.walkTopDown()
            .filter { it.isFile && (it.extension == "kt" || it.extension == "java") }
            .map { HookSource(it.relativeTo(root).invariantSeparatorsPath, it.readText()) }
            .sortedBy { it.path }
            .toList()
    }

    /** Finds the repository root: the first folder at or above the working folder with settings.gradle.kts. */
    fun repositoryRoot(): File {
        var dir: File? = File(System.getProperty("user.dir")).absoluteFile
        while (dir != null) {
            if (File(dir, "settings.gradle.kts").isFile && File(dir, "hook").isDirectory) return dir
            dir = dir.parentFile
        }
        error("No repository root above ${System.getProperty("user.dir")}.")
    }

    // Wrapper check.

    /** Returns every Xposed callback body that does not only forward to SafeHook, and every direct install. */
    fun wrapperFindings(sources: List<HookSource>, installers: Set<String> = HOOK_INSTALLERS.keys): List<HookFinding> {
        val findings = mutableListOf<HookFinding>()
        for (source in sources) {
            val code = source.code
            for (match in CALLBACK_SUPERTYPE.findAll(code)) {
                val bodyStart = code.indexOf('{', match.range.last)
                if (bodyStart < 0) {
                    val line = lineOf(code, match.range.first)
                    findings += HookFinding(source.path, line, "callback class without a body")
                    continue
                }
                val bodyEnd = matchingBrace(code, bodyStart)
                // The SafeHook values: constructor parameters before the body, fields inside it.
                val classHeader = code.substring(headerStart(code, match.range.first), bodyStart)
                val classBody = code.substring(bodyStart + 1, bodyEnd)
                val safeHooks = safeHookNames(classHeader + "\n" + classBody)
                findings += callbackFindings(source.path, code, bodyStart + 1, classBody, safeHooks)
            }
            if (source.path !in installers) {
                for (match in DIRECT_INSTALL.findAll(code)) {
                    findings += HookFinding(
                        source.path,
                        lineOf(code, match.range.first),
                        "installs an Xposed hook directly; use HookSink.safeHook instead",
                    )
                }
            }
        }
        return findings
    }

    /** Returns the installer entries whose file no longer exists. */
    fun staleInstallers(sources: List<HookSource>, installers: Set<String> = HOOK_INSTALLERS.keys): List<String> {
        val paths = sources.map { it.path }.toSet()
        return installers.filter { it !in paths }
    }

    private fun callbackFindings(
        path: String,
        code: String,
        offset: Int,
        classBody: String,
        safeHooks: Set<String>,
    ): List<HookFinding> {
        val findings = mutableListOf<HookFinding>()
        for (override in CALLBACK_OVERRIDE.findAll(classBody)) {
            val line = lineOf(code, offset + override.range.first)
            val name = override.groupValues[1]
            val paramsEnd = matchingParen(classBody, override.range.last)
            val body = callbackBody(classBody, paramsEnd + 1)
            if (body == null) {
                findings += HookFinding(path, line, "$name has no body")
                continue
            }
            if (!forwardsToSafeHook(body, safeHooks)) {
                findings += HookFinding(path, line, "$name does not only forward to a SafeHook value")
            }
        }
        return findings
    }

    // Returns the body text of a function whose parameter list ends before [from]: the text in
    // braces, or the expression after "=". Null when neither follows.
    private fun callbackBody(text: String, from: Int): String? {
        var i = from
        // Skip a return type (": Unit", ": Any?") or a Java throws clause.
        while (i < text.length && text[i] != '{' && text[i] != '=' && text[i] != ';' && text[i] != '}') i++
        if (i >= text.length) return null
        return when (text[i]) {
            '{' -> text.substring(i + 1, matchingBrace(text, i))
            '=' -> {
                val end = text.indexOf('\n', i).let { if (it < 0) text.length else it }
                text.substring(i + 1, end)
            }
            else -> null
        }
    }

    // True when [body] is one call of before, after or replace on a SafeHook value, with nothing
    // else around it (an optional "return" is allowed).
    private fun forwardsToSafeHook(body: String, safeHooks: Set<String>): Boolean {
        val trimmed = body.trim().removePrefix("return").trim().removeSuffix(";").trim()
        for (name in safeHooks) {
            val call = Regex("""^(?:this\.)?${Regex.escape(name)}\s*\.\s*(?:before|after|replace)\s*\(""").find(trimmed)
                ?: continue
            val close = matchingParen(trimmed, call.range.last)
            if (close == trimmed.length - 1) return true
        }
        return false
    }

    private fun safeHookNames(text: String): Set<String> =
        SAFE_HOOK_VALUE.findAll(text).map { m -> m.groupValues[1].ifEmpty { m.groupValues[2] } }.toSet()

    // The start of the line that holds [at], so the constructor parameters of the class are in
    // the header. A header over several lines is found from the "class" keyword before [at].
    private fun headerStart(code: String, at: Int): Int {
        val classKeyword = code.lastIndexOf("class ", at)
        val objectKeyword = code.lastIndexOf("object", at)
        val start = maxOf(classKeyword, objectKeyword)
        return if (start < 0) code.lastIndexOf('\n', at).coerceAtLeast(0) else start
    }

    // Payload check.

    /** Returns the files that load into the phone process: the payload packages and every hook package they import. */
    fun payloadClosure(sources: List<HookSource>): List<HookSource> {
        val byPackage = sources.groupBy { it.packageName }
        val wanted = ArrayDeque<String>()
        val seen = mutableSetOf<String>()
        byPackage.keys.filter { pkg -> PAYLOAD_PACKAGES.any { pkg == it || pkg.startsWith("$it.") } }
            .forEach { wanted.addLast(it) }
        while (wanted.isNotEmpty()) {
            val pkg = wanted.removeFirst()
            if (!seen.add(pkg)) continue
            for (source in byPackage[pkg].orEmpty()) {
                for (import in source.imports) {
                    if (!import.startsWith("$HOOK_PACKAGE.")) continue
                    val target = packageOf(import, byPackage.keys) ?: continue
                    if (target == HOST_PACKAGE || target.startsWith("$HOST_PACKAGE.")) continue
                    if (target !in seen) wanted.addLast(target)
                }
            }
        }
        return seen.sorted().flatMap { byPackage[it].orEmpty() }
    }

    /** Returns every import or full name in [files] that phone-process code must not use. */
    fun payloadFindings(files: List<HookSource>): List<HookFinding> {
        val findings = mutableListOf<HookFinding>()
        for (source in files) {
            if (source.packageName == HOST_PACKAGE || source.packageName.startsWith("$HOST_PACKAGE.")) continue
            val code = source.code
            for (match in IMPORT_LINE.findAll(code)) {
                val name = match.groupValues[1]
                val line = lineOf(code, match.range.first)
                val banned = bannedNamespace(name)
                when {
                    banned != null -> findings += HookFinding(source.path, line, "imports $name ($banned)")
                    ALLOWED_PREFIXES.keys.none { name.startsWith(it) } ->
                        findings += HookFinding(source.path, line, "imports $name, which is not on the allowed list")
                }
            }
            val withoutImports = IMPORT_LINE.replace(code) { m -> " ".repeat(m.value.length) }
            for ((namespace, what) in BANNED_NAMESPACES) {
                val reference = Regex("""(?<![\w.])${Regex.escape(namespace)}\.\w""")
                for (match in reference.findAll(withoutImports)) {
                    findings += HookFinding(source.path, lineOf(code, match.range.first), "uses $namespace ($what)")
                }
            }
        }
        return findings
    }

    private val IMPORT_LINE = Regex("""(?m)^[ \t]*import[ \t]+(?:static[ \t]+)?([\w.]+(?:\.\*)?)""")

    private fun bannedNamespace(name: String): String? =
        BANNED_NAMESPACES.entries.firstOrNull { (ns, _) -> name == ns || name.startsWith("$ns.") }?.value

    // The longest known package that [import] starts with, or null for a name outside the
    // known packages (for example a generated AIDL class).
    private fun packageOf(import: String, packages: Set<String>): String? =
        packages.filter { import.startsWith("$it.") || import == it }.maxByOrNull { it.length }

    // Shared text helpers.

    internal fun lineOf(text: String, index: Int): Int {
        var line = 1
        for (k in 0 until index.coerceAtMost(text.length)) if (text[k] == '\n') line++
        return line
    }

    // Index of the brace that closes the one at [open], or the text end when it is not closed.
    private fun matchingBrace(text: String, open: Int): Int = matching(text, open, '{', '}')

    // Index of the parenthesis that closes the one at [open] (or the first one after it).
    private fun matchingParen(text: String, open: Int): Int {
        val start = text.indexOf('(', open).let { if (it < 0) return text.length - 1 else it }
        return matching(text, start, '(', ')')
    }

    // Strings are still in the code, so braces inside string literals are skipped.
    private fun matching(text: String, open: Int, openChar: Char, closeChar: Char): Int {
        var depth = 0
        var i = open
        while (i < text.length) {
            val c = text[i]
            when {
                c == '"' -> i = skipString(text, i)
                c == openChar -> depth++
                c == closeChar -> {
                    depth--
                    if (depth == 0) return i
                }
            }
            i++
        }
        return text.length - 1
    }

    // Returns the index of the closing quote of the string at [from].
    private fun skipString(text: String, from: Int): Int {
        var i = from + 1
        while (i < text.length && text[i] != '"' && text[i] != '\n') i += if (text[i] == '\\') 2 else 1
        return i.coerceAtMost(text.length - 1)
    }
}
