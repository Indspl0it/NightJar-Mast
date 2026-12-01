package dev.nightjar.mast.hook.lint

import com.android.tools.lint.checks.infrastructure.TestFile
import com.android.tools.lint.checks.infrastructure.TestFiles.java
import com.android.tools.lint.checks.infrastructure.TestFiles.kotlin
import com.android.tools.lint.checks.infrastructure.TestLintResult
import com.android.tools.lint.checks.infrastructure.TestLintTask.lint
import com.android.tools.lint.checks.infrastructure.TestMode
import com.android.tools.lint.client.api.LintClient
import org.junit.Assert.assertEquals
import org.junit.Test

class PayloadIsolationDetectorTest {
    // Only the default test mode runs. The other modes rewrite the source (fully qualified names,
    // type aliases, extra parentheses), which moves references across lines. The rule reports at
    // most one problem for each line, so the error count would change with the mode. Alias imports
    // have their own test below.
    private fun lintFiles(vararg files: TestFile, allowCompilationErrors: Boolean = false): TestLintResult =
        lint()
            .files(*Stubs.all.toTypedArray(), *files)
            .issues(PayloadIsolationDetector.ISSUE)
            .allowMissingSdk()
            .allowCompilationErrors(allowCompilationErrors)
            .testModes(TestMode.DEFAULT)
            .run()

    private fun payload(fileName: String, source: String): TestFile =
        kotlin("$MAIN_KOTLIN/dev/nightjar/mast/hook/payload/$fileName", source).indented()

    @Test
    fun aSeededHiltImportInThePayloadFailsLint() {
        lintFiles(
            payload(
                "Collector.kt",
                """
                package dev.nightjar.mast.hook.payload

                import dagger.hilt.android.AndroidEntryPoint

                class Collector
                """,
            ),
        )
            .expectErrorCount(1)
            .expectContains("NjHookPayloadIsolation")
            .expectContains("Hilt")
    }

    @Test
    fun aComposeImportInAPluginFailsLint() {
        lintFiles(
            kotlin(
                "$MAIN_KOTLIN/dev/nightjar/mast/hook/plugins/oplus/KeylogPlugin.kt",
                """
                package dev.nightjar.mast.hook.plugins.oplus

                import androidx.compose.runtime.Composable

                class KeylogPlugin
                """,
            ).indented(),
        )
            .expectErrorCount(1)
            .expectContains("Compose code")
    }

    @Test
    fun coreApiCoreRuntimeAndAppImportsFailLint() {
        lintFiles(
            payload(
                "Sample.kt",
                """
                package dev.nightjar.mast.hook.payload

                import dev.nightjar.mast.R
                import dev.nightjar.mast.core.api.EventBus
                import dev.nightjar.mast.detection.Detector

                class Sample
                """,
            ),
        )
            .expectErrorCount(3)
            .expectContains("part of the app module")
            .expectContains("part of :core:api")
            .expectContains("part of a :core runtime module")
    }

    @Test
    fun aStarImportOfAForbiddenPackageFailsLint() {
        lintFiles(
            payload(
                "Sample.kt",
                """
                package dev.nightjar.mast.hook.payload

                import dagger.hilt.android.*

                class Sample
                """,
            ),
        ).expectErrorCount(1)
    }

    @Test
    fun anAliasImportFailsLint() {
        lintFiles(
            payload(
                "Sample.kt",
                """
                package dev.nightjar.mast.hook.payload

                import dev.nightjar.mast.detection.Detector as Finder

                class Sample
                """,
            ),
        ).expectErrorCount(1)
    }

    @Test
    fun aFullyQualifiedNameWithoutImportFailsLint() {
        lintFiles(
            payload(
                "Build.kt",
                """
                package dev.nightjar.mast.hook.payload

                fun build(): Any = dev.nightjar.mast.detection.Detector()
                """,
            ),
        ).expectErrorCount(1)
    }

    @Test
    fun aFullyQualifiedNameThatDoesNotResolveFailsLint() {
        lintFiles(
            payload(
                "Build.kt",
                """
                package dev.nightjar.mast.hook.payload

                fun build(): Any = dev.nightjar.mast.policy.MissingClass()
                """,
            ),
            allowCompilationErrors = true,
        )
            .expectErrorCount(1)
            .expectContains("dev.nightjar.mast.policy.MissingClass")
    }

    @Test
    fun aQualifiedAnnotationAndSuperTypeFailLint() {
        lintFiles(
            payload(
                "Wiring.kt",
                """
                package dev.nightjar.mast.hook.payload

                @dagger.Module
                class Wiring : dev.nightjar.mast.detection.Detector()
                """,
            ),
        ).expectErrorCount(2)
    }

    @Test
    fun aForbiddenTypeArgumentFailsLint() {
        lintFiles(
            payload(
                "Buses.kt",
                """
                package dev.nightjar.mast.hook.payload

                fun buses(): List<dev.nightjar.mast.core.api.EventBus> = emptyList()
                """,
            ),
        ).expectErrorCount(1)
    }

    @Test
    fun aCallThatReturnsAForbiddenTypeFailsLint() {
        lintFiles(
            payload(
                "Use.kt",
                """
                package dev.nightjar.mast.hook.payload

                import dev.nightjar.mast.hook.core.leakDetector

                fun use() {
                    leakDetector()
                }
                """,
            ),
        )
            .expectErrorCount(1)
            .expectContains("dev.nightjar.mast.detection.Detector")
    }

    @Test
    fun javaFilesInThePayloadAreCheckedToo() {
        lintFiles(
            java(
                "$MAIN_JAVA/dev/nightjar/mast/hook/payload/JavaWiring.java",
                """
                package dev.nightjar.mast.hook.payload;

                import dagger.Module;

                @Module
                public class JavaWiring {}
                """,
            ).indented(),
        ).expectErrorCount(2)
    }

    @Test
    fun theFolderDecidesWhenThePackageStatementIsWrong() {
        lintFiles(
            payload(
                "Odd.kt",
                """
                package dev.nightjar.mast.hook.odd

                import dagger.Module

                class Odd
                """,
            ),
        ).expectErrorCount(1)
    }

    @Test
    fun theAllowedModulesPass() {
        lintFiles(
            kotlin(
                "$MAIN_KOTLIN/dev/nightjar/mast/hook/plugins/phone/PhonePlugin.kt",
                """
                package dev.nightjar.mast.hook.plugins.phone

                import de.robv.android.xposed.XposedHelpers
                import dev.nightjar.mast.dal.api.HookConstants
                import dev.nightjar.mast.hook.core.HookPlugin
                import nightjar.contract.v1.NormalizedEvent

                class PhonePlugin : HookPlugin {
                    override val id: String = HookConstants.PHONE_PROCESS

                    fun find(loader: ClassLoader): Class<*> = XposedHelpers.findClass("com.android.phone.App", loader)

                    fun event(): NormalizedEvent = NormalizedEvent(seq = 1L)
                }
                """,
            ).indented(),
        ).expectClean()
    }

    @Test
    fun localNamesThatLookLikeForbiddenPackagesPass() {
        lintFiles(
            payload(
                "Names.kt",
                """
                package dev.nightjar.mast.hook.payload

                fun size(dagger: List<Int>): Int = dagger.size

                fun length(): Int {
                    val compose = "text"
                    return compose.length
                }
                """,
            ),
        ).expectClean()
    }

    @Test
    fun codeOutsideTheIsolatedPackagesIsNotChecked() {
        lintFiles(
            kotlin(
                "$MAIN_KOTLIN/dev/nightjar/mast/hook/core/Wiring.kt",
                """
                package dev.nightjar.mast.hook.core

                import dagger.Module

                @Module
                class Wiring
                """,
            ).indented(),
        ).expectClean()
    }

    @Test
    fun testSourcesAreNotChecked() {
        lintFiles(
            kotlin(
                "src/test/kotlin/dev/nightjar/mast/hook/payload/CollectorTest.kt",
                """
                package dev.nightjar.mast.hook.payload

                import dev.nightjar.mast.core.api.EventBus

                class CollectorTest
                """,
            ).indented(),
        ).expectClean()
    }

    @Test
    fun aSuppressAnnotationDoesNotSilenceTheRule() {
        lintFiles(
            payload(
                "Suppressed.kt",
                """
                package dev.nightjar.mast.hook.payload

                @Suppress("NjHookPayloadIsolation")
                fun build(): Any = dev.nightjar.mast.detection.Detector()
                """,
            ),
        )
            // No exact count: lint can also report that the annotation tries to suppress an issue
            // that does not allow it. The rule's own error must be present.
            .expectContains("[NjHookPayloadIsolation]")
            .expectContains("must not use dev.nightjar.mast.detection.Detector")
    }

    @Test
    fun theIssueAcceptsNoSuppressAnnotation() {
        assertEquals(emptyList<String>(), PayloadIsolationDetector.ISSUE.suppressNames?.toList())
    }

    @Test
    fun aPackageFolderNamedSrcTestBelowTheMainSourcesIsStillChecked() {
        lintFiles(
            payload(
                "src/test/Leak.kt",
                """
                package dev.nightjar.mast.hook.payload.src.test

                import dagger.Module

                class Leak
                """,
            ),
        ).expectErrorCount(1)
    }

    @Test
    fun theRegistryHoldsTheRule() {
        // An issue registry reads the lint client name. The lint() harness sets it, a plain test must.
        if (!LintClient.isClientNameInitialized()) LintClient.clientName = LintClient.CLIENT_UNIT_TESTS
        assertEquals(listOf(PayloadIsolationDetector.ISSUE), HookLintRegistry().issues)
    }

    private companion object {
        const val MAIN_KOTLIN = "src/main/kotlin"
        const val MAIN_JAVA = "src/main/java"
    }
}

/** Small stand-ins for the forbidden and the allowed classes, so the tests need no real libraries. */
private object Stubs {
    private fun mainKotlin(path: String, source: String): TestFile = kotlin("src/main/kotlin/$path", source).indented()

    private fun mainJava(path: String, source: String): TestFile = java("src/main/java/$path", source).indented()

    val all: List<TestFile> = listOf(
        mainJava(
            "dagger/Module.java",
            """
            package dagger;
            public @interface Module {}
            """,
        ),
        mainJava(
            "dagger/hilt/android/AndroidEntryPoint.java",
            """
            package dagger.hilt.android;
            public @interface AndroidEntryPoint {}
            """,
        ),
        mainKotlin(
            "androidx/compose/runtime/Composable.kt",
            """
            package androidx.compose.runtime

            annotation class Composable
            """,
        ),
        mainKotlin(
            "dev/nightjar/mast/detection/Detector.kt",
            """
            package dev.nightjar.mast.detection

            open class Detector
            """,
        ),
        mainKotlin(
            "dev/nightjar/mast/core/api/EventBus.kt",
            """
            package dev.nightjar.mast.core.api

            interface EventBus
            """,
        ),
        mainJava(
            "dev/nightjar/mast/R.java",
            """
            package dev.nightjar.mast;
            public final class R {}
            """,
        ),
        mainKotlin(
            "dev/nightjar/mast/hook/core/HookPlugin.kt",
            """
            package dev.nightjar.mast.hook.core

            import dev.nightjar.mast.detection.Detector

            interface HookPlugin {
                val id: String
            }

            fun leakDetector(): Detector = Detector()
            """,
        ),
        mainKotlin(
            "dev/nightjar/mast/dal/api/HookConstants.kt",
            """
            package dev.nightjar.mast.dal.api

            object HookConstants {
                const val PHONE_PROCESS: String = "com.android.phone"
            }
            """,
        ),
        mainKotlin(
            "nightjar/contract/v1/NormalizedEvent.kt",
            """
            package nightjar.contract.v1

            class NormalizedEvent(val seq: Long)
            """,
        ),
        mainJava(
            "de/robv/android/xposed/XposedHelpers.java",
            """
            package de.robv.android.xposed;
            public final class XposedHelpers {
                public static Class<?> findClass(String className, ClassLoader classLoader) { return null; }
            }
            """,
        ),
    )
}
