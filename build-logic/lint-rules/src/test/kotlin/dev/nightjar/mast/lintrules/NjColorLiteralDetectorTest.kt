package dev.nightjar.mast.lintrules

import com.android.tools.lint.checks.infrastructure.TestFiles.kotlin
import com.android.tools.lint.checks.infrastructure.TestFiles.xml
import org.junit.Test

class NjColorLiteralDetectorTest {
    private fun checkCode(path: String, source: String) = lintInModule(
        path.substringBefore("/src/"),
        Stubs.composeColor,
        Stubs.androidColor,
        kotlin(source).indented(),
    )
        .issues(NjColorLiteralDetector.CODE_ISSUE)
        .run()

    private fun checkResource(path: String, source: String) = lintInModule(
        path.substringBefore("/src/"),
        xml(path.substringAfter("/src/main/"), source).indented(),
    )
        .issues(NjColorLiteralDetector.RESOURCE_ISSUE)
        .run()

    private val offender = """
        package dev.nightjar.mast.sample

        import android.graphics.Color as AndroidColor
        import androidx.compose.ui.graphics.Color

        val literal = Color(0xFF123456)
        val named = Color.Red
        val parsed = AndroidColor.parseColor("#123456")
        val constant = AndroidColor.RED
    """.trimIndent()

    @Test
    fun codeOutsideTheDesignModuleIsReported() {
        checkCode("ui/feature-status/src/main/kotlin/dev/nightjar/mast/sample/Paint.kt", offender)
            .expectErrorCount(4)
    }

    @Test
    fun theDesignModuleMayUseLiterals() {
        checkCode("ui/design/src/main/kotlin/dev/nightjar/mast/sample/Paint.kt", offender)
            .expectClean()
    }

    @Test
    fun colourWithoutHueIsAllowed() {
        checkCode(
            "ui/feature-status/src/main/kotlin/dev/nightjar/mast/sample/Clear.kt",
            """
            package dev.nightjar.mast.sample

            import androidx.compose.ui.graphics.Color

            val clear = Color.Transparent
            """.trimIndent(),
        ).expectClean()
    }

    @Test
    fun hexColourInAResourceFileIsReported() {
        checkResource(
            "ui/feature-status/src/main/res/values/colors.xml",
            """
            <resources>
                <color name="brand">#FF123456</color>
            </resources>
            """.trimIndent(),
        ).expectErrorCount(1)
    }

    @Test
    fun hexColourInAnAttributeIsReported() {
        checkResource(
            "ui/feature-status/src/main/res/drawable/dot.xml",
            """
            <shape xmlns:android="http://schemas.android.com/apk/res/android">
                <solid android:color="#123" />
            </shape>
            """.trimIndent(),
        ).expectErrorCount(1)
    }

    @Test
    fun resourceReferencesAndTheDesignModuleAreClean() {
        checkResource(
            "ui/feature-status/src/main/res/drawable/dot.xml",
            """
            <shape xmlns:android="http://schemas.android.com/apk/res/android">
                <solid android:color="@color/brand" />
            </shape>
            """.trimIndent(),
        ).expectClean()
        checkResource(
            "ui/design/src/main/res/values/colors.xml",
            """
            <resources>
                <color name="brand">#FF123456</color>
            </resources>
            """.trimIndent(),
        ).expectClean()
    }
}
