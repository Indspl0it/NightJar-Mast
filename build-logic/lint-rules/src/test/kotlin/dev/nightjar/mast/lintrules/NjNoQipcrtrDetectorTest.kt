package dev.nightjar.mast.lintrules

import com.android.tools.lint.checks.infrastructure.TestFiles.kotlin
import org.junit.Test

class NjNoQipcrtrDetectorTest {
    private fun check(path: String, source: String) = lintInModule(
        path.substringBefore("/src/"),
        Stubs.androidOs,
        kotlin(source).indented(),
    )
        .issues(NjNoQipcrtrDetector.ISSUE)
        .run()

    private val offender = """
        package dev.nightjar.mast.sample

        import android.system.Os

        const val AF_QIPCRTR = 42

        fun open() {
            Os.socket(42, 2, 0)
            java.io.File("/dev/diag")
        }
    """.trimIndent()

    @Test
    fun modemAccessOutsideTheBackendIsReported() {
        // The constant declaration, the socket call and the device path.
        check("core/detection/src/main/kotlin/dev/nightjar/mast/sample/Modem.kt", offender)
            .expectErrorCount(3)
    }

    @Test
    fun backendModulesAreAllowed() {
        check("backend/qualcomm/src/main/kotlin/dev/nightjar/mast/sample/Modem.kt", offender)
            .expectClean()
    }

    @Test
    fun otherSocketDomainsAreClean() {
        check(
            "core/detection/src/main/kotlin/dev/nightjar/mast/sample/Local.kt",
            """
            package dev.nightjar.mast.sample

            import android.system.Os

            fun open() {
                Os.socket(1, 1, 0)
            }
            """.trimIndent(),
        ).expectClean()
    }
}
