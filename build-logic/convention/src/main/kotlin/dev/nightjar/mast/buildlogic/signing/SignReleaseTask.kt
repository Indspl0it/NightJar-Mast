package dev.nightjar.mast.buildlogic.signing

import org.gradle.api.DefaultTask
import org.gradle.api.GradleException
import org.gradle.api.file.DirectoryProperty
import org.gradle.api.file.RegularFileProperty
import org.gradle.api.provider.Property
import org.gradle.api.tasks.Input
import org.gradle.api.tasks.InputFile
import org.gradle.api.tasks.Internal
import org.gradle.api.tasks.Optional
import org.gradle.api.tasks.OutputDirectory
import org.gradle.api.tasks.PathSensitive
import org.gradle.api.tasks.PathSensitivity
import org.gradle.api.tasks.TaskAction
import java.io.File
import java.security.MessageDigest

/**
 * Signs the unsigned release APK with the offline maintainer key (APK Signature Scheme v2 and v3),
 * checks the signer certificate against the pinned SHA-256 digest, and writes `SHA256SUMS`. The draft
 * `SHA256SUMS` next to the unsigned APK is the base: only the line of the signed APK is added or replaced. It uses `apksigner` from the Android SDK build-tools.
 *
 * Passwords reach `apksigner` through its environment, never through arguments, and no value is
 * ever logged. The task is always out of date.
 */
abstract class SignReleaseTask : DefaultTask() {
    @get:InputFile
    @get:PathSensitive(PathSensitivity.NONE)
    abstract val unsignedApk: RegularFileProperty

    /** The `SHA256SUMS` of the draft release, when it sits next to the unsigned APK. */
    @get:Optional
    @get:InputFile
    @get:PathSensitive(PathSensitivity.NONE)
    abstract val draftChecksums: RegularFileProperty

    @get:OutputDirectory
    abstract val outputDirectory: DirectoryProperty

    @get:Input
    abstract val expectedCertificateSha256: Property<String>

    @get:Internal
    abstract val keystore: Property<String>

    @get:Internal
    abstract val keyAlias: Property<String>

    @get:Internal
    abstract val keystorePassword: Property<String>

    @get:Internal
    abstract val keyPassword: Property<String>

    @get:Internal
    abstract val androidSdk: Property<String>

    init {
        outputs.upToDateWhen { false }
    }

    @TaskAction
    fun sign() {
        val missing = listOf(
            "NJ_KEYSTORE" to keystore,
            "NJ_KEY_ALIAS" to keyAlias,
            "NJ_KEYSTORE_PASSWORD" to keystorePassword,
            "NJ_KEY_PASSWORD" to keyPassword,
        ).filter { !it.second.isPresent }.map { it.first }
        if (missing.isNotEmpty()) {
            throw GradleException(
                "Cannot sign the release APK. These signing values are missing: ${missing.joinToString(", ")}. " +
                    "Set them in the environment or in local.properties.",
            )
        }
        val keystoreFile = File(keystore.get())
        if (!keystoreFile.isFile) throw GradleException("The NJ_KEYSTORE file does not exist.")

        if (expectedCertificateSha256.get() != EXPECTED_CERT_SHA256) {
            logger.warn(
                "WARNING: the expected certificate digest is replaced by a Gradle property. " +
                    "Never do this for a real release.",
            )
        }
        val folder = outputDirectory.get().asFile.apply { mkdirs() }
        val signed = folder.resolve(SIGNED_APK_NAME)
        val sums = folder.resolve(SUMS_NAME)
        signed.delete()
        sums.delete()

        val apksigner = findApksigner()
        val environment = mapOf(PASSWORD_VARIABLE to keystorePassword.get(), KEY_PASSWORD_VARIABLE to keyPassword.get())
        val signResult = run(
            apksigner,
            listOf(
                "sign",
                "--ks", keystoreFile.absolutePath,
                "--ks-key-alias", keyAlias.get(),
                "--ks-pass", "env:$PASSWORD_VARIABLE",
                "--key-pass", "env:$KEY_PASSWORD_VARIABLE",
                "--v1-signing-enabled", "false",
                "--v2-signing-enabled", "true",
                "--v3-signing-enabled", "true",
                "--min-sdk-version", SIGN_MIN_SDK,
                "--out", signed.absolutePath,
                unsignedApk.get().asFile.absolutePath,
            ),
            environment,
        )
        if (signResult.exitCode != 0) {
            signed.delete()
            throw GradleException("apksigner could not sign the APK (exit ${signResult.exitCode}).\n${signResult.text}")
        }

        // apksigner only reports the scheme that applies to the SDK range it is given, so verify
        // twice: devices on API 24 to 27 read the v2 block, devices on API 28 and later read v3.
        val verifyV2 = verify(apksigner, signed, "24", "27")
        val verifyV3 = verify(apksigner, signed, "34", null)
        checkScheme(verifyV2, "v2", signed)
        checkScheme(verifyV3, "v3", signed)
        checkCertificate(verifyV2 + "\n" + verifyV3, signed)

        sums.writeText(checksums(signed))
        logger.lifecycle("Signed APK: ${signed.path}")
        logger.lifecycle("Checksums: ${sums.path}")
    }

    private fun verify(apksigner: String, signed: File, minSdk: String, maxSdk: String?): String {
        val arguments = mutableListOf("verify", "--print-certs", "-v", "--min-sdk-version", minSdk)
        if (maxSdk != null) arguments += listOf("--max-sdk-version", maxSdk)
        val result = run(apksigner, arguments + signed.absolutePath, emptyMap())
        if (result.exitCode != 0) {
            signed.delete()
            throw GradleException("apksigner verify failed (exit ${result.exitCode}).\n${result.text}")
        }
        return result.text
    }

    private fun checkScheme(report: String, scheme: String, signed: File) {
        val ok = Regex("""Verified using $scheme scheme \(APK Signature Scheme $scheme\): true""").containsMatchIn(report)
        if (!ok) {
            signed.delete()
            throw GradleException("The signed APK does not verify with APK Signature Scheme $scheme.")
        }
    }

    private fun checkCertificate(report: String, signed: File) {
        val found = Regex("""certificate SHA-256 digest:\s*([0-9a-fA-F:]+)""")
            .findAll(report).map { normalize(it.groupValues[1]) }.toSet()
        val expected = normalize(expectedCertificateSha256.get())
        if (found.isEmpty() || found != setOf(expected)) {
            signed.delete()
            throw GradleException(
                "The signer certificate does not match the expected SHA-256 digest. " +
                    "Expected $expected but found ${found.joinToString().ifEmpty { "no certificate" }}. " +
                    "The signed APK was deleted. Check that NJ_KEYSTORE points to the NightJar release keystore.",
            )
        }
    }

    /** The draft lines stay as they are. Only the line of the signed APK is added or replaced. */
    private fun checksums(signed: File): String {
        val kept = draftChecksums.orNull?.asFile?.readLines().orEmpty()
            .filter { it.isNotBlank() && it.substringAfter("  ", "").trim().removePrefix("*") != signed.name }
        val lines = kept + "${sha256(signed)}  ${signed.name}"
        return lines.sortedBy { it.substringAfter("  ", it) }.joinToString("") { it + "\n" }
    }

    private fun findApksigner(): String {
        val sdk = androidSdk.orNull
            ?: throw GradleException("No Android SDK found. Set ANDROID_HOME or sdk.dir in local.properties.")
        val name = if (isWindows()) "apksigner.bat" else "apksigner"
        val tools = File(sdk, "build-tools").listFiles().orEmpty()
            .filter { File(it, name).isFile }
            .maxWithOrNull(compareBy({ versionKey(it.name) }, { it.name }))
            ?: throw GradleException("apksigner not found in $sdk/build-tools. Install the Android SDK build-tools.")
        return File(tools, name).absolutePath
    }

    private fun versionKey(name: String): Long =
        name.split('.', '-').take(VERSION_PARTS).fold(0L) { acc, part -> acc * VERSION_BASE + (part.toLongOrNull() ?: 0) }

    private class Result(val exitCode: Int, val text: String)

    private fun run(apksigner: String, arguments: List<String>, environment: Map<String, String>): Result {
        val command = if (isWindows()) listOf("cmd.exe", "/c", apksigner) + arguments else listOf(apksigner) + arguments
        val builder = ProcessBuilder(command).redirectErrorStream(true)
        builder.environment().putAll(environment)
        val process = builder.start()
        val text = process.inputStream.bufferedReader().readText()
        return Result(process.waitFor(), text)
    }

    private fun isWindows(): Boolean = System.getProperty("os.name").startsWith("Windows")

    private fun normalize(digest: String): String = digest.replace(":", "").trim().lowercase()

    private fun sha256(file: File): String {
        val md = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input ->
            val buffer = ByteArray(BUFFER_SIZE)
            while (true) {
                val read = input.read(buffer)
                if (read < 0) break
                md.update(buffer, 0, read)
            }
        }
        return md.digest().joinToString("") { "%02x".format(it) }
    }

    private companion object {
        const val SIGNED_APK_NAME = "nightjar-mast-release.apk"
        const val SUMS_NAME = "SHA256SUMS"
        const val SIGN_MIN_SDK = "24"
        const val PASSWORD_VARIABLE = "NJ_SIGN_KS_PASS"
        const val KEY_PASSWORD_VARIABLE = "NJ_SIGN_KEY_PASS"
        const val BUFFER_SIZE = 64 * 1024
        const val VERSION_PARTS = 3
        const val VERSION_BASE = 1000
    }
}
