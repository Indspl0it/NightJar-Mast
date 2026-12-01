package dev.nightjar.mast.ui.protect.rules.schedule

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dagger.BindsOptionalOf
import dagger.Module
import dagger.hilt.InstallIn
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.components.SingletonComponent
import dev.nightjar.mast.core.api.model.policy.Level
import dev.nightjar.mast.core.api.read.ProtectionState
import dev.nightjar.mast.core.api.read.ProtectionStateReader
import dev.nightjar.mast.core.api.security.NjLog
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.onStart
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import java.time.Clock
import java.time.DayOfWeek
import java.time.LocalDateTime
import java.util.Optional
import javax.inject.Inject

/** A one-line notice on the schedule rules screen. */
enum class ScheduleNotice {
    /** No schedule store is bound. Nothing changed. */
    NOT_AVAILABLE_YET,

    /** The schedule is saved. */
    SAVED,

    /** The schedule is deleted. */
    DELETED,

    /** The editor has no day selected. Nothing is saved. */
    NO_DAYS,

    /** The start and the end are the same time. Nothing is saved. */
    SAME_TIME,

    /** The list of schedules is full. Nothing is saved. */
    FULL,

    /** The change could not be saved, or the schedule is gone. Nothing changed. */
    FAILED,
}

/**
 * One saved schedule in the list.
 *
 * @property number The schedule number for the screen, from 1, in stored order.
 * @property level The level of the schedule, or null for a set of shield values.
 */
data class ScheduleRow(
    val id: String,
    val number: Int,
    val days: Set<DayOfWeek>,
    val startMinute: Int,
    val endMinute: Int,
    val level: Level?,
    val enabled: Boolean,
)

/**
 * The open schedule editor.
 *
 * @property id The schedule that is changed, or null for a new schedule.
 * @property number The schedule number, or null for a new schedule.
 * @property level The selected level, or null to keep the shield values of an existing schedule.
 */
data class ScheduleEditor(
    val id: String?,
    val number: Int?,
    val days: Set<DayOfWeek>,
    val startMinute: Int,
    val endMinute: Int,
    val level: Level?,
    val enabled: Boolean,
)

/**
 * The schedule rules screen state.
 *
 * @property schedules The saved schedules, or null when no schedule store is bound.
 * @property editor The open editor, or null. The open editor is the expanded window on the screen.
 * @property saving True while a schedule change is written.
 * @property defaultLevel The level of the user where no window applies, or null when it cannot be
 *   read. The chart then draws Detect as a neutral base and the screen says "Default not visible".
 * @property today The weekday of the now marker, at the time of the last state.
 * @property nowMinute The minute of the day of the now marker, at the time of the last state. It
 *   moves with the next state, not on a timer.
 */
data class ScheduleRulesUiState(
    val schedules: List<ScheduleRow>? = null,
    val editor: ScheduleEditor? = null,
    val saving: Boolean = false,
    val notice: ScheduleNotice? = null,
    val defaultLevel: Level? = null,
    val today: DayOfWeek = DayOfWeek.MONDAY,
    val nowMinute: Int = 0,
)

/** The levels that a schedule can apply, in screen order. */
val SCHEDULE_LEVELS: List<Level> = listOf(Level.WATCH, Level.GUARD, Level.LOCKDOWN)

/** How far one "Earlier" or "Later" tap moves a time, in minutes. */
const val SCHEDULE_STEP_MINUTES: Int = 30

/** The minutes in one day. */
const val MINUTES_PER_DAY: Int = 24 * 60

internal const val MINUTES_PER_HOUR = 60

private const val TAG = "ScheduleRules"

/** The editor of a new schedule: Monday to Friday, 22:00 to 07:00, Lockdown. */
val NEW_SCHEDULE: ScheduleEditor = ScheduleEditor(
    id = null,
    number = null,
    days = setOf(DayOfWeek.MONDAY, DayOfWeek.TUESDAY, DayOfWeek.WEDNESDAY, DayOfWeek.THURSDAY, DayOfWeek.FRIDAY),
    startMinute = 22 * 60,
    endMinute = 7 * 60,
    level = Level.LOCKDOWN,
    enabled = true,
)

/** [minute] moved by [delta] minutes, on the 24-hour clock. */
fun shiftMinute(minute: Int, delta: Int): Int = Math.floorMod(minute + delta, MINUTES_PER_DAY)

/** The list rows of [rules], numbered from 1 in stored order. */
fun scheduleRows(rules: List<ScheduleRule>): List<ScheduleRow> = rules.mapIndexed { index, rule ->
    ScheduleRow(rule.id, index + 1, rule.days, rule.startMinute, rule.endMinute, rule.level, rule.enabled)
}

/**
 * The schedule rules model. It reads and writes the schedules of the schedule trigger and reads the
 * level of the user for the chart.
 *
 * - "Add window" opens the editor for a new window. "Save" stores it. A tap on a saved window opens
 *   the editor to change its days, times or level, or to remove it. A second tap closes it. The
 *   schedule trigger reads the same store, so a change applies at once.
 * - The switch of a window turns it on or off at once, without the editor.
 * - Without a schedule store every change says that it is not available yet.
 *
 * @param protection Reads the level of the user, the default level of the chart. Null when not bound.
 * @param clock The clock for the now marker of the chart. Tests pass a fixed clock.
 */
@HiltViewModel
class ScheduleRulesViewModel internal constructor(
    private val port: ScheduleRulesPort?,
    protection: ProtectionStateReader? = null,
    private val clock: Clock = Clock.systemDefaultZone(),
) : ViewModel() {
    @Inject
    internal constructor(
        port: Optional<ScheduleRulesPort>,
        protection: Optional<ProtectionStateReader>,
    ) : this(port.orElse(null), protection.orElse(null), Clock.systemDefaultZone())

    private val local = MutableStateFlow(LocalState())

    private val rules: Flow<List<ScheduleRule>?> = port?.schedules
        ?.map<List<ScheduleRule>, List<ScheduleRule>?> { it }
        ?.onStart { emit(null) }
        ?.catch { error ->
            if (error is CancellationException) throw error
            NjLog.w(TAG, "schedules not readable", error)
            emit(null)
        }
        ?: flowOf(null)

    /** The level of the user: the device policy, else the first SIM policy. Null while unknown. */
    private val defaultLevel: Flow<Level?> = protection?.state()
        ?.map<ProtectionState, Level?> { state ->
            (state.policies.firstOrNull { it.sim.isDevice } ?: state.policies.minByOrNull { it.sim.index })?.level
        }
        ?.onStart { emit(null) }
        ?.catch { error ->
            if (error is CancellationException) throw error
            NjLog.w(TAG, "protection level not readable", error)
            emit(null)
        }
        ?: flowOf(null)

    /** The single screen state. */
    val uiState: StateFlow<ScheduleRulesUiState> = combine(rules, defaultLevel, local) { rules, level, local ->
        val now = LocalDateTime.now(clock)
        ScheduleRulesUiState(
            schedules = rules?.let(::scheduleRows) ?: if (port != null) emptyList() else null,
            editor = local.editor,
            saving = local.saving,
            notice = local.notice,
            defaultLevel = level,
            today = now.dayOfWeek,
            nowMinute = now.hour * MINUTES_PER_HOUR + now.minute,
        )
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(STOP_TIMEOUT_MS), ScheduleRulesUiState())

    /** "Add window": opens the editor for a new window, at the end of the list. */
    fun onAdd() {
        if (port == null) {
            local.update { it.copy(notice = ScheduleNotice.NOT_AVAILABLE_YET) }
            return
        }
        local.update { if (it.saving) it else it.copy(editor = NEW_SCHEDULE) }
    }

    /** The user tapped a saved window: opens its editor. A tap on the open window closes it. */
    fun onEdit(id: String) {
        val row = uiState.value.schedules?.firstOrNull { it.id == id } ?: return
        local.update {
            when {
                it.saving -> it
                it.editor?.id == id -> it.copy(editor = null)
                else -> it.copy(
                    editor = ScheduleEditor(
                        row.id, row.number, row.days, row.startMinute, row.endMinute, row.level, row.enabled,
                    ),
                )
            }
        }
    }

    /**
     * The user moved the switch of a saved window: stores the new state at once. The days, times and
     * level in the store stay as they are. When the window is open in the editor, the switch of the
     * editor follows, so "Save" does not undo the change. A failed write gives the failed notice.
     */
    fun onToggleEnabled(id: String, enabled: Boolean) {
        val store = port ?: return onAdd()
        val row = uiState.value.schedules?.firstOrNull { it.id == id } ?: return
        if (local.value.saving || row.enabled == enabled) return
        local.update { it.copy(saving = true) }
        viewModelScope.launch {
            val rule = ScheduleRule(row.id, row.days, row.startMinute, row.endMinute, row.level, enabled)
            val notice = write { if (store.update(rule)) ScheduleNotice.SAVED else ScheduleNotice.FAILED }
            local.update { state ->
                val editor = state.editor
                val followed = if (notice == ScheduleNotice.SAVED && editor?.id == id) editor.copy(enabled = enabled) else editor
                state.copy(saving = false, notice = notice, editor = followed)
            }
        }
    }

    /** The user tapped a day in the editor: adds it or removes it. */
    fun onDay(day: DayOfWeek) {
        edit { editor -> editor.copy(days = if (day in editor.days) editor.days - day else editor.days + day) }
    }

    /** "Earlier" or "Later" for the start: moves it by [delta] minutes. */
    fun onShiftStart(delta: Int) {
        edit { editor -> editor.copy(startMinute = shiftMinute(editor.startMinute, delta)) }
    }

    /** "Earlier" or "Later" for the end: moves it by [delta] minutes. */
    fun onShiftEnd(delta: Int) {
        edit { editor -> editor.copy(endMinute = shiftMinute(editor.endMinute, delta)) }
    }

    /** The user selected a level in the editor. */
    fun onLevel(level: Level) {
        edit { editor -> editor.copy(level = level) }
    }

    /** The user closed the editor without a change. Ignored while a change is written. */
    fun onCancel() {
        local.update { if (it.saving) it else it.copy(editor = null) }
    }

    /** "Save": stores the new schedule or the change. The editor closes when the change is stored. */
    fun onSave() {
        val store = port ?: return onAdd()
        val editor = local.value.editor ?: return
        if (local.value.saving) return
        when {
            editor.days.isEmpty() -> return local.update { it.copy(notice = ScheduleNotice.NO_DAYS) }
            editor.startMinute == editor.endMinute -> return local.update { it.copy(notice = ScheduleNotice.SAME_TIME) }
        }
        local.update { it.copy(saving = true) }
        viewModelScope.launch {
            val notice = write {
                if (editor.id == null) {
                    val level = editor.level ?: Level.LOCKDOWN
                    val id = store.add(editor.days, editor.startMinute, editor.endMinute, level)
                    if (id != null) ScheduleNotice.SAVED else ScheduleNotice.FULL
                } else {
                    val rule = ScheduleRule(
                        editor.id, editor.days, editor.startMinute, editor.endMinute, editor.level, editor.enabled,
                    )
                    if (store.update(rule)) ScheduleNotice.SAVED else ScheduleNotice.FAILED
                }
            }
            finish(notice)
        }
    }

    /** "Delete" in the editor of a saved schedule. */
    fun onDelete() {
        val store = port ?: return onAdd()
        val id = local.value.editor?.id ?: return
        if (local.value.saving) return
        local.update { it.copy(saving = true) }
        viewModelScope.launch {
            finish(write { if (store.remove(id)) ScheduleNotice.DELETED else ScheduleNotice.FAILED })
        }
    }

    /** The screen showed the notice. */
    fun onNoticeShown() {
        local.update { it.copy(notice = null) }
    }

    private fun edit(change: (ScheduleEditor) -> ScheduleEditor) {
        local.update { state ->
            val editor = state.editor
            if (editor == null || state.saving) state else state.copy(editor = change(editor))
        }
    }

    private fun finish(notice: ScheduleNotice) {
        val done = notice == ScheduleNotice.SAVED || notice == ScheduleNotice.DELETED
        local.update { it.copy(saving = false, notice = notice, editor = if (done) null else it.editor) }
    }

    private suspend fun write(change: suspend () -> ScheduleNotice): ScheduleNotice = try {
        change()
    } catch (error: CancellationException) {
        throw error
    } catch (error: Exception) {
        NjLog.w(TAG, "schedule change not stored", error)
        ScheduleNotice.FAILED
    }

    private data class LocalState(
        val editor: ScheduleEditor? = null,
        val saving: Boolean = false,
        val notice: ScheduleNotice? = null,
    )

    private companion object {
        const val STOP_TIMEOUT_MS = 5_000L
    }
}

/** Declares the schedule store, so that the screen works while none is bound. */
@Module
@InstallIn(SingletonComponent::class)
internal abstract class ScheduleRulesModule {
    @BindsOptionalOf
    abstract fun scheduleRulesPort(): ScheduleRulesPort
}
