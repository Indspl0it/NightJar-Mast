package dev.nightjar.mast.ui.design.budget

import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.remember
import androidx.compose.runtime.staticCompositionLocalOf
import dev.nightjar.mast.ui.design.chart.core.ChartMarkLevel
import dev.nightjar.mast.ui.design.glyph.HeroKind
import dev.nightjar.mast.ui.design.glyph.VerdictKind

/**
 * Where a severity colour (`verdictWarn`, `verdictBad` or the chart mark of the same hue) is used on a
 * screen. The colour budget allows one [TopMark] per screen, at most one chart that carries [ChartMark]s
 * (the marks inside that chart may repeat, for example the incidents of a timeline), and any number
 * of [RowLead] marks. A use in no known place is [Other], and the budget check fails for it.
 */
enum class SeverityRole {
    /** The header badge (or hero ring), or the verdict glyph of a tag. At most one per screen. */
    TopMark,

    /** A marked element of a chart. Only one chart per screen may carry marks; it may carry many. */
    ChartMark,

    /** The leading glyph of a row. Exempt from the budget. */
    RowLead,

    /** Any other place. Never allowed. */
    Other,
}

/** The two severity hues the budget rations. The all-clear hue is not rationed. */
enum class SeverityHue {
    /** `verdictWarn`. */
    Warn,

    /** `verdictBad`. */
    Bad,
}

/** One use that the colour budget counts while it is on screen. */
sealed interface BudgetUse {
    /** A severity colour in [role]. [chart] identifies the chart of a [SeverityRole.ChartMark]. */
    class Severity(val role: SeverityRole, val hue: SeverityHue, val chart: Any? = null) : BudgetUse {
        override fun toString(): String = "Severity($role, $hue)"
    }

    /** A primary kit button. At most one per screen. */
    data object PrimaryButton : BudgetUse
}

/**
 * Counts the budget uses that are on screen. Test builds provide one through
 * [LocalColourBudgetRecorder]. Without one nothing is counted, so production pays nothing.
 */
interface ColourBudgetRecorder {
    /** Starts counting [use]. Closing the result stops counting it. */
    fun record(use: BudgetUse): AutoCloseable
}

/** The recorder of the current composition, or null when nothing is counted. */
val LocalColourBudgetRecorder = staticCompositionLocalOf<ColourBudgetRecorder?> { null }

/** The role that a severity glyph gets in the current slot. Outside every slot it is [SeverityRole.Other]. */
val LocalSeverityRole = staticCompositionLocalOf { SeverityRole.Other }

/**
 * Gives every severity glyph in [content] the role [role]. Slots of the kit components use it.
 * Without a recorder the role is never read, so [content] runs with no provider around it.
 */
@Composable
fun SeverityRoleScope(role: SeverityRole, content: @Composable () -> Unit) {
    if (LocalColourBudgetRecorder.current == null) {
        content()
    } else {
        CompositionLocalProvider(LocalSeverityRole provides role, content = content)
    }
}

/** The rationed hue of a verdict glyph, or null for a glyph that uses no severity colour. */
internal fun VerdictKind.severityHue(): SeverityHue? = when (this) {
    VerdictKind.Warn -> SeverityHue.Warn
    VerdictKind.Bad -> SeverityHue.Bad
    VerdictKind.Ok, VerdictKind.Info, VerdictKind.Fail, VerdictKind.None -> null
}

/** The rationed hue of a hero ring, or null for a ring that uses no severity colour. */
internal fun HeroKind.severityHue(): SeverityHue? = when (this) {
    HeroKind.Warn -> SeverityHue.Warn
    HeroKind.Bad -> SeverityHue.Bad
    HeroKind.Ok, HeroKind.Health -> null
}

/** The rationed hue of a chart mark level. */
internal fun ChartMarkLevel.severityHue(): SeverityHue = when (this) {
    ChartMarkLevel.Warn -> SeverityHue.Warn
    ChartMarkLevel.Bad -> SeverityHue.Bad
}

/**
 * Counts one use of [hue] in [role] while the caller is on screen. A null [hue] (the all-clear
 * colour, or no colour) counts nothing. A recomposition does not count the use again.
 */
@Composable
fun RecordSeverityUse(hue: SeverityHue?, role: SeverityRole = LocalSeverityRole.current) {
    val recorder = LocalColourBudgetRecorder.current ?: return
    if (hue == null) return
    DisposableEffect(recorder, role, hue) {
        val handle = recorder.record(BudgetUse.Severity(role, hue))
        onDispose { handle.close() }
    }
}

/**
 * Counts the marks of one chart instance while the chart is on screen. A null [hue] or a [count] of
 * zero means the chart has no mark. A chart may carry many marks (for example the incidents of a
 * timeline), but a screen may show only one chart that carries marks.
 */
@Composable
fun RecordChartMark(hue: SeverityHue?, count: Int = 1) {
    val recorder = LocalColourBudgetRecorder.current ?: return
    val chart = remember { Any() }
    if (hue == null || count <= 0) return
    DisposableEffect(recorder, hue, chart, count) {
        val handles = List(count) { recorder.record(BudgetUse.Severity(SeverityRole.ChartMark, hue, chart)) }
        onDispose { handles.forEach { it.close() } }
    }
}

/** Counts one primary kit button while it is on screen. */
@Composable
fun RecordPrimaryButton() {
    val recorder = LocalColourBudgetRecorder.current ?: return
    DisposableEffect(recorder) {
        val handle = recorder.record(BudgetUse.PrimaryButton)
        onDispose { handle.close() }
    }
}
