package dev.nightjar.mast.ui.design.test

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.requiredHeight
import androidx.compose.foundation.layout.requiredWidth
import androidx.compose.runtime.Composable
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.junit4.ComposeContentTestRule
import androidx.compose.ui.unit.Dp
import dev.nightjar.mast.ui.design.theme.NjMastTheme

/**
 * Time the helpers let pass after a change before a test reads the screen, in milliseconds.
 * One-shot motion (at most 900 ms) has ended by then. A loop stops at the same phase on every run,
 * because the test clock only moves when the test moves it.
 */
const val NJ_SETTLE_MILLIS: Long = 5_000L

/** Test tag of the frame Box in [NjFrame]. A pixel check reads this node, not the whole window. */
const val NJ_FRAME_TAG: String = "nj-frame"

/**
 * Sets [content] inside an [NjFrame] and lets the screen settle, so that every run draws the same
 * pixels. The test clock never moves by itself: after the content is set the helper publishes the
 * state, draws one frame and moves the clock by [NJ_SETTLE_MILLIS].
 *
 * Pass `height = null` for content that sizes itself. Call it once per test: a Compose test rule
 * sets its content only once. Run it under [NjComposeRule], or with the [DesignFixtures.QUALIFIERS]
 * and [DesignFixtures.SDK] config and a fixed time zone, so locale, density and time are fixed too.
 */
fun ComposeContentTestRule.setNjContent(
    dark: Boolean = true,
    width: Dp = DesignFixtures.SCREEN.width,
    height: Dp? = DesignFixtures.SCREEN.height,
    content: @Composable () -> Unit,
) {
    mainClock.autoAdvance = false
    setContent { NjFrame(dark, width, height, content) }
    settle()
}

/**
 * Publishes the state changes made outside composition, draws one frame and moves the paused test
 * clock by [NJ_SETTLE_MILLIS]. Call it after each change in a test that pauses the clock.
 */
fun ComposeContentTestRule.settle() {
    Snapshot.sendApplyNotifications()
    mainClock.advanceTimeByFrame()
    mainClock.advanceTimeBy(NJ_SETTLE_MILLIS)
    waitForIdle()
}

/**
 * The frame of one test screen: the dark or light theme, [width] wide, [height] high (or as high as
 * the content when null), on the theme background. The Box carries the tag [NJ_FRAME_TAG].
 */
@Composable
fun NjFrame(dark: Boolean, width: Dp, height: Dp?, content: @Composable () -> Unit) {
    NjMastTheme(dark = dark) {
        val size = Modifier.requiredWidth(width).let { if (height != null) it.requiredHeight(height) else it }
        Box(size.testTag(NJ_FRAME_TAG).background(NjMastTheme.colors.bg)) { content() }
    }
}
