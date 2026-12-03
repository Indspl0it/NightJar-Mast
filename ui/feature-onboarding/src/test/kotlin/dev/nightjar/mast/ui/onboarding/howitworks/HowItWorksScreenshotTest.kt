package dev.nightjar.mast.ui.onboarding.howitworks

import androidx.compose.runtime.Composable
import androidx.compose.ui.unit.dp
import dev.nightjar.mast.core.api.model.policy.Level
import dev.nightjar.mast.dal.api.capability.Tier
import dev.nightjar.mast.ui.design.test.DesignFixtures
import dev.nightjar.mast.ui.design.test.NjScreenshotRule
import dev.nightjar.mast.ui.onboarding.check.model.CapabilityCheck
import dev.nightjar.mast.ui.onboarding.check.model.FeatureAvailability
import dev.nightjar.mast.ui.onboarding.check.model.ProbeResult
import dev.nightjar.mast.ui.onboarding.check.model.ProbeSnapshot
import dev.nightjar.mast.ui.onboarding.check.model.RootState
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * Goldens of the "How NightJar works" pages that carry real layout: the level page and the limits
 * page with each probe state. Each is in dark, light, font scale 2 and right to left. The probe
 * data is synthetic. The flow containers need the navigation host and view models, so the pages
 * they show are captured here and the device check page has its own goldens.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
// The display is as high as the 2000 dp golden frame: a frame higher than the display is centred and only
// the part inside the display draws.
@Config(sdk = [DesignFixtures.SDK], qualifiers = "en-rGB-w390dp-h2000dp-xxhdpi")
class HowItWorksScreenshotTest {

    @get:Rule
    val screenshots = NjScreenshotRule()

    // The shared harness: dark and light.
    private fun golden(name: String, content: @Composable () -> Unit) =
        screenshots.njScreenshot(name, height = 2000.dp, content = content)

    @Test
    fun levelKnown() = golden("how_level_guard") {
        ReplayLevel(level = Level.GUARD, onChange = {}, onNext = {}, onBack = {})
    }

    @Test
    fun levelUnknown() = golden("how_level_unknown") {
        ReplayLevel(level = null, onChange = {}, onNext = {}, onBack = {})
    }

    @Test
    fun limitsNotChecked() = golden("how_limits_not_checked") {
        LimitsPage(probe = null, onDone = {}, onBack = {})
    }

    @Test
    fun limitsChecking() = golden("how_limits_checking") {
        LimitsPage(probe = ProbeSnapshot.Running, onDone = {}, onBack = {})
    }

    @Test
    fun limitsDone() = golden("how_limits_done") {
        LimitsPage(
            probe = ProbeSnapshot.Done(
                ProbeResult(
                    tier = Tier.T1,
                    root = RootState.GRANTED,
                    modemData = CapabilityCheck(available = true),
                    radioControl = CapabilityCheck(available = false, reason = "Needs the boot module"),
                    bootModuleInstalled = false,
                    lsposedActive = null,
                    features = listOf(
                        FeatureAvailability(id = "modem_data", title = "Read modem data", available = true),
                        FeatureAvailability(
                            id = "block_2g",
                            title = "Block 2G",
                            available = false,
                            reason = "Needs the boot module",
                        ),
                    ),
                    tierDescription = "Reference phone with root access",
                ),
            ),
            onDone = {},
            onBack = {},
        )
    }

    @Test
    fun limitsFailed() = golden("how_limits_failed") {
        LimitsPage(probe = ProbeSnapshot.Failed(reason = null), onDone = {}, onBack = {})
    }
}
