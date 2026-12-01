package dev.nightjar.mast.lintrules

import com.android.tools.lint.checks.infrastructure.ProjectDescription
import com.android.tools.lint.checks.infrastructure.TestFile
import com.android.tools.lint.checks.infrastructure.TestFiles.java
import com.android.tools.lint.checks.infrastructure.TestFiles.kotlin
import com.android.tools.lint.checks.infrastructure.TestLintTask
import com.android.tools.lint.checks.infrastructure.TestLintTask.lint
import com.android.tools.lint.checks.infrastructure.TestMode

/**
 * A lint project that lives in the given module folder, for example "net/downloader". The module
 * folder is part of every file path, like in the repository.
 */
internal fun moduleProject(module: String, vararg files: TestFile): ProjectDescription =
    ProjectDescription(*files).name(module)

internal fun lintInModule(module: String, vararg files: TestFile): TestLintTask =
    lint().projects(moduleProject(module, *files)).allowMissingSdk().skipTestModes(TestMode.IMPORT_ALIAS)

/** Small stand-ins for platform and library classes, so the tests need no Android SDK. */
internal object Stubs {
    val androidLog: TestFile = java(
        """
        package android.util;
        public final class Log {
            public static int d(String tag, String msg) { return 0; }
            public static int e(String tag, String msg) { return 0; }
        }
        """,
    ).indented()

    val webView: TestFile = java(
        """
        package android.webkit;
        public class WebView {
            public void loadUrl(String url) {}
        }
        """,
    ).indented()

    val androidColor: TestFile = java(
        """
        package android.graphics;
        public class Color {
            public static final int RED = 0xFFFF0000;
            public static int parseColor(String colorString) { return 0; }
        }
        """,
    ).indented()

    val composeColor: TestFile = kotlin(
        """
        package androidx.compose.ui.graphics

        @JvmInline
        value class Color(val value: ULong) {
            companion object {
                val Red: Color = Color(0xFFFF0000UL)
                val Transparent: Color = Color(0x00000000UL)
            }
        }

        fun Color(color: Long): Color = Color(color.toULong())
        """,
    ).indented()

    val androidOs: TestFile = java(
        """
        package android.system;
        public final class Os {
            public static int socket(int domain, int type, int protocol) { return 0; }
        }
        """,
    ).indented()

    val okHttpClient: TestFile = java(
        """
        package okhttp3;
        public class OkHttpClient {}
        """,
    ).indented()
}
