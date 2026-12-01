package dev.nightjar.mast.ui.settings.home

import android.text.format.Formatter
import androidx.annotation.StringRes
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.EnterTransition
import androidx.compose.animation.ExitTransition
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.nightjar.mast.core.api.read.MonitoringState
import dev.nightjar.mast.core.api.service.control.RestartOutcome
import dev.nightjar.mast.ui.design.component.kit.NjButton
import dev.nightjar.mast.ui.design.component.kit.NjButtonStyle
import dev.nightjar.mast.ui.design.component.kit.NjCard
import dev.nightjar.mast.ui.design.component.kit.NjRow
import dev.nightjar.mast.ui.design.component.kit.NjRowLead
import dev.nightjar.mast.ui.design.component.kit.NjSection
import dev.nightjar.mast.ui.design.component.kit.NjSegment
import dev.nightjar.mast.ui.design.component.kit.NjSegmented
import dev.nightjar.mast.ui.design.component.kit.NjSheetScaffold
import dev.nightjar.mast.ui.design.component.kit.NjTopBar
import dev.nightjar.mast.ui.design.icon.NjLogo
import dev.nightjar.mast.ui.design.theme.NjMastTheme
import dev.nightjar.mast.ui.settings.R

/** Where the rows of the Settings screen go. Each one is a route of the shell. */
data class SettingsNavigation(
    val onBack: () -> Unit,
    val onNotifications: () -> Unit,
    val onExport: () -> Unit,
    val onHealth: () -> Unit,
    val onResearch: () -> Unit,
    val onHowItWorks: () -> Unit,
    val onLegend: () -> Unit = {},
    /** Opens the help pages on the web. Null when this build has no help address: the row is hidden. */
    val onHelpPages: (() -> Unit)? = null,
    val onCannotSee: () -> Unit = {},
)

/** The Settings screen with its view model. */
@Composable
fun SettingsRoute(navigation: SettingsNavigation, viewModel: SettingsViewModel = hiltViewModel()) {
    val state by viewModel.uiState.collectAsStateWithLifecycle()
    SettingsScreen(
        state = state,
        navigation = navigation,
        onMaskIdentifiers = viewModel::setMaskIdentifiers,
        onTheme = viewModel::setTheme,
        onOpenSheet = viewModel::openSheet,
        onRestart = viewModel::restart,
        onMonitoring = viewModel::setMonitoring,
        onMorningSummary = viewModel::setMorningSummary,
        sheet = { key ->
            viewModel.sheetContent[key]?.Content(onClose = viewModel::closeSheet)
        },
    )
}

/**
 * The Settings screen without a view model, for previews and tests.
 *
 * [sheet] draws the open sheet of [SettingsUiState.openSheet]. The About sheet and the morning
 * summary time sheet are part of this screen.
 */
@Composable
fun SettingsScreen(
    state: SettingsUiState,
    navigation: SettingsNavigation,
    onMaskIdentifiers: (Boolean) -> Unit,
    onTheme: (ThemeChoice) -> Unit,
    onOpenSheet: (SettingsSheetKey) -> Unit,
    sheet: @Composable (SettingsSheetKey) -> Unit,
    onRestart: (RestartAction) -> Unit = {},
    onMonitoring: (Boolean) -> Unit = {},
    onMorningSummary: (Int) -> Unit = {},
    aboutOpen: Boolean = false,
    summaryOpen: Boolean = false,
    reducedMotion: Boolean = rememberReducedMotion(),
) {
    val colors = NjMastTheme.colors
    var showAbout by rememberSaveable { mutableStateOf(aboutOpen) }
    var showSummary by rememberSaveable { mutableStateOf(summaryOpen) }
    Box(modifier = Modifier.fillMaxSize().background(colors.bg)) {
        Column(modifier = Modifier.fillMaxSize()) {
            NjTopBar(title = stringResource(R.string.settings_title), onBack = navigation.onBack)
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .verticalScroll(rememberScrollState())
                    .padding(horizontal = NjMastTheme.spacing.screenSide)
                    .padding(bottom = NjMastTheme.spacing.xl),
                verticalArrangement = Arrangement.spacedBy(NjMastTheme.spacing.screenGap),
            ) {
                AlertsSection(state, navigation, onShowSummary = { showSummary = true })
                DataSection(state, navigation, onMaskIdentifiers, onOpenSheet)
                Group(R.string.settings_section_app_lock) {
                    SheetRow(
                        state = state,
                        key = SettingsSheetKey.APP_LOCK,
                        title = stringResource(R.string.settings_app_lock),
                        icon = "lock",
                        fallbackSub = null,
                        onOpenSheet = onOpenSheet,
                    )
                }
                DeviceSection(state, navigation, onRestart, onMonitoring)
                DisplaySection(state, onTheme)
                GuideSection(navigation)
                Group(R.string.settings_section_about) {
                    NjRow(
                        title = stringResource(R.string.settings_about),
                        sub = stringResource(R.string.settings_about_sub),
                        lead = { NjLogo(size = LOGO_SIZE) },
                        showChevron = true,
                        onClick = { showAbout = true },
                    )
                }
            }
        }

        val open = state.openSheet
        AnimatedVisibility(
            visible = open != null,
            enter = sheetEnter(reducedMotion),
            exit = sheetExit(reducedMotion),
        ) {
            if (open != null) sheet(open)
        }
        AnimatedVisibility(
            visible = showAbout && open == null,
            enter = sheetEnter(reducedMotion),
            exit = sheetExit(reducedMotion),
        ) {
            AboutSheet(state = state, helpAvailable = navigation.onHelpPages != null, onClose = { showAbout = false })
        }
        val minute = state.morningMinute
        AnimatedVisibility(
            visible = showSummary && minute != null && open == null,
            enter = sheetEnter(reducedMotion),
            exit = sheetExit(reducedMotion),
        ) {
            if (minute != null) {
                MorningSummarySheet(minuteOfDay = minute, onSet = onMorningSummary, onClose = { showSummary = false })
            }
        }
    }
}

/** A labelled group: the section label and one flush card of rows. */
@Composable
private fun Group(@StringRes title: Int, content: @Composable ColumnScope.() -> Unit) {
    Column(verticalArrangement = Arrangement.spacedBy(NjMastTheme.spacing.s)) {
        NjSection(title = stringResource(title))
        NjCard(flush = true, content = content)
    }
}

@Composable
private fun AlertsSection(state: SettingsUiState, navigation: SettingsNavigation, onShowSummary: () -> Unit) {
    val frequency = stringResource(
        when (state.frequency) {
            AlertFrequencyChoice.FEWER -> R.string.settings_frequency_fewer
            AlertFrequencyChoice.BALANCED -> R.string.settings_frequency_balanced
            AlertFrequencyChoice.MORE -> R.string.settings_frequency_more
        },
    )
    Group(R.string.settings_section_alerts) {
        NjRow(
            title = stringResource(R.string.settings_alert_frequency_title),
            end = frequency,
            lead = { NjRowLead(icon = "notifications_active") },
            showChevron = true,
            onClick = navigation.onNotifications,
        )
        RowDivider()
        NjRow(
            title = stringResource(R.string.settings_notifications),
            sub = stringResource(R.string.settings_notifications_sub),
            lead = { NjRowLead(icon = "notifications") },
            showChevron = true,
            onClick = navigation.onNotifications,
        )
        RowDivider()
        NjRow(
            title = stringResource(R.string.settings_muted_checks),
            end = state.mutedCount?.takeIf { it > 0 }?.toString(),
            lead = { NjRowLead(icon = "notifications_off") },
            showChevron = true,
            onClick = navigation.onNotifications,
        )
        val minute = state.morningMinute
        if (minute != null) {
            RowDivider()
            NjRow(
                title = stringResource(R.string.settings_morning_summary),
                end = MorningSummaryTime.format(minute),
                lead = { NjRowLead(icon = "wb_twilight") },
                showChevron = true,
                onClick = onShowSummary,
            )
        }
    }
}

@Composable
private fun DataSection(
    state: SettingsUiState,
    navigation: SettingsNavigation,
    onMaskIdentifiers: (Boolean) -> Unit,
    onOpenSheet: (SettingsSheetKey) -> Unit,
) {
    val context = LocalContext.current
    val historyAvailable = SettingsSheetKey.HISTORY in state.sheets
    Group(R.string.settings_section_data) {
        NjRow(
            title = stringResource(R.string.settings_history),
            end = sheetValue(state, SettingsSheetKey.HISTORY),
            lead = { NjRowLead(icon = "history") },
            showChevron = historyAvailable,
            onClick = if (historyAvailable) ({ onOpenSheet(SettingsSheetKey.HISTORY) }) else null,
        )
        RowDivider()
        NjRow(
            title = stringResource(R.string.settings_storage),
            sub = stringResource(R.string.settings_storage_sub),
            end = state.storageBytes?.let { Formatter.formatShortFileSize(context, it) },
            lead = { NjRowLead(icon = "database") },
            showChevron = historyAvailable,
            onClick = if (historyAvailable) ({ onOpenSheet(SettingsSheetKey.HISTORY) }) else null,
        )
        RowDivider()
        NjRow(
            title = stringResource(R.string.settings_export),
            lead = { NjRowLead(icon = "ios_share") },
            showChevron = true,
            onClick = navigation.onExport,
        )
        RowDivider()
        SheetRow(
            state = state,
            key = SettingsSheetKey.MAP_DATA,
            title = stringResource(R.string.settings_map_data),
            icon = "download_for_offline",
            fallbackSub = stringResource(R.string.settings_map_data_sub),
            onOpenSheet = onOpenSheet,
        )
        RowDivider()
        SheetRow(
            state = state,
            key = SettingsSheetKey.PINNED_DATA,
            title = stringResource(R.string.settings_pinned_data),
            icon = "database",
            fallbackSub = stringResource(R.string.settings_pinned_data_sub),
            onOpenSheet = onOpenSheet,
        )
        RowDivider()
        SwitchRow(
            icon = "hide_source",
            title = stringResource(R.string.settings_mask_identifiers),
            sub = stringResource(
                if (state.maskIdentifiers) R.string.settings_mask_identifiers_on else R.string.settings_mask_identifiers_off,
            ),
            checked = state.maskIdentifiers,
            enabled = !state.loading,
            onChange = onMaskIdentifiers,
        )
    }
}

/** The short value of a sheet row, or null when the sheet is not in this build or the value is not known. */
@Composable
private fun sheetValue(state: SettingsUiState, key: SettingsSheetKey): String? = when {
    state.loading -> stringResource(R.string.settings_loading)
    key !in state.sheets -> stringResource(R.string.settings_not_available)
    else -> state.sheets[key]
}

@Composable
private fun DeviceSection(
    state: SettingsUiState,
    navigation: SettingsNavigation,
    onRestart: (RestartAction) -> Unit,
    onMonitoring: (Boolean) -> Unit,
) {
    Column(verticalArrangement = Arrangement.spacedBy(NjMastTheme.spacing.s)) {
        NjSection(title = stringResource(R.string.settings_section_device))
        NjCard(flush = true) {
            NjRow(
                title = stringResource(R.string.settings_monitoring),
                end = monitoringWord(state.health),
                lead = { NjRowLead(icon = "monitor_heart") },
                showChevron = true,
                onClick = navigation.onHealth,
            )
            val monitoring = state.monitoring
            if (monitoring != null) {
                RowDivider()
                SwitchRow(
                    icon = "sensors",
                    title = stringResource(R.string.settings_monitoring_service),
                    sub = stringResource(if (monitoring) R.string.settings_monitoring_on else R.string.settings_monitoring_off),
                    checked = monitoring,
                    enabled = !state.loading,
                    onChange = onMonitoring,
                )
            }
            RowDivider()
            NjRow(
                title = stringResource(R.string.settings_research),
                end = state.research?.let {
                    stringResource(if (it) R.string.settings_research_on else R.string.settings_research_off)
                },
                lead = { NjRowLead(icon = "terminal") },
                showChevron = true,
                onClick = navigation.onResearch,
            )
        }
        if (state.restart.available) RestartCard(state.restart, onRestart)
    }
}

/** The restart card: the modem row and the phone service row. Internal for tests. */
@Composable
internal fun RestartCard(state: RestartUiState, onRestart: (RestartAction) -> Unit) {
    NjCard(flush = true) {
        RestartRow(state, RestartAction.MODEM, onRestart)
        RowDivider()
        RestartRow(state, RestartAction.PHONE_SERVICE, onRestart)
    }
}

/**
 * One restart row. The second line says what the restart does, that it runs, why the row cannot
 * be tapped (a call, an unknown call state, the other restart), or the result of the last run.
 * A row that cannot be tapped has no click action, so TalkBack reads the reason with the title.
 */
@Composable
private fun RestartRow(state: RestartUiState, action: RestartAction, onRestart: (RestartAction) -> Unit) {
    val row = state.row(action)
    val title = when (action) {
        RestartAction.MODEM -> stringResource(R.string.settings_restart_modem)
        RestartAction.PHONE_SERVICE -> stringResource(R.string.settings_restart_phone)
    }
    val icon = when (action) {
        RestartAction.MODEM -> "restart_alt"
        RestartAction.PHONE_SERVICE -> "phone_in_talk"
    }
    val tappable = !row.running && row.block == null
    NjRow(
        title = title,
        sub = stringResource(restartSubOf(action, row)),
        lead = { NjRowLead(icon = icon) },
        onClick = if (tappable) ({ onRestart(action) }) else null,
    )
}

/** The second line of a restart row: a block reason first, then the running state, then the last result. */
@StringRes
internal fun restartSubOf(action: RestartAction, row: RestartRowState): Int = when {
    row.running -> R.string.settings_restart_running
    row.block == RestartBlock.OTHER_RUNNING -> R.string.settings_restart_other_running
    else -> when (row.last) {
        null -> when (action) {
            RestartAction.MODEM -> R.string.settings_restart_modem_sub
            RestartAction.PHONE_SERVICE -> R.string.settings_restart_phone_sub
        }
        RestartOutcome.DONE -> R.string.settings_restart_done
        RestartOutcome.ALREADY_RUNNING -> R.string.settings_restart_already_running
        RestartOutcome.NO_ROOT -> R.string.settings_restart_no_root
        RestartOutcome.NOT_FOUND -> when (action) {
            RestartAction.MODEM -> R.string.settings_restart_modem_not_found
            RestartAction.PHONE_SERVICE -> R.string.settings_restart_phone_not_found
        }
        RestartOutcome.FAILED -> R.string.settings_restart_failed
        RestartOutcome.CALL_ACTIVE -> R.string.settings_restart_call_active
    }
}

@Composable
private fun DisplaySection(state: SettingsUiState, onTheme: (ThemeChoice) -> Unit) {
    val labels = listOf(
        stringResource(R.string.settings_theme_dark),
        stringResource(R.string.settings_theme_light),
        stringResource(R.string.settings_theme_system),
    )
    Column(verticalArrangement = Arrangement.spacedBy(NjMastTheme.spacing.s)) {
        NjSection(title = stringResource(R.string.settings_section_display))
        NjCard {
            Column(verticalArrangement = Arrangement.spacedBy(NjMastTheme.spacing.m)) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(ROW_GAP),
                ) {
                    NjRowLead(icon = "contrast")
                    Text(
                        text = stringResource(R.string.settings_theme_title),
                        style = NjMastTheme.type.rowTitle,
                        color = NjMastTheme.colors.text1,
                    )
                }
                NjSegmented(
                    segments = labels.map { NjSegment(label = it) },
                    selectedIndex = ThemeChoice.entries.indexOf(state.theme),
                    onSelect = { index -> ThemeChoice.entries.getOrNull(index)?.let(onTheme) },
                )
            }
        }
    }
}

@Composable
private fun GuideSection(navigation: SettingsNavigation) {
    Group(R.string.settings_section_guide) {
        NjRow(
            title = stringResource(R.string.settings_legend),
            sub = stringResource(R.string.settings_legend_sub),
            lead = { NjRowLead(icon = "legend_toggle") },
            showChevron = true,
            onClick = navigation.onLegend,
        )
        RowDivider()
        navigation.onHelpPages?.let { openHelp ->
            NjRow(
                title = stringResource(R.string.settings_help_pages),
                lead = { NjRowLead(icon = "menu_book") },
                showChevron = true,
                onClick = openHelp,
            )
            RowDivider()
        }
        NjRow(
            title = stringResource(R.string.settings_cannot_see),
            lead = { NjRowLead(icon = "visibility_off") },
            showChevron = true,
            onClick = navigation.onCannotSee,
        )
        RowDivider()
        NjRow(
            title = stringResource(R.string.settings_how_it_works),
            lead = { NjRowLead(icon = "help") },
            showChevron = true,
            onClick = navigation.onHowItWorks,
        )
    }
}

/** A row that opens an in-screen sheet. With no sheet in this build, it says so and does not open. */
@Composable
private fun SheetRow(
    state: SettingsUiState,
    key: SettingsSheetKey,
    title: String,
    icon: String,
    fallbackSub: String?,
    onOpenSheet: (SettingsSheetKey) -> Unit,
) {
    val available = key in state.sheets
    val sub = when {
        state.loading -> stringResource(R.string.settings_loading)
        !available -> stringResource(R.string.settings_not_available)
        else -> state.sheets[key] ?: fallbackSub ?: stringResource(R.string.settings_unknown)
    }
    NjRow(
        title = title,
        sub = sub,
        lead = { NjRowLead(icon = icon) },
        showChevron = available,
        onClick = if (available) ({ onOpenSheet(key) }) else null,
    )
}

@Composable
private fun AboutSheet(state: SettingsUiState, helpAvailable: Boolean, onClose: () -> Unit) {
    val colors = NjMastTheme.colors
    val type = NjMastTheme.type
    NjSheetScaffold(paneTitle = stringResource(R.string.settings_about), onDismiss = onClose) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(NjMastTheme.spacing.m),
        ) {
            NjLogo(size = ABOUT_LOGO_SIZE)
            Column {
                Text(aboutLine(state.deviceName), style = type.cardTitle, color = colors.text1)
                Text(
                    text = state.versionName?.let { stringResource(R.string.settings_about_version, it) }
                        ?: stringResource(R.string.settings_unknown),
                    style = type.rowSub,
                    color = colors.text2,
                )
            }
        }
        Spacer(Modifier.size(NjMastTheme.spacing.m))
        Text(stringResource(R.string.settings_about_licence_title), style = type.rowTitle, color = colors.text1)
        Text(stringResource(R.string.settings_about_licence), style = type.body, color = colors.text2)
        if (helpAvailable) {
            Spacer(Modifier.size(NjMastTheme.spacing.m))
            Text(stringResource(R.string.settings_about_docs_title), style = type.rowTitle, color = colors.text1)
            Text(stringResource(R.string.settings_about_docs), style = type.body, color = colors.text2)
        }
        Spacer(Modifier.size(NjMastTheme.spacing.l))
        NjButton(
            text = stringResource(R.string.settings_about_close),
            onClick = onClose,
            style = NjButtonStyle.Secondary,
            modifier = Modifier.fillMaxWidth(),
        )
    }
}

@Composable
private fun aboutLine(deviceName: String?): String =
    deviceName?.let { stringResource(R.string.settings_about_name_device, it) }
        ?: stringResource(R.string.settings_about_name)

/** The monitoring state as the word of the glossary, or null when the build has no health source. */
@Composable
private fun monitoringWord(health: HealthSummary): String? = when (health) {
    HealthSummary.NotAvailable -> null
    HealthSummary.Unknown -> stringResource(R.string.settings_unknown)
    is HealthSummary.Known -> stringResource(
        when (health.monitoring) {
            MonitoringState.LIVE -> R.string.settings_health_live
            MonitoringState.STARTING -> R.string.settings_health_starting
            MonitoringState.DEGRADED -> R.string.settings_health_degraded
            MonitoringState.BLIND -> R.string.settings_health_blind
        },
    )
}

private fun sheetEnter(reducedMotion: Boolean): EnterTransition =
    if (reducedMotion) EnterTransition.None else fadeIn() + slideInVertically { it / SLIDE_FRACTION }

private fun sheetExit(reducedMotion: Boolean): ExitTransition =
    if (reducedMotion) ExitTransition.None else fadeOut() + slideOutVertically { it / SLIDE_FRACTION }

private val LOGO_SIZE = 30.dp
private val ABOUT_LOGO_SIZE = 40.dp
private val ROW_GAP = 14.dp
private const val SLIDE_FRACTION = 3
