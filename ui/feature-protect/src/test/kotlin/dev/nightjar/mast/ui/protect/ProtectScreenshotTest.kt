package dev.nightjar.mast.ui.protect

import androidx.compose.runtime.Composable
import androidx.compose.ui.unit.dp
import dev.nightjar.mast.core.api.model.policy.Level
import dev.nightjar.mast.core.api.read.AllowState
import dev.nightjar.mast.core.api.read.AllowedNow
import dev.nightjar.mast.core.api.read.AllowedRow
import dev.nightjar.mast.core.api.read.RadioGeneration
import dev.nightjar.mast.core.api.service.control.CallActivity
import dev.nightjar.mast.dal.api.plugin.SimSlot
import dev.nightjar.mast.ui.design.test.NjScreenshotRule
import dev.nightjar.mast.ui.protect.lockdown.LockdownNote
import dev.nightjar.mast.ui.protect.home.vm.ShieldAvailability
import dev.nightjar.mast.ui.protect.home.vm.ShieldKey
import dev.nightjar.mast.ui.protect.lockdown.AppliedGroup
import dev.nightjar.mast.ui.protect.lockdown.LockdownIssues
import dev.nightjar.mast.ui.protect.lockdown.LockdownSheetContent
import dev.nightjar.mast.ui.protect.lockdown.LockdownUiState
import dev.nightjar.mast.ui.protect.restore.RestoreEverythingSheet
import dev.nightjar.mast.ui.protect.restore.RestoreReviewItem
import dev.nightjar.mast.ui.protect.restore.RestoreStep
import dev.nightjar.mast.ui.protect.restore.RestoreUiState
import dev.nightjar.mast.ui.protect.rules.modem.BackupFlowSheet
import dev.nightjar.mast.ui.protect.rules.modem.ModemBackup
import dev.nightjar.mast.ui.protect.rules.modem.ModemRulesUiState
import dev.nightjar.mast.ui.protect.shield.ReadyShieldSheet
import dev.nightjar.mast.ui.protect.shield.ShieldHome
import dev.nightjar.mast.ui.protect.shield.ShieldSheetUiState
import dev.nightjar.mast.ui.protect.shield.ShieldVoiceHold
import dev.nightjar.mast.ui.protect.shield.logs.DetectorLog
import dev.nightjar.mast.ui.protect.shield.logs.DetectorLogContent
import dev.nightjar.mast.ui.protect.shield.logs.DetectorLogState
import dev.nightjar.mast.ui.protect.shield.logs.DetectorLogUiState
import dev.nightjar.mast.ui.protect.state.lockdown.LockdownEndStep
import dev.nightjar.mast.ui.protect.state.lockdown.LockdownUntil
import dev.nightjar.mast.ui.protect.state.lockdown.ProtectLockdownChip
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.time.ZoneOffset

/**
 * Goldens of the sheets that had none (the Protect screen has its own file): shield, lockdown, restore everything, modem
 * backup, detector log and the sheet of a destination that is not built yet. Each is in the shared matrix
 * (dark and light). The states are synthetic and carry no clock value.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], qualifiers = "en-rGB-w390dp-h1400dp-xxhdpi")
class ProtectScreenshotTest {
    @get:Rule val screenshots = NjScreenshotRule()

    private fun golden(name: String, content: @Composable () -> Unit) =
        screenshots.njScreenshot(name, height = 1400.dp) { content() }

    @Test
    fun lockdownChipReady() = golden("protect_lockdown_chip_ready") { chip(LockdownEndStep.IDLE, LockdownUntil.UserStops) }

    @Test
    fun lockdownChipEnding() = golden("protect_lockdown_chip_ending") { chip(LockdownEndStep.ENDING, LockdownUntil.LeaveArea) }

    @Test
    fun lockdownChipFailed() = golden("protect_lockdown_chip_failed") { chip(LockdownEndStep.FAILED, LockdownUntil.UserStops) }

    @Test
    fun lockdownChipWithoutEngine() = golden("protect_lockdown_chip_no_engine") {
        chip(LockdownEndStep.IDLE, LockdownUntil.UserStops, canEnd = false)
    }

    @Composable
    private fun chip(step: LockdownEndStep, until: LockdownUntil, canEnd: Boolean = true) {
        ProtectLockdownChip(until = until, step = step, canEnd = canEnd, onEnd = {})
    }

    @Test
    fun shieldSheetSwitch() = golden("protect_sheet_shield") { shield(home = null) }

    @Test
    fun shieldSheetLinked() = golden("protect_sheet_shield_linked") { shield(home = ShieldHome.ATTACK_RULES) }

    @Test
    fun shieldSheetVoiceWaiting() = golden("protect_sheet_shield_voice_waiting") {
        shield(home = null, voiceHold = ShieldVoiceHold.WAITING_FOR_IMS)
    }

    @Test
    fun shieldSheetVoiceNotRegistered() = golden("protect_sheet_shield_voice_not_registered") {
        shield(home = null, voiceHold = ShieldVoiceHold.IMS_NOT_REGISTERED)
    }

    @Test
    fun shieldSheetVoiceVolteUnavailable() = golden("protect_sheet_shield_voice_volte_unavailable") {
        shield(home = null, voiceHold = ShieldVoiceHold.VOLTE_NOT_AVAILABLE)
    }

    @Test
    fun shieldSheetVoiceVolteOffByUser() = golden("protect_sheet_shield_voice_volte_off_by_user") {
        shield(home = null, voiceHold = ShieldVoiceHold.VOLTE_OFF_BY_USER)
    }

    @Test
    fun shieldSheetVoiceCallActive() = golden("protect_sheet_shield_voice_call_active") {
        shield(home = null, voiceHold = ShieldVoiceHold.CALL_ACTIVE)
    }

    @Composable
    private fun shield(home: ShieldHome?, voiceHold: ShieldVoiceHold? = null) {
        ReadyShieldSheet(
            state = ShieldSheetUiState.Ready(
                featureId = ShieldKey.BLOCK_2G.featureId,
                key = ShieldKey.BLOCK_2G,
                title = null,
                reason = null,
                cost = null,
                icon = ShieldKey.BLOCK_2G.icon,
                on = true,
                availability = ShieldAvailability.AVAILABLE,
                blockedThisWeek = 3,
                showLadder = false,
                restartRequired = false,
                home = home,
                voiceHold = voiceHold,
            ),
            onChoose = {},
            onClose = {},
            onOpenHome = {},
            zone = java.time.ZoneOffset.UTC,
        )
    }

    @Test
    fun lockdownSheetWithIssues() = golden("protect_sheet_lockdown_issues") {
        LockdownSheetContent(
            state = LockdownUiState(
                simIndex = 0,
                titleNumber = 1,
                issues = LockdownIssues(
                    failed = listOf("block_2g"),
                    pending = listOf("require_encryption", "unknown_feature"),
                ),
            ),
            onSelectDuration = {},
            onLockDown = {},
            onClose = {},
        )
    }

    @Test
    fun lockdownResultFull() = golden("protect_sheet_lockdown_result") {
        LockdownSheetContent(
            state = LockdownUiState(
                issues = RESULT_ISSUES,
                until = LockdownUntil.At(UNTIL_MS),
                fromLevel = Level.GUARD,
                voiceKnown = true,
                voiceHolds = mapOf(1 to ShieldVoiceHold.VOLTE_OFF_BY_USER),
            ),
            onSelectDuration = {},
            onLockDown = {},
            onClose = {},
            zone = ZoneOffset.UTC,
        )
    }

    @Test
    fun lockdownResultEnding() = golden("protect_sheet_lockdown_result_ending") {
        LockdownSheetContent(
            state = LockdownUiState(
                issues = RESULT_ISSUES,
                until = LockdownUntil.UserStops,
                fromLevel = Level.WATCH,
                voiceKnown = true,
                ending = true,
            ),
            onSelectDuration = {},
            onLockDown = {},
            onClose = {},
            zone = ZoneOffset.UTC,
        )
    }

    @Test
    fun lockdownResultEndFailed() = golden("protect_sheet_lockdown_result_end_failed") {
        LockdownSheetContent(
            state = LockdownUiState(
                issues = RESULT_ISSUES,
                until = LockdownUntil.LeaveArea,
                fromLevel = Level.GUARD,
                note = LockdownNote.END_FAILED,
            ),
            onSelectDuration = {},
            onLockDown = {},
            onClose = {},
            zone = ZoneOffset.UTC,
        )
    }

    @Test
    fun lockdownHeldByCall() = golden("protect_sheet_lockdown_call") {
        LockdownSheetContent(
            state = LockdownUiState(
                issues = LockdownIssues(
                    pending = listOf("block_3g", "volte_vowifi_kill", "qcom_fake_bts_barring"),
                    applied = listOf(AppliedGroup(0, listOf("block_2g")), AppliedGroup(null, listOf("require_encryption"))),
                ),
                call = CallActivity.CALL,
                voiceKnown = true,
            ),
            onSelectDuration = {},
            onLockDown = {},
            onClose = {},
        )
    }

    @Test
    fun lockdownHeldByEmergencyCall() = golden("protect_sheet_lockdown_call_emergency") {
        LockdownSheetContent(
            state = LockdownUiState(
                issues = LockdownIssues(pending = listOf("block_3g")),
                call = CallActivity.EMERGENCY_CALL,
            ),
            onSelectDuration = {},
            onLockDown = {},
            onClose = {},
        )
    }

    @Test
    fun lockdownSheetVoiceHold() = golden("protect_sheet_lockdown_voice_hold") {
        LockdownSheetContent(
            state = LockdownUiState(
                simIndex = null,
                titleNumber = null,
                allowed = PREVIEW_ALLOWED,
                fromLevel = Level.GUARD,
                voiceKnown = true,
                voiceHolds = mapOf(0 to ShieldVoiceHold.IMS_NOT_REGISTERED),
            ),
            onSelectDuration = {},
            onLockDown = {},
            onClose = {},
        )
    }

    @Test
    fun lockdownSheetPreviewBothSims() = golden("protect_sheet_lockdown_preview") {
        LockdownSheetContent(
            state = LockdownUiState(
                simIndex = null,
                titleNumber = null,
                allowed = PREVIEW_ALLOWED,
                fromLevel = Level.GUARD,
                voiceKnown = true,
            ),
            onSelectDuration = {},
            onLockDown = {},
            onClose = {},
        )
    }

    @Test
    fun lockdownSheetPreviewOneSim() = golden("protect_sheet_lockdown_preview_sim") {
        LockdownSheetContent(
            state = LockdownUiState(
                simIndex = 0,
                titleNumber = 1,
                allowed = PREVIEW_ALLOWED,
                fromLevel = Level.WATCH,
            ),
            onSelectDuration = {},
            onLockDown = {},
            onClose = {},
        )
    }

    @Test
    fun lockdownSheetNoPlace() = golden("protect_sheet_lockdown_no_place") {
        LockdownSheetContent(
            state = LockdownUiState(simIndex = 0, titleNumber = 1, note = LockdownNote.HERE_NOT_AVAILABLE, selected = 1),
            onSelectDuration = {},
            onLockDown = {},
            onClose = {},
        )
    }

    @Test
    fun lockdownSheet() = golden("protect_sheet_lockdown") {
        LockdownSheetContent(
            state = LockdownUiState(simIndex = 0, titleNumber = 1),
            onSelectDuration = {},
            onLockDown = {},
            onClose = {},
        )
    }

    private val reviewItems = listOf(
        RestoreReviewItem("block-2g", "net_mask", 0, "01", "00", stockSaved = true, currentKey = "on", stockKey = "off"),
        RestoreReviewItem("block-2g", "net_mask", 1, "01", "00", stockSaved = true, currentKey = "on", stockKey = "off"),
        RestoreReviewItem("null-cipher", "root_toggle", null, "01", "00", stockSaved = true, currentKey = "on", stockKey = "off"),
        // No word for the values: "Changed" to "Stock", with the hexadecimal text behind Technical.
        RestoreReviewItem("lte-bands", "band_mask", 0, "0f", "ff", stockSaved = true),
    )

    @Test
    fun restoreReview() = golden("protect_sheet_restore_review") {
        RestoreEverythingSheet(
            state = RestoreUiState(step = RestoreStep.REVIEW, review = reviewItems),
            onRestore = {},
            onClose = {},
        )
    }

    @Test
    fun restoreReviewWithNotSavedRow() = golden("protect_sheet_restore_review_not_saved") {
        RestoreEverythingSheet(
            state = RestoreUiState(
                step = RestoreStep.REVIEW,
                review = reviewItems + RestoreReviewItem("lpp-gating", "nv_item", 0, "01", null, stockSaved = false),
            ),
            onRestore = {},
            onClose = {},
        )
    }

    @Test
    fun restoreReviewEmpty() = golden("protect_sheet_restore_review_empty") {
        RestoreEverythingSheet(
            state = RestoreUiState(step = RestoreStep.REVIEW),
            onRestore = {},
            onClose = {},
        )
    }

    @Test
    fun restoreReviewUnknown() = golden("protect_sheet_restore_review_unknown") {
        RestoreEverythingSheet(
            state = RestoreUiState(step = RestoreStep.REVIEW, reviewKnown = false),
            onRestore = {},
            onClose = {},
        )
    }

    @Test
    fun restoreRunning() = golden("protect_sheet_restore_running") {
        RestoreEverythingSheet(
            state = RestoreUiState(step = RestoreStep.RESTORING, total = 3, restoredCount = 1),
            onRestore = {},
            onClose = {},
        )
    }

    @Test
    fun restoreNotAvailable() = golden("protect_sheet_restore_not_available") {
        RestoreEverythingSheet(
            state = RestoreUiState(step = RestoreStep.NOT_AVAILABLE),
            onRestore = {},
            onClose = {},
        )
    }

    @Test
    fun restoreDone() = golden("protect_sheet_restore_done") {
        RestoreEverythingSheet(
            state = RestoreUiState(
                step = RestoreStep.DONE,
                total = 2,
                restoredCount = 2,
            ),
            onRestore = {},
            onClose = {},
        )
    }

    @Test
    fun modemBackup() = golden("protect_sheet_modem_backup") {
        BackupFlowSheet(
            state = ModemRulesUiState(loading = false, backup = ModemBackup.None, backupFlowOpen = true),
            onStart = {},
            onCopy = {},
            onClose = {},
        )
    }

    @Test
    fun detectorLogNotAvailable() = golden("protect_detector_log_not_available") {
        DetectorLogContent(
            state = DetectorLogUiState(log = DetectorLog.FORWARDING, state = DetectorLogState.NotAvailable),
            onRevertForwarding = {},
            onAllowForwarding = {},
            onOpenCoarseLocation = {},
        )
    }

    @Test
    fun detectorLogLocations() = golden("protect_detector_log_locations") {
        DetectorLogContent(
            state = DetectorLogUiState(
                log = DetectorLog.LOCATION_REQUESTS,
                state = DetectorLogState.Locations(emptyList()),
                coarseLocationOn = true,
            ),
            onRevertForwarding = {},
            onAllowForwarding = {},
            onOpenCoarseLocation = {},
        )
    }

    private companion object {
        /** 15:16 UTC on 30 Nov 2026. */
        const val UNTIL_MS: Long = 1_796_051_760_000L

        val RESULT_ISSUES = LockdownIssues(
            failed = listOf("volte_vowifi_kill"),
            pending = listOf("qcom_fake_bts_barring"),
            applied = listOf(
                AppliedGroup(0, listOf("block_3g", "block_2g")),
                AppliedGroup(1, listOf("block_3g", "block_2g")),
                AppliedGroup(null, listOf("require_encryption")),
            ),
        )

        val PREVIEW_ALLOWED = AllowedNow(
            rows = listOf(0, 1).map { slot ->
                AllowedRow(
                    sim = SimSlot(slot),
                    generations = mapOf(
                        RadioGeneration.G5 to AllowState.ALLOWED,
                        RadioGeneration.G4 to AllowState.ALLOWED,
                        RadioGeneration.G3 to AllowState.ALLOWED,
                        RadioGeneration.G2 to AllowState.BLOCKED,
                    ),
                )
            },
        )
    }
}
