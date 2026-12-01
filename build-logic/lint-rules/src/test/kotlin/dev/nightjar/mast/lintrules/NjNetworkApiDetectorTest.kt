package dev.nightjar.mast.lintrules

import com.android.tools.lint.checks.infrastructure.TestFiles.kotlin
import org.junit.Test

class NjNetworkApiDetectorTest {
    private fun check(path: String, source: String) = lintInModule(
        path.substringBefore("/src/"),
        Stubs.webView,
        Stubs.okHttpClient,
        kotlin(source).indented(),
    )
        .issues(NjNetworkApiDetector.ISSUE)
        .run()

    private val offender = """
        package dev.nightjar.mast.sample

        import android.webkit.WebView
        import java.net.Socket
        import java.net.URL
        import okhttp3.OkHttpClient

        fun connect(view: WebView) {
            URL("https://example.org").openConnection()
            Socket("example.org", 80)
            view.loadUrl("https://example.org")
            OkHttpClient()
        }
    """.trimIndent()

    @Test
    fun codeOutsideTheDownloaderIsReported() {
        check("core/detection/src/main/kotlin/dev/nightjar/mast/sample/Connect.kt", offender)
            .expectErrorCount(5)
    }

    @Test
    fun theDownloaderModuleMayUseTheSameCalls() {
        check("net/downloader/src/main/kotlin/dev/nightjar/mast/sample/Connect.kt", offender)
            .expectClean()
    }

    @Test
    fun theMapModuleIsReportedAlthoughMapLibreBringsOkHttp() {
        // The classpath exception for MapLibre does not let the map code call an HTTP client.
        check("ui/feature-map/src/main/kotlin/dev/nightjar/mast/ui/map/Connect.kt", offender)
            .expectErrorCount(5)
    }

    @Test
    fun aDirectOkHttpCallInTheMapModuleIsReported() {
        check(
            "ui/feature-map/src/main/kotlin/dev/nightjar/mast/ui/map/Tiles.kt",
            """
            package dev.nightjar.mast.ui.map

            import okhttp3.OkHttpClient

            fun tileClient(): Any = OkHttpClient()
            """.trimIndent(),
        ).expectErrorCount(2)
    }

    @Test
    fun aFullyQualifiedOkHttpCallWithoutAnImportIsReported() {
        check(
            "ui/feature-map/src/main/kotlin/dev/nightjar/mast/ui/map/Tiles.kt",
            """
            package dev.nightjar.mast.ui.map

            fun tileClient(): Any = okhttp3.OkHttpClient()
            """.trimIndent(),
        ).expectErrorCount(1)
    }

    @Test
    fun loadingALocalFileInAWebViewIsAllowed() {
        check(
            "ui/feature-map/src/main/kotlin/dev/nightjar/mast/sample/Page.kt",
            """
            package dev.nightjar.mast.sample

            import android.webkit.WebView

            fun show(view: WebView) {
                view.loadUrl("file:///android_asset/help.html")
            }
            """.trimIndent(),
        ).expectClean()
    }
}
