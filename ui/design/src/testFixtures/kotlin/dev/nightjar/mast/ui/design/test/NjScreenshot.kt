package dev.nightjar.mast.ui.design.test

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.requiredHeight
import androidx.compose.foundation.layout.requiredWidth
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.junit4.ComposeContentTestRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.LayoutDirection
import com.github.takahirom.roborazzi.captureRoboImage
import dev.nightjar.mast.ui.design.theme.NjMastTheme

/** Folder of all goldens, relative to the module. Each golden name gets its own folder in it. */
const val NJ_GOLDEN_ROOT: String = "src/test/snapshots"

/**
 * Time the harness lets pass after each change before it records, in milliseconds. One-shot motion
 * (at most 900 ms) has ended by then. A loop stops at the same phase on every run, because the test
 * clock only moves when the harness moves it.
 */
const val NJ_SETTLE_MILLIS: Long = 5_000L

/**
 * Test tag of the frame Box in [NjScreenshotFrame]. The harness records this node, not the root, so a
 * golden holds only the frame: with `height = null` the image is exactly as high as the content, and
 * no empty window area below it gets into the golden.
 */
const val NJ_SCREENSHOT_FRAME_TAG: String = "nj-screenshot-frame"

/**
 * Records [name] once for each of [variants] with Roborazzi, as
 * `src/test/snapshots/<name>/<name>_<variant>.png`.
 *
 * The harness makes every run give the same pixels:
 * - The test clock never moves by itself. After each change the harness publishes the new state
 *   with [Snapshot.sendApplyNotifications], draws one frame and then moves the clock by
 *   [NJ_SETTLE_MILLIS], so motion is complete in the golden.
 * - Each variant gets a new composition, so no state carries over from the variant before.
 * - The theme, font scale and layout direction come from the variant. The frame is [width] wide and
 *   [height] high (the design screen by default) and fills it with the theme background.
 * - Run it under [NjScreenshotRule], or with the [DesignFixtures.QUALIFIERS] and [DesignFixtures.SDK] config
 *   and a fixed time zone, so locale, density and time are fixed too.
 *
 * Pass `height = null` for a component that sizes itself, for example a single row. The harness
 * records the frame node (tag [NJ_SCREENSHOT_FRAME_TAG]), not the root, so the golden is [width]
 * wide and exactly as high as the content. `tall = true` does the same whatever [height] is. Use it to
 * record a whole scrolling screen in one image, the way the mockups are reviewed.
 *
 * Call it once per test: a Compose test rule sets its content only once.
 */
fun ComposeContentTestRule.njScreenshot(
    name: String,
    variants: List<ScreenshotVariant> = ScreenshotVariant.MATRIX,
    width: Dp = DesignFixtures.SCREEN.width,
    height: Dp? = DesignFixtures.SCREEN.height,
    tall: Boolean = false,
    content: @Composable () -> Unit,
) {
    require(name.isNotBlank() && name.none { it == '/' || it == '\\' || it.isWhitespace() }) {
        "Golden name must be one word without path separators: \"$name\""
    }
    require(variants.isNotEmpty()) { "Give at least one variant" }
    require(variants.map { it.suffix }.toSet().size == variants.size) { "Variants must not repeat" }
    var variant by mutableStateOf(variants.first())
    var generation by mutableIntStateOf(0)
    mainClock.autoAdvance = false
    setContent {
        key(generation) {
            NjScreenshotFrame(variant, width, if (tall) null else height, content)
        }
    }
    for (v in variants) {
        variant = v
        generation++
        settle()
        onNodeWithTag(NJ_SCREENSHOT_FRAME_TAG).captureRoboImage("$NJ_GOLDEN_ROOT/$name/${name}_${v.suffix}.png")
    }
}

/**
 * Publishes the state changes made outside composition, draws one frame and moves the paused test
 * clock by [NJ_SETTLE_MILLIS]. Call it after each change in a test that records goldens itself.
 */
fun ComposeContentTestRule.settle() {
    Snapshot.sendApplyNotifications()
    mainClock.advanceTimeByFrame()
    mainClock.advanceTimeBy(NJ_SETTLE_MILLIS)
    waitForIdle()
}

/**
 * The frame of one golden: the theme, font scale and layout direction of [variant], [width] wide,
 * [height] high (or as high as the content when null), on the theme background. The Box carries
 * the tag [NJ_SCREENSHOT_FRAME_TAG]. The font scale is linear and RTL is layout direction only (see
 * [njScreenshot]).
 */
@Composable
fun NjScreenshotFrame(variant: ScreenshotVariant, width: Dp, height: Dp?, content: @Composable () -> Unit) {
    NjMastTheme(dark = variant.dark) {
        val density = LocalDensity.current
        CompositionLocalProvider(
            LocalDensity provides Density(density.density, variant.fontScale),
            LocalLayoutDirection provides if (variant.rtl) LayoutDirection.Rtl else LayoutDirection.Ltr,
        ) {
            val size = Modifier.requiredWidth(width).let { if (height != null) it.requiredHeight(height) else it }
            Box(size.testTag(NJ_SCREENSHOT_FRAME_TAG).background(NjMastTheme.colors.bg)) { content() }
        }
    }
}
