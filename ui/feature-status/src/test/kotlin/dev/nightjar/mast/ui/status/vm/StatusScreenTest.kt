package dev.nightjar.mast.ui.status.vm

import androidx.compose.ui.test.onFirst
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.SemanticsMatcher
import dev.nightjar.mast.core.api.nav.ResearchRoute
import dev.nightjar.mast.core.api.nav.Route
import dev.nightjar.mast.core.api.read.CheckKind
import dev.nightjar.mast.core.api.ui.FeatureNavigator
import dev.nightjar.mast.ui.design.test.NjComposeRule
import dev.nightjar.mast.ui.design.theme.NjMastTheme
import dev.nightjar.mast.ui.status.ui.StatusContent
import kotlin.test.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * Status screen: the buttons, tiles and verdict words, with fake and fixed data.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], qualifiers = "en-rGB-w390dp-h1800dp-xxhdpi")
class StatusScreenTest {
    @get:Rule
    val rule = NjComposeRule()

    private val compose get() = rule.compose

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
