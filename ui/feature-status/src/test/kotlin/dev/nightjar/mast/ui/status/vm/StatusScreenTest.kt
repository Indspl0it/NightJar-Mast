package dev.nightjar.mast.ui.status.vm

import androidx.compose.ui.test.onFirst
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import dev.nightjar.mast.core.api.nav.ResearchRoute
import dev.nightjar.mast.core.api.nav.Route
import dev.nightjar.mast.core.api.read.CheckKind
import dev.nightjar.mast.core.api.read.MonitoringPart
import dev.nightjar.mast.core.api.read.MonitoringState
import dev.nightjar.mast.core.api.read.ProblemAction
import dev.nightjar.mast.core.api.read.ProblemCause
import dev.nightjar.mast.core.api.read.SourceState
import dev.nightjar.mast.core.api.ui.FeatureNavigator
import dev.nightjar.mast.ui.design.test.NjScreenshotRule
import dev.nightjar.mast.ui.design.theme.NjMastTheme
import dev.nightjar.mast.ui.status.state.call.CallBanner
import dev.nightjar.mast.ui.status.state.learning.LearningBanner
import dev.nightjar.mast.ui.status.state.learning.LearningBannerCard
import dev.nightjar.mast.ui.status.state.lockdown.EndStep
import dev.nightjar.mast.ui.status.state.lockdown.LockdownChip
import dev.nightjar.mast.ui.status.state.lockdown.LockdownUntil
import dev.nightjar.mast.ui.status.ui.StatusContent
import kotlin.test.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * Status screen: one golden per state through the shared harness (dark and light). The layout adapts to
 * width, so the busiest states also render on a small phone and a tablet. The data is fake and fixed.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], qualifiers = "en-rGB-w390dp-h1800dp-xxhdpi")
class StatusScreenTest {
    @get:Rule
    val screenshots = NjScreenshotRule()

    private val compose get() = screenshots.compose

    private val fx = StatusFixtures

    @Test
    fun attackButtonsGoToTheirRoutes() {
        val navigator = RecordingNavigator()
        compose.setContent {
            NjMastTheme(dark = true) {
                StatusContent(fx.state(fx.attack()), navigator, zone = fx.ZONE)
            }
        }
        compose.onNodeWithText("Threat", useUnmergedTree = true).assertExists()
        compose.onNodeWithContentDescription("Settings").performClick()
        // The SIM row replaces its semantics with one spoken label that starts "SIM 1", and stays one button.
        val simRow = SemanticsMatcher("is the clickable SIM 1 row") { node ->
            node.config.getOrNull(SemanticsProperties.ContentDescription)?.firstOrNull()?.startsWith("SIM 1") == true
        } and hasClickAction()
        compose.onAllNodes(simRow).onFirst().performScrollTo().performClick()
        compose.onNodeWithText("Protection").performScrollTo().performClick()
        assertEquals(listOf(Route.Settings, Route.Sim(0), Route.Protect), navigator.routes)
    }

    @Test
    fun clearNeverShowsAnAttackWord() {
        compose.setContent {
            NjMastTheme(dark = true) { StatusContent(fx.state(fx.allClear()), RecordingNavigator(), zone = fx.ZONE) }
        }
        compose.onNodeWithText("Threat", useUnmergedTree = true).assertDoesNotExist()
    }

    @Test
    fun unavailableNeverSaysClear() {
        compose.setContent {
            NjMastTheme(dark = true) {
                StatusContent(
                    StatusUiState.Unavailable(HealthLine(null, null)),
                    RecordingNavigator(),
                    zone = fx.ZONE,
                )
            }
        }
        compose.onNodeWithText("Secure", useUnmergedTree = true).assertDoesNotExist()
    }

    @Test
    fun aCheckTileOpensItsCheck() {
        val navigator = RecordingNavigator()
        compose.setContent {
            NjMastTheme(dark = true) { StatusContent(fx.state(fx.allClear()), navigator, zone = fx.ZONE) }
        }
        compose.onNodeWithText("Encryption").performScrollTo().performClick()
        assertEquals(listOf<Route>(Route.Check(CheckKind.ENCRYPTION.key)), navigator.routes)
    }

    // Every state of the screen, one golden test each.

    private fun golden(
        name: String,
        value: StatusUiState,
        width: Dp = 390.dp,
        banner: @androidx.compose.runtime.Composable () -> Unit = {},
    ) = screenshots.njScreenshot(name, width = width, height = 2000.dp) {
        StatusContent(value, RecordingNavigator(), banner = banner, zone = fx.ZONE)
    }

    @Test
    fun clearGolden() = golden("status_clear", fx.state(fx.allClear()))

    @Test
    fun watchGolden() = golden("status_watch", fx.state(fx.watch()))

    @Test
    fun attackGolden() = golden("status_attack", fx.state(fx.attack()))

    @Test
    fun startingGolden() = golden(
        "status_starting",
        fx.state(fx.starting(), health = fx.healthWith(monitoring = MonitoringState.STARTING)),
    )

    @Test
    fun partlyBlindHeroNamesThePartTheCauseAndTheLiveCount() {
        compose.setContent {
            NjMastTheme(dark = true) {
                StatusContent(
                    fx.state(
                        fx.partlyBlind(),
                        health = fx.healthWith(
                            monitoring = MonitoringState.DEGRADED,
                            problems = listOf(
                                fx.problem(ProblemCause.PARTLY_FAILING, ProblemAction.RESTART_MONITORING, MonitoringPart.CHECKS),
                            ),
                        ),
                    ),
                    RecordingNavigator(),
                    zone = fx.ZONE,
                )
            }
        }
        compose.onNodeWithText("Partly failing since 13:00").assertExists()
        compose.onNodeWithText("10 of 11 live").assertExists()
        compose.onNodeWithText("Fix").assertExists()
    }

    @Test
    fun partlyBlindGolden() = golden(
        "status_partly_blind",
        fx.state(
            fx.partlyBlind(),
            health = fx.healthWith(
                monitoring = MonitoringState.DEGRADED,
                problems = listOf(
                    fx.problem(ProblemCause.PARTLY_FAILING, ProblemAction.RESTART_MONITORING, MonitoringPart.CHECKS),
                ),
            ),
        ),
    )

    /** A stock phone with no root: Android data only. The modem is not available, which is neutral. */
    @Test
    fun stockGolden() = golden(
        "status_stock",
        fx.state(
            fx.allClear().copy(monitoring = MonitoringState.LIVE),
            health = fx.healthWith(modem = SourceState.NOT_AVAILABLE, bridge = SourceState.NOT_AVAILABLE),
        ),
    )

    @Test
    fun noRootGolden() = golden(
        "status_no_root",
        fx.state(
            fx.allClear().copy(monitoring = MonitoringState.BLIND),
            health = fx.healthWith(
                monitoring = MonitoringState.BLIND,
                modem = SourceState.NOT_AVAILABLE,
                bridge = SourceState.NOT_AVAILABLE,
                problems = listOf(fx.problem(ProblemCause.NOT_GRANTED, ProblemAction.GRANT_ROOT)),
            ),
        ),
    )

    @Test
    fun oneSimGolden() = golden("status_one_sim", fx.state(fx.oneSim(), radio = fx.radio(fx.SIM_1)))

    @Test
    fun noSimGolden() = golden("status_no_sim", fx.state(fx.noSim(), radio = emptyMap(), guard = null))

    @Test
    fun noGuardGolden() = golden("status_no_guard", fx.state(fx.allClear(), guard = null))

    @Test
    fun familyOffGolden() = golden("status_family_off", fx.state(fx.allClear(), off = setOf(CheckKind.LOCATION_REQUESTS)))

    @Test
    fun unavailableGolden() = golden("status_unavailable", StatusUiState.Unavailable(HealthLine(null, null)))

    @Test
    fun loadingGolden() = golden("status_loading", StatusUiState.Loading)

    @Test
    fun callOpenGolden() = golden("status_call_open", fx.state(fx.allClear()), banner = {
        CallBanner(expanded = true, onToggle = {})
    })

    @Test
    fun callFoldedGolden() = golden("status_call_folded", fx.state(fx.allClear()), banner = {
        CallBanner(expanded = false, onToggle = {})
    })

    @Test
    fun lockdownGolden() = golden("status_lockdown", fx.state(fx.allClear(), lockdown = true), banner = {
        LockdownChip(
            until = LockdownUntil.At(fx.at(18, 0)),
            zone = fx.ZONE,
            step = EndStep.IDLE,
            canEnd = true,
            onEnd = {},
        )
    })

    @Test
    fun learningGolden() = golden("status_learning", fx.state(fx.allClear()), banner = {
        LearningBannerCard(LearningBanner.AllSims(day = 1, of = 3))
    })

    /** One SIM learns the area, for example after a SIM change. */
    @Test
    fun learningOneSimGolden() = golden("status_learning_one_sim", fx.state(fx.allClear()), banner = {
        LearningBannerCard(LearningBanner.OneSim(simNumber = 2, day = 0, of = 3))
    })

    // Width variants of the busiest state.

    @Test
    fun attackSmallPhoneGolden() = golden("status_attack_small", fx.state(fx.attack()), width = 360.dp)

    @Test
    @Config(sdk = [34], qualifiers = "en-rGB-w840dp-h2000dp-xxhdpi")
    fun clearTabletGolden() = golden("status_clear_tablet", fx.state(fx.allClear()), width = 840.dp)
}

internal class RecordingNavigator : FeatureNavigator {
    val routes = mutableListOf<Route>()
    var backs = 0
    override fun navigate(route: Route) {
        routes += route
    }
    override fun navigate(route: ResearchRoute) = Unit
    override fun back() {
        backs++
    }
}
