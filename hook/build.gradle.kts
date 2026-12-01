// LSPosed module. The NightJar APK is the module, so this library ships inside the app.
// Both stub projects are compile-only: LSPosed and the phone process supply the real classes.

import groovy.json.JsonOutput
import groovy.json.JsonSlurper

plugins {
    alias(libs.plugins.nightjar.android.library)
    alias(libs.plugins.ksp)
}

/**
 * Writes `hook-scopes.json`, the scope facts that the hook needs at load time, from the device
 * profiles (`profiles/src/main/assets/devices/<name>.json`). The Xposed load runs before the app
 * can send a policy snapshot, so the hook cannot take these from the profile of the phone.
 *
 * - `hook_makers`: for each hook id in the profile group `oem.hooks`, the `match.manufacturer`
 *   of every profile that sends at least one item for it. A plug-in loads only on a phone of such a maker.
 * - `oem_service_packages`: the values of the item `process=<package>` of those hooks. The OEM
 *   service scope of the hook loads in them.
 *
 * The output is deterministic (sorted, no time stamps). The task fails when a profile that
 * sends hook items names no maker, or when a `process` value is not a package name.
 */
@CacheableTask
abstract class HookScopesTask : DefaultTask() {
    @get:InputFiles
    @get:PathSensitive(PathSensitivity.RELATIVE)
    abstract val profiles: ConfigurableFileCollection

    /** The copy that the unit tests read. */
    @get:OutputDirectory
    abstract val outputDir: DirectoryProperty

    /** The copy that goes into the APK as an asset (the Android plugin sets this directory). */
    @get:OutputDirectory
    abstract val assetsDir: DirectoryProperty

    @TaskAction
    fun generate() {
        val makers = sortedMapOf<String, MutableSet<String>>()
        val packages = sortedSetOf<String>()
        val packagePattern = Regex("[A-Za-z][A-Za-z0-9_]*(\\.[A-Za-z][A-Za-z0-9_]*)+")
        for (file in profiles.files.filter { it.name.endsWith(".json") }.sortedBy { it.name }) {
            val root = JsonSlurper().parse(file) as? Map<*, *> ?: throw GradleException("${file.name}: not a JSON object.")
            val hooks = (root["oem"] as? Map<*, *>)?.get("hooks") as? Map<*, *> ?: continue
            val maker = ((root["match"] as? Map<*, *>)?.get("manufacturer") as? String)?.trim().orEmpty()
            for ((hookId, items) in hooks) {
                val texts = (items as? List<*>).orEmpty().filterIsInstance<String>()
                if (texts.isEmpty()) continue
                if (maker.isEmpty()) {
                    throw GradleException("${file.name}: it sends items for the hook $hookId but match.manufacturer is empty.")
                }
                makers.getOrPut(hookId.toString()) { sortedSetOf() }.add(maker)
                for (text in texts) {
                    if (!text.startsWith("process=")) continue
                    val value = text.removePrefix("process=").trim()
                    if (!packagePattern.matches(value)) {
                        throw GradleException("${file.name}: the process value of $hookId is not a package name: $value")
                    }
                    packages.add(value)
                }
            }
        }
        val out = linkedMapOf<String, Any>(
            "format" to 1,
            "oem_service_packages" to packages.toList(),
            "hook_makers" to makers.mapValues { it.value.toList() },
        )
        val text = JsonOutput.prettyPrint(JsonOutput.toJson(out)) + "\n"
        for (dir in listOf(outputDir.get().asFile, assetsDir.get().asFile)) {
            dir.mkdirs()
            dir.resolve("hook-scopes.json").writeText(text, Charsets.UTF_8)
        }
    }
}

val hookScopes = tasks.register<HookScopesTask>("hookScopes") {
    group = "build"
    description = "Writes hook-scopes.json from the device profiles."
    profiles.from(
        fileTree(rootProject.file("profiles/src/main/assets/devices")) { include("*.json") },
    )
    outputDir.set(layout.buildDirectory.dir("hook-scopes"))
    assetsDir.set(layout.buildDirectory.dir("hook-scopes-assets"))
}

// The hook and the app talk over binder interfaces defined in src/main/aidl.
android {
    buildFeatures {
        aidl = true
    }
}

androidComponents {
    onVariants { variant ->
        variant.sources.assets?.addGeneratedSourceDirectory(hookScopes, HookScopesTask::assetsDir)
    }
}

// The unit tests read the generated file from the module directory.
tasks.withType<Test>().configureEach { dependsOn(hookScopes) }

dependencies {
    compileOnly(project(":xposed-stubs"))
    compileOnly(project(":hiddenapi-stubs"))
    implementation(project(":contract"))
    implementation(project(":dal:api"))
    ksp(project(":hook:ksp"))
    lintChecks(project(":hook:lint"))
}
