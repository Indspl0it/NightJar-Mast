package dev.nightjar.mast.buildlogic.repro

import com.google.common.truth.Truth.assertThat
import com.google.common.truth.Truth.assertWithMessage
import dev.nightjar.mast.buildlogic.SampleProject
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.zip.ZipFile

class ReproducibleBuildsFunctionalTest {
    @get:Rule
    val folder = TemporaryFolder()

    @Test
    fun theRootProjectListsTheVerifyReproducibleTask() {
        val sample = SampleProject("repro-register")

        val listed = sample.build("tasks", "--group", "nightjar").output

        assertThat(listed).contains("verifyReproducible - ")
    }

    @Test
    fun theBuildRootPropertyMovesProjectOutputIntoItsOwnFolder() {
        val sample = contextSample("repro-build-root")
        val root = folder.newFolder("out")

        sample.build(":core:context:jar", "-P$BUILD_ROOT_PROPERTY=${root.absolutePath}")

        assertWithMessage("jar under the build root").that(jarsUnder(root)).isNotEmpty()
        assertWithMessage("no output in the module folder")
            .that(sample.dir.resolve("core/context/build").exists()).isFalse()
    }

    @Test
    fun twoBuildsInSeparateOutputFoldersGiveTheSameJarBytes() {
        val sample = contextSample("repro-jar")
        val first = folder.newFolder("first")
        val second = folder.newFolder("second")

        sample.build(":core:context:jar", "-P$BUILD_ROOT_PROPERTY=${first.absolutePath}")
        sample.build(":core:context:jar", "-P$BUILD_ROOT_PROPERTY=${second.absolutePath}")

        assertThat(jarsUnder(first).single().readBytes()).isEqualTo(jarsUnder(second).single().readBytes())
    }

    @Test
    fun theReleaseApkHasNoVcsInfoAndDependencyInfoIsOff() {
        val sample = SampleProject("repro-app")
            .module(
                ":app",
                "nightjar.android.application",
                """
                afterEvaluate {
                    val android = extensions.getByType(com.android.build.api.dsl.ApplicationExtension::class.java)
                    val inApk = android.dependenciesInfo.includeInApk
                    val inBundle = android.dependenciesInfo.includeInBundle
                    val vcs = android.buildTypes.getByName("release").vcsInfo.include
                    tasks.register("printReproSettings") {
                        doLast { println("repro inApk=${'$'}inApk inBundle=${'$'}inBundle vcs=${'$'}vcs") }
                    }
                }
                """,
            )
            .file(
                "app/src/main/AndroidManifest.xml",
                "<?xml version=\"1.0\" encoding=\"utf-8\"?>\n<manifest xmlns:android=\"http://schemas.android.com/apk/res/android\">\n" +
                    "    <application android:label=\"Sample\" />\n</manifest>\n",
            )
            .file(
                "app/src/main/kotlin/dev/nightjar/mast/app/ModuleMarker.kt",
                "package dev.nightjar.mast.app\n\ninternal object ModuleMarker\n",
            )

        val printed = sample.build(":app:printReproSettings", ":app:assembleRelease").output
        assertThat(printed).contains("repro inApk=false inBundle=false vcs=false")

        val apks = sample.dir.resolve("app/build/outputs/apk/release").listFiles { f -> f.extension == "apk" }.orEmpty()
        assertWithMessage("release APK").that(apks).isNotEmpty()
        ZipFile(apks.first()).use { zip ->
            val names = zip.entries().asSequence().map { it.name }.toList()
            assertThat(names).doesNotContain("META-INF/version-control-info.textproto")
        }
    }

    private fun contextSample(name: String): SampleProject = SampleProject(name)
        .module(":core:context", "nightjar.jvm.library")
        .file(
            "core/context/src/main/kotlin/dev/nightjar/mast/context/Marker.kt",
            "package dev.nightjar.mast.context\n\ninternal object Marker\n",
        )

    private fun jarsUnder(root: File): List<File> =
        root.resolve("core.context").walkTopDown().filter { it.isFile && it.extension == "jar" }.toList()
}
