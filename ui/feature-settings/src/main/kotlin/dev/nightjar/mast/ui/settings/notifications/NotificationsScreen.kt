package dev.nightjar.mast.ui.settings.notifications

import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.provider.Settings
import androidx.annotation.StringRes
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.nightjar.mast.ui.design.component.kit.NjCard
import dev.nightjar.mast.ui.design.component.kit.NjRow
import dev.nightjar.mast.ui.design.component.kit.NjRowAction
import dev.nightjar.mast.ui.design.component.kit.NjRowLead
import dev.nightjar.mast.ui.design.component.kit.NjSectionLabel
import dev.nightjar.mast.ui.design.component.kit.NjSegment
import dev.nightjar.mast.ui.design.component.kit.NjSegmented
import dev.nightjar.mast.ui.design.component.kit.NjTopBar
import dev.nightjar.mast.ui.design.theme.NjMastTheme
import dev.nightjar.mast.ui.settings.R
import dev.nightjar.mast.ui.settings.home.AlertFrequencyChoice
import dev.nightjar.mast.ui.settings.home.MorningSummarySheet
import dev.nightjar.mast.ui.settings.home.MorningSummaryTime
import dev.nightjar.mast.ui.settings.home.RowDivider
import dev.nightjar.mast.ui.settings.home.SwitchRow

/** The Notifications screen with its view model. */
@Composable
fun NotificationsRoute(onBack: () -> Unit, viewModel: NotificationsViewModel = hiltViewModel()) {
    val state by viewModel.uiState.collectAsStateWithLifecycle()
    val context = LocalContext.current
    NotificationsScreen(
        state = state,
        onBack = onBack,
        onFrequency = viewModel::setFrequency,
        onLikelyAttack = viewModel::setLikelyAttack,
        onWorthALook = viewModel::setWorthALook,
        onBackToNormal = viewModel::setBackToNormal,
        onProtectionChanges = viewModel::setProtectionChanges,
        onMonitoringProblems = viewModel::setMonitoringProblems,
        onUnmute = viewModel::unmute,
        onAndroidSettings = { openChannelSettings(context, "") },
        onOpenTime = viewModel::openTimeSheet,
        onCloseTime = viewModel::closeTimeSheet,
        onSetTime = viewModel::setMorningSummary,
    )
}

/** The Notifications screen without a view model, for previews and tests. */
@Composable
fun NotificationsScreen(
    state: NotificationsUiState,
    onBack: () -> Unit,
    onFrequency: (AlertFrequencyChoice) -> Unit,
    onLikelyAttack: (Boolean) -> Unit,
    onWorthALook: (WorthALookMode) -> Unit,
    onBackToNormal: (Boolean) -> Unit,
    onProtectionChanges: (Boolean) -> Unit,
    onMonitoringProblems: (Boolean) -> Unit,
    onUnmute: (String) -> Unit,
    onAndroidSettings: () -> Unit,
    onOpenTime: () -> Unit = {},
    onCloseTime: () -> Unit = {},
    onSetTime: (Int) -> Unit = {},
) {
    val colors = NjMastTheme.colors
    Box(modifier = Modifier.fillMaxSize().background(colors.bg)) {
        Column(modifier = Modifier.fillMaxSize()) {
            NjTopBar(title = stringResource(R.string.notifications_title), onBack = onBack)
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .verticalScroll(rememberScrollState())
                    .padding(horizontal = NjMastTheme.spacing.screenSide)
                    .padding(bottom = NjMastTheme.spacing.xl),
                verticalArrangement = Arrangement.spacedBy(NjMastTheme.spacing.screenGap),
            ) {
                FrequencyCard(state, onFrequency)
                AlertsGroup(state, onLikelyAttack, onWorthALook, onBackToNormal, onOpenTime)
                SelfAlertsGroup(state, onProtectionChanges, onMonitoringProblems)
                MutedGroup(state.muted, onUnmute)
                NjCard(flush = true) {
                    NjRow(
                        title = stringResource(R.string.notifications_sound_title),
                        sub = stringResource(R.string.notifications_sound_sub),
                        lead = { NjRowLead(icon = "volume_up") },
                        showChevron = false,
                        onClick = onAndroidSettings,
                    )
                }
            }
        }
        val minute = state.morningMinute
        if (state.timeSheetOpen && minute != null) {
            MorningSummarySheet(minuteOfDay = minute, onSet = onSetTime, onClose = onCloseTime)
        }
    }
}

@Composable
private fun Group(@StringRes title: Int, aside: String? = null, content: @Composable ColumnScope.() -> Unit) {
    Column(verticalArrangement = Arrangement.spacedBy(NjMastTheme.spacing.s)) {
        NjSectionLabel(title = stringResource(title), aside = aside)
        NjCard(flush = true, content = content)
    }
}

/** The frequency choice with one sentence that says what the choice does. */
@Composable
private fun FrequencyCard(state: NotificationsUiState, onFrequency: (AlertFrequencyChoice) -> Unit) {
    val colors = NjMastTheme.colors
    val labels = listOf(
        stringResource(R.string.settings_frequency_fewer),
        stringResource(R.string.settings_frequency_balanced),
        stringResource(R.string.settings_frequency_more),
    )
    val explanation = stringResource(
        when (state.frequency) {
            AlertFrequencyChoice.FEWER -> R.string.notifications_frequency_fewer
            AlertFrequencyChoice.BALANCED -> R.string.notifications_frequency_balanced
            AlertFrequencyChoice.MORE -> R.string.notifications_frequency_more
        },
    )
    Column(verticalArrangement = Arrangement.spacedBy(NjMastTheme.spacing.s)) {
        NjSectionLabel(title = stringResource(R.string.notifications_section_frequency))
        NjCard {
            Column(verticalArrangement = Arrangement.spacedBy(NjMastTheme.spacing.m)) {
                NjSegmented(
                    segments = labels.map { NjSegment(label = it) },
                    selectedIndex = AlertFrequencyChoice.entries.indexOf(state.frequency),
                    onSelect = { index ->
                        if (!state.loading) AlertFrequencyChoice.entries.getOrNull(index)?.let(onFrequency)
                    },
                )
                Text(text = explanation, style = NjMastTheme.type.rowSub, color = colors.text2)
            }
        }
    }
}

@Composable
private fun AlertsGroup(
    state: NotificationsUiState,
    onLikelyAttack: (Boolean) -> Unit,
    onWorthALook: (WorthALookMode) -> Unit,
    onBackToNormal: (Boolean) -> Unit,
    onOpenTime: () -> Unit,
) {
    val prefs = state.prefs
    val digest = prefs.worthALook == WorthALookMode.DIGEST
    Group(R.string.notifications_section_alerts) {
        SwitchRow(
            icon = "gpp_maybe",
            title = stringResource(R.string.notifications_likely_title),
            sub = stringResource(if (prefs.likelyAttack) R.string.notifications_likely_on else R.string.notifications_likely_off),
            checked = prefs.likelyAttack,
            enabled = !state.loading,
            onChange = onLikelyAttack,
        )
        RowDivider()
        NjRow(
            title = stringResource(R.string.notifications_worth_title),
            sub = stringResource(
                if (digest) R.string.notifications_worth_digest_sub else R.string.notifications_worth_silent_sub,
            ),
            lead = { NjRowLead(icon = "visibility") },
        )
        RowDivider()
        SwitchRow(
            icon = "task_alt",
            title = stringResource(R.string.notifications_normal_title),
            sub = stringResource(R.string.notifications_normal_sub),
            checked = prefs.backToNormal,
            enabled = !state.loading,
            onChange = onBackToNormal,
        )
        RowDivider()
        SwitchRow(
            icon = "wb_twilight",
            title = stringResource(R.string.notifications_summary_title),
            sub = stringResource(if (digest) R.string.notifications_summary_on else R.string.notifications_summary_off),
            checked = digest,
            enabled = !state.loading,
            onChange = { on -> onWorthALook(if (on) WorthALookMode.DIGEST else WorthALookMode.SILENT) },
            value = state.morningMinute?.let(MorningSummaryTime::format),
            onValue = if (state.morningMinute != null) onOpenTime else null,
        )
    }
}

@Composable
private fun SelfAlertsGroup(
    state: NotificationsUiState,
    onProtectionChanges: (Boolean) -> Unit,
    onMonitoringProblems: (Boolean) -> Unit,
) {
    // Both switches always show. Without a stored value they read on, the default.
    val self = state.selfAlerts ?: SelfAlertPrefs()
    Group(R.string.notifications_section_self) {
        run {
            SwitchRow(
                icon = "shield",
                title = stringResource(R.string.notifications_protection_title),
                sub = stringResource(R.string.notifications_protection_sub),
                checked = self.protectionChanges,
                enabled = !state.loading,
                onChange = onProtectionChanges,
            )
            RowDivider()
            SwitchRow(
                icon = "monitor_heart",
                title = stringResource(R.string.notifications_problems_title),
                sub = stringResource(R.string.notifications_problems_sub),
                checked = self.monitoringProblems,
                enabled = !state.loading,
                onChange = onMonitoringProblems,
            )
            RowDivider()
        }
        NjRow(
            title = stringResource(R.string.notifications_service_title),
            sub = stringResource(R.string.notifications_service_sub),
            lead = { NjRowLead(icon = "sensors") },
        )
    }
}

@Composable
private fun MutedGroup(muted: MutedList, onUnmute: (String) -> Unit) {
    val count = (muted as? MutedList.Known)?.analyzers?.size?.takeIf { it > 0 }?.toString()
    Group(R.string.notifications_section_muted, aside = count) {
        when (muted) {
            MutedList.NotAvailable -> NjRow(
                title = stringResource(R.string.notifications_muted_title),
                sub = stringResource(R.string.notifications_not_available),
                // Not available or not known is not a fault: a neutral mark, not the mute mark.
                lead = { NjRowLead(icon = "remove") },
            )
            MutedList.Unknown -> NjRow(
                title = stringResource(R.string.notifications_muted_title),
                sub = stringResource(R.string.notifications_unknown),
                lead = { NjRowLead(icon = "help") },
            )
            is MutedList.Known -> if (muted.analyzers.isEmpty()) {
                NjRow(
                    title = stringResource(R.string.notifications_muted_none),
                    sub = stringResource(R.string.notifications_muted_none_sub),
                    lead = { NjRowLead(icon = "notifications") },
                )
            } else {
                muted.analyzers.forEachIndexed { index, analyzer ->
                    if (index > 0) RowDivider()
                    NjRow(
                        title = analyzer.title,
                        sub = stringResource(
                            if (analyzer.untilMs == null) R.string.notifications_muted_forever else R.string.notifications_muted_for_now,
                        ),
                        lead = { NjRowLead(icon = "notifications_off") },
                        actions = listOf(
                            NjRowAction(
                                label = stringResource(R.string.notifications_unmute),
                                onClick = { onUnmute(analyzer.analyzerId) },
                            ),
                        ),
                    )
                }
            }
        }
    }
}

/**
 * Opens the Android settings of [channel]. When the channel does not exist yet, [channel] is
 * empty or the system has no such screen, it opens the app notification settings instead.
 */
internal fun openChannelSettings(context: Context, channel: String) {
    val channelIntent = Intent(Settings.ACTION_CHANNEL_NOTIFICATION_SETTINGS)
        .putExtra(Settings.EXTRA_APP_PACKAGE, context.packageName)
        .putExtra(Settings.EXTRA_CHANNEL_ID, channel)
        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
    val appIntent = Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS)
        .putExtra(Settings.EXTRA_APP_PACKAGE, context.packageName)
        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
    val manager = context.getSystemService(android.app.NotificationManager::class.java)
    val exists = channel.isNotEmpty() &&
        runCatching { manager?.getNotificationChannel(channel) != null }.getOrDefault(false)
    val first = if (exists) channelIntent else appIntent
    try {
        context.startActivity(first)
    } catch (_: ActivityNotFoundException) {
        runCatching { context.startActivity(appIntent) }
    } catch (_: SecurityException) {
        runCatching { context.startActivity(appIntent) }
    }
}
