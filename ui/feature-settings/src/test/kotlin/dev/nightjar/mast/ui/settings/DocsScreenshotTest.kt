package dev.nightjar.mast.ui.settings

import androidx.compose.runtime.Composable
import dev.nightjar.mast.core.api.read.MonitoringState
import dev.nightjar.mast.ui.design.test.DesignFixtures
import dev.nightjar.mast.ui.design.test.NJ_DOCS_TALL_QUALIFIERS
import dev.nightjar.mast.ui.design.test.NjScreenshotRule
import dev.nightjar.mast.ui.design.test.njDocsScreenshot
import dev.nightjar.mast.ui.settings.home.AlertFrequencyChoice
import dev.nightjar.mast.ui.settings.home.HealthSummary
import dev.nightjar.mast.ui.settings.home.SettingsNavigation
import dev.nightjar.mast.ui.settings.home.SettingsScreen
import dev.nightjar.mast.ui.settings.home.SettingsSheetKey
import dev.nightjar.mast.ui.settings.home.SettingsUiState
import dev.nightjar.mast.ui.settings.notifications.MutedList
import dev.nightjar.mast.ui.settings.notifications.NotificationsScreen
import dev.nightjar.mast.ui.settings.notifications.NotificationsUiState
import dev.nightjar.mast.ui.settings.notifications.SelfAlertPrefs
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * The images of the documentation website for the Settings and Notifications screens: one phone screen
 * each, in the dark theme, through the shared harness, plus tall images of each whole screen. The states
 * are synthetic.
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

    @Composable
    private fun settings(aboutOpen: Boolean = false) {
        SettingsScreen(
            state = FULL,
            navigation = NAVIGATION,
            onMaskIdentifiers = {},
            onTheme = {},
            onOpenSheet = {},
            onMonitoring = {},
            sheet = {},
            aboutOpen = aboutOpen,
            summaryOpen = false,
            reducedMotion = true,
        )
    }

    @Composable
    private fun notifications() {
        NotificationsScreen(
            state = NotificationsUiState(
                loading = false,
                muted = MutedList.Known(emptyList()),
                morningMinute = 8 * 60,
                selfAlerts = SelfAlertPrefs(),
            ),
            onBack = {},
            onFrequency = {},
            onLikelyAttack = {},
            onWorthALook = {},
            onBackToNormal = {},
            onProtectionChanges = {},
            onMonitoringProblems = {},
            onUnmute = {},
            onAndroidSettings = {},
        )
    }

    @Test
    fun settingsHome() = screenshots.njDocsScreenshot("settings") { settings() }

    @Test
    @Config(sdk = [DesignFixtures.SDK], qualifiers = NJ_DOCS_TALL_QUALIFIERS)
    fun settingsWhole() = screenshots.njDocsScreenshot("settings-whole", tall = true) { settings() }

    @Test
    fun settingsAbout() = screenshots.njDocsScreenshot("settings-about") { settings(aboutOpen = true) }

    @Test
    fun notificationSettings() = screenshots.njDocsScreenshot("settings-notifications") { notifications() }

    @Test
    @Config(sdk = [DesignFixtures.SDK], qualifiers = NJ_DOCS_TALL_QUALIFIERS)
    fun notificationSettingsWhole() =
        screenshots.njDocsScreenshot("settings-notifications-whole", tall = true) { notifications() }

    private companion object {
        val NAVIGATION = SettingsNavigation(
            onBack = {},
            onNotifications = {},
            onExport = {},
            onHealth = {},
            onResearch = {},
            onHowItWorks = {},
            onLegend = {},
            onHelpPages = {},
            onCannotSee = {},
        )

        /** The Settings screen of a build with every optional source bound. */
        val FULL = SettingsUiState(
            loading = false,
            frequency = AlertFrequencyChoice.BALANCED,
            monitoring = null,
            health = HealthSummary.Known(MonitoringState.LIVE, 0),
            deviceName = "Reference phone",
            versionName = "1.0",
            morningMinute = 8 * 60,
            research = false,
            storageBytes = 48_000_000L,
            mutedCount = 1,
            sheets = mapOf(
                SettingsSheetKey.HISTORY to "30 days",
                SettingsSheetKey.MAP_DATA to null,
                SettingsSheetKey.PINNED_DATA to null,
                SettingsSheetKey.APP_LOCK to "On · relock after 1 min",
            ),
        )
    }
}
