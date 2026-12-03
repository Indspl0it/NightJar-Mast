package dev.nightjar.mast.buildlogic

/**
 * Plain rules about module paths and build settings. They need no Gradle project, so unit tests
 * cover them directly.
 */
object ModuleRules {
    /** Package root of every module, and the Android namespace and application id of `:app`. */
    const val BASE_PACKAGE: String = "dev.nightjar.mast"

    /** Application id of the NightJar Mast APK. */
    const val APPLICATION_ID: String = BASE_PACKAGE

    /** The project that holds the custom Android Lint rules. */
    const val LINT_RULES_PATH: String = ":lint-rules"

    /** The project that `nightjar.android.test` modules instrument. */
    const val APP_PATH: String = ":app"

    /** Modules whose public API is frozen for other teams: Kotlin explicit API mode is on there. */
    val explicitApiModules: Set<String> = setOf(":contract", ":core:api", ":dal:api")

    /** Gradle property that turns Kotlin warnings into errors, as CI does. */
    const val CI_PROPERTY: String = "nightjar.ci"

    /**
     * Kotlin package of a module: `dev.nightjar.mast.` plus the Gradle path, with `:` as `.`,
     * segments in lower case and hyphens dropped. Exceptions:
     * - `:core:<x>` drops `core` (`:core:detection` gives `dev.nightjar.mast.detection`), but the
     *   frozen API keeps it (`:core:api`, `:core:api:ui` give `dev.nightjar.mast.core.api[.ui]`);
     * - `:ui:feature-<x>` drops `feature-` (`:ui:feature-status` gives `dev.nightjar.mast.ui.status`);
     * - `:net:downloader` gives `dev.nightjar.mast.downloader`;
     * - `:app` sources live in `dev.nightjar.mast.app` (its namespace is [BASE_PACKAGE], see [namespaceFor]).
     * The root project maps to [BASE_PACKAGE].
     */
    fun packageFor(projectPath: String): String {
        if (projectPath == ":") return BASE_PACKAGE
        var segments = projectPath.split(':').filter { it.isNotEmpty() }
        if (segments.size >= 2 && segments[0] == "core" && segments[1] != "api") {
            segments = segments.drop(1)
        }
        if (segments.size >= 2 && segments[0] == "ui" && segments[1].startsWith(FEATURE_PREFIX)) {
            segments = listOf(segments[0], segments[1].removePrefix(FEATURE_PREFIX)) + segments.drop(2)
        }
        if (segments == listOf("net", "downloader")) {
            segments = listOf("downloader")
        }
        val packageSegments = segments.map { segment -> segment.lowercase().filter { it.isLetterOrDigit() } }
        require(packageSegments.isNotEmpty() && packageSegments.all { it.isNotEmpty() && it.first().isLetter() }) {
            "Cannot derive a package name from project path \"$projectPath\"."
        }
        return (listOf(BASE_PACKAGE) + packageSegments).joinToString(".")
    }

    /**
     * Android namespace of a module: `:app` uses [BASE_PACKAGE] (also its application id); every
     * other module uses [packageFor], with a trailing `_` on any segment that is a Java keyword,
     * because the generated R and BuildConfig classes are Java (`static` gives `static_`).
     */
    fun namespaceFor(projectPath: String): String {
        if (projectPath == APP_PATH) return BASE_PACKAGE
        return packageFor(projectPath).split('.')
            .joinToString(".") { if (it in javaKeywords) "${it}_" else it }
    }

    private const val FEATURE_PREFIX = "feature-"

    /** Java reserved words and literals, which cannot be package segments in Java code. */
    val javaKeywords: Set<String> = setOf(
        "abstract", "assert", "boolean", "break", "byte", "case", "catch", "char", "class", "const",
        "continue", "default", "do", "double", "else", "enum", "extends", "final", "finally", "float",
        "for", "goto", "if", "implements", "import", "instanceof", "int", "interface", "long", "native",
        "new", "package", "private", "protected", "public", "return", "short", "static", "strictfp",
        "super", "switch", "synchronized", "this", "throw", "throws", "transient", "try", "void",
        "volatile", "while", "true", "false", "null", "var", "yield", "record", "sealed", "permits",
    )

    /**
     * Compile-only stub projects (`:hiddenapi-stubs`, `:xposed-stubs`) stand in for classes the
     * device provides at runtime. They must never reach a runtime classpath or an APK.
     */
    fun isStubsProject(projectPath: String): Boolean = projectPath.substringAfterLast(':').endsWith("-stubs")

    /**
     * True for configurations that put a dependency on a runtime classpath or into an APK:
     * `implementation`, `api`, `runtimeOnly` and their variant or test forms
     * (`debugImplementation`, `testRuntimeOnly`, ...). Compile-only, lint and annotation
     * processor configurations are false.
     */
    fun isRuntimeDeclaration(configurationName: String): Boolean {
        val name = configurationName.lowercase()
        if (name.contains("compileonly")) return false
        return name.endsWith("implementation") || name.endsWith("api") || name.endsWith("runtimeonly")
    }

    /**
     * An Android API level from the catalog: `"37"` or, for a minor SDK release, `"37.1"`.
     * Libraries such as Compose can require a minor release as compileSdk.
     */
    fun apiLevel(text: String): ApiLevel {
        val parts = text.trim().split('.')
        val numbers = parts.map { it.toIntOrNull() }
        require(parts.size in 1..2 && numbers.all { it != null && it >= 0 }) {
            "Android API level \"$text\" must be a major level such as 37, or major.minor such as 37.1."
        }
        return ApiLevel(major = numbers[0]!!, minor = numbers.getOrNull(1))
    }

    /** An Android API level: [major], plus [minor] for a minor SDK release. */
    data class ApiLevel(val major: Int, val minor: Int?)

    /** Kotlin warnings fail the build in CI: when the CI environment variable or [CI_PROPERTY] is true. */
    fun warningsAsErrors(ciEnvironment: String?, ciProperty: String?): Boolean =
        ciEnvironment.equals("true", ignoreCase = true) || ciProperty.equals("true", ignoreCase = true)

    /**
     * Aggregate tasks the root build registers. Each one depends on the matching task of every
     * module that registers it; with no such module it does nothing and passes.
     */
    val aggregates: List<Aggregate> = listOf(
        Aggregate(
            name = "nightjarUnit",
            description = "Runs the unit tests of every module (debug variant for Android modules).",
            memberTasks = listOf("testDebugUnitTest", "test"),
            firstMatchOnly = true,
        ),
        Aggregate(
            name = "nightjarLint",
            description = "Runs Android Lint, with the custom NightJar rules, on every module.",
            memberTasks = listOf("lintDebug", "lint"),
            firstMatchOnly = true,
        ),
        Aggregate(
            name = "nightjarReplay",
            description = "Runs every replay fixture through detection and correlation.",
            memberTasks = listOf("replayTest"),
            extraTasks = mapOf(":replay" to "test"),
        ),
        Aggregate(
            name = "nightjarScreenshot",
            description = "Verifies the screenshot tests of every UI module against the recorded images.",
            memberTasks = listOf("verifyRoborazziDebug"),
        ),
        Aggregate(
            name = "nightjarProfileLint",
            description = "Validates every device profile against its JSON Schema.",
            memberTasks = listOf("profileLint"),
        ),
        Aggregate(
            name = "nightjarStaticChecks",
            description = "Runs the static-analysis checks (ktlint, and Detekt once it is enabled) on every module.",
            memberTasks = listOf("ktlintCheck", "detekt"),
        ),
        Aggregate(
            name = "checkModuleDependencies",
            description = "Checks every module's dependencies against the module dependency rule.",
            memberTasks = listOf("checkModuleDependencies"),
        ),
    )

    /**
     * One aggregate task.
     *
     * @property memberTasks task names looked up in every subproject.
     * @property firstMatchOnly when true, a module contributes only the first name it registers
     *   (for example `testDebugUnitTest` rather than every unit test variant).
     * @property extraTasks tasks of named projects that also belong to the aggregate.
     */
    data class Aggregate(
        val name: String,
        val description: String,
        val memberTasks: List<String>,
        val firstMatchOnly: Boolean = false,
        val extraTasks: Map<String, String> = emptyMap(),
    ) {
        /** The tasks of one project, given the names it registers, that this aggregate depends on. */
        fun tasksOf(projectPath: String, registered: Set<String>): List<String> {
            val members = memberTasks.filter { it in registered }
            val chosen = if (firstMatchOnly) members.take(1) else members
            val extra = extraTasks[projectPath]?.takeIf { it in registered && it !in chosen }
            return chosen + listOfNotNull(extra)
        }
    }
}
