package dev.nightjar.mast.quality.static.arc

import dev.nightjar.mast.quality.static.hardban.SourceText
import dev.nightjar.mast.quality.static.structure.SourceTree
import dev.nightjar.mast.quality.static.structure.StructureFinding

/**
 * The recorder has no network: no network API reference on its class path.
 *
 * The class path is `:core:recorder` and the project modules it depends on, followed through
 * their build files (`project(":x")` in any configuration except test ones). The scan fails when:
 * - a build file in that closure adds a network library or the downloader module, or
 * - production code in that closure names a network API (sockets, URL connections, HTTP clients).
 *
 * `java.net.URI` only parses text and is not a network API. The dex scan of the release APK, which
 * checks that every network call comes from the downloader, covers the packed classes.
 */
internal object RecorderNetworkScan {
    const val RECORDER: String = ":core:recorder"
    private val PROJECT_DEPENDENCY = Regex("""(\w+)\s*\(\s*project\(\s*"(:[\w:-]+)"\s*\)""")
    private val QUALIFIED_NAME = Regex("""(?<![\w.])(java|javax|android|okhttp3|io|retrofit2|org|com)\.[\w.]+""")
    private val TEST_CONFIGURATIONS = Regex("""^(test|androidTest|testFixtures|kspTest|debugTest|releaseTest)""")
    private val NETWORK_LIBRARY = Regex(
        """okhttp|ktor|retrofit|cronet|volley|httpclient|httpcore|:net:downloader|net\.downloader""",
        RegexOption.IGNORE_CASE,
    )

    /** Fully named network APIs and package prefixes (ending with a dot). */
    val NETWORK_APIS: List<String> = listOf(
        "java.net.Socket", "java.net.ServerSocket", "java.net.DatagramSocket", "java.net.MulticastSocket",
        "java.net.URL", "java.net.URLConnection", "java.net.HttpURLConnection", "java.net.InetAddress",
        "java.net.InetSocketAddress", "java.net.Proxy", "java.net.http.",
        "java.nio.channels.SocketChannel", "java.nio.channels.ServerSocketChannel", "java.nio.channels.DatagramChannel",
        "javax.net.", "android.net.http.", "android.webkit.WebView",
        "okhttp3.", "io.ktor.", "retrofit2.", "org.chromium.net.", "com.android.volley.",
        "org.apache.http.", "org.apache.hc.",
    )

    /** `:core:recorder` gives `core/recorder`. */
    fun folderOf(project: String): String = project.removePrefix(":").replace(':', '/')

    /** The project paths in the closure of [start], [start] included, in visit order. */
    fun closure(tree: SourceTree, start: String = RECORDER): List<String> {
        val seen = linkedSetOf<String>()
        val queue = ArrayDeque(listOf(start))
        while (queue.isNotEmpty() && seen.size < 200) {
            val project = queue.removeFirst()
            if (!seen.add(project)) continue
            val build = tree.read("${folderOf(project)}/build.gradle.kts") ?: continue
            for (match in PROJECT_DEPENDENCY.findAll(SourceText.stripComments(build))) {
                if (TEST_CONFIGURATIONS.containsMatchIn(match.groupValues[1])) continue
                queue += match.groupValues[2]
            }
        }
        return seen.toList()
    }

    /**
     * The network API that [ref] names, or null. [ref] is a dotted name from the code. A name that
     * ends with a dot is a wildcard import (`import java.net.*`) and counts when it covers an API.
     */
    fun networkApi(ref: String): String? = NETWORK_APIS.firstOrNull { api ->
        when {
            ref.endsWith(".") -> api.startsWith(ref) || ref.startsWith(api)
            api.endsWith(".") -> ref.startsWith(api)
            else -> ref == api || ref.startsWith("$api.")
        }
    }

    fun findings(tree: SourceTree, start: String = RECORDER): List<StructureFinding> {
        val findings = mutableListOf<StructureFinding>()
        val projects = closure(tree, start)
        for (project in projects) {
            val folder = folderOf(project)
            val buildPath = "$folder/build.gradle.kts"
            val build = tree.read(buildPath)
            if (build == null) {
                findings += StructureFinding(buildPath, "is missing, so the class path of $start cannot be checked")
                continue
            }
            SourceText.stripComments(build).lineSequence().forEachIndexed { index, line ->
                val config = Regex("""^\s*(\w+)\s*\(""").find(line)?.groupValues?.get(1).orEmpty()
                if (!TEST_CONFIGURATIONS.containsMatchIn(config) && NETWORK_LIBRARY.containsMatchIn(line)) {
                    findings += StructureFinding(
                        "$buildPath:${index + 1}",
                        "adds a network library to the class path of $start",
                    )
                }
            }
            val prefix = "$folder/src/main/"
            for (path in tree.paths) {
                if (!path.startsWith(prefix) || !(path.endsWith(".kt") || path.endsWith(".java"))) continue
                val code = tree.read(path)?.let { SourceText.stripComments(it) } ?: continue
                for (match in QUALIFIED_NAME.findAll(code)) {
                    val api = networkApi(match.value) ?: continue
                    findings += StructureFinding(
                        "$path:${lineOf(code, match.range.first)}",
                        "names the network API $api, which is on the class path of $start",
                    )
                }
            }
        }
        return findings
    }

    private fun lineOf(text: String, index: Int): Int {
        var line = 1
        for (i in 0 until minOf(index, text.length)) if (text[i] == '\n') line++
        return line
    }
}
