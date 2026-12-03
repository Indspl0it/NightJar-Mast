package dev.nightjar.mast.ui.protect

import androidx.compose.runtime.Composable
import androidx.compose.ui.unit.dp
import dev.nightjar.mast.core.api.read.ChangeEntry
import dev.nightjar.mast.core.api.read.ChangeOutcome
import dev.nightjar.mast.core.api.read.ChangeSource
import dev.nightjar.mast.core.api.read.HeldReason
import dev.nightjar.mast.dal.api.plugin.SimSlot
import dev.nightjar.mast.ui.design.test.NjScreenshotRule
import dev.nightjar.mast.ui.protect.changelog.ChangeLogScreen
import dev.nightjar.mast.ui.protect.changelog.ChangeLogUiState
import dev.nightjar.mast.ui.protect.changelog.restartableEntries
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.time.LocalDate
import java.time.ZoneOffset
import java.util.Locale

/** Goldens of every state of the change log, dark and light. The zone is UTC and the locale is fixed. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], qualifiers = "en-rGB-w390dp-h1400dp-xxhdpi")
class ChangeLogScreenshotTest {
    @get:Rule val screenshots = NjScreenshotRule()

    private fun golden(name: String, content: @Composable () -> Unit) =
        screenshots.njScreenshot(name, height = 1400.dp) { content() }

    @Test
    fun loading() = golden("changelog_loading") { screen(ChangeLogUiState(loading = true)) }

    @Test
    fun notVisible() = golden("changelog_not_visible") { screen(ChangeLogUiState(loading = false, available = false)) }

    @Test
    fun empty() = golden("changelog_empty") { screen(ChangeLogUiState(loading = false, available = true)) }

    @Test
    fun full() = golden("changelog_full") {
        screen(ChangeLogUiState(loading = false, available = true, entries = ENTRIES, revertibleCount = 3))
    }

    @Test
    fun heldRestart() = golden("changelog_held_restart") {
        screen(
            ChangeLogUiState(
                loading = false,
                available = true,
                entries = ENTRIES,
                revertibleCount = 3,
                restartable = restartableEntries(ENTRIES),
            ),
        )
    }

    @Test
    fun heldRestarting() = golden("changelog_held_restarting") {
        screen(
            ChangeLogUiState(
                loading = false,
                available = true,
                entries = ENTRIES,
                revertibleCount = 3,
                restartable = restartableEntries(ENTRIES),
                restarting = true,
            ),
        )
    }

    @Test
    fun oneLiveChange() = golden("changelog_one_live") {
        screen(ChangeLogUiState(loading = false, available = true, entries = ENTRIES.take(1), revertibleCount = 1))
    }

    @Composable
    private fun screen(state: ChangeLogUiState) {
        ChangeLogScreen(
            state = state,
            onBack = {},
            onRestoreEverything = {},
            zone = ZoneOffset.UTC,
            locale = Locale.UK,
        )
    }

    private companion object {
        fun at(day: Int, hour: Int, minute: Int): Long =
            LocalDate.of(2026, 11, day).atTime(hour, minute).toInstant(ZoneOffset.UTC).toEpochMilli()

        fun change(
            atMs: Long,
            id: String,
            from: String?,
            to: String,
            source: ChangeSource,
            detail: String? = null,
            sim: Int? = null,
            outcome: ChangeOutcome = ChangeOutcome.READ_BACK,
            held: HeldReason = HeldReason.NEEDS_MODEM_RESTART,
            failure: String = "readback_mismatch",
        ) = ChangeEntry(
            atMs = atMs,
            featureId = id,
            sim = sim?.let(::SimSlot),
            fromValue = from,
            toValue = to,
            source = source,
            sourceDetail = detail,
            outcome = outcome,
            readbackMs = atMs.takeIf { outcome == ChangeOutcome.READ_BACK },
            heldReason = held.takeIf { outcome == ChangeOutcome.HELD },
            failureReason = failure.takeIf { outcome == ChangeOutcome.FAILED },
        )

        val ENTRIES = listOf(
            change(at(30, 9, 8), "block_3g", "on", "off", ChangeSource.RULE, "Left Office"),
            change(at(30, 8, 31), "block_3g", "off", "on", ChangeSource.RULE, "Office"),
            change(
                at(28, 21, 40),
                "qcom_fake_bts_barring",
                "off",
                "on",
                ChangeSource.LEVEL,
                "Prevent",
                outcome = ChangeOutcome.HELD,
            ),
            change(at(28, 21, 40), "require_encryption", "off", "on", ChangeSource.LEVEL, "Prevent"),
            change(at(28, 21, 40), "level", "watch", "guard", ChangeSource.YOU),
            change(at(27, 18, 12), "block_2g", "off", "on", ChangeSource.RULE, "Office", sim = 1, outcome = ChangeOutcome.HELD, held = HeldReason.CALL_ACTIVE),
            change(at(27, 9, 2), "block_3g", "off", "on", ChangeSource.YOU, sim = 1, outcome = ChangeOutcome.FAILED, failure = "unmapped_key"),
            change(at(26, 15, 3), "block_2g", "on", "off", ChangeSource.ATTACK, sim = 0),
            change(at(26, 14, 3), "hide_sim_id", null, "on", ChangeSource.ATTACK, sim = 0, outcome = ChangeOutcome.FAILED),
        )
    }
}
