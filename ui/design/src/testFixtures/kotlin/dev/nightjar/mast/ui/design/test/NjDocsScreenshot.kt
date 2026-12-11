package dev.nightjar.mast.ui.design.test

import androidx.compose.runtime.Composable
import androidx.compose.ui.test.onNodeWithTag
import com.github.takahirom.roborazzi.captureRoboImage
import org.junit.Assume

/**
 * Folder of the documentation screenshots, relative to the module. It is build output: the website copy
 * script reads it, and nothing in it is committed or verified.
 */
const val NJ_DOCS_ROOT: String = "build/outputs/docs-screens"

/**
 * Qualifiers for a documentation test that records a tall image: 390 x 3400 dp, with the locale and the
 * density of [DesignFixtures.QUALIFIERS].
 */
const val NJ_DOCS_TALL_QUALIFIERS: String = "en-rGB-w390dp-h3400dp-xxhdpi"

/** A documentation image name: lower-case words joined by hyphens, for example "status-alert". */
private val DOCS_NAME = Regex("[a-z0-9]+(-[a-z0-9]+)*")

/**
 * True when the Roborazzi record task runs the test. The documentation images have no golden to compare
 * with, so a verify or a plain test run skips them.
 */
fun njDocsRecording(): Boolean = System.getProperty("roborazzi.test.record") == "true"

/**
 * Records one documentation image as `build/outputs/docs-screens/<name>.png` through the shared frame of
 * [njScreenshot]: the dark theme, font scale 1.0, left to right, and the design phone screen of
 * [DesignFixtures.SCREEN] (390 x 844 dp). The test clock is paused and moved the same way, so every run
 * gives the same pixels.
 *
 * Pass `tall = true` to record the whole content height instead of one phone screen. A tall test needs a
 * window that holds the content: give it `@Config(qualifiers = NJ_DOCS_TALL_QUALIFIERS)`.
 *
 * The image is written only under `recordRoborazziDebug`. Any other run skips the test with an
 * assumption, because the image is not a golden. Run it under [NjScreenshotRule] with the
 * [DesignFixtures.QUALIFIERS] and [DesignFixtures.SDK] config. Call it once per test.
 */
fun NjScreenshotRule.njDocsScreenshot(name: String, tall: Boolean = false, content: @Composable () -> Unit) {
    require(DOCS_NAME.matches(name)) {
        "Documentation image name must be lower-case words joined by hyphens: \"$name\""
    }
    Assume.assumeTrue("Documentation images record only under recordRoborazziDebug", njDocsRecording())
    val screen = DesignFixtures.SCREEN
    compose.mainClock.autoAdvance = false
    compose.setContent {
        NjScreenshotFrame(ScreenshotVariant.DEFAULT, screen.width, if (tall) null else screen.height, content)
    }
    compose.settle()
    compose.onNodeWithTag(NJ_SCREENSHOT_FRAME_TAG).captureRoboImage("$NJ_DOCS_ROOT/$name.png")
}
