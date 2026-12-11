package dev.nightjar.mast.app.theme

import org.junit.Test
import java.io.File
import kotlin.test.assertTrue
import kotlin.test.fail

/**
 * Every screen gets its light and dark look from the same tokens. Only the design module may ask
 * whether the system is in the dark theme. This test searches the Kotlin sources of every other
 * module for a theme check: the Compose dark-theme query, the night-mode flags and the night-mode
 * query of the Android configuration, and the flags of the night-mode setter.
 */
class ThemeBranchSearchTest {

    @Test
    fun onlyTheDesignModuleChecksTheSystemTheme() {
        val root = repositoryRoot()
        val sources = kotlinSources(root)
        // The search must see the code, or it proves nothing.
        val mainActivity = "app/src/main/kotlin/dev/nightjar/mast/app/MainActivity.kt"
        assertTrue(sources.any { it.invariantSeparatorsPath.endsWith(mainActivity) })

        val offences = ArrayList<String>()
        for (file in sources) {
            val path = file.relativeTo(root).invariantSeparatorsPath
            if (isAllowed(path)) continue
            file.useLines { lines ->
                lines.forEachIndexed { index, line ->
                    if (isCode(line) && THEME_CHECK.containsMatchIn(line)) offences += "$path:${index + 1}"
                }
            }
        }
        if (offences.isNotEmpty()) {
            fail("Theme checks outside the design module:\n" + offences.joinToString(separator = "\n"))
        }
    }

    @Test
    fun searchRulesFindEveryFormOfAThemeCheck() {
        assertTrue(THEME_CHECK.containsMatchIn("val dark = isSystemInDarkTheme()"))
        assertTrue(THEME_CHECK.containsMatchIn("import androidx.compose.foundation.isSystemInDarkTheme"))
        assertTrue(THEME_CHECK.containsMatchIn("if (uiMode and Configuration.UI_MODE_NIGHT_MASK == UI_NIGHT)"))
        assertTrue(THEME_CHECK.containsMatchIn("val night = Configuration.UI_MODE_NIGHT_YES"))
        assertTrue(THEME_CHECK.containsMatchIn("setDefaultNightMode(AppCompatDelegate.MODE_NIGHT_YES)"))
        assertTrue(THEME_CHECK.containsMatchIn("val dark = resources.configuration.isNightModeActive"))
        assertTrue(!THEME_CHECK.containsMatchIn("val darkness = isSystemInDarkThemeLike()"))
        assertTrue(!isCode("    // isSystemInDarkTheme() is only called in the design module."))
        assertTrue(!isCode("     * isSystemInDarkTheme() is only called in the design module."))
        assertTrue(isAllowed("ui/design/src/main/kotlin/dev/nightjar/mast/ui/design/theme/NjMastTheme.kt"))
        assertTrue(!isAllowed("ui/feature-status/src/main/kotlin/dev/nightjar/mast/ui/status/StatusScreen.kt"))
        assertTrue(!isAllowed("app/src/main/kotlin/dev/nightjar/mast/app/MainActivity.kt"))
    }

    private fun isAllowed(path: String): Boolean =
        path.startsWith(DESIGN_MODULE) || path == SELF || path.split('/').any { it in SKIPPED_DIRS }

    /** False for a comment line. A check that is only mentioned in a comment is not a branch. */
    private fun isCode(line: String): Boolean {
        val trimmed = line.trimStart()
        return !(trimmed.startsWith("//") || trimmed.startsWith("*") || trimmed.startsWith("/*"))
    }

    /** The repository root: the nearest folder above the working folder with the settings script. */
    private fun repositoryRoot(): File {
        var dir: File? = File(System.getProperty("user.dir") ?: ".").absoluteFile
        repeat(MAX_DEPTH) {
            val current = dir ?: return@repeat
            if (File(current, "settings.gradle.kts").isFile) return current
            dir = current.parentFile
        }
        fail("No settings.gradle.kts above ${System.getProperty("user.dir")}")
    }

    private fun kotlinSources(root: File): List<File> = root.walkTopDown()
        .onEnter { it.name !in SKIPPED_DIRS }
        .filter { it.isFile && it.extension == "kt" }
        .toList()

    private companion object {
        const val DESIGN_MODULE = "ui/design/"
        const val SELF = "app/src/test/kotlin/dev/nightjar/mast/app/theme/ThemeBranchSearchTest.kt"
        const val MAX_DEPTH = 8

        /**
         * Build output and tool folders, which have no screen code. A folder with one of these
         * names is skipped wherever it is, so the set holds no name that a Kotlin package uses
         * (the `bridge` module, for example, holds Kotlin and is searched).
         */
        val SKIPPED_DIRS = setOf("build", ".gradle", ".git", ".idea", "target", "node_modules", "build-logic")

        /**
         * The Compose dark-theme query, the configuration night flags, the configuration
         * night-mode query and the night-mode setter flags.
         */
        val THEME_CHECK = Regex(
            "\\bisSystemInDarkTheme\\b|\\bUI_MODE_NIGHT_[A-Z]+\\b|\\bMODE_NIGHT_[A-Z_]+\\b|\\bisNightModeActive\\b",
        )
    }
}
