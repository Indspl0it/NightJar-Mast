package dev.nightjar.mast.hook.lint

/**
 * The isolation rule for hook payload and plug-in code, as plain functions with no lint types, so
 * unit tests can cover it directly.
 *
 * The rule in words: code in the packages `dev.nightjar.mast.hook.payload` and
 * `dev.nightjar.mast.hook.plugins` (and every package below them) runs inside the phone process and
 * the other scoped processes. It may use the hook module itself, the protobuf contract, the
 * `:dal:api` constants, the stub projects, the platform and the Kotlin and Java libraries. It must
 * not use Hilt, Compose, `:core:api`, a `:core` runtime module, the app module or any other NightJar
 * module.
 *
 * NightJar code is checked against an allow-list, so a new module is forbidden until this rule
 * names it. Third-party code is checked against the Hilt and Compose families only.
 */
internal object PayloadIsolationRule {
    private const val NIGHTJAR = "dev.nightjar.mast"
    private const val HOOK = "$NIGHTJAR.hook"

    /** The packages whose code this rule checks, with every package below them. */
    val isolatedPackages: List<String> = listOf("$HOOK.payload", "$HOOK.plugins")

    /** The source folders of [isolatedPackages], as they appear in a path with forward slashes. */
    private val isolatedFolders: List<String> = isolatedPackages.map { "/" + it.replace('.', '/') + "/" }

    /**
     * NightJar packages that isolated code may use: the hook module, the hand-written contract code
     * and the `:dal:api` constants. The generated protobuf classes live in `nightjar.contract`, and
     * the stub projects declare platform and Xposed packages (`android`, `com.android`,
     * `de.robv.android.xposed`). All of those are outside the NightJar package, so they pass without
     * an entry here. The stub projects' own marker packages are not on the list and are reported.
     */
    private val allowedNightjarPackages: List<String> = listOf(
        HOOK,
        "$NIGHTJAR.contract",
        "$NIGHTJAR.dal.api",
    )

    /** Build-machine projects inside the hook folder. They never ship, so the payload must not use them. */
    private val forbiddenHookPackages: List<String> = listOf("$HOOK.ksp", "$HOOK.lint")

    /** Hilt, Dagger and the injection annotations that Hilt reads. */
    private val hiltPackages: List<String> = listOf(
        "dagger",
        "javax.inject",
        "jakarta.inject",
        "hilt_aggregated_deps",
        "androidx.hilt",
    )

    /** The package segment that every Compose library uses (`androidx.compose`, `androidx.activity.compose`). */
    private const val COMPOSE_SEGMENT = "compose"

    /** Package segments of the `:core` runtime modules (the package rule drops `core` for them). */
    private val coreRuntimeSegments: Set<String> = setOf(
        "context",
        "detection",
        "baseline",
        "correlation",
        "policy",
        "enforcement",
        "alerts",
        "recorder",
        "store",
    )

    /** Why a name is forbidden. */
    enum class Kind {
        HILT,
        COMPOSE,
        CORE_API,
        CORE_RUNTIME,
        APP,
        OTHER_MODULE,
    }

    /** True when [packageName] is one of [isolatedPackages] or a package below one of them. */
    fun isIsolatedPackage(packageName: String): Boolean {
        val name = normalize(packageName)
        return isolatedPackages.any { name.isUnder(it) }
    }

    /** True when [path] is a file in the source folder of an isolated package, on any operating system. */
    fun isIsolatedPath(path: String): Boolean {
        val normalized = path.replace('\\', '/')
        return isolatedFolders.any { normalized.contains(it) }
    }

    /** Test source sets: `test`, `androidTest`, `testFixtures` and their variant forms (`testDebug`). */
    private val testSourceSet = Regex("(test|androidTest|testFixtures)([A-Z][A-Za-z0-9]*)?")

    /**
     * A source root: `src`, the source set, then a source folder kind. A checkout folder such as
     * `src/test/repo` has no source folder kind after the source set, so it does not match.
     */
    private val sourceRoot = Regex("/src/([^/]+)/(java|kotlin|res|resources|assets)/")

    /**
     * True when [path] is in a test source set. The first source root in the path decides. A
     * package folder named `src/test` below a main source root cannot make main code look like a
     * test, and a checkout inside a folder named `src/test` does not hide the main sources.
     */
    fun isTestSourcePath(path: String): Boolean {
        val sourceSet = sourceRoot.find(path.replace('\\', '/'))?.groupValues?.get(1) ?: return false
        return testSourceSet.matches(sourceSet)
    }

    /**
     * A qualified name as the rule compares it: no white space, no Kotlin backticks, no type
     * arguments, no nullable mark, no array brackets and no trailing star or dot.
     */
    fun normalize(qualifiedName: String): String =
        qualifiedName
            .filterNot { it.isWhitespace() || it == '`' }
            .substringBefore('<')
            .substringBefore('[')
            .trimEnd('?', '*', '.')

    /**
     * Why isolated code must not use [qualifiedName], or null when it may. The name can be a class,
     * a member or a package (a star import), with or without backticks and white space.
     */
    fun violation(qualifiedName: String): Kind? {
        val name = normalize(qualifiedName)
        if (name.isEmpty()) return null
        if (hiltPackages.any { name.isUnder(it) }) return Kind.HILT
        if (name.split('.').any { it == COMPOSE_SEGMENT }) return Kind.COMPOSE
        if (!name.isUnder(NIGHTJAR)) return null
        if (forbiddenHookPackages.any { name.isUnder(it) }) return Kind.OTHER_MODULE
        if (allowedNightjarPackages.any { name.isUnder(it) }) return null
        val first = name.removePrefix(NIGHTJAR).removePrefix(".").substringBefore('.')
        return when {
            // The bare package dev.nightjar.mast and the classes in it (R, BuildConfig) belong to the app.
            first.isEmpty() -> Kind.APP
            first.first().isUpperCase() -> Kind.APP
            first == "app" -> Kind.APP
            first == "core" -> Kind.CORE_API
            first in coreRuntimeSegments -> Kind.CORE_RUNTIME
            else -> Kind.OTHER_MODULE
        }
    }

    /** The lint message for a use of [qualifiedName], which breaks the rule for the reason [kind]. */
    fun message(qualifiedName: String, kind: Kind): String {
        val what = when (kind) {
            Kind.HILT -> "Hilt or dependency injection code"
            Kind.COMPOSE -> "Compose code"
            Kind.CORE_API -> "part of :core:api"
            Kind.CORE_RUNTIME -> "part of a :core runtime module"
            Kind.APP -> "part of the app module"
            Kind.OTHER_MODULE -> "part of a NightJar module that hook code must not use"
        }
        return "Hook payload and plug-in code must not use ${normalize(qualifiedName)}. It is $what. " +
            "This code runs inside the phone process. " +
            "Use only the hook module, :contract, :dal:api constants and the stub projects."
    }

    private fun String.isUnder(prefix: String): Boolean = this == prefix || startsWith("$prefix.")
}
