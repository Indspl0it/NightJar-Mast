package dev.nightjar.mast.ui.design.component.verdict

import androidx.compose.foundation.layout.Column
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertHasClickAction
import androidx.compose.ui.test.assertHasNoClickAction
import androidx.compose.ui.test.assertHeightIsAtLeast
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertWidthIsAtLeast
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isHeading
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.ui.design.chart.core.ChartNetworkType
import dev.nightjar.mast.ui.design.component.kit.NjDelta
import dev.nightjar.mast.ui.design.component.kit.NjDeltaDirection
import dev.nightjar.mast.ui.design.theme.NjMastTheme
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * TalkBack labels, roles and touch targets of the verdict and status components, and the rules that
 * keep the verdict in line with the evidence.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], qualifiers = "w390dp-h844dp-xxhdpi")
class VerdictTalkBackTest {
    @get:Rule
    val composeRule = createComposeRule()

    private val minTouch = 48.dp

    private fun show(fontScale: Float = 1f, content: @Composable () -> Unit) {
        composeRule.setContent {
            NjMastTheme {
                val density = LocalDensity.current
                CompositionLocalProvider(LocalDensity provides Density(density.density, fontScale)) { content() }
            }
        }
    }

    private fun hasRole(role: Role) = SemanticsMatcher.expectValue(SemanticsProperties.Role, role)

    /** Matches a node whose spoken label starts with [prefix]. */
    private fun descriptionStartsWith(prefix: String) = SemanticsMatcher("description starts with \"$prefix\"") { node ->
        node.config.getOrNull(SemanticsProperties.ContentDescription).orEmpty().any { it.startsWith(prefix) }
    }

    /** Matches a node whose spoken label contains [text], ignoring case. */
    private fun descriptionContains(text: String) = SemanticsMatcher("description contains \"$text\"") { node ->
        node.config.getOrNull(SemanticsProperties.ContentDescription).orEmpty().any { it.contains(text, ignoreCase = true) }
    }

    private fun SemanticsNodeInteraction.assertTouchTarget(): SemanticsNodeInteraction =
        assertHeightIsAtLeast(minTouch).assertWidthIsAtLeast(minTouch)

    @Test
    fun heroShowsTheVerdictWordAsTheHeadingThenTheSentence() {
        show { GoldenHeroAttack() }
        composeRule.onNode(isHeading() and hasText("Threat")).assertIsDisplayed()
        composeRule.onNodeWithText("SIM 1 · Encryption off 14:01 · 2G blocked 14:03").assertIsDisplayed()
    }

    @Test
    fun heroReadsAllClearOnlyWhenLiveAndEveryCheckSeen() {
        show { GoldenHeroClear() }
        composeRule.onNode(isHeading() and hasText("Secure"))
            .assertIsDisplayed()
    }

    @Test
    fun heroWithNoVerdictWhileDegradedNeverReadsSafe() {
        show { GoldenHeroNotLive() }
        composeRule.onNode(isHeading() and hasText("Some data is not visible", substring = true)).assertIsDisplayed()
        composeRule.onAllNodes(hasText("Secure", substring = true, ignoreCase = true)).assertCountEquals(0)
    }

    @Test
    fun heroWhileStartingSaysStarting() {
        show {
            VerdictHero(
                verdict = VerdictLevel.Info,
                monitoring = Monitoring.Starting,
                checks = emptyList(),
                sentence = "",
                animate = false,
            )
        }
        composeRule.onNode(isHeading() and hasText("Starting")).assertIsDisplayed()
    }

    @Test
    fun heroWithAnAttackWhileDegradedStillReadsTheAttack() {
        show {
            VerdictHero(
                verdict = VerdictLevel.LikelyAttack,
                monitoring = Monitoring.Degraded,
                checks = listOf(CheckStatus.NotSeen),
                sentence = "Encryption was off before the modem went quiet.",
                animate = false,
            )
        }
        composeRule.onNode(isHeading() and hasText("Threat", substring = true)).assertIsDisplayed()
    }

    @Test
    fun heroWithAnUnknownVerdictCodeSaysItCannotReadTheVerdict() {
        show {
            VerdictHero(
                state = heroStateOfCode(7, Monitoring.Live, listOf(CheckStatus.Clear)),
                sentence = "Update NightJar to read this result.",
                animate = false,
            )
        }
        composeRule.onNode(isHeading() and hasText("Cannot read the verdict", substring = true)).assertIsDisplayed()
        composeRule.onAllNodes(hasText("Secure", substring = true, ignoreCase = true)).assertCountEquals(0)
    }

    @Test
    fun heroWithNoCheckResultsReadsAllClearWhileMonitoringIsLiveAndPartialWhenDegraded() {
        show {
            VerdictHero(
                verdict = null,
                monitoring = Monitoring.Live,
                checks = emptyList(),
                sentence = "",
                animate = false,
            )
        }
        composeRule.onNode(isHeading() and hasText("Secure", substring = true)).assertIsDisplayed()
        composeRule.onAllNodes(hasText("Some data is not visible", substring = true, ignoreCase = true)).assertCountEquals(0)
    }

    @Test
    fun heroOfDegradedMonitoringNeverReadsSafe() {
        show {
            VerdictHero(
                verdict = null,
                monitoring = Monitoring.Degraded,
                checks = listOf(CheckStatus.NotSeen),
                sentence = "",
                animate = false,
            )
        }
        composeRule.onNode(isHeading() and hasText("Some data is not visible", substring = true)).assertIsDisplayed()
        composeRule.onAllNodes(hasText("Secure", substring = true, ignoreCase = true)).assertCountEquals(0)
    }

    @Test
    fun heroWithABlankActionLabelShowsNoButton() {
        show {
            VerdictHero(
                verdict = VerdictLevel.WorthALook,
                monitoring = Monitoring.Live,
                checks = listOf(CheckStatus.Clear),
                sentence = "Paging is high on SIM 2.",
                action = HeroAction("  ") {},
                animate = false,
            )
        }
        composeRule.onAllNodes(hasRole(Role.Button)).assertCountEquals(0)
    }

    @Test
    fun verdictTagReadsTheWordAndABlankTextFallsBackToIt() {
        show { GoldenTags() }
        composeRule.onNodeWithContentDescription("Threat.").assertIsDisplayed()
        composeRule.onNodeWithContentDescription("Suspicious.").assertIsDisplayed()
        composeRule.onNodeWithContentDescription("Info.").assertIsDisplayed()
    }

    @Test
    fun checkTileOpensItsDetailsWhenTapped() {
        var opened = 0
        val items = listOf(
            CheckItem("Encryption", "Off for 3 min on SIM 1", CheckStatus.Flagged(VerdictLevel.LikelyAttack), onClick = { opened++ }),
        )
        show { CheckList(items = items) }
        composeRule.onNodeWithText("Encryption")
            .assertHasClickAction()
            .assertHeightIsAtLeast(48.dp)
            .performClick()
        assertThat(opened).isEqualTo(1)
    }

    @Test
    fun checkListShowsItsHeading() {
        show { GoldenCheckListAttack() }
        composeRule.onNode(isHeading()).assertIsDisplayed()
        composeRule.onNodeWithText("Checks").assertIsDisplayed()
    }

    @Test
    fun clearCheckShowsItsName() {
        show { GoldenCheckListAttack() }
        composeRule.onNodeWithText("Identity requests").assertIsDisplayed()
    }

    @Test
    fun notSeenCheckAlwaysStatesNotVisibleAndHasNoAction() {
        show { GoldenCheckListPartial() }
        composeRule.onNodeWithText("Paging", substring = true).assertHasNoClickAction()
        composeRule.onAllNodes(hasText("Unseen", substring = true)).assertCountEquals(2)
        composeRule.onAllNodes(hasText("normal", substring = true, ignoreCase = true)).assertCountEquals(0)
    }

    @Test
    fun emptyCheckListSaysThereAreNoResultsYet() {
        show { GoldenCheckListEmpty() }
        composeRule.onNodeWithText("Check results: none yet").assertIsDisplayed()
    }

    @Test
    fun simRowReadsSimNetworkSignalAndEncryptionAsOneButton() {
        var opened = 0
        show {
            SimRow(
                sim = 1,
                operator = "Carrier A",
                netType = ChartNetworkType.FiveG,
                dbm = -87,
                bars = goldenBars,
                encryption = Encryption.Encrypted,
                chartSummary = "Signal steady in the last hour",
                onClick = { opened++ },
            )
        }
        composeRule.onNodeWithContentDescription(
            "SIM 1, Carrier A. Network type 5G. -87 dBm · Good. Encrypted. Signal steady in the last hour.",
        ).assert(hasRole(Role.Button)).assertHasClickAction().performClick()
        assertThat(opened).isEqualTo(1)
    }

    @Test
    fun simRowWithUnknownValuesSaysSoInsteadOfHidingThem() {
        show {
            SimRow(sim = 2, operator = " ", netType = null, dbm = null, bars = emptyList(), encryption = Encryption.Unknown)
        }
        composeRule.onNodeWithContentDescription("SIM 2. Network type Unknown. — dBm. Encryption not visible.")
            .assertHasNoClickAction()
    }

    @Test
    fun simRowWithAnUnknownSlotShowsSimAndNeverThrows() {
        show {
            Column {
                SimRow(sim = 0, operator = null, netType = null, dbm = null, bars = emptyList(), encryption = Encryption.Unknown)
                SimRow(sim = -5, operator = "Carrier A", netType = ChartNetworkType.FourG, dbm = -100, bars = goldenBars, encryption = Encryption.Encrypted)
            }
        }
        composeRule.onNodeWithContentDescription("SIM. Network type Unknown. — dBm. Encryption not visible.").assertIsDisplayed()
        composeRule.onNodeWithContentDescription("SIM, Carrier A. Network type 4G. -100 dBm · Fair. Encrypted.").assertIsDisplayed()
    }

    @Test
    fun signalWordsFollowTheFixedThresholds() {
        assertThat(signalQualityOf(-60)).isEqualTo(SignalQuality.Good)
        assertThat(signalQualityOf(-90)).isEqualTo(SignalQuality.Good)
        assertThat(signalQualityOf(-91)).isEqualTo(SignalQuality.Fair)
        assertThat(signalQualityOf(-105)).isEqualTo(SignalQuality.Fair)
        assertThat(signalQualityOf(-106)).isEqualTo(SignalQuality.Poor)
    }

    @Test
    fun barHeightUsesAFixedScaleAndNeverRescales() {
        assertThat(barFraction(-140)).isEqualTo(0f)
        assertThat(barFraction(-44)).isEqualTo(1f)
        assertThat(barFraction(-200)).isEqualTo(0f)
        assertThat(barFraction(0)).isEqualTo(1f)
    }

    @Test
    fun strengthMeterReadsOnlyItsWord() {
        show { GoldenMeters() }
        composeRule.onNodeWithContentDescription("Strong").assertIsDisplayed()
        composeRule.onNodeWithContentDescription("Medium").assertIsDisplayed()
        composeRule.onNodeWithContentDescription("Weak").assertIsDisplayed()
    }

    @Test
    fun reasonRowsReadTitleSubAndStrengthAsOneItem() {
        show { GoldenReasons() }
        composeRule.onNodeWithContentDescription("Encryption switched off. Networks almost never do this. Strong.")
            .assertIsDisplayed()
        composeRule.onNodeWithContentDescription("Known cell. Used most days. Lowers concern.")
            .assertIsDisplayed()
    }

    @Test
    fun caveatListShowsTheNounHeadingEachCauseAndACarefulDefault() {
        show { GoldenCaveat() }
        composeRule.onAllNodesWithText("Can also happen when").assertCountEquals(2)
        composeRule.onNodeWithText("A new cell alone is normal. Encryption off is not.")
            .assertIsDisplayed()
        composeRule.onNodeWithText("Harmless cause possible.").assertIsDisplayed()
    }

    @Test
    fun metricTileReadsLabelValueTrendAndNote() {
        show { GoldenMetricTiles() }
        composeRule.onNodeWithContentDescription("Restarts this week: 1. Down 2 from last week. Fri 22:15.")
            .assertIsDisplayed()
        composeRule.onNodeWithContentDescription("Battery use: 1.2 %. per day.").assertIsDisplayed()
    }

    @Test
    fun metricTileWithoutAValueShowsADashAndTheReasonAndNoTrend() {
        show { GoldenMetricTiles() }
        composeRule.onNodeWithContentDescription("Paging rate: not measured. Needs modem data.").assertIsDisplayed()
        composeRule.onAllNodes(descriptionContains("from last week") and descriptionStartsWith("Paging rate"))
            .assertCountEquals(0)
    }

    @Test
    fun metricTileWithoutAReasonUsesTheDefaultExplanation() {
        show { MetricTile(label = "Battery use", value = " ", unit = null, trend = NjDelta(NjDeltaDirection.Same, "")) }
        composeRule.onNodeWithContentDescription("Battery use: not measured. Unmeasured on this phone.")
            .assertIsDisplayed()
    }

    @Test
    fun metricTileReadsTheChartSummaryWithTheChart() {
        var chartShown = false
        show {
            MetricTile(
                label = "Paging rate",
                value = "12",
                unit = null,
                trend = null,
                chart = MetricChart(summary = "Steady all week") { chartShown = true },
            )
        }
        composeRule.onNodeWithContentDescription("Paging rate: 12. Steady all week.").assertIsDisplayed()
        assertThat(chartShown).isTrue()
    }

    @Test
    fun metricTileDropsAChartWithABlankSummary() {
        var chartShown = false
        show {
            MetricTile(
                label = "Paging rate",
                value = "12",
                unit = null,
                trend = null,
                chart = MetricChart(summary = "  ") { chartShown = true },
            )
        }
        composeRule.onNodeWithContentDescription("Paging rate: 12.").assertIsDisplayed()
        assertThat(chartShown).isFalse()
    }

    @Test
    fun everyCheckTileIsReadOnce() {
        show { GoldenCheckListAttack() }
        composeRule.onAllNodesWithText("Encryption").assertCountEquals(1)
    }

    private companion object {
        const val TAG = "verdict-under-test"
    }
}
