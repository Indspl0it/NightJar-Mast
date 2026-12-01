package dev.nightjar.mast.policy.triggers.schedule

import dev.nightjar.mast.core.api.feature.FeatureDescriptor
import dev.nightjar.mast.core.api.feature.FeatureDescriptorSource
import dev.nightjar.mast.core.api.feature.PresetValue
import dev.nightjar.mast.core.api.model.policy.Level
import dev.nightjar.mast.core.api.security.NjLog
import dev.nightjar.mast.core.api.trigger.PolicyOverlay
import dev.nightjar.mast.core.api.trigger.Trigger
import dev.nightjar.mast.core.api.trigger.TriggerKind
import dev.nightjar.mast.core.api.trigger.TriggerState
import dev.nightjar.mast.dal.api.plugin.CORE_API_LEVEL
import dev.nightjar.mast.dal.api.plugin.PluginMeta
import dev.nightjar.mast.policy.merge.PolicyClock
import dev.nightjar.mast.policy.triggers.core.OverlayValues
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import java.time.ZoneId
import javax.inject.Inject

/** The schedules that the user set. The app binds it to the schedule store. */
interface ScheduleSource {
    /** The current schedules. It emits again after each change. */
    val schedules: Flow<List<Schedule>>
}

/**
 * Exact alarms for the window times. The app binds it to an exact alarm that also wakes the phone
 * from idle, so a window opens and closes on time while the phone sleeps.
 */
interface ScheduleAlarms {
    /** Sets the one alarm to [wallMs], wall-clock milliseconds, or removes it when null. */
    fun set(wallMs: Long?)

    /** Emits when the alarm fires, and when the time, the date or the time zone changes. */
    val wakeups: Flow<Unit>
}

/** The time zone of the phone. It can change while the app runs. */
fun interface ZoneSource {
    fun zone(): ZoneId
}

/**
 * The schedule trigger: it applies the target of each weekly schedule while its window is open.
 *
 * One trigger serves all schedules. When windows overlap, the overlay holds the stricter value of
 * each feature, and for values that cannot be compared the value of the window that opened last.
 * The overlay ends at the first close of an open window; the trigger then sends the next state.
 *
 * The state is computed from the current time only, so a window that passed while the phone was off
 * is never applied later. The trigger asks [alarms] for an exact alarm at the next window time and
 * computes the state again only when that alarm fires, when the time, the date or the time zone
 * changes, or when the schedules change. It runs no timer or poll of its own.
 */
class ScheduleTrigger @Inject constructor(
    private val source: ScheduleSource,
    private val descriptors: FeatureDescriptorSource,
    private val clock: PolicyClock,
    private val zones: ZoneSource,
    private val alarms: ScheduleAlarms,
) : Trigger {
    override val meta: PluginMeta = PluginMeta(
        id = ID,
        version = 1,
        apiLevels = CORE_API_LEVEL..CORE_API_LEVEL,
        requires = emptySet(),
        provides = emptySet(),
    )

    override val kind: TriggerKind = TriggerKind.SCHEDULE

    // The descriptors do not change while the app runs: loaded once, on first need.
    @Volatile
    private var levelValues: Map<Level, Map<String, PresetValue>>? = null

    override fun states(): Flow<TriggerState> = channelFlow {
        val wake = Channel<Unit>(Channel.CONFLATED)
        val latest = MutableStateFlow<List<Schedule>?>(null)
        launch {
            source.schedules.collect {
                latest.value = valid(it)
                wake.trySend(Unit)
            }
        }
        launch { alarms.wakeups.collect { wake.trySend(Unit) } }
        var last: TriggerState? = null
        try {
            latest.filterNotNull().first()
            while (true) {
                val now = clock.wallMs()
                val plan = ScheduleWindows.plan(latest.value.orEmpty(), now, zone())
                val state = stateOf(plan)
                if (state != last) {
                    send(state)
                    last = state
                }
                // The alarm is set again after every wake-up, also with the same time: an alarm that
                // fired a little early (a window, not an exact time) must not leave the next change
                // without an alarm, because no timer backs it up.
                alarms.set(plan.nextChangeMs)
                // No timer of its own: the exact alarm, a change of the time, the date or the zone,
                // and a change of the schedules are the only events that can change the state.
                wake.receive()
            }
        } finally {
            alarms.set(null)
        }
    }

    private fun zone(): ZoneId = try {
        zones.zone()
    } catch (e: CancellationException) {
        throw e
    } catch (@Suppress("TooGenericExceptionCaught") e: Exception) {
        NjLog.w(TAG, "The time zone cannot be read. UTC is used.", e)
        ZoneId.of("UTC")
    }

    private suspend fun stateOf(plan: SchedulePlan): TriggerState {
        if (plan.active.isEmpty()) return TriggerState.inactive(REASON_IDLE)
        val merged = LinkedHashMap<String, PresetValue>()
        for ((schedule, _) in plan.active) {
            for ((key, value) in valuesOf(schedule.target)) {
                val before = merged[key]
                if (before == null || keepsNew(before, value)) merged[key] = value
            }
        }
        if (merged.isEmpty()) return TriggerState.inactive(REASON_NO_FEATURES)
        val until = plan.active.minOf { it.second.endMs }
        return TriggerState(
            active = true,
            overlay = PolicyOverlay(merged),
            reasonKey = REASON_ACTIVE,
            untilWallMs = until,
        )
    }

    /**
     * True when [new] replaces [before]: it is stricter, or the two cannot be compared (the window
     * that opened later wins, and [new] comes from it).
     */
    private fun keepsNew(before: PresetValue, new: PresetValue): Boolean {
        val a = OverlayValues.featureValue(new) ?: return false
        val b = OverlayValues.featureValue(before) ?: return true
        val order = OverlayValues.compareStrictness(a, b) ?: return true
        return order > 0
    }

    private suspend fun valuesOf(target: ScheduleTarget): Map<String, PresetValue> = when (target) {
        is ScheduleTarget.ToValues -> target.values
        is ScheduleTarget.ToLevel -> levels()[target.level].orEmpty()
    }

    private suspend fun levels(): Map<Level, Map<String, PresetValue>> {
        levelValues?.let { return it }
        val loaded = try {
            descriptors.descriptors()
        } catch (e: CancellationException) {
            throw e
        } catch (@Suppress("TooGenericExceptionCaught") e: Exception) {
            // Not cached: the next event (alarm, time change or schedule change) tries again.
            NjLog.w(TAG, "The feature descriptors cannot be read. Level schedules wait.", e)
            return emptyMap()
        }
        val values = Level.entries.associateWith { level -> valuesAt(loaded, level) }
        levelValues = values
        return values
    }

    private fun valuesAt(list: List<FeatureDescriptor>, level: Level): Map<String, PresetValue> {
        val out = LinkedHashMap<String, PresetValue>()
        for (descriptor in list) {
            if (!Schedule.FEATURE_KEY.matches(descriptor.id) || descriptor.id in out) continue
            out[descriptor.id] = when (level) {
                Level.WATCH -> descriptor.presets.watch
                Level.GUARD -> descriptor.presets.guard
                Level.LOCKDOWN -> descriptor.presets.lockdown
            }
        }
        return out
    }

    /** At most [Schedule.MAX_SCHEDULES] schedules with distinct IDs. A repeated ID keeps the first. */
    private fun valid(list: List<Schedule>): List<Schedule> {
        val distinct = list.distinctBy { it.id }
        if (distinct.size != list.size) NjLog.w(TAG, "Schedules with a repeated ID are ignored.")
        if (distinct.size > Schedule.MAX_SCHEDULES) {
            NjLog.w(TAG, "Only the first ${Schedule.MAX_SCHEDULES} schedules apply.")
        }
        return distinct.take(Schedule.MAX_SCHEDULES)
    }

    companion object {
        /** The trigger ID. */
        const val ID: String = "schedule"

        const val REASON_ACTIVE: String = "policy_schedule_reason_active"
        const val REASON_IDLE: String = "policy_schedule_reason_idle"
        const val REASON_NO_FEATURES: String = "policy_schedule_reason_no_features"

        private const val TAG = "ScheduleTrigger"
    }
}
