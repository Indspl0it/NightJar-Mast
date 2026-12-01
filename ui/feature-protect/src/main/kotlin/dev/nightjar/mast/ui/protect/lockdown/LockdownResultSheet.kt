package dev.nightjar.mast.ui.protect.lockdown

import android.content.Context
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import dev.nightjar.mast.core.api.model.policy.Level
import dev.nightjar.mast.core.api.service.control.CallActivity
import dev.nightjar.mast.ui.design.component.kit.NjButton
import dev.nightjar.mast.ui.design.component.kit.NjButtonRow
import dev.nightjar.mast.ui.design.component.kit.NjButtonStyle
import dev.nightjar.mast.ui.design.component.kit.NjCard
import dev.nightjar.mast.ui.design.component.kit.NjGroupedList
import dev.nightjar.mast.ui.design.component.kit.NjRowStatus
import dev.nightjar.mast.ui.design.component.kit.NjSectionLabel
import dev.nightjar.mast.ui.design.component.kit.NjSheetScaffold
import dev.nightjar.mast.ui.design.icon.NjSymbol
import dev.nightjar.mast.ui.design.component.protect.AppliedChangeRow
import dev.nightjar.mast.ui.design.theme.NjMastTheme
import dev.nightjar.mast.ui.protect.R
import dev.nightjar.mast.ui.protect.home.ui.clockText
import dev.nightjar.mast.ui.protect.home.ui.resolve
import dev.nightjar.mast.ui.protect.home.ui.titleRes
import dev.nightjar.mast.ui.protect.home.vm.ShieldKey
import dev.nightjar.mast.ui.protect.shield.textRes
import dev.nightjar.mast.ui.protect.state.lockdown.LockdownUntil
import java.time.ZoneId

/** One row of the held and failed list: the title of a change and whether it failed or waits. */
private data class IssueRow(val title: String, val status: NjRowStatus)

/**
 * The result of a Lockdown that is not fully on ("Lockdown on"): when it ends and which
 * settings return, the held and failed changes, the applied changes by SIM, the voice line, "End
 * lockdown" and "Done". NightJar does not retry a failed write, and the sheet says so. The sheet stays
 * open until the user taps Done or ends the Lockdown.
 */
@Composable
fun LockdownResultSheet(
    state: LockdownUiState,
    onClose: () -> Unit,
    onEndLockdown: () -> Unit = {},
    zone: ZoneId = ZoneId.systemDefault(),
) {
    val context = LocalContext.current
    val rows = issueTitles(context, state, state.issues.failed).map { IssueRow(it, NjRowStatus.Failed) } +
        issueTitles(context, state, state.issues.pending).map { IssueRow(it, NjRowStatus.Held) }
    val title = stringResource(R.string.lockdown_result_title)
    val failedDetail = stringResource(R.string.lockdown_result_failed_detail)
    val heldDetail = stringResource(R.string.lockdown_result_held_detail)
    NjSheetScaffold(paneTitle = title, onDismiss = onClose) {
        SheetHead(title = title, line = untilLine(context, state.until, state.fromLevel, zone))
        NjSectionLabel(title = stringResource(R.string.lockdown_result_held_failed), aside = rows.size.toString())
        NjGroupedList(items = rows, inSheet = true) { row ->
            AppliedChangeRow(
                title = row.title,
                status = row.status,
                detail = if (row.status == NjRowStatus.Failed) failedDetail else heldDetail,
            )
        }
        AppliedGroups(context, state)
        voiceLine(context, state)?.let { VoiceNote(it) }
        EndNote(state)
        SheetActions(
            endLabel = stringResource(if (state.ending) R.string.lockdown_result_ending else R.string.lockdown_result_end),
            ending = state.ending,
            onEnd = onEndLockdown,
            onClose = onClose,
        )
    }
}

/**
 * The Lockdown that waits for a call ("Lockdown held"): NightJar changes nothing during a call,
 * so the changes wait and apply when the call ends. It lists the changes that wait and the ones already
 * on, with "Cancel lockdown" and "Done".
 */
@Composable
fun LockdownCallSheet(
    state: LockdownUiState,
    onClose: () -> Unit,
    onCancelLockdown: () -> Unit = {},
) {
    val context = LocalContext.current
    val colors = NjMastTheme.colors
    val type = NjMastTheme.type
    val title = stringResource(R.string.lockdown_call_title)
    val heldDetail = stringResource(R.string.lockdown_call_held_detail)
    NjSheetScaffold(paneTitle = title, onDismiss = onClose) {
        SheetHead(title = title, line = stringResource(R.string.lockdown_call_line))
        NjCard {
            Row(verticalAlignment = Alignment.CenterVertically) {
                NjSymbol(name = "call", contentDescription = null, color = colors.text2)
                Column(modifier = Modifier.weight(1f).padding(start = 12.dp)) {
                    Text(
                        text = stringResource(
                            if (state.call == CallActivity.EMERGENCY_CALL) {
                                R.string.lockdown_call_emergency
                            } else {
                                R.string.lockdown_call_active
                            },
                        ),
                        style = type.rowTitle,
                        color = colors.text1,
                    )
                    Text(text = stringResource(R.string.lockdown_call_source), style = type.rowSub, color = colors.text2)
                }
            }
        }
        val waiting = issueTitles(context, state, state.issues.pending)
        NjSectionLabel(title = stringResource(R.string.lockdown_call_waiting), aside = waiting.size.toString())
        NjGroupedList(items = waiting, inSheet = true) { name ->
            AppliedChangeRow(title = name, status = NjRowStatus.Held, detail = heldDetail)
        }
        val failed = issueTitles(context, state, state.issues.failed)
        if (failed.isNotEmpty()) {
            val failedDetail = stringResource(R.string.lockdown_result_failed_detail)
            NjSectionLabel(title = stringResource(R.string.lockdown_call_failed), aside = failed.size.toString())
            NjGroupedList(items = failed, inSheet = true) { name ->
                AppliedChangeRow(title = name, status = NjRowStatus.Failed, detail = failedDetail)
            }
        }
        AppliedGroups(context, state, label = stringResource(R.string.lockdown_call_already_on))
        voiceLine(context, state)?.let { VoiceNote(it) }
        EndNote(state)
        SheetActions(
            endLabel = stringResource(if (state.ending) R.string.lockdown_result_ending else R.string.lockdown_call_cancel),
            ending = state.ending,
            onEnd = onCancelLockdown,
            onClose = onClose,
        )
    }
}

@Composable
private fun SheetHead(title: String, line: String) {
    val colors = NjMastTheme.colors
    val type = NjMastTheme.type
    Column(modifier = Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(
            text = title,
            style = type.topTitle,
            color = colors.text1,
            modifier = Modifier.fillMaxWidth().semantics { heading() },
        )
        Text(text = line, style = type.sub, color = colors.text2, modifier = Modifier.fillMaxWidth())
    }
}

/** The applied changes, one row per SIM and one for the whole phone. Nothing shows when none applied. */
@Composable
private fun AppliedGroups(
    context: Context,
    state: LockdownUiState,
    label: String = stringResource(R.string.lockdown_result_applied),
) {
    val groups = state.issues.applied
    if (groups.isEmpty()) return
    NjSectionLabel(title = label, aside = state.issues.appliedCount.toString())
    NjGroupedList(items = groups, inSheet = true) { group ->
        AppliedChangeRow(
            title = group.simIndex?.let { stringResource(R.string.protect_sim_label, it + 1) }
                ?: stringResource(R.string.lockdown_result_all_sims),
            status = NjRowStatus.Applied,
            detail = issueTitles(context, state, group.featureIds).joinToString(" · "),
        )
    }
}

@Composable
private fun VoiceNote(text: String) {
    val colors = NjMastTheme.colors
    Row(verticalAlignment = Alignment.Top) {
        NjSymbol(name = "call", contentDescription = null, color = colors.text3)
        Text(
            text = text,
            style = NjMastTheme.type.sub,
            color = colors.text2,
            modifier = Modifier.weight(1f).padding(start = 8.dp),
        )
    }
}

/** The line after a failed end, or after an end with no policy engine. */
@Composable
private fun EndNote(state: LockdownUiState) {
    val res = when (state.note) {
        LockdownNote.END_FAILED -> R.string.lockdown_result_end_failed
        LockdownNote.NOT_AVAILABLE_YET -> R.string.lockdown_not_available
        else -> return
    }
    Text(text = stringResource(res), style = NjMastTheme.type.sub, color = NjMastTheme.colors.text2)
}

@Composable
private fun SheetActions(endLabel: String, ending: Boolean, onEnd: () -> Unit, onClose: () -> Unit) {
    NjButtonRow {
        NjButton(
            text = endLabel,
            onClick = { if (!ending) onEnd() },
            style = NjButtonStyle.Text,
            enabled = !ending,
        )
        NjButton(
            text = stringResource(R.string.lockdown_result_close),
            onClick = onClose,
            style = NjButtonStyle.Primary,
        )
    }
}

/** The titles of [ids]. An ID never shows: a change with no known title shows the same plain label. */
private fun issueTitles(context: Context, state: LockdownUiState, ids: List<String>): List<String> {
    val other = context.getString(R.string.lockdown_result_other_change)
    return ids.map { id ->
        context.resolve(state.issueTitles[id])
            ?: ShieldKey.entries.firstOrNull { it.featureId == id }?.let { context.getString(it.titleRes()) }
            ?: other
    }.distinct()
}

/** "Until 15:16. Prevent settings return after that." and the forms for a place end or a user end. */
internal fun untilLine(context: Context, until: LockdownUntil?, from: Level?, zone: ZoneId): String {
    val level = from?.takeIf { it != Level.LOCKDOWN }?.let { context.getString(it.lockdownLevelRes()) }
        ?: context.getString(R.string.lockdown_result_previous)
    return when (until) {
        is LockdownUntil.At -> context.getString(R.string.lockdown_result_until_at, clockText(until.untilMs, zone), level)
        LockdownUntil.LeaveArea -> context.getString(R.string.lockdown_result_until_area, level)
        LockdownUntil.UserStops -> context.getString(R.string.lockdown_result_until_stop, level)
        null -> context.getString(R.string.lockdown_result_no_retry)
    }
}

/**
 * The voice line of the Lockdown sheets, or null when no voice hold source is bound.
 *
 * - A SIM where 2G stays on gets its reason, one line per SIM.
 * - Otherwise the line states what the voice guard does: 2G stays on for a SIM until VoLTE is ready.
 */
internal fun voiceLine(context: Context, state: LockdownUiState): String? {
    if (!state.voiceKnown) return null
    if (state.voiceHolds.isEmpty()) return context.getString(R.string.lockdown_voice_ready)
    return state.voiceHolds.entries
        .sortedBy { it.key }
        .joinToString("\n") { (index, hold) ->
            context.getString(R.string.lockdown_voice_sim, index + 1, context.getString(hold.textRes()))
        }
}

internal fun Level.lockdownLevelRes(): Int = when (this) {
    Level.WATCH -> R.string.lockdown_level_watch
    Level.GUARD -> R.string.lockdown_level_guard
    Level.LOCKDOWN -> R.string.lockdown_level_lockdown
}
