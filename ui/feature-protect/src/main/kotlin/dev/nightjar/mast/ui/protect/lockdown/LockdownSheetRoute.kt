package dev.nightjar.mast.ui.protect.lockdown

import androidx.compose.ui.platform.LocalResources
import java.time.ZoneId
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.nightjar.mast.core.api.model.policy.Level
import dev.nightjar.mast.core.api.model.policy.LockdownEnd
import dev.nightjar.mast.core.api.nav.Route
import dev.nightjar.mast.ui.design.component.sheet.LockdownSheet
import dev.nightjar.mast.ui.protect.R

/**
 * The lockdown sheet, opened from Protect, the level control or a deep link.
 *
 * @param onClose closes the sheet.
 */
@Composable
fun LockdownSheetRoute(
    route: Route.LockdownSheet,
    onClose: () -> Unit,
    viewModel: LockdownViewModel = hiltViewModel(key = "lockdown:${route.simSlot}"),
) {
    LockdownSheetHost(route, onClose, viewModel)
}

/** The route body, separate so a test can give it a model that is not from Hilt. */
@Composable
internal fun LockdownSheetHost(
    route: Route.LockdownSheet,
    onClose: () -> Unit,
    viewModel: LockdownViewModel,
) {
    var opening by remember { mutableIntStateOf(0) }
    LaunchedEffect(route) { opening = viewModel.show(route.simSlot) }
    val state by viewModel.uiState.collectAsStateWithLifecycle()
    // The Lockdown is saved and applies now: the sheet has done its job. Close only for a state
    // of this opening. A done flag from an earlier opening never closes it.
    LaunchedEffect(state.done, state.opening, opening) {
        if (state.done && opening != 0 && state.opening == opening) onClose()
    }
    LockdownSheetContent(
        state = state,
        onSelectDuration = viewModel::onSelectDuration,
        onLockDown = viewModel::onLockDown,
        onClose = onClose,
        onEndLockdown = viewModel::onEndLockdown,
    )
}

/** The stateless lockdown sheet. */
@Composable
fun LockdownSheetContent(
    state: LockdownUiState,
    onSelectDuration: (Int) -> Unit,
    onLockDown: () -> Unit,
    onClose: () -> Unit,
    onEndLockdown: () -> Unit = {},
    zone: ZoneId = ZoneId.systemDefault(),
) {
    if (state.heldByCall) {
        LockdownCallSheet(state = state, onClose = onClose, onCancelLockdown = onEndLockdown)
        return
    }
    if (!state.issues.none) {
        LockdownResultSheet(state = state, onClose = onClose, onEndLockdown = onEndLockdown, zone = zone)
        return
    }
    val context = LocalContext.current
    val resources = LocalResources.current
    val required = stringResource(R.string.lockdown_preview_required)
    val preview = remember(state.allowed, state.simIndex, required) {
        state.allowed
            ?.let { allowed ->
                lockdownPreviewRows(
                    allowed = allowed,
                    simIndex = state.simIndex,
                    simLabel = { number -> resources.getString(R.string.protect_sim_label, number) },
                    requiredText = required,
                )
            }
            .orEmpty()
    }
    val from = state.fromLevel?.takeIf { it != Level.LOCKDOWN }
    LockdownSheet(
        simSlot = state.titleNumber,
        keepsWorking = state.keepsWorking.map { stringResource(it.textRes()) },
        stops = state.stops.map { stringResource(it.textRes()) },
        durations = state.durations.map { stringResource(it.textRes()) },
        selectedDuration = state.selected,
        onSelectDuration = onSelectDuration,
        onLockDown = { if (!state.saving) onLockDown() },
        onCancel = onClose,
        onDismiss = onClose,
        placeNote = state.note?.let { stringResource(it.textRes()) },
        wholePhone = state.titleNumber == null,
        preview = preview,
        changeLabel = from?.let { stringResource(R.string.lockdown_preview_from, stringResource(it.nameRes())) },
        voiceNote = voiceLine(context, state),
    )
}

private fun KeepsWorking.textRes(): Int = when (this) {
    KeepsWorking.CALLS_4G_5G -> R.string.lockdown_keeps_calls
    KeepsWorking.MOBILE_DATA -> R.string.lockdown_keeps_data
}

private fun Stops.textRes(): Int = when (this) {
    Stops.TWO_G_THREE_G -> R.string.lockdown_stops_2g_3g
    Stops.UNKNOWN_TOWERS -> R.string.lockdown_stops_unknown_cells
    Stops.UNENCRYPTED_LINKS -> R.string.lockdown_stops_unencrypted
}

private fun LockdownEnd.textRes(): Int = when (this) {
    LockdownEnd.ONE_HOUR -> R.string.lockdown_duration_hour
    LockdownEnd.HERE -> R.string.lockdown_duration_here
    LockdownEnd.UNTIL_STOPPED -> R.string.lockdown_duration_until_stop
}

private fun LockdownNote.textRes(): Int = when (this) {
    LockdownNote.HERE_NOT_AVAILABLE -> R.string.lockdown_here_not_available
    LockdownNote.HERE_INFO -> R.string.lockdown_here_info
    LockdownNote.NOT_AVAILABLE_YET -> R.string.lockdown_not_available
    LockdownNote.FAILED -> R.string.lockdown_failed
    LockdownNote.END_FAILED -> R.string.lockdown_result_end_failed
}

private fun Level.nameRes(): Int = when (this) {
    Level.WATCH -> R.string.lockdown_level_watch
    Level.GUARD -> R.string.lockdown_level_guard
    Level.LOCKDOWN -> R.string.lockdown_level_lockdown
}
