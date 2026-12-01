package dev.nightjar.mast.lintrules

import com.android.tools.lint.checks.infrastructure.TestFiles.kotlin
import org.junit.Test

class NjNoRawLogDetectorTest {
    private fun check(path: String, source: String) = lintInModule(
        path.substringBefore("/src/"),
        Stubs.androidLog,
        kotlin(source).indented(),
    )
        .issues(NjNoRawLogDetector.ISSUE)
        .run()

    private fun offender(pkg: String, name: String) = """
        package $pkg

        import android.util.Log

        class $name {
            fun write() {
                Log.d("tag", "message")
                println("message")
            }
        }
    """.trimIndent()

    @Test
    fun rawLogCallsAreReported() {
        check(
            "core/detection/src/main/kotlin/dev/nightjar/mast/sample/Writer.kt",
            offender("dev.nightjar.mast.sample", "Writer"),
        ).expectErrorCount(2)
    }

    @Test
    fun theRedactingLoggerMayWriteToTheLog() {
        check(
            "core/api/src/main/kotlin/dev/nightjar/mast/core/api/security/NjLog.kt",
            offender("dev.nightjar.mast.core.api.security", "NjLog"),
        ).expectClean()
    }

    @Test
    fun callsToTheRedactingLoggerAreClean() {
        check(
            "core/detection/src/main/kotlin/dev/nightjar/mast/sample/Quiet.kt",
            """
            package dev.nightjar.mast.sample

            class Quiet {
                fun e(message: String) = message.length
                fun write() = e("message")
            }
            """.trimIndent(),
        ).expectClean()
    }

    @Test
    fun theReplayModuleMayPrint() {
        check(
            "replay/src/main/kotlin/dev/nightjar/mast/replay/Report.kt",
            offender("dev.nightjar.mast.replay", "Report"),
        ).expectClean()
    }

    @Test
    fun theStaticChecksModuleMayPrint() {
        check(
            "quality/static/src/main/kotlin/dev/nightjar/mast/quality/Check.kt",
            offender("dev.nightjar.mast.quality", "Check"),
        ).expectClean()
    }

    @Test
    fun anAndroidLogSinkClassMayCallTheAndroidLog() {
        check(
            "core/alerts/src/main/kotlin/dev/nightjar/mast/alerts/AndroidLogSink.kt",
            offender("dev.nightjar.mast.alerts", "AndroidLogSink"),
        ).expectClean()
    }

    @Test
    fun aClassWithASimilarNameIsStillReported() {
        check(
            "core/alerts/src/main/kotlin/dev/nightjar/mast/alerts/LogSinkHelper.kt",
            offender("dev.nightjar.mast.alerts", "LogSinkHelper"),
        ).expectErrorCount(2)
    }

    @Test
    fun otherModulesNamedLikeAnExemptModuleAreStillReported() {
        check(
            "core/replay/src/main/kotlin/dev/nightjar/mast/sample/Report.kt",
            offender("dev.nightjar.mast.sample", "Report"),
        ).expectErrorCount(2)
    }
}
