package dev.nightjar.mast.buildlogic.datasign

import com.google.common.truth.Truth.assertThat
import com.google.common.truth.Truth.assertWithMessage
import dev.nightjar.mast.buildlogic.SampleProject
import org.gradle.testkit.runner.TaskOutcome
import org.junit.Test
import java.io.File
import java.security.KeyFactory
import java.security.KeyPairGenerator
import java.security.Signature
import java.security.spec.X509EncodedKeySpec
import java.util.Base64

/** Data signing in a throwaway app module. Release keys are generated in the test and never leave the build. */
class DataSigningTest {
    private val profile = "{\"name\":\"sample profile\"}\n"
    private val bundle = "title: sample analyzer\n"

    private class ThrowawayKey {
        private val pair = KeyPairGenerator.getInstance("Ed25519").generateKeyPair()
        val privateText: String = Base64.getEncoder().encodeToString(pair.private.encoded)
        val publicText: String = Base64.getEncoder().encodeToString(pair.public.encoded)
    }

    private val libraryMap = "f3 map bytes\n"

    private fun sample(name: String, exempt: String? = null): SampleProject = SampleProject(name)
        .module(":app", "nightjar.android.application", "dependencies {\n    implementation(project(\":core:store\"))\n}")
        .module(":core:store", "nightjar.android.library")
        .file("core/store/src/main/assets/f3/library.map", libraryMap)
        .apply { if (exempt != null) file("fastlane/release/unsigned-assets.txt", exempt) }
        .file(
            "app/src/main/AndroidManifest.xml",
            """
            <?xml version="1.0" encoding="utf-8"?>
            <manifest xmlns:android="http://schemas.android.com/apk/res/android">
                <application android:label="Sample" />
            </manifest>
            """,
        )
        .file("app/src/main/assets/profiles/sample.json", profile)
        .file("app/src/main/assets/analyzers/sample.yaml", bundle)

    private fun verifies(publicKey: String, data: ByteArray, signature: ByteArray): Boolean {
        val key = KeyFactory.getInstance("Ed25519").generatePublic(X509EncodedKeySpec(Base64.getDecoder().decode(publicKey)))
        return Signature.getInstance("Ed25519").run {
            initVerify(key)
            update(data)
            verify(signature)
        }
    }

    @Test
    fun releaseSigningWritesOneDetachedSignaturePerFileThatVerifiesWithTheReleaseKey() {
        val key = ThrowawayKey()
        val sample = sample("data-sign-release")
        val env = mapOf("NJ_DATA_SIGNING_KEY" to key.privateText)

        val first = sample.build(":app:nightjarSignData", environment = env)
        assertThat(first.task(":app:nightjarSignDataRelease")?.outcome).isEqualTo(TaskOutcome.SUCCESS)
        assertThat(first.output).doesNotContain(key.privateText)

        mapOf("profiles/sample.json" to profile, "analyzers/sample.yaml" to bundle).forEach { (path, text) ->
            val signature = signedAsset(sample, "release", "$path.sig")
            assertThat(signature.readBytes()).hasLength(64)
            assertThat(verifies(key.publicText, text.toByteArray(), signature.readBytes())).isTrue()
        }
        assertThat(signedAsset(sample, "release", "security/data-signing.pub").readText()).isEqualTo(key.publicText)

        // Deterministic: a second run from scratch gives the same bytes.
        fun snapshot() = listOf("profiles/sample.json.sig", "analyzers/sample.yaml.sig")
            .associateWith { signedAsset(sample, "release", it).readBytes().toList() }
        val before = snapshot()
        sample.build(":app:nightjarSignDataRelease", "--rerun-tasks", environment = env)
        assertThat(snapshot()).isEqualTo(before)
    }

    @Test
    fun releaseSigningWithoutAKeyWarnsByNameAndLeavesTheFilesUnsigned() {
        val sample = sample("data-sign-no-key")
        val result = sample.build(":app:nightjarSignData", environment = mapOf("NJ_DATA_SIGNING_KEY" to ""))
        assertThat(result.output).contains("NJ_DATA_SIGNING_KEY")
        assertThat(signedAsset(sample, "release", "profiles/sample.json").isFile).isTrue()
        assertThat(signedFile(sample, "release", "profiles/sample.json.sig")).isNull()
        assertThat(signedFile(sample, "release", "security/data-signing.pub")).isNull()
    }

    @Test
    fun releaseSigningWithoutAKeyFailsWhenSigningIsRequired() {
        val result = sample("data-sign-required").buildAndFail(
            ":app:nightjarSignData",
            "-Pnightjar.requireDataSigning=true",
            environment = mapOf("NJ_DATA_SIGNING_KEY" to ""),
        )
        assertThat(result.output).contains("NJ_DATA_SIGNING_KEY")
    }

    @Test
    fun aBadReleaseKeyFailsWithoutEchoingIt() {
        val bad = Base64.getEncoder().encodeToString("definitely-not-a-key-0123456789".toByteArray())
        val result = sample("data-sign-bad-key").buildAndFail(":app:nightjarSignData", environment = mapOf("NJ_DATA_SIGNING_KEY" to bad))
        assertThat(result.output).contains("not valid")
        assertThat(result.output).doesNotContain(bad)
    }

    @Test
    fun debugBuildsUseAGeneratedDebugKeyAndOnlyDebugVariantsEmbedItsPublicKey() {
        val release = ThrowawayKey()
        val sample = sample("data-sign-debug")
        val env = mapOf("NJ_DATA_SIGNING_KEY" to release.privateText)

        sample.build(":app:nightjarSignDataDebug", ":app:nightjarSignDataRelease", environment = env)

        val keyFile = sample.dir.resolve("build/nightjar/data-signing-debug.key")
        assertWithMessage("debug key under build/ at the repository root").that(keyFile.isFile).isTrue()
        val debugPublic = signedAsset(sample, "debug", "security/data-signing.pub").readText()
        assertThat(debugPublic).isNotEqualTo(release.publicText)
        assertThat(signedAsset(sample, "release", "security/data-signing.pub").readText()).isEqualTo(release.publicText)

        val debugSignature = signedAsset(sample, "debug", "profiles/sample.json.sig").readBytes()
        assertThat(verifies(debugPublic, profile.toByteArray(), debugSignature)).isTrue()
        assertThat(verifies(release.publicText, profile.toByteArray(), debugSignature)).isFalse()

        // The debug key is created once and kept.
        val keyBefore = keyFile.readText()
        sample.build(":app:nightjarSignDataDebug", "--rerun-tasks", environment = env)
        assertThat(keyFile.readText()).isEqualTo(keyBefore)
    }

    @Test
    fun aDebugBuildNeedsNoReleaseKey() {
        val result = sample("data-sign-debug-only").build(":app:nightjarSignDataDebug", environment = mapOf("NJ_DATA_SIGNING_KEY" to ""))
        assertThat(result.task(":app:nightjarSignDataDebug")?.outcome).isEqualTo(TaskOutcome.SUCCESS)
    }

    @Test
    fun aDataFileFromALibraryModuleGetsASignature() {
        val key = ThrowawayKey()
        val sample = sample("data-sign-library")
        sample.build(":app:nightjarSignDataRelease", environment = mapOf("NJ_DATA_SIGNING_KEY" to key.privateText))
        val signature = signedAsset(sample, "release", "f3/library.map.sig").readBytes()
        assertThat(verifies(key.publicText, libraryMap.toByteArray(), signature)).isTrue()
    }

    @Test
    fun aFileThatMatchesAnExemptPatternGetsNoSignature() {
        val key = ThrowawayKey()
        val sample = sample("data-sign-exempt", exempt = "# comment\nanalyzers/*.yaml\n")
        sample.build(":app:nightjarSignDataRelease", environment = mapOf("NJ_DATA_SIGNING_KEY" to key.privateText))
        assertThat(signedAsset(sample, "release", "analyzers/sample.yaml").isFile).isTrue()
        assertThat(signedFile(sample, "release", "analyzers/sample.yaml.sig")).isNull()
        assertThat(signedFile(sample, "release", "profiles/sample.json.sig")).isNotNull()
    }

    /** A file of the signed assets of [variant], found by its path under the output of the sign task. */
    private fun signedFile(sample: SampleProject, variant: String, path: String): File? {
        val capital = variant.replaceFirstChar { it.uppercase() }
        return sample.dir.resolve("app/build").walkTopDown().firstOrNull {
            val name = it.invariantSeparatorsPath
            it.isFile && "/nightjarSignData$capital/" in name && name.endsWith("/$path")
        }
    }

    private fun signedAsset(sample: SampleProject, variant: String, path: String): File {
        val file = signedFile(sample, variant, path)
        assertWithMessage("signed $variant asset $path").that(file).isNotNull()
        return file!!
    }
}
