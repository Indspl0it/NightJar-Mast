package dev.nightjar.mast.ui.protect

import androidx.compose.runtime.Composable
import dev.nightjar.mast.core.api.model.policy.Level
import dev.nightjar.mast.core.api.read.AllowState
import dev.nightjar.mast.core.api.read.AllowedNow
import dev.nightjar.mast.core.api.read.AllowedRow
import dev.nightjar.mast.core.api.read.AppliedState
import dev.nightjar.mast.core.api.read.ChangeEntry
import dev.nightjar.mast.core.api.read.ChangeOutcome
import dev.nightjar.mast.core.api.read.ChangeSource
import dev.nightjar.mast.core.api.read.HeldReason
import dev.nightjar.mast.core.api.read.RadioGeneration
import dev.nightjar.mast.core.api.read.WifiCallingMode
import dev.nightjar.mast.dal.api.plugin.SimSlot
import dev.nightjar.mast.ui.design.test.DesignFixtures
import dev.nightjar.mast.ui.design.test.NJ_DOCS_TALL_QUALIFIERS
import dev.nightjar.mast.ui.design.test.NjScreenshotRule
import dev.nightjar.mast.ui.design.test.njDocsScreenshot
import dev.nightjar.mast.ui.protect.changelog.ChangeLogScreen
import dev.nightjar.mast.ui.protect.changelog.ChangeLogUiState
import dev.nightjar.mast.ui.protect.home.ui.ModemSettingsGroup
import dev.nightjar.mast.ui.protect.home.ui.ProtectActions
import dev.nightjar.mast.ui.protect.home.ui.ProtectScreen
import dev.nightjar.mast.ui.protect.home.vm.AppliedItem
import dev.nightjar.mast.ui.protect.home.vm.ProtectUiState
import dev.nightjar.mast.ui.protect.home.vm.RulesSummary
import dev.nightjar.mast.ui.protect.home.vm.ShieldAvailability
import dev.nightjar.mast.ui.protect.home.vm.ShieldCategoryKey
import dev.nightjar.mast.ui.protect.home.vm.ShieldItem
import dev.nightjar.mast.ui.protect.home.vm.ShieldKey
import dev.nightjar.mast.ui.protect.home.vm.ShieldValue
import dev.nightjar.mast.ui.protect.restore.RestoreEverythingSheet
import dev.nightjar.mast.ui.protect.restore.RestoreReviewItem
import dev.nightjar.mast.ui.protect.restore.RestoreStep
import dev.nightjar.mast.ui.protect.restore.RestoreUiState
import dev.nightjar.mast.ui.protect.rules.modem.BackupPartition
import dev.nightjar.mast.ui.protect.rules.modem.ModemBackup
import dev.nightjar.mast.ui.protect.rules.modem.ModemRulesUiState
import dev.nightjar.mast.ui.protect.state.lockdown.LockdownUntil
import java.time.LocalDate
import java.time.ZoneOffset
import java.util.Locale
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * The images of the documentation website for the Protect tab, the change log and the Restore everything
 * sheet: one phone screen each, in the dark theme, through the shared harness, plus one tall image of the
 * whole Protect tab. The state is synthetic and the zone is UTC, so the times do not move.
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
    private fun protect(state: ProtectUiState) {
        ProtectScreen(
            state = state,
            actions = ProtectActions(),
            zone = ZoneOffset.UTC,
            modemSettings = {
                ModemSettingsGroup(
                    state = ModemRulesUiState(
                        loading = false,
                        backup = ModemBackup.Present(
                            listOf(
                                BackupPartition("modemst1", 2_097_152L, "ab".repeat(32), CHECKED_MS),
                                BackupPartition("modemst2", 2_097_152L, "cd".repeat(32), CHECKED_MS),
                                BackupPartition("fsg", 2_097_152L, "ef".repeat(32), CHECKED_MS),
                            ),
                        ),
                    ),
                    onBackUpNow = {},
                    onCopy = {},
                    onOpenShield = {},
                    zone = ZoneOffset.UTC,
                )
            },
        )
    }

    @Test
    fun protectPrevent() = screenshots.njDocsScreenshot("protect") { protect(PREVENT) }

    @Test
    fun protectDetect() = screenshots.njDocsScreenshot("protect-detect") {
        protect(PREVENT.copy(level = Level.WATCH, applied = emptyList(), allowed = ALLOWED_ALL, rules = RulesSummary()))
    }

    @Test
    fun protectLockdown() = screenshots.njDocsScreenshot("protect-lockdown") {
        protect(
            PREVENT.copy(
                level = Level.LOCKDOWN,
                lockdownActive = true,
                lockdownUntil = LockdownUntil.UserStops,
                canEndLockdown = true,
            ),
        )
    }

    @Test
    @Config(sdk = [DesignFixtures.SDK], qualifiers = NJ_DOCS_TALL_QUALIFIERS)
    fun protectWhole() = screenshots.njDocsScreenshot("protect-whole", tall = true) { protect(PREVENT) }

    @Test
    fun changeLog() = screenshots.njDocsScreenshot("change-log") {
        ChangeLogScreen(
            state = ChangeLogUiState(loading = false, available = true, entries = ENTRIES, revertibleCount = 3),
            onBack = {},
            onRestoreEverything = {},
            zone = ZoneOffset.UTC,
            locale = Locale.UK,
        )
    }

    @Test
    fun restoreReview() = screenshots.njDocsScreenshot("restore-sheet") {
        RestoreEverythingSheet(
            state = RestoreUiState(step = RestoreStep.REVIEW, review = REVIEW),
            onRestore = {},
            onClose = {},
        )
    }

    @Test
    fun restoreDone() = screenshots.njDocsScreenshot("restore-done") {
        RestoreEverythingSheet(
            state = RestoreUiState(step = RestoreStep.DONE, total = 2, restoredCount = 2),
            onRestore = {},
            onClose = {},
        )
    }

    private companion object {
        /** 2026-11-30 14:02 UTC. */
        const val CHECKED_MS = 1_796_047_320_000L

        val ALLOWED_ALL = AllowedNow(
            rows = listOf(
                AllowedRow(
                    sim = SimSlot(0),
                    generations = mapOf(
                        RadioGeneration.G5 to AllowState.ALLOWED,
                        RadioGeneration.G4 to AllowState.ALLOWED,
                        RadioGeneration.G3 to AllowState.ALLOWED,
                        RadioGeneration.G2 to AllowState.ALLOWED,
                    ),
                ),
            ),
            checkedMs = CHECKED_MS,
        )

        val ALLOWED_PREVENT = AllowedNow(
            rows = listOf(0, 1).map { slot ->
                AllowedRow(
                    sim = SimSlot(slot),
                    generations = mapOf(
                        RadioGeneration.G5 to AllowState.ALLOWED,
                        RadioGeneration.G4 to AllowState.ALLOWED,
                        RadioGeneration.G3 to AllowState.ALLOWED,
                        RadioGeneration.G2 to AllowState.BLOCKED,
                    ),
                    requireEncryption = true,
                    wifiCalling = WifiCallingMode.FAMILIAR_ONLY,
                )
            },
            avoidedCells = 1,
            checkedMs = CHECKED_MS,
        )

        fun applied(id: String, state: AppliedState, held: HeldReason? = null) = AppliedItem(
            featureId = id,
            key = ShieldKey.of(id),
            title = null,
            sim = null,
            state = state,
            readbackMs = if (state == AppliedState.APPLIED) CHECKED_MS else null,
            heldReason = held,
            failureReason = null,
        )

        fun shield(
            id: String,
            category: ShieldCategoryKey,
            value: ShieldValue = ShieldValue.LEVEL_DEFAULT,
            availability: ShieldAvailability = ShieldAvailability.AVAILABLE,
        ) = ShieldItem(
            featureId = id,
            key = ShieldKey.of(id),
            title = null,
            summary = null,
            icon = "shield",
            on = true,
            availability = availability,
            blockedThisWeek = 0,
            category = category,
            value = value,
        )

        /** The Prevent level (the enum name is GUARD) with a full list of shields and applied changes. */
        val PREVENT = ProtectUiState(
            loading = false,
            dataAvailable = true,
            level = Level.GUARD,
            allowed = ALLOWED_PREVENT,
            applied = listOf(
                applied("block_2g", AppliedState.APPLIED),
                applied("require_encryption", AppliedState.APPLIED),
                applied("hide_sim_id", AppliedState.HELD, held = HeldReason.NEEDS_MODEM_RESTART),
            ),
            shields = listOf(
                shield("block_2g", ShieldCategoryKey.NETWORK),
                shield("require_encryption", ShieldCategoryKey.NETWORK, ShieldValue.ON),
                shield(
                    "call_forwarding_watchdog",
                    ShieldCategoryKey.NETWORK,
                    ShieldValue.NEEDS_LSPOSED,
                    ShieldAvailability.NEEDS_LSPOSED,
                ),
                shield("hide_sim_id", ShieldCategoryKey.LOCATION),
                shield(
                    "silent_sms_alerts",
                    ShieldCategoryKey.CALLS_SIM,
                    ShieldValue.NOT_ON_PHONE,
                    ShieldAvailability.NOT_ON_THIS_PHONE,
                ),
                shield("lockdown_on_attack", ShieldCategoryKey.TELEMETRY, ShieldValue.OFF),
            ),
            rules = RulesSummary(
                placesCount = 2,
                scheduleOn = false,
                wifiCalling = WifiCallingMode.FAMILIAR_ONLY,
                lockdownOnAttack = true,
                airplaneOnAttack = false,
                untrustedCount = 1,
            ),
            lastChangeMs = CHECKED_MS,
        )

        val REVIEW = listOf(
            RestoreReviewItem(
                "block-2g", "net_mask", 0, "01", "00", stockSaved = true, currentKey = "on", stockKey = "off",
            ),
            RestoreReviewItem(
                "block-2g", "net_mask", 1, "01", "00", stockSaved = true, currentKey = "on", stockKey = "off",
            ),
            RestoreReviewItem(
                "null-cipher",
                "root_toggle",
                null,
                "01",
                "00",
                stockSaved = true,
                currentKey = "on",
                stockKey = "off",
            ),
            RestoreReviewItem("lte-bands", "band_mask", 0, "0f", "ff", stockSaved = true),
        )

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
            failureReason = "readback_mismatch".takeIf { outcome == ChangeOutcome.FAILED },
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
            change(
                at(27, 18, 12),
                "block_2g",
                "off",
                "on",
                ChangeSource.RULE,
                "Office",
                sim = 1,
                outcome = ChangeOutcome.HELD,
                held = HeldReason.CALL_ACTIVE,
            ),
            change(at(27, 9, 2), "block_3g", "off", "on", ChangeSource.YOU, sim = 1, outcome = ChangeOutcome.FAILED),
            change(at(26, 15, 3), "block_2g", "on", "off", ChangeSource.ATTACK, sim = 0),
        )
    }
}
