package dev.nightjar.mast.quality.static.arc

import dev.nightjar.mast.quality.static.hardban.SourceText
import dev.nightjar.mast.quality.static.structure.SourceTree
import dev.nightjar.mast.quality.static.structure.StructureFinding

/**
 * Every screen has a screenshot test that the screenshot aggregate runs.
 *
 * A screen is a top-level, non-private composable function named `<Name>Screen` in production
 * code of `:app` or a `:ui:*` module. It is covered when a unit-test file of the same module takes
 * a Roborazzi image (`captureRoboImage`, or `njScreenshot` of the shared harness) and calls `<Name>Screen(` or its stateless body
 * `<Name>Content(`.
 *
 * [KNOWN_SCREENSHOT_GAPS] lists the screens without a test when this check was added. A screen that
 * gets its test must leave the list, so the list only shrinks.
 */
internal object ScreenshotCoverage {
    private val UI_MAIN = Regex("""^((?:ui/[^/]+)|app)/src/main/.+\.kt$""")
    private val SCREEN = Regex("""(?m)^(?:public\s+|internal\s+)?fun\s+([A-Z]\w*Screen)\s*\(""")
    private val CAPTURES = listOf("captureRoboImage", "njScreenshot")

    /** One screen: its module folder and function name. */
    data class Screen(val module: String, val name: String, val path: String)

    fun screens(tree: SourceTree): List<Screen> {
        val out = mutableListOf<Screen>()
        for (path in tree.paths) {
            val module = UI_MAIN.matchEntire(path)?.groupValues?.get(1) ?: continue
            val text = tree.read(path) ?: continue
            if (!text.contains("Screen")) continue
            val code = SourceText.stripComments(text)
            if (!code.contains("@Composable")) continue
            for (match in SCREEN.findAll(code)) out += Screen(module, match.groupValues[1], path)
        }
        return out
    }

    data class Result(val findings: List<StructureFinding>, val staleGaps: List<String>)

    fun check(tree: SourceTree, knownGaps: Set<String> = emptySet()): Result {
        val screenshotTests = mutableMapOf<String, MutableList<String>>()
        for (path in tree.paths) {
            if ("/src/test/" !in path || !path.endsWith(".kt")) continue
            val module = path.substringBefore("/src/test/")
            val text = tree.read(path) ?: continue
            if (CAPTURES.none { text.contains(it) }) continue
            screenshotTests.getOrPut(module) { mutableListOf() } += SourceText.stripComments(text)
        }
        val findings = mutableListOf<StructureFinding>()
        val all = mutableSetOf<String>()
        val covered = mutableSetOf<String>()
        for (screen in screens(tree)) {
            val key = "${screen.module}:${screen.name}"
            all += key
            val base = screen.name.removeSuffix("Screen")
            val call = Regex("""\b(${Regex.escape(screen.name)}|${Regex.escape(base)}Content)\s*\(""")
            if (screenshotTests[screen.module].orEmpty().any { call.containsMatchIn(it) }) {
                covered += key
                continue
            }
            if (key in knownGaps) continue
            findings += StructureFinding(
                screen.path,
                "screen ${screen.name} has no screenshot test. Add ${screen.module}/src/test/kotlin/<package path>/" +
                    "${base}ScreenshotTest.kt that calls njScreenshot on ${screen.name} or ${base}Content",
            )
        }
        val stale = knownGaps.filter { it !in all || it in covered }.sorted()
        return Result(findings, stale)
    }
}

/** Screens without a screenshot test, as `<module>:<function>`. Empty: never add one. */
internal val KNOWN_SCREENSHOT_GAPS: Set<String> = emptySet()
