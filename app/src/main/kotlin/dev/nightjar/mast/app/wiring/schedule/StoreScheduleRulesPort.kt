package dev.nightjar.mast.app.wiring.schedule

import dev.nightjar.mast.core.api.model.policy.Level
import dev.nightjar.mast.policy.triggers.schedule.FileScheduleStore
import dev.nightjar.mast.policy.triggers.schedule.Schedule
import dev.nightjar.mast.policy.triggers.schedule.ScheduleTarget
import dev.nightjar.mast.ui.protect.rules.schedule.ScheduleRule
import dev.nightjar.mast.ui.protect.rules.schedule.ScheduleRulesPort
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.time.DayOfWeek
import java.time.LocalTime

/**
 * The schedule rules screen over the schedule store of the schedule trigger. The trigger reads the
 * same store, so a saved, changed or deleted schedule applies at once.
 *
 * - A new schedule gets the first free ID `schedule-<n>` and a level target.
 * - A schedule with a set of shield values keeps the set unless the screen gives a level.
 */
class StoreScheduleRulesPort(private val store: FileScheduleStore) : ScheduleRulesPort {

    private val mutex = Mutex()

    override val schedules: Flow<List<ScheduleRule>> = store.schedules.map { list -> list.map(::toRule) }

    override suspend fun add(days: Set<DayOfWeek>, startMinute: Int, endMinute: Int, level: Level): String? =
        mutex.withLock {
            val ids = store.schedules.first().map { it.id }.toSet()
            val id = (1..Schedule.MAX_SCHEDULES).map { "$ID_PREFIX$it" }.firstOrNull { it !in ids }
                ?: return@withLock null
            val schedule = Schedule(
                id = id,
                days = days,
                start = timeOf(startMinute),
                end = timeOf(endMinute),
                target = ScheduleTarget.ToLevel(level),
                enabled = true,
            )
            if (store.put(schedule)) id else null
        }

    override suspend fun update(rule: ScheduleRule): Boolean = mutex.withLock {
        val old = store.schedules.first().firstOrNull { it.id == rule.id } ?: return@withLock false
        val target = rule.level?.let { ScheduleTarget.ToLevel(it) } ?: old.target
        store.put(
            old.copy(
                days = rule.days,
                start = timeOf(rule.startMinute),
                end = timeOf(rule.endMinute),
                target = target,
                enabled = rule.enabled,
            ),
        )
    }

    override suspend fun remove(id: String): Boolean = mutex.withLock { store.remove(id) }

    private companion object {
        const val ID_PREFIX: String = "schedule-"
        const val MINUTES_PER_HOUR: Int = 60
        const val MINUTES_PER_DAY: Int = 24 * MINUTES_PER_HOUR

        /** The time of [minute]. A minute off the clock throws [IllegalArgumentException]. */
        fun timeOf(minute: Int): LocalTime {
            require(minute in 0 until MINUTES_PER_DAY) { "A time is 0 to 1439 minutes after midnight." }
            return LocalTime.of(minute / MINUTES_PER_HOUR, minute % MINUTES_PER_HOUR)
        }

        fun toRule(schedule: Schedule): ScheduleRule = ScheduleRule(
            id = schedule.id,
            days = schedule.days,
            startMinute = schedule.start.hour * MINUTES_PER_HOUR + schedule.start.minute,
            endMinute = schedule.end.hour * MINUTES_PER_HOUR + schedule.end.minute,
            level = (schedule.target as? ScheduleTarget.ToLevel)?.level,
            enabled = schedule.enabled,
        )
    }
}
