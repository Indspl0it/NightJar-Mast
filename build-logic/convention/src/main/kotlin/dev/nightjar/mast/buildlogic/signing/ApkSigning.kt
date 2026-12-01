package dev.nightjar.mast.buildlogic.signing

import dev.nightjar.mast.buildlogic.NightjarRootPlugin
import org.gradle.api.Project
import org.gradle.api.provider.Provider
import java.io.File
import java.util.Properties

/**
 * Offline release signing of the APK with the maintainer key.
 *
 * The release APK that Gradle builds is always unsigned, so that CI builds are reproducible and
 * never hold the key. The maintainer signs it on their own computer with `./gradlew signRelease`.
 *
 * - Application module: reads the four signing values. When only some are set and a release task
 *   is requested, it prints a warning that names the missing values (never a value).
 * - Root project: registers `signRelease`.
 */
internal fun Project.applyApkSigning() {
    if (this == rootProject) {
        registerSignRelease()
    } else {
        warnAboutPartialSigningValues()
    }
}

internal const val SIGNING_TASK_NAME = "signRelease"

/** Certificate SHA-256 digest of the suite APK key (the NightJar Postmark release key). */
internal const val EXPECTED_CERT_SHA256: String =
    "BA:4C:89:90:1C:27:D3:FB:D6:B1:24:84:2E:B8:0C:BA:A3:E8:D3:AB:E5:F2:A3:B0:69:25:AC:47:8F:1B:13:8A"

/** Gradle property that replaces the pinned digest. Only the tests use it. */
internal const val EXPECTED_DIGEST_PROPERTY = "nightjar.signing.expectedCertSha256"

/** Gradle property that names the APK to sign instead of the default release APK of `:app`. */
internal const val UNSIGNED_APK_PROPERTY = "nightjar.signing.unsignedApk"

private const val DEFAULT_UNSIGNED_APK = "outputs/apk/release/app-release-unsigned.apk"
private const val SIGNED_FOLDER = "release-signed"
private const val DRAFT_SUMS_NAME = "SHA256SUMS"
private const val ALL_VALUES = 4

private fun Project.warnAboutPartialSigningValues() {
    val releaseRequested = gradle.startParameter.taskNames.any { it.contains("release", ignoreCase = true) }
    if (!releaseRequested) return
    val missing = SigningValues.of(this).missing()
    if (missing.isNotEmpty() && missing.size < ALL_VALUES) {
        logger.warn(
            "Signing values are incomplete, so the release APK stays unsigned. Missing: ${missing.joinToString(", ")}.",
        )
    }
}

private fun Project.registerSignRelease() {
    val values = SigningValues.of(this)
    val unsigned = providers.gradleProperty(UNSIGNED_APK_PROPERTY)
        .map { layout.projectDirectory.file(it) }
        .orElse(defaultUnsignedApk())
    val root = this
    val projectDirectory = layout.projectDirectory
    val buildDirectory = layout.buildDirectory
    val expectedDigest = providers.gradleProperty(EXPECTED_DIGEST_PROPERTY).orElse(EXPECTED_CERT_SHA256)
    val apkOverridden = providers.gradleProperty(UNSIGNED_APK_PROPERTY).isPresent
    tasks.register(SIGNING_TASK_NAME, SignReleaseTask::class.java) {
        val task = this
        task.group = NightjarRootPlugin.GROUP
        task.description = "Signs the release APK with the offline maintainer key, checks the certificate and writes SHA256SUMS."
        task.unsignedApk.set(unsigned)
        task.outputDirectory.set(buildDirectory.dir(SIGNED_FOLDER))
        task.draftChecksums.set(
            task.unsignedApk.map { apk ->
                apk.asFile.resolveSibling(DRAFT_SUMS_NAME).let { sums -> projectDirectory.file(sums.absolutePath) }
            }.filter { it.asFile.isFile },
        )
        task.expectedCertificateSha256.set(expectedDigest)
        task.keystore.set(values.keystore.map { projectDirectory.file(it).asFile.absolutePath })
        task.keyAlias.set(values.keyAlias)
        task.keystorePassword.set(values.keystorePassword)
        task.keyPassword.set(values.keyPassword)
        task.androidSdk.set(androidSdkDirectory(root))
        if (root.findProject(":app") != null && !apkOverridden) {
            task.dependsOn(":app:assembleRelease")
        }
    }
}

/** The default release APK of `:app`, in that module's own build folder. */
private fun Project.defaultUnsignedApk(): Provider<org.gradle.api.file.RegularFile> {
    val app = findProject(":app")
    val folder = app?.layout?.buildDirectory ?: layout.buildDirectory
    return folder.file(DEFAULT_UNSIGNED_APK)
}

/** The Android SDK: ANDROID_HOME, ANDROID_SDK_ROOT, then `sdk.dir` in `local.properties`. */
private fun androidSdkDirectory(project: Project): Provider<String> {
    val providers = project.providers
    val fromFile = providers.fileContents(project.layout.projectDirectory.file("local.properties")).asText
        .map { text -> Properties().apply { load(text.reader()) }.getProperty("sdk.dir") ?: "" }
    return providers.environmentVariable("ANDROID_HOME")
        .orElse(providers.environmentVariable("ANDROID_SDK_ROOT"))
        .orElse(fromFile)
        .filter { it.isNotBlank() && File(it).isDirectory }
}
