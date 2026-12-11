package dev.nightjar.mast.ui.health

import dev.nightjar.mast.ui.design.test.DesignFixtures
import dev.nightjar.mast.ui.design.test.NJ_DOCS_TALL_QUALIFIERS
import dev.nightjar.mast.ui.design.test.NjScreenshotRule
import dev.nightjar.mast.ui.design.test.njDocsScreenshot
import dev.nightjar.mast.ui.health.detail.RestartsScreen
import dev.nightjar.mast.ui.health.state.lsposed.LsposedRowState
import dev.nightjar.mast.ui.health.ui.HealthScreen
import dev.nightjar.mast.ui.health.ui.LsposedGuideScreen
import dev.nightjar.mast.ui.health.ui.MonitoringActions
import dev.nightjar.mast.ui.health.vm.AccessUi
import dev.nightjar.mast.ui.health.vm.BootModuleAccess
import dev.nightjar.mast.ui.health.vm.HealthUiState
import dev.nightjar.mast.ui.health.vm.MonitoringPage
import dev.nightjar.mast.ui.health.vm.RootAccess
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * The images of the documentation website for the Monitoring screen and its pages: one phone screen each,
 * in the dark theme, through the shared harness, plus one tall image of the whole live screen. The states
 * are synthetic and the clock is fixed.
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

    private val allAccess = MonitoringFixtures.LIVE.copy(
        access = AccessUi(RootAccess.GRANTED, BootModuleAccess.INSTALLED, LsposedRowState.ACTIVE),
    )

    private fun monitoring(name: String, state: HealthUiState, tall: Boolean = false) =
        screenshots.njDocsScreenshot(name, tall = tall) { HealthScreen(state = state, actions = MonitoringActions()) }

    @Test
    fun live() = monitoring("monitoring", allAccess)

    @Test
    @Config(sdk = [DesignFixtures.SDK], qualifiers = NJ_DOCS_TALL_QUALIFIERS)
    fun liveWhole() = monitoring("monitoring-whole", allAccess, tall = true)

    @Test
    fun limited() = monitoring("monitoring-limited", MonitoringFixtures.LIMITED)

    @Test
    fun problems() = monitoring("monitoring-problems", MonitoringFixtures.SEVERAL_PROBLEMS)

    @Test
    fun noRoot() = monitoring("monitoring-no-root", MonitoringFixtures.NO_ROOT)

    @Test
    fun restarts() = screenshots.njDocsScreenshot("monitoring-restarts") {
        RestartsScreen(
            state = MonitoringFixtures.LIVE.copy(
                page = MonitoringPage.RESTARTS,
                restartsThisWeek = MonitoringFixtures.RESTARTS,
            ),
            actions = MonitoringActions(),
        )
    }

    @Test
    fun lsposedGuide() = screenshots.njDocsScreenshot("monitoring-lsposed-guide") {
        LsposedGuideScreen(
            state = MonitoringFixtures.LIVE.copy(
                page = MonitoringPage.LSPOSED_GUIDE,
                access = MonitoringFixtures.ACCESS_TWO_OF_THREE.copy(lsposed = LsposedRowState.NOT_ACTIVE),
                lsposedFeatureKeys = emptyList(),
            ),
            actions = MonitoringActions(),
        )
    }
}
