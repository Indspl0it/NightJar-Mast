package dev.nightjar.mast.buildlogic.datasign

import com.android.build.api.artifact.SingleArtifact
import com.android.build.api.variant.ApplicationAndroidComponentsExtension
import org.gradle.api.Project

/**
 * Signing of the data files bundled into the APK, one detached Ed25519 signature per file.
 *
 * - Each variant gets its own task, `nightjarSignData<Variant>`. It transforms the merged assets of
 *   the variant, so it signs the files of every library module too. A `.sig` file goes next to each
 *   data file. Files that match a pattern in `fastlane/release/unsigned-assets.txt` get none.
 * - `release` variants sign with the release data key from the environment variable
 *   `NJ_DATA_SIGNING_KEY`. Without it the task prints a warning that names the variable and leaves
 *   the files unsigned. It fails instead when `-Pnightjar.requireDataSigning=true`.
 * - Every other variant signs with a debug key generated once per checkout, so the debug public key
 *   is only in those builds.
 * - `nightjarSignData` is a lifecycle task that runs the release task.
 *
 * The root project has nothing to add: Gradle runs a task of that name in every project that has it.
 */
internal fun Project.applyDataSigning() {
    if (this == rootProject || !pluginManager.hasPlugin("com.android.application")) return

    val debugKeyFile = rootProject.layout.buildDirectory.file(DataSigningKeys.DEBUG_KEY_PATH)
    val generateDebugKey = tasks.register("nightjarGenerateDebugDataKey", GenerateDebugDataKeyTask::class.java) {
        val task = this
        task.group = TASK_GROUP
        task.description = "Creates the debug data signing key of this checkout, once."
        task.keyFile.set(debugKeyFile)
    }
    val lifecycle = tasks.register("nightjarSignData") {
        val task = this
        task.group = TASK_GROUP
        task.description = "Signs the bundled data files of the release variant with the release data key ($ENV_KEY)."
    }

    val exemptFile = layout.file(providers.provider { rootProject.file(EXEMPT_LIST).takeIf { it.isFile } })
    val releaseKey = providers.environmentVariable(ENV_KEY).filter { it.isNotBlank() }
    val required = providers.gradleProperty(REQUIRE_PROPERTY).map { it.toBoolean() }.orElse(false)

    extensions.getByType(ApplicationAndroidComponentsExtension::class.java).onVariants { variant ->
        val isRelease = variant.buildType == "release"
        val sign = tasks.register("nightjarSignData" + variant.name.replaceFirstChar { it.uppercase() }, SignDataTask::class.java) {
            val task = this
            task.group = TASK_GROUP
            task.exemptFile.set(exemptFile)
            if (isRelease) {
                task.description = "Signs the bundled data files of ${variant.name} with the release data key ($ENV_KEY)."
                task.keyText.set(releaseKey)
                task.keyId.set(releaseKey.map { text -> runCatching { Ed25519Keys.publicKeyOf(text) }.getOrDefault("invalid") })
                task.keyHint.set("the environment variable $ENV_KEY")
                task.required.set(required)
            } else {
                task.description = "Signs the bundled data files of ${variant.name} with the debug data key of this checkout."
                task.keyFile.set(generateDebugKey.flatMap { it.keyFile })
                task.keyHint.set("the debug key file")
                task.required.set(true)
            }
        }
        variant.artifacts.use(sign)
            .wiredWithDirectories(SignDataTask::inputAssets, SignDataTask::outputAssets)
            .toTransform(SingleArtifact.ASSETS)
        if (isRelease) lifecycle.configure { dependsOn(sign) }
    }
}

private const val EXEMPT_LIST = "fastlane/release/unsigned-assets.txt"
private const val TASK_GROUP = "nightjar"
private const val ENV_KEY = DataSigningKeys.ENV_KEY
private const val REQUIRE_PROPERTY = "nightjar.requireDataSigning"
