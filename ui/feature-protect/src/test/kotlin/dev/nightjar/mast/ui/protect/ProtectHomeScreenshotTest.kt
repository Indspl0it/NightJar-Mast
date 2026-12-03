package dev.nightjar.mast.ui.protect

import androidx.compose.foundation.layout.Box
import androidx.compose.material3.SnackbarDuration
import androidx.compose.material3.SnackbarHostState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import dev.nightjar.mast.core.api.model.policy.Level
import dev.nightjar.mast.core.api.read.AllowState
import dev.nightjar.mast.core.api.read.AllowedNow
import dev.nightjar.mast.core.api.read.AllowedRow
import dev.nightjar.mast.core.api.read.AppliedState
import dev.nightjar.mast.core.api.read.HeldReason
import dev.nightjar.mast.core.api.read.RadioGeneration
import dev.nightjar.mast.core.api.read.WifiCallingMode
import dev.nightjar.mast.dal.api.plugin.SimSlot
import dev.nightjar.mast.ui.design.component.kit.NjSnackbarHost
import dev.nightjar.mast.ui.design.test.NjScreenshotRule
import dev.nightjar.mast.ui.protect.home.ui.ProtectScreen
import dev.nightjar.mast.ui.protect.home.ui.ModemSettingsGroup
import dev.nightjar.mast.ui.protect.home.vm.AppliedItem
import dev.nightjar.mast.ui.protect.home.vm.ProtectReadPart
import dev.nightjar.mast.ui.protect.home.vm.ProtectUiState
import dev.nightjar.mast.ui.protect.home.vm.RulesSummary
import dev.nightjar.mast.ui.protect.home.vm.ShieldAvailability
import dev.nightjar.mast.ui.protect.home.vm.ShieldCategoryKey
import dev.nightjar.mast.ui.protect.home.vm.ShieldItem
import dev.nightjar.mast.ui.protect.home.vm.ShieldKey
import dev.nightjar.mast.ui.protect.home.vm.ShieldValue
import dev.nightjar.mast.ui.protect.home.vm.StockSnapshotState
import dev.nightjar.mast.ui.protect.home.vm.StockSnapshotView
import dev.nightjar.mast.ui.protect.rules.modem.BackupPartition
import dev.nightjar.mast.ui.protect.rules.modem.ModemBackup
import dev.nightjar.mast.ui.protect.rules.modem.ModemRulesUiState
import dev.nightjar.mast.ui.protect.state.lockdown.LockdownUntil
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.time.ZoneOffset

/**
 * Goldens of every state of the Protect screen, dark and light: no data, Detect with nothing applied, Guard with
 * the full list, held and paused changes, a failed write, a restart that runs, a lockdown, and a restart that
 * the app skipped during a call. The state is fixed and the zone is UTC, so the times do not move.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], qualifiers = "en-rGB-w390dp-h1400dp-xxhdpi")
class ProtectHomeScreenshotTest {
    @get:Rule val screenshots = NjScreenshotRule()

    private fun golden(name: String, content: @Composable () -> Unit) =
        screenshots.njScreenshot(name, height = 2200.dp) { content() }

    @Test
    fun noData() = golden("protect_home_no_data") { protect(ProtectUiState(loading = false)) }

    @Test
    fun watchNothingApplied() = golden("protect_home_watch_empty") {
        protect(GUARD.copy(level = Level.WATCH, applied = emptyList(), allowed = ALLOWED_ALL, rules = RulesSummary()))
    }

    @Test
    fun guardFull() = golden("protect_home_guard") { protect(GUARD) }

    @Test
    fun heldForCallPausedAndFailed() = golden("protect_home_held_paused_failed") {
        protect(
            GUARD.copy(
                callActive = true,
                applied = listOf(
                    applied("block_2g", AppliedState.HELD, held = HeldReason.CALL_ACTIVE),
                    applied("require_encryption", AppliedState.PAUSED),
                    applied("hide_sim_id", AppliedState.FAILED, failure = "readback_mismatch"),
                    applied("block_3g", AppliedState.HELD, held = HeldReason.WAITING_FOR_HOOK),
                ),
            ),
        )
    }

    @Test
    fun sourcesNotReadable() = golden("protect_home_not_readable") {
        protect(
            ProtectUiState(
                loading = false,
                unreadable = setOf(
                    ProtectReadPart.STATE,
                    ProtectReadPart.SHIELDS,
                    ProtectReadPart.APPLIED,
                    ProtectReadPart.ALLOWED,
                    ProtectReadPart.LOG,
                    ProtectReadPart.PLACES,
                    ProtectReadPart.SCHEDULE,
                ),
            ),
        )
    }

    @Test
    fun snapshotSaved() = golden("protect_home_snapshot_saved") {
        protect(GUARD.copy(snapshot = StockSnapshotView(StockSnapshotState.SAVED)))
    }

    @Test
    fun snapshotPartialWithUnsaved() = golden("protect_home_snapshot_partial") {
        protect(
            GUARD.copy(
                snapshot = StockSnapshotView(StockSnapshotState.PARTIAL, unreadCount = 2, earlierInstall = true, unsavedChanges = 1),
            ),
        )
    }

    @Test
    fun snapshotNotSavedYet() = golden("protect_home_snapshot_none") {
        protect(GUARD.copy(snapshot = StockSnapshotView(StockSnapshotState.NONE)))
    }

    @Test
    fun snapshotDamaged() = golden("protect_home_snapshot_damaged") {
        protect(GUARD.copy(snapshot = StockSnapshotView(StockSnapshotState.DAMAGED)))
    }

    @Test
    fun snapshotNewer() = golden("protect_home_snapshot_newer") {
        protect(GUARD.copy(snapshot = StockSnapshotView(StockSnapshotState.NEWER)))
    }

    @Test
    fun restartRunning() = golden("protect_home_restarting") { protect(GUARD.copy(restarting = true)) }

    @Test
    fun lockdownOn() = golden("protect_home_lockdown") {
        protect(
            GUARD.copy(
                level = Level.LOCKDOWN,
                lockdownActive = true,
                lockdownUntil = LockdownUntil.UserStops,
                canEndLockdown = true,
            ),
        )
    }

    @Test
    fun restartSkippedDuringCall() = golden("protect_home_restart_skipped_call") {
        Box {
            protect(GUARD.copy(callActive = true, applied = listOf(applied("require_encryption", AppliedState.HELD, held = HeldReason.CALL_ACTIVE))))
            val host = remember { SnackbarHostState() }
            val text = stringResource(R.string.protect_notice_restart_skipped)
            LaunchedEffect(Unit) { host.showSnackbar(text, duration = SnackbarDuration.Indefinite) }
            NjSnackbarHost(hostState = host, modifier = Modifier.align(Alignment.BottomCenter))
        }
    }

    @Composable
    private fun protect(state: ProtectUiState) {
        ProtectScreen(
            state = state,
            actions = dev.nightjar.mast.ui.protect.home.ui.ProtectActions(),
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

        val ALLOWED_GUARD = AllowedNow(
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

        fun applied(
            id: String,
            state: AppliedState,
            held: HeldReason? = null,
            failure: String? = null,
        ) = AppliedItem(
            featureId = id,
            key = ShieldKey.of(id),
            title = null,
            sim = null,
            state = state,
            readbackMs = if (state == AppliedState.APPLIED) CHECKED_MS else null,
            heldReason = held,
            failureReason = failure,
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

        val GUARD = ProtectUiState(
            loading = false,
            dataAvailable = true,
            level = Level.GUARD,
            allowed = ALLOWED_GUARD,
            applied = listOf(
                applied("block_2g", AppliedState.APPLIED),
                applied("require_encryption", AppliedState.APPLIED),
                applied("hide_sim_id", AppliedState.HELD, held = HeldReason.NEEDS_MODEM_RESTART),
            ),
            shields = listOf(
                shield("block_2g", ShieldCategoryKey.NETWORK),
                shield("require_encryption", ShieldCategoryKey.NETWORK, ShieldValue.ON),
                shield("call_forwarding_watchdog", ShieldCategoryKey.NETWORK, ShieldValue.NEEDS_LSPOSED, ShieldAvailability.NEEDS_LSPOSED),
                shield("hide_sim_id", ShieldCategoryKey.LOCATION),
                shield("silent_sms_alerts", ShieldCategoryKey.CALLS_SIM, ShieldValue.NOT_ON_PHONE, ShieldAvailability.NOT_ON_THIS_PHONE),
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
    }
}
