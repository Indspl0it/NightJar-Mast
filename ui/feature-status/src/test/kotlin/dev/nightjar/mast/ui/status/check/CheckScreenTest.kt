package dev.nightjar.mast.ui.status.check

import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import dev.nightjar.mast.core.api.model.detection.IncidentId
import dev.nightjar.mast.core.api.nav.Route
import dev.nightjar.mast.core.api.read.CheckKind
import dev.nightjar.mast.core.api.read.CheckMute
import dev.nightjar.mast.core.api.read.CheckState
import dev.nightjar.mast.ui.design.test.NjScreenshotRule
import dev.nightjar.mast.ui.design.theme.NjMastTheme
import dev.nightjar.mast.ui.status.check.ui.CheckContent
import dev.nightjar.mast.ui.status.check.ui.MuteSheetContent
import dev.nightjar.mast.ui.status.check.vm.CheckScreenState
import dev.nightjar.mast.ui.status.check.vm.CheckUiState
import dev.nightjar.mast.ui.status.check.vm.MuteChoice
import dev.nightjar.mast.ui.status.check.vm.MuteSheetState
import dev.nightjar.mast.ui.status.check.vm.MuteStep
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
 * Check screen and mute sheet: one golden per state through the shared harness (dark and light), fake and
 * fixed data. The busiest state also renders on a small phone and a tablet.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], qualifiers = "en-rGB-w390dp-h1800dp-xxhdpi")
class CheckScreenTest {
    @get:Rule
    val screenshots = NjScreenshotRule()

    private val compose get() = screenshots.compose
    private val fx = StatusFixtures
    private val cf = CheckFixtures

    private fun ready(model: dev.nightjar.mast.ui.status.check.vm.CheckModel, unmuteFailed: Boolean = false) =
        CheckScreenState(CheckUiState.Ready(model), unmuteFailed)

    private val encryptionDetail = cf.detail(
        kind = CheckKind.ENCRYPTION,
        detectors = listOf(cf.RUNNING_EVENTS.copy(detectorId = "encryption-android-radio"), cf.NEEDS_LOGS.copy(detectorId = "encryption-modem-logs")),
        related = listOf("require-encryption"),
    )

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

    // One golden per state.

    private fun golden(
        name: String,
        screen: CheckScreenState,
        kind: CheckKind = CheckKind.IDENTITY_REQUESTS,
        width: Dp = 390.dp,
    ) = screenshots.njScreenshot(name, width = width, height = 1900.dp) {
        CheckContent(screen, kind, RecordingNavigator(), zone = fx.ZONE)
    }

    @Test
    fun clearGolden() = golden("check_clear", ready(cf.model()))

    @Test
    fun rateFamilyGolden() = golden(
        "check_rate",
        ready(cf.model(detail = cf.detail(incidents = listOf(IncidentId(1), IncidentId(2))), incidents = cf.INCIDENTS, rates = true)),
    )

    @Test
    fun rateLearningGolden() = golden("check_rate_learning", ready(cf.model(learning = true)))

    @Test
    fun flaggedGolden() = golden(
        "check_flagged",
        ready(
            cf.model(
                detail = cf.detail(state = CheckState.FLAGGED, incidents = listOf(IncidentId(1), IncidentId(2))),
                incidents = cf.INCIDENTS,
                rates = true,
            ),
        ),
    )

    @Test
    fun encryptionGolden() = golden(
        "check_encryption",
        ready(cf.model(detail = encryptionDetail)),
        kind = CheckKind.ENCRYPTION,
    )

    @Test
    fun notVisibleGolden() = golden(
        "check_not_visible",
        ready(cf.model(detail = cf.detail(detectors = listOf(cf.NEEDS_LOGS, cf.NEEDS_LSPOSED), related = emptyList()))),
    )

    @Test
    fun offGolden() = golden(
        "check_off",
        ready(cf.model(detail = cf.detail(detectors = listOf(cf.SWITCHED_OFF)))),
    )

    @Test
    fun mutedUntilGolden() = golden(
        "check_muted_until",
        ready(cf.model(detail = cf.detail(mute = CheckMute(fx.at(18, 0))))),
    )

    @Test
    fun mutedUntilUnmutedGolden() = golden(
        "check_muted_forever",
        ready(cf.model(detail = cf.detail(mute = CheckMute(null)))),
    )

    @Test
    fun unmuteFailedGolden() = golden(
        "check_unmute_failed",
        ready(cf.model(detail = cf.detail(mute = CheckMute(null))), unmuteFailed = true),
    )

    @Test
    fun noMuteControlGolden() = golden("check_no_mute", ready(cf.model(canMute = false)))

    @Test
    fun unavailableGolden() = golden(
        "check_unavailable",
        CheckScreenState(CheckUiState.Unavailable(CheckKind.IDENTITY_REQUESTS), false),
    )

    @Test
    fun loadingGolden() = golden("check_loading", CheckScreenState(CheckUiState.Loading, false))

    @Test
    fun smallPhoneGolden() = golden(
        "check_rate_small",
        ready(cf.model(detail = cf.detail(incidents = listOf(IncidentId(1), IncidentId(2))), incidents = cf.INCIDENTS, rates = true)),
        width = 360.dp,
    )

    @Test
    @Config(sdk = [34], qualifiers = "en-rGB-w840dp-h2000dp-xxhdpi")
    fun tabletGolden() = golden(
        "check_rate_tablet",
        ready(cf.model(detail = cf.detail(incidents = listOf(IncidentId(1), IncidentId(2))), incidents = cf.INCIDENTS, rates = true)),
        width = 840.dp,
    )

    // The mute sheet.

    private fun sheetState(
        choice: MuteChoice = MuteChoice.ONE_HOUR,
        step: MuteStep = MuteStep.IDLE,
        available: Boolean = true,
    ) = MuteSheetState(CheckKind.IDENTITY_REQUESTS, choice, step, available, fx.NOW_MS, fx.ZONE)

    private fun sheetGolden(name: String, state: MuteSheetState) =
        screenshots.njScreenshot(name, height = 900.dp) {
            MuteSheetContent(state, onChoose = {}, onSave = {}, onDismiss = {})
        }

    @Test
    fun muteSheetHourGolden() = sheetGolden("check_mute_sheet", sheetState())

    @Test
    fun muteSheetTomorrowGolden() = sheetGolden("check_mute_sheet_tomorrow", sheetState(MuteChoice.UNTIL_TOMORROW))

    @Test
    fun muteSheetUnmutedGolden() = sheetGolden("check_mute_sheet_unmuted", sheetState(MuteChoice.UNTIL_UNMUTED))

    @Test
    fun muteSheetSavingGolden() = sheetGolden("check_mute_sheet_saving", sheetState(step = MuteStep.SAVING))

    @Test
    fun muteSheetFailedGolden() = sheetGolden("check_mute_sheet_failed", sheetState(step = MuteStep.FAILED))

    @Test
    fun muteSheetUnavailableGolden() = sheetGolden("check_mute_sheet_unavailable", sheetState(available = false))
}
