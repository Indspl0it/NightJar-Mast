package dev.nightjar.mast.ui.status.check

import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import dev.nightjar.mast.core.api.model.detection.IncidentId
import dev.nightjar.mast.core.api.nav.Route
import dev.nightjar.mast.core.api.read.CheckKind
import dev.nightjar.mast.ui.design.test.NjComposeRule
import dev.nightjar.mast.ui.design.theme.NjMastTheme
import dev.nightjar.mast.ui.status.check.ui.CheckContent
import dev.nightjar.mast.ui.status.check.vm.CheckScreenState
import dev.nightjar.mast.ui.status.check.vm.CheckUiState
import dev.nightjar.mast.ui.status.vm.RecordingNavigator
import dev.nightjar.mast.ui.status.vm.StatusFixtures
import kotlin.test.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * Check screen: the hero, the incident and mute rows and the back control, with fake and fixed data.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], qualifiers = "en-rGB-w390dp-h1800dp-xxhdpi")
class CheckScreenTest {
    @get:Rule
    val rule = NjComposeRule()

    private val compose get() = rule.compose
    private val fx = StatusFixtures
    private val cf = CheckFixtures

    private fun ready(model: dev.nightjar.mast.ui.status.check.vm.CheckModel, unmuteFailed: Boolean = false) =
        CheckScreenState(CheckUiState.Ready(model), unmuteFailed)

    @Test
    fun theHeroNamesTheStateAndTheDetectorCount() {
        compose.setContent {
            NjMastTheme(dark = true) {
                CheckContent(ready(cf.model()), CheckKind.IDENTITY_REQUESTS, RecordingNavigator(), zone = fx.ZONE)
            }
        }
        compose.onNodeWithText("Secure").assertExists()
        compose.onNodeWithText("2 of 4 detectors running").assertExists()
    }

    @Test
    fun aFamilyWithAllDetectorsOffReadsOff() {
        compose.setContent {
            NjMastTheme(dark = true) {
                CheckContent(
                    ready(cf.model(detail = cf.detail(detectors = listOf(cf.SWITCHED_OFF)))),
                    CheckKind.IDENTITY_REQUESTS,
                    RecordingNavigator(),
                    zone = fx.ZONE,
                )
            }
        }
        compose.onAllNodesWithText("Off")[0].assertExists()
        compose.onNodeWithText("Secure").assertDoesNotExist()
    }

    @Test
    fun anIncidentRowOpensTheIncident() {
        val navigator = RecordingNavigator()
        val model = cf.model(detail = cf.detail(incidents = listOf(IncidentId(1), IncidentId(2))), incidents = cf.INCIDENTS)
        compose.setContent {
            NjMastTheme(dark = true) {
                CheckContent(ready(model), CheckKind.IDENTITY_REQUESTS, navigator, zone = fx.ZONE)
            }
        }
        // Incident 1 is the Suspicious one; incident 2 has the same title with another verdict.
        compose.onNode(hasText("SIM identity requested", substring = true) and hasText("Suspicious", substring = true))
            .performScrollTo()
            .performClick()
        assertEquals(listOf<Route>(Route.Incident(1L)), navigator.routes)
    }

    @Test
    fun theMuteRowOpensTheMuteSheet() {
        val navigator = RecordingNavigator()
        compose.setContent {
            NjMastTheme(dark = true) {
                CheckContent(ready(cf.model()), CheckKind.IDENTITY_REQUESTS, navigator, zone = fx.ZONE)
            }
        }
        compose.onNodeWithText("Mute alerts").performScrollTo().performClick()
        assertEquals(listOf<Route>(Route.MuteSheet("identity")), navigator.routes)
    }

    @Test
    fun withoutAMuteControlThereIsNoMuteRow() {
        compose.setContent {
            NjMastTheme(dark = true) {
                CheckContent(ready(cf.model(canMute = false)), CheckKind.IDENTITY_REQUESTS, RecordingNavigator(), zone = fx.ZONE)
            }
        }
        compose.onNodeWithText("Mute alerts").assertDoesNotExist()
    }

    @Test
    fun backGoesBack() {
        val navigator = RecordingNavigator()
        compose.setContent {
            NjMastTheme(dark = true) {
                CheckContent(ready(cf.model()), CheckKind.IDENTITY_REQUESTS, navigator, zone = fx.ZONE)
            }
        }
        compose.onNodeWithContentDescription("Back").performClick()
        assertEquals(1, navigator.backs)
    }
}
