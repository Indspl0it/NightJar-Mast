package dev.nightjar.mast.ui.protect.rules.schedule

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.nightjar.mast.core.api.model.policy.Level
import dev.nightjar.mast.ui.design.chart.core.ChartLegend
import dev.nightjar.mast.ui.design.chart.time.ProtectionLevel
import dev.nightjar.mast.ui.design.chart.time.ScheduleWeekBars
import dev.nightjar.mast.ui.design.chart.time.protectionLevelLegend
import dev.nightjar.mast.ui.design.component.kit.NjButton
import dev.nightjar.mast.ui.design.component.kit.NjButtonStyle
import dev.nightjar.mast.ui.design.component.kit.NjEmptyLine
import dev.nightjar.mast.ui.design.component.kit.NjIconButton
import dev.nightjar.mast.ui.design.component.kit.NjSectionLabel
import dev.nightjar.mast.ui.design.component.kit.NjSegment
import dev.nightjar.mast.ui.design.component.kit.NjSegmented
import dev.nightjar.mast.ui.design.component.kit.NjSnackbarHost
import dev.nightjar.mast.ui.design.component.kit.NjSwitch
import dev.nightjar.mast.ui.design.component.kit.NjTopBar
import dev.nightjar.mast.ui.design.icon.NjSymbol
import dev.nightjar.mast.ui.design.theme.NjMastTheme
import dev.nightjar.mast.ui.protect.R
import java.time.DayOfWeek
import java.time.format.TextStyle

/**
 * The schedule rules screen (`Rules("schedule")`): the level by day, and the windows. The open
 * editor is the expanded window.
 *
 * @param onBack goes back.
 */
@Composable
fun ScheduleRulesRoute(onBack: () -> Unit, viewModel: ScheduleRulesViewModel = hiltViewModel()) {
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
        ScheduleRulesScreen(
            state = state,
            onBack = onBack,
            actions = ScheduleActions(
                onAdd = viewModel::onAdd,
                onEdit = viewModel::onEdit,
                onToggle = viewModel::onToggleEnabled,
                onDay = viewModel::onDay,
                onShiftStart = viewModel::onShiftStart,
                onShiftEnd = viewModel::onShiftEnd,
                onLevel = viewModel::onLevel,
                onSave = viewModel::onSave,
                onDelete = viewModel::onDelete,
                onCancel = viewModel::onCancel,
            ),
        )
        NjSnackbarHost(hostState = snackbar, modifier = Modifier.align(Alignment.BottomCenter))
    }
}

/** The taps of the schedule rules screen. */
data class ScheduleActions(
    val onAdd: () -> Unit = {},
    val onEdit: (String) -> Unit = {},
    val onToggle: (String, Boolean) -> Unit = { _, _ -> },
    val onDay: (DayOfWeek) -> Unit = {},
    val onShiftStart: (Int) -> Unit = {},
    val onShiftEnd: (Int) -> Unit = {},
    val onLevel: (Level) -> Unit = {},
    val onSave: () -> Unit = {},
    val onDelete: () -> Unit = {},
    val onCancel: () -> Unit = {},
)

/** The stateless schedule rules screen. */
@Composable
fun ScheduleRulesScreen(state: ScheduleRulesUiState, onBack: () -> Unit, actions: ScheduleActions) {
    val spacing = NjMastTheme.spacing
    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(NjMastTheme.colors.bg),
    ) {
        NjTopBar(title = stringResource(R.string.rules_schedule_title), onBack = onBack)
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = spacing.screenSide, vertical = spacing.m),
            verticalArrangement = Arrangement.spacedBy(spacing.screenGap),
        ) {
            val schedules = state.schedules
            if (schedules == null) {
                NjEmptyLine(text = stringResource(R.string.rules_schedule_not_available_line), icon = "calendar_month")
            } else {
                WeekSection(schedules, state)
                WindowsSection(schedules, state, actions)
                if (state.editor == null || state.editor.id != null) AddWindow(actions.onAdd)
                Note(stringResource(R.string.rules_schedule_note))
            }
        }
    }
}

@Composable
private fun WeekSection(schedules: List<ScheduleRow>, state: ScheduleRulesUiState) {
    val locale = LocalConfiguration.current.locales[0]
    val week = remember(schedules, state.defaultLevel, state.today, state.nowMinute, locale) {
        val rules = schedules.map {
            ScheduleRule(it.id, it.days, it.startMinute, it.endMinute, it.level, it.enabled)
        }
        scheduleWeek(
            rules = rules,
            // An unknown default level draws the quietest tone as a neutral base. The aside says so.
            defaultLevel = state.defaultLevel?.toProtection() ?: ProtectionLevel.Watch,
            today = state.today,
            nowMinute = state.nowMinute,
            dayLabel = { it.getDisplayName(TextStyle.SHORT, locale) },
        )
    }
    val aside = state.defaultLevel?.let { stringResource(R.string.rules_schedule_week_default, stringResource(it.textRes())) }
        ?: stringResource(R.string.rules_schedule_week_default_unknown)
    val detect = stringResource(R.string.rules_schedule_level_watch)
    val prevent = stringResource(R.string.rules_schedule_level_guard)
    val lockdown = stringResource(R.string.rules_schedule_level_lockdown)
    Column(verticalArrangement = Arrangement.spacedBy(NjMastTheme.spacing.s)) {
        NjSectionLabel(title = stringResource(R.string.rules_schedule_week_title), aside = aside)
        ScheduleWeekBars(week)
        ChartLegend(
            protectionLevelLegend { level ->
                when (level) {
                    ProtectionLevel.Watch -> detect
                    ProtectionLevel.Guard -> prevent
                    ProtectionLevel.Lockdown -> lockdown
                }
            },
        )
    }
}

@Composable
private fun WindowsSection(schedules: List<ScheduleRow>, state: ScheduleRulesUiState, actions: ScheduleActions) {
    val editor = state.editor
    Column(verticalArrangement = Arrangement.spacedBy(NjMastTheme.spacing.s)) {
        NjSectionLabel(title = stringResource(R.string.rules_schedule_windows_title), aside = schedules.size.toString())
        if (schedules.isEmpty() && editor == null) {
            NjEmptyLine(text = stringResource(R.string.rules_schedule_none), icon = "calendar_month")
        }
        schedules.forEach { row ->
            val open = editor?.id == row.id
            if (open && editor != null) {
                WindowItem(WindowModel.of(editor), open = true, saving = state.saving, actions = actions)
            } else {
                WindowItem(WindowModel.of(row), open = false, saving = state.saving, actions = actions)
            }
        }
        if (editor != null && editor.id == null) {
            WindowItem(WindowModel.of(editor), open = true, saving = state.saving, actions = actions)
        }
    }
}

/** What one window card shows. [id] is null for a new window that has no row yet. */
private data class WindowModel(
    val id: String?,
    val days: Set<DayOfWeek>,
    val startMinute: Int,
    val endMinute: Int,
    val level: Level?,
    val enabled: Boolean,
) {
    companion object {
        fun of(row: ScheduleRow) = WindowModel(row.id, row.days, row.startMinute, row.endMinute, row.level, row.enabled)

        fun of(editor: ScheduleEditor) =
            WindowModel(editor.id, editor.days, editor.startMinute, editor.endMinute, editor.level, editor.enabled)
    }
}

/**
 * One window as a card: the time, the days and the level, a switch for a saved window and a chevron.
 * A tap on the head opens or closes the editor. The open card holds the editor.
 */
@Composable
private fun WindowItem(window: WindowModel, open: Boolean, saving: Boolean, actions: ScheduleActions) {
    val colors = NjMastTheme.colors
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(NjMastTheme.shapes.card)
            .background(if (open) colors.surface2 else colors.surface1),
    ) {
        val level = window.level?.let { stringResource(it.textRes()) } ?: stringResource(R.string.rules_schedule_custom)
        val sub = stringResource(R.string.rules_schedule_item_sub, daysText(window.days), level)
        val id = window.id
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .clickable(onClickLabel = stringResource(R.string.rules_schedule_edit)) {
                    if (id != null) actions.onEdit(id) else actions.onCancel()
                }
                .padding(start = HEAD_SIDE, end = HEAD_END, top = HEAD_VERTICAL, bottom = HEAD_VERTICAL),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(HEAD_GAP),
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = windowText(window.startMinute, window.endMinute),
                    style = NjMastTheme.type.mono.copy(fontSize = 17.sp, lineHeight = 24.sp, fontWeight = FontWeight.Medium),
                    color = colors.text1,
                )
                Text(text = sub, style = NjMastTheme.type.sub, color = colors.text3, modifier = Modifier.padding(top = 2.dp))
            }
            if (id != null) {
                NjSwitch(
                    checked = window.enabled,
                    onCheckedChange = { actions.onToggle(id, it) },
                    enabled = !saving,
                    contentDescription = windowText(window.startMinute, window.endMinute),
                )
            }
            NjSymbol(
                name = if (open) "expand_less" else "expand_more",
                contentDescription = null,
                color = colors.text3,
            )
        }
        if (open) WindowEditor(window, saving, actions)
    }
}

private val HEAD_SIDE = 16.dp
private val HEAD_END = 12.dp
private val HEAD_VERTICAL = 12.dp
private val HEAD_GAP = 12.dp
private val BODY_SIDE = 14.dp

@Composable
private fun WindowEditor(window: WindowModel, saving: Boolean, actions: ScheduleActions) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(start = BODY_SIDE, end = BODY_SIDE, bottom = BODY_SIDE),
        verticalArrangement = Arrangement.spacedBy(NjMastTheme.spacing.s),
    ) {
        FieldLabel(stringResource(R.string.rules_schedule_editor_days))
        DayToggles(window.days, actions.onDay)
        FieldLabel(stringResource(R.string.rules_schedule_editor_time))
        Row(horizontalArrangement = Arrangement.spacedBy(NjMastTheme.spacing.s)) {
            TimeField(
                label = stringResource(R.string.rules_schedule_editor_start),
                minute = window.startMinute,
                earlier = stringResource(R.string.rules_schedule_start_earlier),
                later = stringResource(R.string.rules_schedule_start_later),
                onShift = actions.onShiftStart,
                modifier = Modifier.weight(1f),
            )
            TimeField(
                label = stringResource(R.string.rules_schedule_editor_end),
                minute = window.endMinute,
                earlier = stringResource(R.string.rules_schedule_stop_earlier),
                later = stringResource(R.string.rules_schedule_stop_later),
                onShift = actions.onShiftEnd,
                modifier = Modifier.weight(1f),
            )
        }
        if (window.endMinute < window.startMinute) {
            Text(
                text = stringResource(R.string.rules_schedule_editor_next_day),
                style = NjMastTheme.type.sub,
                color = NjMastTheme.colors.text3,
            )
        }
        FieldLabel(stringResource(R.string.rules_schedule_editor_level))
        NjSegmented(
            segments = SCHEDULE_LEVELS.map { NjSegment(stringResource(it.textRes())) },
            selectedIndex = SCHEDULE_LEVELS.indexOf(window.level),
            onSelect = { index -> SCHEDULE_LEVELS.getOrNull(index)?.let(actions.onLevel) },
        )
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(top = NjMastTheme.spacing.xs),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            if (window.id != null) {
                NjButton(
                    text = stringResource(R.string.rules_schedule_delete),
                    onClick = { if (!saving) actions.onDelete() },
                    style = NjButtonStyle.Text,
                    compact = true,
                )
            } else {
                NjButton(
                    text = stringResource(R.string.rules_schedule_cancel),
                    onClick = actions.onCancel,
                    style = NjButtonStyle.Secondary,
                    compact = true,
                )
            }
            NjButton(
                text = stringResource(R.string.rules_schedule_save),
                onClick = { if (!saving) actions.onSave() },
                compact = true,
                enabled = !saving,
            )
        }
    }
}

/** Seven round day toggles, Monday first, with the narrow day name ("M", "T", "W"...). */
@Composable
private fun DayToggles(selected: Set<DayOfWeek>, onDay: (DayOfWeek) -> Unit) {
    val colors = NjMastTheme.colors
    val locale = LocalConfiguration.current.locales[0]
    Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
        DayOfWeek.entries.forEach { day ->
            val on = day in selected
            val full = day.getDisplayName(TextStyle.FULL, locale)
            Box(
                modifier = Modifier
                    .size(DAY_SIZE)
                    .clip(NjMastTheme.shapes.pill)
                    .background(if (on) colors.primaryContainer else colors.surface3)
                    .toggleable(value = on, role = Role.Checkbox, onValueChange = { onDay(day) }),
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    text = day.getDisplayName(TextStyle.NARROW, locale),
                    style = NjMastTheme.type.chip,
                    color = if (on) colors.primary else colors.text3,
                )
            }
        }
    }
}

private val DAY_SIZE = 36.dp

/** A time field: its label, the time as HH:mm, and two round buttons that move it by 30 minutes. */
@Composable
private fun TimeField(
    label: String,
    minute: Int,
    earlier: String,
    later: String,
    onShift: (Int) -> Unit,
    modifier: Modifier = Modifier,
) {
    val colors = NjMastTheme.colors
    Column(
        modifier = modifier
            .clip(NjMastTheme.shapes.field)
            .background(colors.surface3)
            .padding(start = 12.dp, end = 4.dp, top = 8.dp, bottom = 2.dp),
    ) {
        Text(text = label, style = NjMastTheme.type.sub, color = colors.text3)
        Text(
            text = clockText(minute),
            style = NjMastTheme.type.mono.copy(fontSize = 17.sp, lineHeight = 24.sp),
            color = colors.text1,
        )
        Row {
            NjIconButton(icon = "remove", contentDescription = earlier, onClick = { onShift(-SCHEDULE_STEP_MINUTES) })
            NjIconButton(icon = "add", contentDescription = later, onClick = { onShift(SCHEDULE_STEP_MINUTES) })
        }
    }
}

@Composable
private fun AddWindow(onAdd: () -> Unit) {
    NjButton(
        text = stringResource(R.string.rules_schedule_add),
        onClick = onAdd,
        style = NjButtonStyle.Tonal,
        icon = "add",
        modifier = Modifier.fillMaxWidth(),
    )
}

@Composable
private fun daysText(days: Set<DayOfWeek>): String {
    val locale = LocalConfiguration.current.locales[0]
    return if (days.size == DayOfWeek.entries.size) {
        stringResource(R.string.rules_schedule_every_day)
    } else {
        days.sorted().joinToString(", ") { it.getDisplayName(TextStyle.SHORT, locale) }
    }
}

private fun Level.textRes(): Int = when (this) {
    Level.WATCH -> R.string.rules_schedule_level_watch
    Level.GUARD -> R.string.rules_schedule_level_guard
    Level.LOCKDOWN -> R.string.rules_schedule_level_lockdown
}

private fun ScheduleNotice.textRes(): Int = when (this) {
    ScheduleNotice.NOT_AVAILABLE_YET -> R.string.rules_schedule_not_available
    ScheduleNotice.SAVED -> R.string.rules_schedule_saved
    ScheduleNotice.DELETED -> R.string.rules_schedule_deleted
    ScheduleNotice.NO_DAYS -> R.string.rules_schedule_no_days
    ScheduleNotice.SAME_TIME -> R.string.rules_schedule_same_time
    ScheduleNotice.FULL -> R.string.rules_schedule_full
    ScheduleNotice.FAILED -> R.string.rules_schedule_failed
}

@Composable
private fun FieldLabel(text: String) {
    Text(
        text = text,
        style = NjMastTheme.type.eyebrow,
        color = NjMastTheme.colors.text3,
        modifier = Modifier.padding(top = NjMastTheme.spacing.xs),
    )
}

@Composable
private fun Note(text: String) {
    Text(
        text = text,
        style = NjMastTheme.type.sub,
        color = NjMastTheme.colors.text3,
        modifier = Modifier.padding(horizontal = NjMastTheme.spacing.xs),
    )
}
