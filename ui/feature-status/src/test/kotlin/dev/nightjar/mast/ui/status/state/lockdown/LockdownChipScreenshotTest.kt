package dev.nightjar.mast.ui.status.state.lockdown

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import dev.nightjar.mast.ui.design.test.NjScreenshotRule
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.time.ZoneId

/**
 * Goldens of the lockdown chip on Status: ready, ending, failed and with no policy engine. Each is in the
 * shared matrix (dark and light). The end time is fixed, so the goldens never change with the clock.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], qualifiers = "en-rGB-w390dp-h400dp-xxhdpi")
class LockdownChipScreenshotTest {
    @get:Rule val screenshots = NjScreenshotRule()

    private fun golden(name: String, content: @Composable () -> Unit) =
        screenshots.njScreenshot(name, height = null) { Box(Modifier.padding(16.dp)) { content() } }

    @Composable
    private fun chip(step: EndStep, until: LockdownUntil, canEnd: Boolean = true) {
        LockdownChip(until = until, zone = ZoneId.of("UTC"), step = step, canEnd = canEnd, onEnd = {})
    }

    @Test
    fun ready() = golden("lockdown_chip_ready") { chip(EndStep.IDLE, LockdownUntil.At(15L * 3_600_000L)) }

    @Test
    fun ending() = golden("lockdown_chip_ending") { chip(EndStep.ENDING, LockdownUntil.LeaveArea) }

    @Test
    fun failed() = golden("lockdown_chip_failed") { chip(EndStep.FAILED, LockdownUntil.UserStops) }

    @Test
    fun withoutPolicyEngine() = golden("lockdown_chip_no_engine") {
        chip(EndStep.IDLE, LockdownUntil.UserStops, canEnd = false)
    }
}
