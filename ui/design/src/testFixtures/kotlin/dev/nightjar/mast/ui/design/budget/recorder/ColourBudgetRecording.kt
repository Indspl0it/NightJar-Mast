package dev.nightjar.mast.ui.design.budget.recorder

import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.test.junit4.ComposeContentTestRule
import dev.nightjar.mast.ui.design.budget.BudgetUse
import dev.nightjar.mast.ui.design.budget.ColourBudgetRecorder
import dev.nightjar.mast.ui.design.budget.LocalColourBudgetRecorder
import dev.nightjar.mast.ui.design.budget.SeverityRole

/** The budget uses on screen at one moment. */
data class ColourBudgetCounts(
    /** Hero rings and tag glyphs in a severity hue. */
    val topMarks: Int,
    /** Chart marks of each chart instance that carries marks. Marks may repeat inside the one allowed chart. */
    val chartMarksPerChart: List<Int>,
    /** Leading row glyphs in a severity hue. They are exempt. */
    val rowLeads: Int,
    /** Severity uses in no known place. */
    val other: Int,
    /** Primary kit buttons. */
    val primaryButtons: Int,
) {
    /** The budget rules this screen breaks, in words. Empty when it keeps the budget. */
    fun violations(): List<String> = buildList {
        if (topMarks > 1) add("$topMarks top severity marks (hero or tag), at most 1 is allowed")
        if (chartMarksPerChart.size > 1) {
            add("${chartMarksPerChart.size} charts carry severity marks, at most 1 chart is allowed")
        }
        if (other > 0) add("$other severity colour uses outside a hero, tag, chart mark or row lead")
        if (primaryButtons > 1) add("$primaryButtons primary buttons, at most 1 is allowed")
    }
}

/**
 * A [ColourBudgetRecorder] for tests. It holds the uses that are on screen now: a use is added when
 * its composable enters the composition and removed when it leaves. It is safe to use from the
 * test thread and the composition thread.
 */
class ColourBudgetRecording : ColourBudgetRecorder {
    private val lock = Any()
    private val live = ArrayList<Entry>()
    private var recorded = 0

    private class Entry(val use: BudgetUse)

    override fun record(use: BudgetUse): AutoCloseable {
        val entry = Entry(use)
        synchronized(lock) {
            live += entry
            recorded++
        }
        // Closing twice removes the use once.
        return AutoCloseable { synchronized(lock) { live.removeAll { it === entry } } }
    }

    /** Every use recorded since the start, also those that left the screen. */
    val recordedCount: Int get() = synchronized(lock) { recorded }

    /** The uses on screen now. */
    fun counts(): ColourBudgetCounts {
        val uses = synchronized(lock) { live.map { it.use } }
        val severity = uses.filterIsInstance<BudgetUse.Severity>()
        return ColourBudgetCounts(
            topMarks = severity.count { it.role == SeverityRole.TopMark },
            chartMarksPerChart = severity.filter { it.role == SeverityRole.ChartMark }
                .groupBy { it.chart ?: NO_CHART }
                .values
                .map { it.size },
            rowLeads = severity.count { it.role == SeverityRole.RowLead },
            other = severity.count { it.role == SeverityRole.Other },
            primaryButtons = uses.count { it == BudgetUse.PrimaryButton },
        )
    }

    /** Fails with every broken rule when the uses on screen break the colour budget. */
    fun assertColourBudget() {
        val violations = counts().violations()
        if (violations.isNotEmpty()) {
            throw AssertionError("Colour budget broken:\n" + violations.joinToString(separator = "\n") { "- $it" })
        }
    }

    private companion object {
        /** The chart of a chart mark that names none. All such marks count as one chart. */
        val NO_CHART = Any()
    }
}

/** Counts the budget uses of [content] in [recording]. */
@Composable
fun RecordColourBudget(recording: ColourBudgetRecording, content: @Composable () -> Unit) {
    CompositionLocalProvider(LocalColourBudgetRecorder provides recording, content = content)
}

/**
 * Sets [content] with a new recording, waits until the composition is idle and checks the colour
 * budget. Returns the recording for more checks. Screen golden tests call this next to the golden.
 */
fun ComposeContentTestRule.assertColourBudget(content: @Composable () -> Unit): ColourBudgetRecording {
    val recording = ColourBudgetRecording()
    setContent { RecordColourBudget(recording, content) }
    waitForIdle()
    recording.assertColourBudget()
    return recording
}

/** Waits until the composition is idle and checks the colour budget of [recording]. */
fun ComposeContentTestRule.assertColourBudget(recording: ColourBudgetRecording) {
    waitForIdle()
    recording.assertColourBudget()
}
