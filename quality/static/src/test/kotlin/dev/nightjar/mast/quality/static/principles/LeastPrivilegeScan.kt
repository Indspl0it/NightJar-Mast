package dev.nightjar.mast.quality.static.principles

import dev.nightjar.mast.quality.static.structure.SourceTree
import dev.nightjar.mast.quality.static.structure.StructureFinding

/**
 * Least privilege.
 *
 * - [suFindings]: only the bridge launcher invokes `su`. A string literal that is the `su`
 *   command (`"su"`, `"/system/xbin/su"`, `"su -c ..."`, `"su 0 ..."`) in any other production
 *   Kotlin or Java file is a finding. Text such as `"su granted"` is not a command.
 * - [permissionFindings]: every permission that a source-set manifest requests (test manifests
 *   excepted) is on the allow-list `allowed-permissions.txt`. An allow-list entry that no
 *   manifest requests is reported too, so the list stays exact.
 */
internal object LeastPrivilegeScan {
    const val LAUNCHER_PATH: String = "bridge/src/main/kotlin/dev/nightjar/mast/bridge/launcher/BridgeLauncher.kt"
    const val ALLOW_LIST_RESOURCE: String = "/allowed-permissions.txt"

    /**
     * The instrumented lab-test module. It is test code (a com.android.test module that drives the
     * app) and runs only on the lab phone, where its modem restart test runs su to restart the modem.
     */
    const val LAB_TEST_MODULE: String = "quality/tests/"

    private val STRING_LITERAL = Regex(""""((?:[^"\\\n]|\\.)*)"""")
    private val SU_COMMAND = Regex("""^\s*(/[\w/]*/)?su(\s+(-\S*|0|root)(\s.*)?)?\s*$""")
    private val MANIFEST = Regex("""^(.+)/src/([^/]+)/AndroidManifest\.xml$""")
    private val TEST_SOURCE_SETS = setOf("test", "androidTest", "testFixtures", "testDebug", "testRelease")
    private val XML_COMMENT = Regex("""<!--.*?-->""", RegexOption.DOT_MATCHES_ALL)
    private val USES_PERMISSION = Regex("""<uses-permission(?:-sdk-23)?\b([^>]*)>""")
    private val NAME_ATTRIBUTE = Regex("""android:name\s*=\s*"([^"]+)"""")
    private val REMOVE_NODE = Regex("""tools:node\s*=\s*"remove"""")

    /** True when [literal] is the su command. */
    fun isSuCommand(literal: String): Boolean = SU_COMMAND.matches(literal)

    fun suFindings(tree: SourceTree): List<StructureFinding> {
        val out = mutableListOf<StructureFinding>()
        for (path in tree.paths) {
            if (!KotlinTypes.isMainSource(path) || path == LAUNCHER_PATH || path.startsWith("build-logic/")) continue
            if (path.startsWith(LAB_TEST_MODULE)) continue
            val code = KotlinTypes.code(tree, path) ?: continue
            if (!code.contains("su")) continue
            for (literal in STRING_LITERAL.findAll(code)) {
                if (isSuCommand(literal.groupValues[1])) {
                    out += StructureFinding(
                        "$path:${KotlinTypes.lineOf(code, literal.range.first)}",
                        "invokes su (\"${literal.groupValues[1]}\"). Only $LAUNCHER_PATH may run su",
                    )
                }
            }
        }
        return out
    }

    /** The permissions each non-test manifest requests, by manifest path. */
    fun requestedPermissions(tree: SourceTree): Map<String, Set<String>> {
        val out = sortedMapOf<String, Set<String>>()
        for (path in tree.paths) {
            val match = MANIFEST.matchEntire(path) ?: continue
            if (match.groupValues[2] in TEST_SOURCE_SETS) continue
            val text = tree.read(path)?.let { XML_COMMENT.replace(it, "") } ?: continue
            val names = USES_PERMISSION.findAll(text)
                .filterNot { REMOVE_NODE.containsMatchIn(it.groupValues[1]) }
                .mapNotNull { NAME_ATTRIBUTE.find(it.groupValues[1])?.groupValues?.get(1) }
                .toSortedSet()
            if (names.isNotEmpty()) out[path] = names
        }
        return out
    }

    /** Parses the allow-list: one permission per line, `#` starts a comment, blank lines skipped. */
    fun parseAllowList(text: String): Set<String> =
        text.lineSequence().map { it.substringBefore('#').trim() }.filter { it.isNotEmpty() }.toSet()

    fun loadAllowList(): Set<String> {
        val stream = LeastPrivilegeScan::class.java.getResourceAsStream(ALLOW_LIST_RESOURCE)
            ?: error("The allow-list $ALLOW_LIST_RESOURCE is not on the test classpath.")
        return stream.bufferedReader(Charsets.UTF_8).use { parseAllowList(it.readText()) }
    }

    fun permissionFindings(requested: Map<String, Set<String>>, allowed: Set<String>): List<StructureFinding> {
        val out = mutableListOf<StructureFinding>()
        for ((manifest, names) in requested) {
            for (name in names) {
                if (name !in allowed) {
                    out += StructureFinding(
                        manifest,
                        "requests $name, which is not in quality/static/src/test/resources$ALLOW_LIST_RESOURCE",
                    )
                }
            }
        }
        val used = requested.values.flatten().toSet()
        for (name in allowed.sorted()) {
            if (name !in used) {
                out += StructureFinding(
                    "quality/static/src/test/resources$ALLOW_LIST_RESOURCE",
                    "allows $name, but no manifest requests it. Remove the line",
                )
            }
        }
        return out
    }
}
