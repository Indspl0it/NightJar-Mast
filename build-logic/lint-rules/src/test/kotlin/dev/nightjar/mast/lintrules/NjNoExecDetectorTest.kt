package dev.nightjar.mast.lintrules

import com.android.tools.lint.checks.infrastructure.TestFiles.kotlin
import org.junit.Test

class NjNoExecDetectorTest {
    private fun check(path: String, source: String) = lintInModule(
        path.substringBefore("/src/"),
        kotlin(source).indented(),
    )
        .issues(NjNoExecDetector.ISSUE)
        .run()

    private fun offender(pkg: String, name: String) = """
        package $pkg

        class $name {
            fun run() {
                Runtime.getRuntime().exec("id")
                ProcessBuilder("ls").start()
                val shell = "su"
            }
        }
    """.trimIndent()

    @Test
    fun anyOtherClassIsReported() {
        check(
            "core/detection/src/main/kotlin/dev/nightjar/mast/sample/Shell.kt",
            offender("dev.nightjar.mast.sample", "Shell"),
        ).expectErrorCount(3)
    }

    @Test
    fun theBridgeLauncherIsAllowed() {
        check(
            "bridge/src/main/kotlin/dev/nightjar/mast/bridge/launcher/BridgeLauncher.kt",
            offender("dev.nightjar.mast.bridge.launcher", "BridgeLauncher"),
        ).expectClean()
    }

    @Test
    fun otherStringsAreClean() {
        check(
            "core/detection/src/main/kotlin/dev/nightjar/mast/sample/Plain.kt",
            """
            package dev.nightjar.mast.sample

            val word = "summary"
            val sentence = "sun rises"
            """.trimIndent(),
        ).expectClean()
    }
}
