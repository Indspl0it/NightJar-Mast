package dev.nightjar.mast.policy.triggers.schedule

import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.core.api.feature.Cost
import dev.nightjar.mast.core.api.feature.CostImpact
import dev.nightjar.mast.core.api.feature.FeatureCategory
import dev.nightjar.mast.core.api.feature.FeatureDescriptor
import dev.nightjar.mast.core.api.feature.FeatureDescriptorSource
import dev.nightjar.mast.core.api.feature.FeatureKind
import dev.nightjar.mast.core.api.feature.FeatureStatus
import dev.nightjar.mast.core.api.feature.PresetValue
import dev.nightjar.mast.core.api.feature.Presets
import dev.nightjar.mast.core.api.feature.Revert
import dev.nightjar.mast.core.api.feature.RevertType
import dev.nightjar.mast.core.api.feature.Shield
import dev.nightjar.mast.core.api.feature.ShieldGroup
import dev.nightjar.mast.core.api.feature.StringRef
import dev.nightjar.mast.core.api.model.policy.Level
import dev.nightjar.mast.core.api.trigger.TriggerKind
import dev.nightjar.mast.core.api.trigger.TriggerState
import dev.nightjar.mast.dal.api.capability.CapabilityId
import dev.nightjar.mast.dal.api.capability.CapabilityRequirement
import dev.nightjar.mast.dal.api.capability.InstallLevel
import dev.nightjar.mast.policy.merge.PolicyClock
import dev.nightjar.mast.policy.triggers.core.OverlayStore
import dev.nightjar.mast.policy.triggers.core.StoredOverlay
import dev.nightjar.mast.policy.triggers.core.TriggerRuntime
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Test
import java.io.IOException
import java.time.DayOfWeek
import java.time.LocalDateTime
import java.time.LocalTime
import java.time.ZoneId
import java.time.ZonedDateTime

@OptIn(ExperimentalCoroutinesApi::class)
class ScheduleTriggerTest {
    private val berlin = ZoneId.of("Europe/Berlin")
    private var zone: ZoneId = berlin
    private val weekdays = setOf(
        DayOfWeek.MONDAY,
        DayOfWeek.TUESDAY,
        DayOfWeek.WEDNESDAY,
        DayOfWeek.THURSDAY,
        DayOfWeek.FRIDAY,
    )

    private class Source(initial: List<Schedule>) : ScheduleSource {
        val list = MutableStateFlow(initial)
        override val schedules = list
    }

    /**
     * An exact alarm on the virtual clock: with a [scope] and a [clock] it fires at the time it was
     * set to, as the phone alarm does. Without them it fires only when a test emits on [fire].
     */
    private class Alarms(
        private val scope: CoroutineScope? = null,
        private val clock: PolicyClock? = null,
    ) : ScheduleAlarms {
        val requests = mutableListOf<Long?>()
        val fire = MutableSharedFlow<Unit>(extraBufferCapacity = 8)
        private var pending: Job? = null

        override fun set(wallMs: Long?) {
            requests += wallMs
            pending?.cancel()
            pending = null
            val runIn = scope ?: return
            val now = clock ?: return
            if (wallMs == null) return
            pending = runIn.launch {
                delay((wallMs - now.wallMs()).coerceAtLeast(0L))
                fire.emit(Unit)
            }
        }

        override val wakeups = fire
    }

    private class Descriptors(var fail: Boolean = false) : FeatureDescriptorSource {
        val list = listOf(
            descriptor("block_2g", Presets(PresetValue.Off, PresetValue.On, PresetValue.On)),
            descriptor(
                "unknown_towers",
                Presets(PresetValue.Suggest, PresetValue.Suggest, PresetValue.AutoOnLikelyAttack),
            ),
        )

        override suspend fun descriptors(): List<FeatureDescriptor> {
            if (fail) throw IOException("assets missing")
            return list
        }
    }

    private class MemoryStore(var records: List<StoredOverlay>) : OverlayStore {
        override suspend fun load(): List<StoredOverlay> = records

        override suspend fun save(overlays: List<StoredOverlay>) {
            records = overlays
        }
    }

    private fun ms(text: String, at: ZoneId = berlin): Long =
        ZonedDateTime.of(LocalDateTime.parse(text), at).toInstant().toEpochMilli()

    private fun TestScope.clock(baseMs: Long) = object : PolicyClock {
        override fun wallMs(): Long = baseMs + testScheduler.currentTime

        override fun elapsedNs(): Long = testScheduler.currentTime * 1_000_000
    }

    private fun night(target: ScheduleTarget = ScheduleTarget.ToLevel(Level.LOCKDOWN), enabled: Boolean = true) =
        Schedule("night", weekdays, LocalTime.of(22, 0), LocalTime.of(7, 0), target, enabled)

    private class Run(
        val trigger: ScheduleTrigger,
        val source: Source,
        val alarms: Alarms,
        val descriptors: Descriptors,
        val clock: PolicyClock,
        val states: MutableList<Pair<Long, TriggerState>>,
        val job: Job,
    )

    private fun TestScope.start(
        baseMs: Long,
        schedules: List<Schedule>,
        descriptors: Descriptors = Descriptors(),
    ): Run {
        val clock = clock(baseMs)
        val source = Source(schedules)
        val alarms = Alarms(backgroundScope, clock)
        val trigger = ScheduleTrigger(source, descriptors, clock, { zone }, alarms)
        val states = mutableListOf<Pair<Long, TriggerState>>()
        val job = backgroundScope.launch { trigger.states().collect { states += clock.wallMs() to it } }
        runCurrent()
        return Run(trigger, source, alarms, descriptors, clock, states, job)
    }

    @Test
    fun `a weekday night Lockdown opens at 22 00 and ends at 07 00`() = runTest {
        val run = start(ms("2026-03-23T21:58:00"), listOf(night()))
        assertThat(run.states.single().second).isEqualTo(TriggerState.inactive(ScheduleTrigger.REASON_IDLE))
        assertThat(run.alarms.requests.last()).isEqualTo(ms("2026-03-23T22:00:00"))

        advanceTimeBy(2 * 60_000L + 1)
        runCurrent()
        val (openedAt, open) = run.states.last()
        assertThat(open.active).isTrue()
        assertThat(openedAt).isEqualTo(ms("2026-03-23T22:00:00"))
        assertThat(open.reasonKey).isEqualTo(ScheduleTrigger.REASON_ACTIVE)
        assertThat(open.untilWallMs).isEqualTo(ms("2026-03-24T07:00:00"))
        assertThat(open.overlay?.values).containsExactly(
            "block_2g", PresetValue.On,
            "unknown_towers", PresetValue.AutoOnLikelyAttack,
        )
        assertThat(run.alarms.requests.last()).isEqualTo(ms("2026-03-24T07:00:00"))

        advanceTimeBy(9L * 3_600_000)
        runCurrent()
        val (closedAt, closed) = run.states.last()
        assertThat(closed.active).isFalse()
        assertThat(closedAt).isEqualTo(ms("2026-03-24T07:00:00"))
        assertThat(run.states).hasSize(3)
    }

    @Test
    fun `across the spring change the window ends at 07 00 local time`() = runTest {
        val saturday = Schedule(
            "weekend",
            setOf(DayOfWeek.SATURDAY),
            LocalTime.of(22, 0),
            LocalTime.of(7, 0),
            ScheduleTarget.ToLevel(Level.LOCKDOWN),
        )
        val run = start(ms("2026-03-28T21:59:00"), listOf(saturday))
        advanceTimeBy(10L * 3_600_000)
        runCurrent()
        val open = run.states.first { it.second.active }
        val closed = run.states.last()
        assertThat(open.first).isEqualTo(ms("2026-03-28T22:00:00"))
        assertThat(open.second.untilWallMs).isEqualTo(ms("2026-03-29T07:00:00"))
        assertThat(closed.second.active).isFalse()
        assertThat(closed.first).isEqualTo(ms("2026-03-29T07:00:00"))
        // The local night is one hour shorter.
        assertThat(closed.first - open.first).isEqualTo(8L * 3_600_000)
    }

    @Test
    fun `a window that passed while the phone was off is not applied after boot`() = runTest {
        val now = ms("2026-03-24T08:00:00")
        val clock = clock(now)
        val stored = StoredOverlay(
            triggerId = ScheduleTrigger.ID,
            kind = TriggerKind.SCHEDULE,
            reasonKey = ScheduleTrigger.REASON_ACTIVE,
            startMs = ms("2026-03-23T22:00:00"),
            untilMs = ms("2026-03-24T07:00:00"),
            values = mapOf("block_2g" to "on"),
        )
        val trigger = ScheduleTrigger(Source(listOf(night())), Descriptors(), clock, { zone }, Alarms())
        val runtime = TriggerRuntime(setOf(trigger), clock, MemoryStore(listOf(stored)))
        runtime.start(backgroundScope)
        runCurrent()
        assertThat(runtime.snapshot.value.active).isEmpty()
        assertThat(runtime.overlaysAt(now)).isEmpty()

        val states = mutableListOf<TriggerState>()
        backgroundScope.launch { trigger.states().collect { states += it } }
        runCurrent()
        assertThat(states).containsExactly(TriggerState.inactive(ScheduleTrigger.REASON_IDLE))
    }

    @Test
    fun `a boot inside a window applies it only until its end`() = runTest {
        val run = start(ms("2026-03-24T03:00:00"), listOf(night()))
        val state = run.states.single().second
        assertThat(state.active).isTrue()
        assertThat(state.untilWallMs).isEqualTo(ms("2026-03-24T07:00:00"))
    }

    @Test
    fun `overlapping windows keep the stricter value and the later one when values cannot be compared`() = runTest {
        val evening = Schedule(
            "evening",
            weekdays,
            LocalTime.of(21, 0),
            LocalTime.of(23, 0),
            ScheduleTarget.ToValues(mapOf("block_2g" to PresetValue.On, "unknown_towers" to PresetValue.Detect)),
        )
        val later = night(
            ScheduleTarget.ToValues(mapOf("block_2g" to PresetValue.Off, "unknown_towers" to PresetValue.DetectPrompt)),
        )
        val run = start(ms("2026-03-23T22:30:00"), listOf(later, evening))
        val state = run.states.single().second
        assertThat(state.overlay?.values).containsExactly(
            "block_2g", PresetValue.On,
            "unknown_towers", PresetValue.DetectPrompt,
        )
        assertThat(state.untilWallMs).isEqualTo(ms("2026-03-23T23:00:00"))
    }

    @Test
    fun `a disabled schedule never applies`() = runTest {
        val run = start(ms("2026-03-23T22:30:00"), listOf(night(enabled = false)))
        assertThat(run.states.single().second.active).isFalse()
    }

    @Test
    fun `a schedule change and a time zone change apply at once`() = runTest {
        val run = start(ms("2026-03-23T22:30:00"), emptyList())
        assertThat(run.states.last().second.active).isFalse()
        run.source.list.value = listOf(night())
        runCurrent()
        assertThat(run.states.last().second.active).isTrue()
        // 22:30 in Berlin is 21:30 in UTC: outside the window.
        zone = ZoneId.of("UTC")
        run.alarms.fire.emit(Unit)
        runCurrent()
        assertThat(run.states.last().second.active).isFalse()
    }

    @Test
    fun `a level schedule waits while the descriptors cannot be read`() = runTest {
        val descriptors = Descriptors(fail = true)
        val run = start(ms("2026-03-23T22:30:00"), listOf(night()), descriptors)
        assertThat(run.states.last().second).isEqualTo(TriggerState.inactive(ScheduleTrigger.REASON_NO_FEATURES))
        descriptors.fail = false
        // No timer asks again: the next event does (here the time changes).
        advanceTimeBy(3_600_000L)
        runCurrent()
        assertThat(run.states.last().second).isEqualTo(TriggerState.inactive(ScheduleTrigger.REASON_NO_FEATURES))
        run.alarms.fire.emit(Unit)
        runCurrent()
        assertThat(run.states.last().second.active).isTrue()
    }

    @Test
    fun `the alarm is removed when the trigger stops`() = runTest {
        val run = start(ms("2026-03-23T21:58:00"), listOf(night()))
        run.job.cancel()
        runCurrent()
        assertThat(run.alarms.requests.last()).isNull()
    }

    private companion object {
        private val RADIO = CapabilityId("ctl.radio.power")

        fun descriptor(id: String, presets: Presets) = FeatureDescriptor(
            id = id,
            kind = FeatureKind.ENFORCEMENT,
            category = FeatureCategory.NET_TYPE_CIPHER_POLICY,
            title = StringRef("@string/policy_test_title"),
            summary = StringRef("@string/policy_test_summary"),
            requires = CapabilityRequirement(all = setOf(RADIO)),
            minInstallLevel = InstallLevel.L1,
            status = FeatureStatus.PROVEN,
            perSim = true,
            cost = Cost(StringRef("@string/policy_test_cost"), CostImpact.COVERAGE_LOSS),
            revert = Revert(RevertType.AUTOMATIC, StringRef("@string/policy_test_revert")),
            presets = presets,
            shield = Shield(visible = true, group = ShieldGroup.COMMON, order = 0),
            actionIds = listOf("${id}_action"),
        )
    }
}
