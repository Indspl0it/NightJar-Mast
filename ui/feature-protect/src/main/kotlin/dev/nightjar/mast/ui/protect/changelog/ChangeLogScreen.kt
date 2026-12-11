package dev.nightjar.mast.ui.protect.changelog

import android.content.Context
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.nightjar.mast.core.api.feature.StringRef
import dev.nightjar.mast.core.api.read.ChangeEntry
import dev.nightjar.mast.ui.design.component.kit.NjEmptyLine
import dev.nightjar.mast.ui.design.component.kit.NjGroupedList
import dev.nightjar.mast.ui.design.component.kit.NjRow
import dev.nightjar.mast.ui.design.component.kit.NjRowAction
import dev.nightjar.mast.ui.design.component.kit.NjRowLead
import dev.nightjar.mast.ui.design.component.kit.NjRowStatus
import dev.nightjar.mast.ui.design.component.kit.NjSectionLabel
import dev.nightjar.mast.ui.design.component.kit.NjSnackbarHost
import dev.nightjar.mast.ui.design.component.kit.NjTopBar
import dev.nightjar.mast.ui.design.component.protect.AppliedChangeRow
import dev.nightjar.mast.ui.design.component.protect.ChangeLogTimeline
import dev.nightjar.mast.ui.design.theme.NjMastTheme
import dev.nightjar.mast.ui.protect.R
import dev.nightjar.mast.ui.protect.home.ui.changeLogEntryOf
import dev.nightjar.mast.ui.protect.home.ui.clockText
import dev.nightjar.mast.ui.protect.home.ui.resolve
import dev.nightjar.mast.ui.protect.home.ui.textRes
import dev.nightjar.mast.ui.protect.home.ui.titleRes
import dev.nightjar.mast.ui.protect.home.vm.ShieldKey
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

/** The feature ID that the log uses for a change of the protection level. */
internal const val LEVEL_FEATURE_ID: String = "level"

/**
 * The change log screen: every change that NightJar made, newest first, grouped by day.
 *
 * @param onBack goes back.
 * @param onRestoreEverything opens the Restore everything sheet.
 */
@Composable
fun ChangeLogRoute(
    onBack: () -> Unit,
    onRestoreEverything: () -> Unit,
    viewModel: ChangeLogViewModel = hiltViewModel(),
) {
    val state by viewModel.uiState.collectAsStateWithLifecycle()
    val snackbar = remember { SnackbarHostState() }
    val noticeText = state.notice?.let { stringResource(it.textRes()) }
    LaunchedEffect(state.notice) {
        if (noticeText != null) {
            viewModel.onNoticeShown()
            snackbar.showSnackbar(noticeText)
        }
    }
    Box(modifier = Modifier.fillMaxSize()) {
        ChangeLogScreen(
            state = state,
            onBack = onBack,
            onRestoreEverything = onRestoreEverything,
            onRestartModem = viewModel::onRestartModem,
        )
        NjSnackbarHost(hostState = snackbar, modifier = Modifier.align(Alignment.BottomCenter))
    }
}

/** The stateless change log screen. */
@Composable
fun ChangeLogScreen(
    state: ChangeLogUiState,
    onBack: () -> Unit,
    onRestoreEverything: () -> Unit,
    modifier: Modifier = Modifier,
    onRestartModem: () -> Unit = {},
    zone: ZoneId = ZoneId.systemDefault(),
    locale: Locale = Locale.getDefault(),
) {
    val spacing = NjMastTheme.spacing
    val context = LocalContext.current
    Column(modifier = modifier.fillMaxSize().background(NjMastTheme.colors.bg)) {
        NjTopBar(title = stringResource(R.string.changelog_title), onBack = onBack)
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = spacing.screenSide, vertical = spacing.m),
            verticalArrangement = Arrangement.spacedBy(spacing.screenGap),
        ) {
            when {
                state.loading -> NjEmptyLine(text = stringResource(R.string.changelog_loading), icon = "receipt_long")
                !state.available -> NjEmptyLine(text = stringResource(R.string.changelog_not_visible), icon = "info")
                state.entries.isEmpty() -> NjEmptyLine(text = stringResource(R.string.changelog_empty), icon = "receipt_long")
                else -> {
                    val count = state.entries.size
                    Text(
                        text = stringResource(
                            R.string.changelog_summary,
                            pluralStringResource(R.plurals.changelog_changes, count, count),
                            state.byYouCount,
                        ),
                        style = NjMastTheme.type.sub,
                        color = NjMastTheme.colors.text2,
                    )
                    val days = remember(state.entries, zone) { changeLogDays(state.entries, zone) }
                    val oldNotSaved = stringResource(R.string.changelog_old_not_saved)
                    days.forEach { (day, entries) ->
                        Column(verticalArrangement = Arrangement.spacedBy(spacing.xs)) {
                            NjSectionLabel(title = dayLabel(day, locale))
                            // The timeline breaks after each held entry that still waits for a restart, so
                            // its Restart button sits right under it, in log order.
                            changeLogRuns(entries, state.restartable).forEach { run ->
                                ChangeLogTimeline(
                                    entries = run.entries.map { entryOf(context, it, state.titles, zone, locale) },
                                    oldNotSaved = oldNotSaved,
                                )
                                run.restart?.let { held ->
                                    HeldRestartRow(
                                        title = changeTitle(context, state.titles, held.featureId),
                                        restarting = state.restarting,
                                        onRestartModem = onRestartModem,
                                    )
                                }
                            }
                        }
                    }
                }
            }
            NjGroupedList(items = listOf(Unit)) {
                NjRow(
                    title = stringResource(R.string.protect_restore),
                    sub = pluralStringResource(
                        R.plurals.changelog_restore_line,
                        state.revertibleCount,
                        state.revertibleCount,
                    ),
                    lead = { NjRowLead("settings_backup_restore") },
                    showChevron = true,
                    onClick = onRestoreEverything,
                )
            }
        }
    }
}

/** The Restart line under a held entry that waits for a modem restart. While a restart runs it has no button. */
@Composable
private fun HeldRestartRow(title: String, restarting: Boolean, onRestartModem: () -> Unit) {
    NjGroupedList(items = listOf(Unit)) {
        AppliedChangeRow(
            title = title,
            status = NjRowStatus.Held,
            actionReason = stringResource(
                if (restarting) R.string.protect_restarting else R.string.protect_held_restart,
            ),
            action = if (restarting) {
                null
            } else {
                NjRowAction(stringResource(R.string.protect_action_restart), onRestartModem, icon = "restart_alt")
            },
        )
    }
}

/**
 * One run of a day: entries for one timeline, then the held entry that ends the run with a Restart line,
 * or null for the last run of the day.
 */
internal data class ChangeLogRun(val entries: List<ChangeEntry>, val restart: ChangeEntry?)

/**
 * Splits the [entries] of one day (newest first) into runs that each end at an entry of [restartable].
 * The order of the entries stays the same. A day with no such entry is one run.
 */
internal fun changeLogRuns(entries: List<ChangeEntry>, restartable: Set<ChangeEntry>): List<ChangeLogRun> {
    val runs = ArrayList<ChangeLogRun>()
    var current = ArrayList<ChangeEntry>()
    for (entry in entries) {
        current += entry
        if (entry in restartable) {
            runs += ChangeLogRun(current, entry)
            current = ArrayList()
        }
    }
    if (current.isNotEmpty()) runs += ChangeLogRun(current, null)
    return runs
}

private fun entryOf(
    context: Context,
    entry: ChangeEntry,
    titles: Map<String, StringRef>,
    zone: ZoneId,
    locale: Locale,
) = changeLogEntryOf(context, entry, changeTitle(context, titles, entry.featureId), zone, locale)
    .copy(time = clockText(entry.atMs, zone))

/**
 * The name of the feature of a change. A level change reads "Level". A feature with no descriptor title and
 * no built-in title shows its ID with spaces in place of underscores, because a log must name every change.
 */
internal fun changeTitle(context: Context, titles: Map<String, StringRef>, featureId: String): String =
    when {
        featureId == LEVEL_FEATURE_ID -> context.getString(R.string.changelog_level)
        else -> context.resolve(titles[featureId])
            ?: ShieldKey.of(featureId)?.let { context.getString(it.titleRes()) }
            ?: featureId.replace('_', ' ').replaceFirstChar { it.uppercase() }
    }

/**
 * Groups [entries] (newest first) by calendar day in [zone]. The days come newest first and the order inside
 * a day stays newest first.
 */
internal fun changeLogDays(entries: List<ChangeEntry>, zone: ZoneId): List<Pair<LocalDate, List<ChangeEntry>>> =
    entries.groupBy { Instant.ofEpochMilli(it.atMs).atZone(zone).toLocalDate() }
        .toList()
        .sortedByDescending { it.first }

private fun dayLabel(day: LocalDate, locale: Locale): String =
    DateTimeFormatter.ofPattern("EEE d MMM", locale).format(day)
