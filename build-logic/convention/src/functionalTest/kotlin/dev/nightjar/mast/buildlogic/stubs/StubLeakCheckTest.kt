package dev.nightjar.mast.buildlogic.stubs

import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.buildlogic.SampleProject
import org.gradle.testkit.runner.TaskOutcome
import org.junit.Test

/** Builds a sample app with a stub project and checks the release APK scan in a throwaway build. */
class StubLeakCheckTest {
    @Test
    fun aReleaseApkWithoutStubClassesPasses() {
        val sample = sample("stub-leak-clean")

        val result = sample.build(":app:checkNoStubsInApk")

        assertThat(result.task(":app:checkReleaseNoStubsInApk")?.outcome).isEqualTo(TaskOutcome.SUCCESS)
        // The check takes the APK artifact, which packageRelease builds; assembleRelease is not needed.
        assertThat(result.task(":app:packageRelease")?.outcome).isEqualTo(TaskOutcome.SUCCESS)
    }

    @Test
    fun aReleaseApkWithAStubClassFailsAndNamesTheClass() {
        val sample = sample("stub-leak-found")
            .file(
                "app/src/main/java/dev/nightjar/mast/hiddenapistubs/Leaked.java",
                """
                package dev.nightjar.mast.hiddenapistubs;

                public final class Leaked {
                }
                """,
            )

        val result = sample.buildAndFail(":app:checkNoStubsInApk")

        assertThat(result.output).contains("The release APK holds 1 stub class(es)")
        assertThat(result.output).contains("dev.nightjar.mast.hiddenapistubs.Leaked")
        assertThat(result.output).contains("compileOnly(project(...))")
    }

    @Test
    fun aDeliberateImplementationOfAStubIsRefused() {
        val sample = sample(
            "stub-leak-implementation",
            appDependencies = "implementation(project(\":hiddenapi-stubs\"))",
        )

        val result = sample.buildAndFail(":app:checkNoStubsInApk")

        assertThat(result.output).contains(":app declares stub project :hiddenapi-stubs on")
    }

    @Test
    fun staticChecksRunTheLeakCheckOfEveryApplication() {
        val sample = sample("stub-leak-wiring")

        val result = sample.build("nightjarStaticChecks", "--dry-run")

        assertThat(result.output).contains(":app:checkNoStubsInApk")
    }

    private fun sample(name: String, appDependencies: String = ""): SampleProject = SampleProject(name)
        .module(":app", "nightjar.android.application", "dependencies {\n    $appDependencies\n}")
        .file(
            "app/src/main/AndroidManifest.xml",
            """
            <?xml version="1.0" encoding="utf-8"?>
            <manifest xmlns:android="http://schemas.android.com/apk/res/android">
                <application android:name="dev.nightjar.mast.app.SampleApplication" android:label="Sample" />
            </manifest>
            """,
        )
        .file(
            "app/src/main/kotlin/dev/nightjar/mast/app/SampleApplication.kt",
            """
            package dev.nightjar.mast.app

            import android.app.Application
            import dagger.hilt.android.HiltAndroidApp

            @HiltAndroidApp
            class SampleApplication : Application()
            """,
        )
        .module(":hiddenapi-stubs", "nightjar.compileonly.stubs")
        .file(
            "hiddenapi-stubs/src/main/java/dev/nightjar/mast/hiddenapistubs/HiddenRadio.java",
            """
            package dev.nightjar.mast.hiddenapistubs;

            public final class HiddenRadio {
                public static int version() {
                    throw new RuntimeException("Stub!");
                }
            }
            """,
        )
}
