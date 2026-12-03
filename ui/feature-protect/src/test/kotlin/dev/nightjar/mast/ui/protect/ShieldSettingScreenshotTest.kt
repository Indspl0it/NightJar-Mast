package dev.nightjar.mast.ui.protect

import dev.nightjar.mast.core.api.read.HeldReason
import dev.nightjar.mast.core.api.read.AppliedState
import dev.nightjar.mast.core.api.read.AppliedRow
import dev.nightjar.mast.core.api.model.detection.Verdict
import dev.nightjar.mast.core.api.read.CheckKind
import dev.nightjar.mast.core.api.read.CheckState
import dev.nightjar.mast.ui.protect.shield.RelatedCheckState
import androidx.compose.runtime.Composable
import androidx.compose.ui.unit.dp
import dev.nightjar.mast.core.api.model.policy.Level
import dev.nightjar.mast.core.api.read.ChangeEntry
import dev.nightjar.mast.core.api.read.ChangeOutcome
import dev.nightjar.mast.core.api.read.ChangeSource
import dev.nightjar.mast.dal.api.plugin.SimSlot
import dev.nightjar.mast.ui.design.test.NjScreenshotRule
import dev.nightjar.mast.ui.protect.home.vm.ShieldAvailability
import dev.nightjar.mast.ui.protect.home.vm.ShieldKey
import dev.nightjar.mast.ui.protect.shield.ReadyShieldSheet
import dev.nightjar.mast.ui.protect.shield.ShieldChoice
import dev.nightjar.mast.ui.protect.shield.ShieldNotice
import dev.nightjar.mast.ui.protect.shield.ShieldSheetUiState
import dev.nightjar.mast.ui.protect.shield.ShieldVoiceHold
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.time.ZoneOffset

/**
 * Goldens of the shield setting sheet, dark and light: Level default with the level aside, On, Off, two SIMs
 * with the scope control, the last changes, the voice note, a restart that is required, a paused shield, a
 * failed save, and a shield that this phone cannot use. Times use UTC and a fixed instant.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], qualifiers = "en-rGB-w390dp-h1400dp-xxhdpi")
class ShieldSettingScreenshotTest {
    @get:Rule val screenshots = NjScreenshotRule()

    private fun golden(name: String, content: @Composable () -> Unit) =
        screenshots.njScreenshot(name, height = 1400.dp) { content() }

    @Test
    fun levelDefault() = golden("shield_setting_level_default") { sheet(ready()) }

    @Test
    fun on() = golden("shield_setting_on") { sheet(ready(choice = ShieldChoice.ON)) }

    @Test
    fun off() = golden("shield_setting_off") { sheet(ready(choice = ShieldChoice.OFF, on = false)) }

    @Test
    fun twoSimsWithLastChanges() = golden("shield_setting_two_sims") {
        sheet(ready(simNumbers = listOf(1, 2), changes = CHANGES))
    }

    @Test
    fun appliedOnTwoSims() = golden("shield_setting_applied_note") {
        sheet(
            ready(simNumbers = listOf(1, 2), changes = CHANGES).copy(
                applied = listOf(
                    AppliedRow("block_2g", SimSlot(0), AppliedState.APPLIED, CHANGED_MS, readbackMs = CHANGED_MS),
                    AppliedRow("block_2g", SimSlot(1), AppliedState.APPLIED, CHANGED_MS, readbackMs = CHANGED_MS),
                ),
            ),
        )
    }

    @Test
    fun appliedHeldAndFailed() = golden("shield_setting_applied_held_failed") {
        sheet(
            ready(simNumbers = listOf(1, 2)).copy(
                applied = listOf(
                    AppliedRow("block_2g", SimSlot(0), AppliedState.HELD, CHANGED_MS, heldReason = HeldReason.CALL_ACTIVE),
                    AppliedRow("block_2g", SimSlot(1), AppliedState.FAILED, CHANGED_MS, failureReason = "readback_mismatch"),
                ),
            ),
        )
    }

    @Test
    fun appliedOneSimAndOneAfterRestart() = golden("shield_setting_after_restart") {
        sheet(
            ready(simNumbers = listOf(1, 2), canRestartModem = true).copy(
                applied = listOf(
                    AppliedRow("block_2g", SimSlot(0), AppliedState.APPLIED, CHANGED_MS, readbackMs = CHANGED_MS),
                    AppliedRow("block_2g", SimSlot(1), AppliedState.HELD, CHANGED_MS, heldReason = HeldReason.NEEDS_MODEM_RESTART),
                ),
            ),
        )
    }

    @Test
    fun restartFailed() = golden("shield_setting_restart_failed") {
        sheet(
            ready(simNumbers = listOf(1, 2), canRestartModem = true, notice = ShieldNotice.RESTART_FAILED).copy(
                applied = listOf(
                    AppliedRow("block_2g", SimSlot(1), AppliedState.HELD, CHANGED_MS, heldReason = HeldReason.NEEDS_MODEM_RESTART),
                ),
            ),
        )
    }

    @Test
    fun sourcesNotReadable() = golden("shield_setting_not_readable") {
        sheet(ready().copy(appliedUnreadable = true, lastChangesUnreadable = true, stateUnreadable = true))
    }

    @Test
    fun oneSimScope() = golden("shield_setting_sim_scope") {
        sheet(ready(simNumbers = listOf(1, 2), scopeSim = 2, changes = CHANGES.take(1)))
    }

    @Test
    fun voiceNote() = golden("shield_setting_voice_note") { sheet(ready(voiceWarning = true)) }

    @Test
    fun voiceHeldForCall() = golden("shield_setting_voice_call") { sheet(ready(voiceHold = ShieldVoiceHold.CALL_ACTIVE)) }

    @Test
    fun restartRequiredAndPaused() = golden("shield_setting_restart_paused") {
        sheet(ready(restartRequired = true, paused = true))
    }

    @Test
    fun relatedCheckSecure() = golden("shield_setting_related_secure") {
        sheet(ready(related = RelatedCheckState(CheckKind.NETWORK_TYPE, CheckState.CLEAR)))
    }

    @Test
    fun relatedCheckSuspicious() = golden("shield_setting_related_suspicious") {
        sheet(ready(related = RelatedCheckState(CheckKind.NETWORK_TYPE, CheckState.FLAGGED, Verdict.WORTH_A_LOOK)))
    }

    @Test
    fun relatedCheckNotVisible() = golden("shield_setting_related_not_visible") {
        sheet(ready(related = RelatedCheckState(CheckKind.NETWORK_TYPE, null)))
    }

    @Test
    fun saveFailed() = golden("shield_setting_failed") { sheet(ready(notice = ShieldNotice.FAILED)) }

    @Test
    fun notOnThisPhone() = golden("shield_setting_not_on_phone") {
        sheet(ready(availability = ShieldAvailability.NOT_ON_THIS_PHONE, on = false))
    }

    @Composable
    private fun sheet(state: ShieldSheetUiState.Ready) {
        ReadyShieldSheet(
            state = state,
            onChoose = {},
            onClose = {},
            onOpenChangeLog = {},
            zone = ZoneOffset.UTC,
        )
    }

    private companion object {
        /** 2026-11-28 21:40 UTC. */
        const val CHANGED_MS = 1_795_902_000_000L

        val CHANGES = listOf(
            ChangeEntry(
                atMs = CHANGED_MS,
                featureId = "block_2g",
                fromValue = "off",
                toValue = "on",
                source = ChangeSource.LEVEL,
                outcome = ChangeOutcome.READ_BACK,
                readbackMs = CHANGED_MS,
            ),
            ChangeEntry(
                atMs = CHANGED_MS - 2 * 86_400_000L,
                featureId = "block_2g",
                sim = SimSlot(0),
                fromValue = "on",
                toValue = "off",
                source = ChangeSource.YOU,
                outcome = ChangeOutcome.READ_BACK,
                readbackMs = CHANGED_MS - 2 * 86_400_000L,
            ),
            ChangeEntry(
                atMs = CHANGED_MS - 3 * 86_400_000L,
                featureId = "block_2g",
                sim = SimSlot(0),
                toValue = "on",
                source = ChangeSource.ATTACK,
                sourceDetail = "Encryption off",
                outcome = ChangeOutcome.HELD,
                heldReason = dev.nightjar.mast.core.api.read.HeldReason.CALL_ACTIVE,
            ),
        )

        fun ready(
            choice: ShieldChoice = ShieldChoice.LEVEL_DEFAULT,
            on: Boolean = true,
            availability: ShieldAvailability = ShieldAvailability.AVAILABLE,
            simNumbers: List<Int> = emptyList(),
            scopeSim: Int? = null,
            changes: List<ChangeEntry> = emptyList(),
            voiceWarning: Boolean = false,
            voiceHold: ShieldVoiceHold? = null,
            restartRequired: Boolean = false,
            paused: Boolean = false,
            notice: ShieldNotice? = null,
            related: RelatedCheckState? = null,
            canRestartModem: Boolean = false,
        ) = ShieldSheetUiState.Ready(
            featureId = ShieldKey.BLOCK_2G.featureId,
            key = ShieldKey.BLOCK_2G,
            title = null,
            reason = null,
            cost = null,
            icon = ShieldKey.BLOCK_2G.icon,
            on = on,
            availability = availability,
            blockedThisWeek = 3,
            showLadder = false,
            restartRequired = restartRequired,
            home = null,
            notice = notice,
            paused = paused,
            voiceWarning = voiceWarning,
            voiceHold = voiceHold,
            choice = choice,
            level = Level.GUARD,
            levelDefaultOn = true,
            levelDefaults = listOf(Level.WATCH to false, Level.GUARD to true, Level.LOCKDOWN to true),
            canRestartModem = canRestartModem,
            simNumbers = simNumbers,
            scopeSim = scopeSim,
            lastChanges = changes,
            related = related,
        )
    }
}
