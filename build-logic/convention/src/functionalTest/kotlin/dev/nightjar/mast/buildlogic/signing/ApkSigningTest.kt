package dev.nightjar.mast.buildlogic.signing

import com.google.common.truth.Truth.assertThat
import com.google.common.truth.Truth.assertWithMessage
import dev.nightjar.mast.buildlogic.SampleProject
import org.junit.Test
import java.io.File
import java.security.MessageDigest

/**
 * Offline APK signing in throwaway builds, with a throwaway keystore made by `keytool` and a tiny
 * APK in place of the real unsigned release APK. The real key never takes part.
 */
class ApkSigningTest {
    private val password = "throwaway-store-pass"
    // A PKCS12 keystore uses the store password for the key as well.
    private val keyPassword = password
    private val noSigningValues = mapOf(
        "NJ_KEYSTORE" to "",
        "NJ_KEY_ALIAS" to "",
        "NJ_KEYSTORE_PASSWORD" to "",
        "NJ_KEY_PASSWORD" to "",
    )

    @Test
    fun signReleaseFailsAndNamesEveryMissingValueWithoutPrintingAnyValue() {
        val sample = rootSample("signing-missing")
        val unsigned = unsignedApk(sample)

        val result = sample.buildAndFail(
            "signRelease",
            "-P$UNSIGNED=${unsigned.absolutePath}",
            environment = noSigningValues + mapOf("NJ_KEY_ALIAS" to "nightjar"),
        )

        assertThat(result.output).contains("NJ_KEYSTORE, NJ_KEYSTORE_PASSWORD, NJ_KEY_PASSWORD")
        assertThat(result.output).doesNotContain("NJ_KEY_ALIAS,")
        assertThat(sample.dir.resolve("build/release-signed/nightjar-mast-release.apk").exists()).isFalse()
    }

    @Test
    fun signReleaseSignsWithV2AndV3ChecksTheCertificateAndWritesChecksums() {
        val sample = rootSample("signing-ok")
        val unsigned = unsignedApk(sample)
        val keystore = newKeystore(sample)

        val result = sample.build(
            "signRelease",
            "-P$UNSIGNED=${unsigned.absolutePath}",
            "-P$EXPECTED=${certificateSha256(keystore)}",
            environment = signingEnvironment(keystore),
        )

        val folder = sample.dir.resolve("build/release-signed")
        val signed = folder.resolve("nightjar-mast-release.apk")
        assertWithMessage("signed APK").that(signed.isFile).isTrue()
        val sums = folder.resolve("SHA256SUMS").readText()
        assertThat(sums).isEqualTo("${sha256(signed)}  nightjar-mast-release.apk\n")
        assertThat(result.output).doesNotContain(password)
        assertThat(result.output).doesNotContain(keystore.absolutePath)
        assertThat(result.output).contains("the expected certificate digest is replaced by a Gradle property")
        assertThat(folder.walkTopDown().filter { it.isFile }.none { it.readBytes().containsText(password) }).isTrue()
    }

    @Test
    fun signReleaseKeepsTheDraftChecksumLinesAndReplacesOnlyTheSignedApkLine() {
        val sample = rootSample("signing-draft-sums")
        val unsigned = unsignedApk(sample)
        val keystore = newKeystore(sample)
        val other = "a".repeat(64)
        unsigned.resolveSibling("SHA256SUMS").writeText(
            "$other  nightjar-mast-data.zip\n${"b".repeat(64)}  nightjar-mast-release.apk\n",
        )

        sample.build(
            "signRelease",
            "-P$UNSIGNED=${unsigned.absolutePath}",
            "-P$EXPECTED=${certificateSha256(keystore)}",
            environment = signingEnvironment(keystore),
        )

        val signed = sample.dir.resolve("build/release-signed/nightjar-mast-release.apk")
        val sums = sample.dir.resolve("build/release-signed/SHA256SUMS").readText()
        assertThat(sums).isEqualTo("$other  nightjar-mast-data.zip\n${sha256(signed)}  nightjar-mast-release.apk\n")
    }

    @Test
    fun signReleaseNamesTheKeystoreValueWithoutItsPathWhenTheFileIsMissing() {
        val sample = rootSample("signing-no-file")
        val unsigned = unsignedApk(sample)

        val result = sample.buildAndFail(
            "signRelease",
            "-P$UNSIGNED=${unsigned.absolutePath}",
            environment = signingEnvironment(sample.dir.resolve("inputs/missing.p12")),
        )

        assertThat(result.output).contains("The NJ_KEYSTORE file does not exist.")
        assertThat(result.output).doesNotContain("missing.p12")
    }

    @Test
    fun signReleaseFailsAndDeletesTheApkWhenTheCertificateDigestDiffers() {
        val sample = rootSample("signing-wrong-key")
        val unsigned = unsignedApk(sample)
        val keystore = newKeystore(sample)

        // The pinned digest of the suite key is the default; the throwaway key does not match it.
        val result = sample.buildAndFail(
            "signRelease",
            "-P$UNSIGNED=${unsigned.absolutePath}",
            environment = signingEnvironment(keystore),
        )

        assertThat(result.output).contains("does not match the expected SHA-256 digest")
        assertThat(result.output).contains("ba4c89901c27d3fbd6b124842eb80cbaa3e8d3abe5f2a3b06925ac478f1b138a")
        assertThat(sample.dir.resolve("build/release-signed/nightjar-mast-release.apk").exists()).isFalse()
        assertThat(sample.dir.resolve("build/release-signed/SHA256SUMS").exists()).isFalse()
    }

    @Test
    fun signingValuesFallBackToLocalPropertiesWhenTheEnvironmentIsEmpty() {
        val sample = rootSample("signing-local-properties")
        val unsigned = unsignedApk(sample)
        val keystore = newKeystore(sample)
        val local = sample.dir.resolve("local.properties")
        local.appendText(
            "nj.keystore=${keystore.invariantSeparatorsPath.replace(":", "\\:")}\n" +
                "nj.keyAlias=nightjar\nnj.keystorePassword=$password\nnj.keyPassword=$keyPassword\n",
        )

        sample.build(
            "signRelease",
            "-P$UNSIGNED=${unsigned.absolutePath}",
            "-P$EXPECTED=${certificateSha256(keystore)}",
            environment = noSigningValues,
        )

        assertThat(sample.dir.resolve("build/release-signed/nightjar-mast-release.apk").isFile).isTrue()
    }

    @Test
    fun aPartialSetOfSigningValuesWarnsWithTheMissingNamesWhenAReleaseTaskIsRequested() {
        val sample = SampleProject("signing-partial")
            .module(":app", "nightjar.android.application")

        val result = sample.build(
            ":app:help",
            "--task",
            "assembleRelease",
            environment = noSigningValues + mapOf("NJ_KEYSTORE" to "keys.p12", "NJ_KEY_ALIAS" to "nightjar"),
        )

        assertThat(result.output).contains("the release APK stays unsigned. Missing: NJ_KEYSTORE_PASSWORD, NJ_KEY_PASSWORD.")
        assertThat(result.output).doesNotContain("keys.p12")
    }

    @Test
    fun anEmptySetOrANormalBuildPrintsNoSigningWarning() {
        val sample = SampleProject("signing-quiet")
            .module(":app", "nightjar.android.application")

        val unset = sample.build(":app:help", "--task", "assembleRelease", environment = noSigningValues)
        val notRelease = sample.build(
            ":app:help",
            environment = noSigningValues + mapOf("NJ_KEYSTORE" to "keys.p12"),
        )

        assertThat(unset.output).doesNotContain("Signing values are incomplete")
        assertThat(notRelease.output).doesNotContain("Signing values are incomplete")
    }

    private fun rootSample(name: String): SampleProject = SampleProject(name)

    private fun signingEnvironment(keystore: File): Map<String, String> = mapOf(
        "NJ_KEYSTORE" to keystore.absolutePath,
        "NJ_KEY_ALIAS" to "nightjar",
        "NJ_KEYSTORE_PASSWORD" to password,
        "NJ_KEY_PASSWORD" to keyPassword,
    )

    /** A tiny unsigned APK with a binary manifest, linked with aapt2 from the SDK build-tools. */
    private fun unsignedApk(sample: SampleProject): File {
        val sdk = File(System.getProperty("nightjar.androidSdk") ?: error("No Android SDK found."))
        val exe = if (windows()) "aapt2.exe" else "aapt2"
        val aapt2 = File(sdk, "build-tools").listFiles().orEmpty().filter { File(it, exe).isFile }.maxByOrNull { it.name }
            ?.resolve(exe) ?: error("aapt2 not found in the SDK build-tools.")
        val androidJar = File(sdk, "platforms").listFiles().orEmpty().map { File(it, "android.jar") }
            .filter { it.isFile }.maxByOrNull { it.parentFile.name } ?: error("android.jar not found in the SDK platforms.")
        val inputs = sample.dir.resolve("inputs").apply { mkdirs() }
        val manifest = inputs.resolve("AndroidManifest.xml")
        manifest.writeText(
            """<?xml version="1.0" encoding="utf-8"?>
            |<manifest xmlns:android="http://schemas.android.com/apk/res/android" package="dev.nightjar.sample">
            |    <uses-sdk android:minSdkVersion="34" />
            |    <application />
            |</manifest>
            |""".trimMargin(),
        )
        val file = inputs.resolve("app-release-unsigned.apk")
        val process = ProcessBuilder(
            aapt2.absolutePath, "link", "-o", file.absolutePath, "--manifest", manifest.absolutePath, "-I", androidJar.absolutePath,
        ).redirectErrorStream(true).start()
        val text = process.inputStream.bufferedReader().readText()
        check(process.waitFor() == 0) { "aapt2 failed: $text" }
        return file
    }

    private fun newKeystore(sample: SampleProject): File {
        val keystore = sample.dir.resolve("inputs/throwaway.p12")
        keystore.parentFile.mkdirs()
        keytool(
            "-genkeypair", "-alias", "nightjar", "-keyalg", "RSA", "-keysize", "2048",
            "-storetype", "PKCS12", "-keystore", keystore.absolutePath,
            "-storepass", password, "-keypass", keyPassword,
            "-dname", "CN=Throwaway", "-validity", "30",
        )
        return keystore
    }

    private fun certificateSha256(keystore: File): String {
        val listing = keytool(
            "-list", "-v", "-alias", "nightjar", "-keystore", keystore.absolutePath, "-storepass", password,
        )
        return Regex("""SHA256:\s*([0-9A-F:]+)""").find(listing)?.groupValues?.get(1)
            ?: error("keytool printed no SHA256 line.")
    }

    private fun keytool(vararg arguments: String): String {
        val executable = File(System.getProperty("java.home"), "bin/keytool" + if (windows()) ".exe" else "")
        val process = ProcessBuilder(listOf(executable.absolutePath) + arguments).redirectErrorStream(true).start()
        val text = process.inputStream.bufferedReader().readText()
        check(process.waitFor() == 0) { "keytool failed: $text" }
        return text
    }

    private fun windows(): Boolean = System.getProperty("os.name").startsWith("Windows")

    private fun sha256(file: File): String =
        MessageDigest.getInstance("SHA-256").digest(file.readBytes()).joinToString("") { "%02x".format(it) }

    private fun ByteArray.containsText(text: String): Boolean = String(this, Charsets.ISO_8859_1).contains(text)

    private companion object {
        const val UNSIGNED = "nightjar.signing.unsignedApk"
        const val EXPECTED = "nightjar.signing.expectedCertSha256"
    }
}
