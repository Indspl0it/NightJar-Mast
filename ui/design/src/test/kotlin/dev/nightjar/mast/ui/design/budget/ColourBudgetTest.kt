package dev.nightjar.mast.ui.design.budget

import androidx.compose.foundation.layout.Column
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.junit4.v2.createComposeRule
import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.ui.design.budget.recorder.ColourBudgetCounts
import dev.nightjar.mast.ui.design.budget.recorder.ColourBudgetRecording
import dev.nightjar.mast.ui.design.budget.recorder.RecordColourBudget
import dev.nightjar.mast.ui.design.budget.recorder.assertColourBudget
import dev.nightjar.mast.ui.design.chart.core.ChartMarkLevel
import dev.nightjar.mast.ui.design.chart.core.ChartMarkSelection
import dev.nightjar.mast.ui.design.chart.core.rememberChartMarkColors
import dev.nightjar.mast.ui.design.component.kit.NjButton
import dev.nightjar.mast.ui.design.component.kit.NjButtonStyle
import dev.nightjar.mast.ui.design.component.kit.NjRow
import dev.nightjar.mast.ui.design.component.kit.NjTag
import dev.nightjar.mast.ui.design.glyph.HeroKind
import dev.nightjar.mast.ui.design.glyph.VerdictGlyph
import dev.nightjar.mast.ui.design.glyph.VerdictKind
import dev.nightjar.mast.ui.design.theme.NjMastTheme
import org.junit.Assert.assertThrows
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * The colour budget recorder: the kit components report their severity colours and primary
 * buttons, and the check fails for a screen that breaks the budget on purpose.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class ColourBudgetTest {

    @get:Rule
    val compose = createComposeRule()

    private fun record(content: @Composable () -> Unit): ColourBudgetRecording {
        val recording = ColourBudgetRecording()
        compose.setContent { NjMastTheme { RecordColourBudget(recording) { Column { content() } } } }
        compose.waitForIdle()
        return recording
    }

    // ----- Screens that keep the budget.

    @Test
    fun oneHeroWithRowLeadsAndOnePrimaryButtonKeepsTheBudget() {
        val recording = record {
            TopMarkOf(HeroKind.Bad)
            repeat(3) { index ->
                NjRow(title = "Row $index", lead = { VerdictGlyph(VerdictKind.Bad) })
            }
            NjButton(text = "Protect", onClick = {})
            NjButton(text = "Later", onClick = {}, style = NjButtonStyle.Tonal)
            NjButton(text = "Details", onClick = {}, style = NjButtonStyle.Outlined)
        }
        assertThat(recording.counts()).isEqualTo(
            ColourBudgetCounts(topMarks = 1, chartMarksPerChart = emptyList(), rowLeads = 3, other = 0, primaryButtons = 1),
        )
        compose.assertColourBudget(recording)
    }

    @Test
    fun oneTagGlyphIsTheTopMark() {
        val recording = record {
            NjTag(text = "Suspicious", leading = { VerdictGlyph(VerdictKind.Warn) })
        }
        assertThat(recording.counts().topMarks).isEqualTo(1)
        compose.assertColourBudget(recording)
    }

    @Test
    fun allClearAndNeutralGlyphsCountNothing() {
        val recording = record {
            TopMarkOf(HeroKind.Ok)
            TopMarkOf(HeroKind.Health)
            VerdictGlyph(VerdictKind.Ok)
            VerdictGlyph(VerdictKind.Info)
            VerdictGlyph(VerdictKind.Fail)
            VerdictGlyph(VerdictKind.None)
        }
        assertThat(recording.recordedCount).isEqualTo(0)
        compose.assertColourBudget(recording)
    }

    @Test
    fun oneChartMayCarryManyMarks() {
        val recording = record {
            Chart(ChartMarkSelection(index = 2, level = ChartMarkLevel.Bad))
            Chart(null)
            ManyMarks(count = 3)
        }
        assertThat(recording.counts().chartMarksPerChart).containsExactly(1, 3)
    }

    @Test
    fun oneChartWithSeveralMarksKeepsTheBudget() {
        val recording = record {
            ManyMarks(count = 4)
            Chart(null)
        }
        assertThat(recording.counts().chartMarksPerChart).containsExactly(4)
        compose.assertColourBudget(recording)
    }

    @Test
    fun twoChartsWithMarksFail() {
        val recording = record {
            Chart(ChartMarkSelection(index = 2, level = ChartMarkLevel.Bad))
            Chart(ChartMarkSelection(index = 0, level = ChartMarkLevel.Warn))
        }
        assertThat(recording.counts().chartMarksPerChart).containsExactly(1, 1)
        val error = assertThrows(AssertionError::class.java) { compose.assertColourBudget(recording) }
        assertThat(error).hasMessageThat().contains("2 charts carry severity marks")
    }

    // ----- Screens that break the budget on purpose.

    @Test
    fun severityGlyphOutsideEveryAllowedPlaceFails() {
        // A severity colour used like text, in no hero, tag, chart mark or row lead.
        val recording = record {
            Text("Status")
            VerdictGlyph(VerdictKind.Bad)
        }
        assertThat(recording.counts().other).isEqualTo(1)
        val error = assertThrows(AssertionError::class.java) { recording.assertColourBudget() }
        assertThat(error).hasMessageThat().contains("outside a hero, tag, chart mark or row lead")
    }

    @Test
    fun twoHeroMarksFail() {
        val recording = record {
            TopMarkOf(HeroKind.Warn)
            TopMarkOf(HeroKind.Bad)
        }
        assertThat(recording.counts().topMarks).isEqualTo(2)
        val error = assertThrows(AssertionError::class.java) { compose.assertColourBudget(recording) }
        assertThat(error).hasMessageThat().contains("2 top severity marks")
    }

    @Test
    fun heroAndTagGlyphTogetherFail() {
        val recording = record {
            TopMarkOf(HeroKind.Warn)
            NjTag(text = "Suspicious", leading = { VerdictGlyph(VerdictKind.Warn) })
        }
        assertThat(recording.counts().topMarks).isEqualTo(2)
        assertThrows(AssertionError::class.java) { recording.assertColourBudget() }
    }

    @Test
    fun twoPrimaryButtonsFail() {
        val recording = record {
            NjButton(text = "Protect", onClick = {})
            NjButton(text = "Protect both SIMs", onClick = {})
        }
        assertThat(recording.counts().primaryButtons).isEqualTo(2)
        val error = assertThrows(AssertionError::class.java) { recording.assertColourBudget() }
        assertThat(error).hasMessageThat().contains("2 primary buttons")
    }

    @Test
    fun ruleExtensionFailsForABrokenScreen() {
        assertThrows(AssertionError::class.java) {
            compose.assertColourBudget {
                NjMastTheme {
                    Column {
                        NjButton(text = "Protect", onClick = {})
                        NjButton(text = "Protect again", onClick = {})
                    }
                }
            }
        }
    }

    @Test
    fun everyBrokenRuleIsListed() {
        val counts = ColourBudgetCounts(
            topMarks = 2,
            chartMarksPerChart = listOf(1, 3),
            rowLeads = 9,
            other = 1,
            primaryButtons = 2,
        )
        assertThat(counts.violations()).hasSize(4)
        assertThat(counts.violations()).contains("2 charts carry severity marks, at most 1 chart is allowed")
    }

    // ----- Recording follows the screen and costs nothing without a recorder.

    @Test
    fun useThatLeavesTheScreenIsNoLongerCounted() {
        var shown by mutableStateOf(true)
        val recording = record {
            if (shown) TopMarkOf(HeroKind.Bad)
        }
        assertThat(recording.counts().topMarks).isEqualTo(1)
        shown = false
        compose.waitForIdle()
        assertThat(recording.counts().topMarks).isEqualTo(0)
        assertThat(recording.recordedCount).isEqualTo(1)
    }

    @Test
    fun recompositionDoesNotCountAUseAgain() {
        var label by mutableStateOf("Protect")
        val recording = record {
            Text(label)
            TopMarkOf(HeroKind.Warn)
        }
        label = "Protect now"
        compose.waitForIdle()
        assertThat(recording.recordedCount).isEqualTo(1)
        assertThat(recording.counts().topMarks).isEqualTo(1)
    }

    @Test
    fun withoutARecorderTheRoleScopeProvidesNothing() {
        var role: SeverityRole? = null
        compose.setContent {
            NjMastTheme {
                SeverityRoleScope(SeverityRole.RowLead) { role = LocalSeverityRole.current }
                TopMarkOf(HeroKind.Bad)
            }
        }
        compose.waitForIdle()
        assertThat(role).isEqualTo(SeverityRole.Other)
    }

    @Test
    fun withARecorderTheRoleScopeSetsTheRole() {
        var role: SeverityRole? = null
        record { SeverityRoleScope(SeverityRole.RowLead) { role = LocalSeverityRole.current } }
        assertThat(role).isEqualTo(SeverityRole.RowLead)
    }

    /** A stand-in chart: one chart instance that resolves its mark colours. */
    @Composable
    private fun Chart(selection: ChartMarkSelection?) {
        val marks = rememberChartMarkColors(selection)
        Text(if (marks.selection == null) "No mark" else "Marked")
    }

    /** A stand-in chart that carries [count] marks, like a timeline with several incidents. */
    @Composable
    private fun ManyMarks(count: Int) {
        RecordChartMark(SeverityHue.Bad, count)
        Text("Marked $count times")
    }
}

/** A stand-in for a screen's top mark: it reports the severity hue of [kind] as the top mark. */
@Composable
private fun TopMarkOf(kind: HeroKind) {
    RecordSeverityUse(kind.severityHue(), SeverityRole.TopMark)
}
