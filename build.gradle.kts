// NightJar Mast root build.
//
// The root project holds no code. It puts every Gradle plugin on one shared classpath (so modules
// apply them without versions), applies the nightjar.root convention plugin that registers the
// aggregate tasks, and checks that the version catalog pins exact, stable versions.

buildscript {
    dependencies {
        // The nightjar.root plugin lives in build-logic/convention, which must set
        // group = "nightjar.build-logic". settings.gradle.kts includes build-logic once it exists,
        // and Gradle substitutes this coordinate with that project.
        if (file("build-logic/settings.gradle.kts").isFile) {
            classpath("nightjar.build-logic:convention")
        }
    }
}

plugins {
    base
    alias(libs.plugins.android.application) apply false
    alias(libs.plugins.android.library) apply false
    alias(libs.plugins.android.test) apply false
    alias(libs.plugins.android.lint) apply false
    alias(libs.plugins.kotlin.jvm) apply false
    alias(libs.plugins.kotlin.compose) apply false
    alias(libs.plugins.kotlin.serialization) apply false
    alias(libs.plugins.kotlin.parcelize) apply false
    alias(libs.plugins.ksp) apply false
    alias(libs.plugins.hilt) apply false
    alias(libs.plugins.room) apply false
    alias(libs.plugins.wire) apply false
    alias(libs.plugins.ktlint) apply false
    alias(libs.plugins.roborazzi) apply false
    alias(libs.plugins.android.junit5) apply false
    alias(libs.plugins.baselineprofile) apply false
}

if (file("build-logic/settings.gradle.kts").isFile) {
    apply(plugin = "nightjar.root")
}

/**
 * Fails when any version in the catalog is not an exact, stable release: no dynamic "+", no
 * "latest.*", no Maven or Gradle ranges, no snapshot or pre-release qualifiers (alpha, beta, rc,
 * milestone, dev, eap). It reads every notation the catalog format allows: plain and rich entries
 * in [versions], "group:artifact:version" and "plugin.id:version" shorthands, and inline tables with
 * version, version.strictly / require / prefer and nested rich versions, in single or double quotes.
 */
@CacheableTask
abstract class VerifyVersionCatalogTask : DefaultTask() {
    @get:InputFile
    @get:PathSensitive(PathSensitivity.NONE)
    abstract val catalog: RegularFileProperty

    @get:OutputFile
    abstract val report: RegularFileProperty

    @TaskAction
    fun verify() {
        val problems = findProblems(catalog.get().asFile.readLines())
        val reportFile = report.get().asFile
        reportFile.parentFile.mkdirs()
        if (problems.isNotEmpty()) {
            reportFile.writeText(problems.joinToString("\n", postfix = "\n"))
            throw GradleException(
                "The version catalog must pin exact, stable versions:\n" +
                    problems.joinToString("\n") { "  - $it" },
            )
        }
        reportFile.writeText("OK\n")
    }

    companion object {
        private const val STRING = """(?:"([^"]*)"|'([^']*)')"""
        private val exactStable = Regex("""^\d+(\.\d+)*(-jre|-android)?$""")
        private val entry = Regex("""^\s*([A-Za-z0-9_.\-]+)\s*=\s*(.*)$""")
        private val leadingString = Regex("^$STRING")
        private val versionValue =
            Regex("""\b(version(?:\.(?:strictly|require|prefer))?|strictly|require|prefer)\s*=\s*$STRING""")
        private val rejectClause = Regex("""\b(reject|rejectAll)\s*=""")

        private fun MatchResult.stringAt(first: Int): String =
            groups[first]?.value ?: groups[first + 1]?.value ?: ""

        fun findProblems(lines: List<String>): List<String> {
            val problems = mutableListOf<String>()
            var section = ""
            lines.forEachIndexed { index, raw ->
                val where = "line ${index + 1}"
                val line = raw.substringBefore('#').trim()
                if (line.isEmpty()) return@forEachIndexed
                if (line.startsWith("[")) {
                    section = line
                    return@forEachIndexed
                }
                if (section == "[bundles]") return@forEachIndexed
                val match = entry.find(line) ?: return@forEachIndexed
                val key = match.groupValues[1]
                val value = match.groupValues[2].trim()
                val versions = mutableListOf<String>()
                val shorthand = leadingString.find(value)
                if (shorthand != null) {
                    val text = shorthand.stringAt(1)
                    when (section) {
                        "[versions]" -> versions += text
                        "[libraries]" -> {
                            val parts = text.split(':')
                            when {
                                parts.size == 3 -> versions += parts[2]
                                parts.size > 3 -> problems += "$where: \"$key\" has an unsupported notation \"$text\""
                            }
                        }
                        "[plugins]" -> if (text.contains(':')) versions += text.substringAfterLast(':')
                    }
                } else {
                    versionValue.findAll(value).forEach { versions += it.stringAt(2) }
                }
                if (rejectClause.containsMatchIn(value)) {
                    problems += "$where: \"$key\" uses a reject clause, which is not allowed"
                }
                versions.forEach { version ->
                    if (!exactStable.matches(version)) {
                        problems += "$where: \"$key\" has version \"$version\", which is not an exact stable release"
                    }
                }
            }
            return problems
        }
    }
}

/** Proves that the catalog check reports every forbidden notation and accepts the allowed ones. */
abstract class VerifyVersionCatalogRulesTask : DefaultTask() {
    @TaskAction
    fun selfTest() {
        val mustFail = listOf(
            "[libraries]" to """foo = "com.example:foo:1.+"""",
            "[libraries]" to """bar = "com.example:bar:2.0.0-SNAPSHOT"""",
            "[libraries]" to """baz = { module = "com.example:baz", version = '1.+' }""",
            "[libraries]" to """qux = 'com.example:qux:1.0.0-alpha01'""",
            "[libraries]" to """range = { module = "g:a", version = { strictly = "[1.0,2.0)" } }""",
            "[libraries]" to """dotted = { module = "g:a", version.strictly = "1.+" }""",
            "[libraries]" to """split = { group = "g", name = "a", version = "latest.release" }""",
            "[plugins]" to """plug = "com.example.plug:latest.release"""",
            "[plugins]" to """snap = { id = "com.example.snap", version = "1.0-SNAPSHOT" }""",
            "[versions]" to """range = "[1.0,2.0)"""",
            "[versions]" to """open = "(,2.0]"""",
            "[versions]" to """plus = "1.+"""",
            "[versions]" to """latest = 'latest.integration'""",
            "[versions]" to """alpha = "1.0.0-alpha01"""",
            "[versions]" to """beta = '2.0-beta1'""",
            "[versions]" to """rc = "3.0.0-rc02"""",
            "[versions]" to """milestone = "5.0.0-M1"""",
            "[versions]" to """dev = "1.0.0-dev123"""",
            "[versions]" to """eap = "2.1.0-eap"""",
            "[versions]" to """rich = { strictly = "[1.0,2.0)", prefer = "1.5" }""",
            "[versions]" to """rejects = { strictly = "1.0", reject = ["1.1"] }""",
        )
        val failures = mutableListOf<String>()
        mustFail.forEach { (section, line) ->
            if (VerifyVersionCatalogTask.findProblems(listOf(section, line)).isEmpty()) {
                failures += "not reported: $section $line"
            }
        }
        val clean = listOf(
            "[versions]",
            """kotlin = "2.4.21"   # comment""",
            "truth = '1.4.5'",
            """guava = "33.4.0-jre"""",
            """rich = { strictly = "1.2.3" }""",
            "[libraries]",
            """a = "com.example:a:1.2.3"""",
            """b = "com.example:b"""",
            """c = { module = "com.example:c", version.ref = "kotlin" }""",
            """d = { group = "com.example", name = "d", version = "1.0" }""",
            """e = { module = "com.example:e", version = { strictly = "2.0.1" } }""",
            "[bundles]",
            """set = ["a", "b"]""",
            "[plugins]",
            """p = "com.example.plug:1.0.0"""",
            """q = { id = "com.example.q", version.ref = "kotlin" }""",
            """r = { id = "nightjar.root" }""",
        )
        failures += VerifyVersionCatalogTask.findProblems(clean).map { "wrongly reported: $it" }
        if (failures.isNotEmpty()) {
            throw GradleException(
                "Version catalog check self-test failed:\n" + failures.joinToString("\n") { "  - $it" },
            )
        }
        logger.lifecycle(
            "Version catalog check self-test: ${mustFail.size} forbidden notations reported, clean sample accepted.",
        )
    }
}

val verifyVersionCatalogRules = tasks.register<VerifyVersionCatalogRulesTask>("verifyVersionCatalogRules") {
    group = "verification"
    description = "Self-test: the version catalog check reports every forbidden version notation."
}

val verifyVersionCatalog = tasks.register<VerifyVersionCatalogTask>("verifyVersionCatalog") {
    group = "verification"
    description = "Checks that every version in gradle/libs.versions.toml is exact and stable."
    dependsOn(verifyVersionCatalogRules)
    catalog.set(layout.projectDirectory.file("gradle/libs.versions.toml"))
    report.set(layout.buildDirectory.file("reports/version-catalog/result.txt"))
}

tasks.named("check") {
    dependsOn(verifyVersionCatalogRules, verifyVersionCatalog)
}
