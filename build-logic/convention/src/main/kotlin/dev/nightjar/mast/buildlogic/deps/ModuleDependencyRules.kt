package dev.nightjar.mast.buildlogic.deps

import dev.nightjar.mast.buildlogic.ModuleRules

/**
 * The module dependency rule, as plain data and functions with no Gradle types, so unit tests can
 * cover it directly.
 *
 * The layering rule in words:
 * - Core modules never depend on each other. A core module sees only the frozen interfaces
 *   (`:core:api`, `:dal:api`) and the data contract (`:contract`). The app module wires the
 *   implementations together.
 * - UI modules see only the frozen interfaces, the Compose contracts, the contract and the design
 *   system. They never see core implementations.
 * - Only the app module wires backends, vendor modules and the provider registry. Backends may
 *   share the bridge client. The test and replay modules are exempt. Other quality modules are exempt on test configurations only.
 * - Only the downloader module may bring an HTTP client onto a runtime classpath.
 * - One named exception: the map module uses MapLibre, and MapLibre brings OkHttp to draw the
 *   base map. OkHttp may reach the map module, and the app through the map module, only on the
 *   path map module, then a MapLibre SDK artifact, then OkHttp. A direct OkHttp dependency, OkHttp
 *   through any other library, and OkHttp in any other module still fail. The map code itself must
 *   never call an HTTP client: the lint rule NjNetworkApi checks that.
 */
internal object ModuleDependencyRules {
    const val APP: String = ":app"
    const val DOWNLOADER: String = ":net:downloader"
    const val BRIDGE_CLIENT: String = ":backend:bridgeclient"
    const val MAP: String = ":ui:feature-map"

    /** The group of the MapLibre artifacts. */
    const val MAPLIBRE_GROUP: String = "org.maplibre.gl"

    /** The MapLibre SDK artifacts that may carry OkHttp into the map module. */
    val mapLibreSdks: Set<String> = setOf("android-sdk", "android-sdk-opengl", "android-sdk-vulkan")

    /** What a module under `:core:` may depend on, apart from itself and compile-only stub projects. */
    val coreAllowed: Set<String> = setOf(":core:api", ":dal:api", ":contract")

    /** What a module under `:ui:` may depend on, apart from itself and compile-only stub projects. */
    val uiAllowed: Set<String> = setOf(":core:api", ":core:api:ui", ":dal:api", ":contract", ":ui:design")

    /** Prefixes and paths that only the app module may depend on. */
    private val wiredByAppOnly: List<String> = listOf(":backend:", ":oem:")
    private const val DAL_REGISTRY = ":dal:registry"

    /** Configurations that carry the custom lint rules, not code: every module has one. */
    private val ignoredConfigurations: Set<String> = setOf("lintChecks", "lintPublish")

    /** One project dependency a module declares. */
    data class Declared(val configuration: String, val target: String)

    /** Messages for every project dependency of [module] that breaks the rule. Empty when it passes. */
    fun violations(module: String, declared: Collection<Declared>): List<String> =
        declared
            .filter { it.target != module && it.configuration !in ignoredConfigurations }
            .filter { !ModuleRules.isStubsProject(it.target) }
            .mapNotNull { violation(module, it) }
            .distinct()
            .sorted()

    private fun violation(module: String, declared: Declared): String? {
        val target = declared.target
        val where = "$module must not depend on $target (declared on \"${declared.configuration}\")."
        if (module.startsWith(":core:") && target !in coreAllowed) {
            return "$where A core module may depend only on ${coreAllowed.sorted().joinToString(", ")}."
        }
        if (module.startsWith(":ui:") && target !in uiAllowed) {
            return "$where A UI module may depend only on ${uiAllowed.sorted().joinToString(", ")}."
        }
        if (isWiredByAppOnly(target) && !mayWire(module, target, declared.configuration)) {
            return "$where Only $APP may depend on backend, vendor and registry modules."
        }
        return null
    }

    private fun isWiredByAppOnly(target: String): Boolean =
        target == DAL_REGISTRY || wiredByAppOnly.any { target.startsWith(it) }

    private fun mayWire(module: String, target: String, configuration: String): Boolean = when {
        module == APP -> true
        // The test module and the replay module exist only for test wiring.
        module == ":quality:tests" || module == ":replay" -> true
        // Other quality modules may wire them on test configurations only.
        module == ":quality" || module.startsWith(":quality:") -> isTestConfiguration(configuration)
        module.startsWith(":backend:") && target == BRIDGE_CLIENT -> true
        else -> false
    }

    private fun isTestConfiguration(configuration: String): Boolean {
        val name = configuration.lowercase()
        return name.startsWith("test") || name.startsWith("androidtest") || name.contains("unittest")
    }

    /** Names the HTTP client family a library belongs to, or null when it is not a banned client. */
    fun bannedHttpClient(group: String, name: String): String? = when {
        name.endsWith("-bom") -> null
        group == "com.squareup.okhttp3" || group == "com.squareup.okhttp" -> "OkHttp"
        group == "io.ktor" && name.startsWith("ktor-client") -> "Ktor client"
        group == "com.squareup.retrofit2" || group == "com.squareup.retrofit" -> "Retrofit"
        group == "org.chromium.net" || (group == "com.google.android.gms" && name.contains("cronet")) -> "Cronet"
        group == "com.android.volley" || group == "com.mcxiaoke.volley" -> "Volley"
        group == "org.apache.httpcomponents" && name.startsWith("httpclient") -> "Apache HttpClient"
        group == "org.apache.httpcomponents.client5" -> "Apache HttpClient"
        else -> null
    }

    /**
     * One edge of a resolved runtime classpath: [from] depends on [to]. A node is a project path
     * (it starts with `:`) or a library as `group:name`.
     */
    data class Edge(val from: String, val to: String)

    /**
     * Messages for every banned HTTP client on the runtime classpath of [module], given as the
     * [edges] of its resolved graph. The edges must not go past the downloader module. Empty when
     * the classpath passes.
     */
    fun httpClientViolations(module: String, edges: Collection<Edge>): List<String> {
        val incoming = edges.groupBy({ it.to }, { it.from })
        val allowed = allowedThroughMapLibre(module, incoming)
        return incoming.keys
            .mapNotNull { node -> library(node)?.let { (group, name) -> Triple(node, group, name) } }
            .mapNotNull { (node, group, name) ->
                val family = bannedHttpClient(group, name) ?: return@mapNotNull null
                if (node in allowed) return@mapNotNull null
                val base = "$module must not have $family on its runtime classpath (found $node). " +
                    "Only $DOWNLOADER may use an HTTP client."
                if ((module == MAP || module == APP) && family == "OkHttp") {
                    "$base OkHttp may reach $MAP only through MapLibre ($MAPLIBRE_GROUP:android-sdk)."
                } else {
                    base
                }
            }
            .distinct()
            .sorted()
    }

    /**
     * The MapLibre SDK and OkHttp nodes that the map exception allows in [module]. A MapLibre SDK
     * node is a carrier when every module or library that depends on it is the map module or
     * another carrier. An OkHttp node is allowed when everything that depends on it is a carrier or
     * another allowed OkHttp node. One other dependent, such as the map module itself, voids it.
     */
    private fun allowedThroughMapLibre(module: String, incoming: Map<String, List<String>>): Set<String> {
        if (module != MAP && module != APP) return emptySet()
        val allowed = hashSetOf<String>()
        var changed = true
        while (changed) {
            changed = false
            for ((node, from) in incoming) {
                if (node in allowed || from.isEmpty()) continue
                val (group, name) = library(node) ?: continue
                val ok = when {
                    group == MAPLIBRE_GROUP && name in mapLibreSdks ->
                        from.all { it == MAP || (it in allowed && isMapLibreSdk(it)) }
                    bannedHttpClient(group, name) == "OkHttp" -> from.all { it in allowed }
                    else -> false
                }
                if (ok) {
                    allowed += node
                    changed = true
                }
            }
        }
        return allowed
    }

    private fun isMapLibreSdk(node: String): Boolean =
        library(node)?.let { (group, name) -> group == MAPLIBRE_GROUP && name in mapLibreSdks } == true

    /** `group` and `name` of a library node, or null for a project node. */
    private fun library(node: String): Pair<String, String>? {
        if (node.startsWith(":")) return null
        val colon = node.indexOf(':')
        if (colon <= 0 || colon == node.length - 1) return null
        return node.substring(0, colon) to node.substring(colon + 1)
    }

    /** True for a resolvable runtime classpath that ships in an app: not a test or tooling classpath. */
    fun isShippedRuntimeClasspath(configurationName: String): Boolean {
        val name = configurationName.lowercase()
        return name.endsWith("runtimeclasspath") && !name.contains("test")
    }
}
