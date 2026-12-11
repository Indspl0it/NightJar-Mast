package dev.nightjar.mast.ui.onboarding

import dev.nightjar.mast.core.api.model.policy.Level
import dev.nightjar.mast.dal.api.capability.Tier
import dev.nightjar.mast.ui.design.test.DesignFixtures
import dev.nightjar.mast.ui.design.test.NjScreenshotRule
import dev.nightjar.mast.ui.design.test.njDocsScreenshot
import dev.nightjar.mast.ui.onboarding.check.DeviceCheckContent
import dev.nightjar.mast.ui.onboarding.check.model.CapabilityCheck
import dev.nightjar.mast.ui.onboarding.check.model.DeviceCheckRules
import dev.nightjar.mast.ui.onboarding.check.model.DeviceCheckUiState
import dev.nightjar.mast.ui.onboarding.check.model.DeviceInfo
import dev.nightjar.mast.ui.onboarding.check.model.FeatureAvailability
import dev.nightjar.mast.ui.onboarding.check.model.PermissionStates
import dev.nightjar.mast.ui.onboarding.check.model.ProbeResult
import dev.nightjar.mast.ui.onboarding.check.model.ProbeSnapshot
import dev.nightjar.mast.ui.onboarding.check.model.RootState
import dev.nightjar.mast.ui.onboarding.level.LevelContent
import dev.nightjar.mast.ui.onboarding.level.LevelPolicies
import dev.nightjar.mast.ui.onboarding.level.LevelUiState
import dev.nightjar.mast.ui.onboarding.welcome.WelcomeScreen
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * The images of the documentation website for the first run: the welcome, the access step and the level
 * step. One phone screen each, in the dark theme, through the shared harness, with motion off. The phone
 * name and build are synthetic.
 *
 * Plain test and verify runs skip this class. The record task with a filter on this class writes the images
 * to `build/outputs/docs-screens/`.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [DesignFixtures.SDK], qualifiers = DesignFixtures.QUALIFIERS)
class DocsScreenshotTest {
    @get:Rule
    val screenshots = NjScreenshotRule()

    private val device = DeviceInfo("Reference phone", "TEST.BUILD.1")

    private fun probe(tier: Tier, root: RootState) = ProbeSnapshot.Done(
        ProbeResult(
            tier = tier,
            root = root,
            modemData = CapabilityCheck(available = tier != Tier.T5),
            radioControl = CapabilityCheck(available = true),
            bootModuleInstalled = false,
            lsposedActive = false,
            features = listOf(
                FeatureAvailability("network_downgrade", "Network downgrade watch", true, worksWithoutRoot = true),
            ),
        ),
    )

    private fun access(name: String, state: DeviceCheckUiState) =
        screenshots.njDocsScreenshot(name) {
            DeviceCheckContent(state, {}, {}, {}, {}, {}, animate = false)
        }

    @Test
    fun welcome() = screenshots.njDocsScreenshot("onboarding-welcome") {
        WelcomeScreen(replay = false, onGetStarted = {}, animate = false)
    }

    @Test
    fun accessRootGranted() = access(
        "onboarding-access",
        DeviceCheckRules.build(
            probe(Tier.T1, RootState.GRANTED),
            PermissionStates(notifications = true, location = false),
            device,
        ),
    )

    @Test
    fun accessNoRoot() = access(
        "onboarding-access-no-root",
        DeviceCheckRules.build(
            probe(Tier.T5, RootState.DENIED),
            PermissionStates(notifications = true, location = false),
            device,
        ),
    )

    @Test
    fun level() = screenshots.njDocsScreenshot("onboarding-level") {
        val state = LevelUiState(LevelPolicies.options(), Level.GUARD, unknownTowersProven = true)
        LevelContent(state, {}, {}, {}, animate = false)
    }
}
