package dev.nightjar.mast.app.wiring.policy3

import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.app.wiring.policy2.ShieldTriggerMergeLayer
import dev.nightjar.mast.core.api.feature.FeatureDescriptor
import dev.nightjar.mast.core.api.feature.FeatureDescriptorSource
import dev.nightjar.mast.core.api.feature.PresetValue
import dev.nightjar.mast.core.api.model.policy.Level
import dev.nightjar.mast.core.api.trigger.Trigger
import dev.nightjar.mast.dal.api.capability.InstallLevel
import dev.nightjar.mast.dal.api.plugin.SimSlot
import dev.nightjar.mast.policy.merge.PolicyMergeInputsSource
import dev.nightjar.mast.policy.merge.MergeInputs
import dev.nightjar.mast.policy.merge.PolicyClock
import dev.nightjar.mast.policy.merge.PolicyStateRepository
import dev.nightjar.mast.policy.model.FeatureValue
import dev.nightjar.mast.policy.model.Preset
import dev.nightjar.mast.policy.model.PresetEntry
import dev.nightjar.mast.policy.model.PresetSet
import dev.nightjar.mast.policy.shields.OverrideMap
import dev.nightjar.mast.policy.shields.OverridePersistence
import dev.nightjar.mast.policy.shields.ShieldOverrideStore
import dev.nightjar.mast.policy.triggers.core.OverlayStore
import dev.nightjar.mast.policy.triggers.core.StoredOverlay
import dev.nightjar.mast.policy.triggers.core.TriggerRuntime
import dev.nightjar.mast.policy.triggers.place.Place
import dev.nightjar.mast.policy.triggers.place.PlaceProximitySource
import dev.nightjar.mast.policy.triggers.place.PlaceSource
import dev.nightjar.mast.policy.triggers.place.PlaceTarget
import dev.nightjar.mast.policy.triggers.place.PlaceTransition
import dev.nightjar.mast.policy.triggers.place.PlaceTrigger
import dev.nightjar.mast.policy.triggers.schedule.Schedule
import dev.nightjar.mast.policy.triggers.schedule.ScheduleAlarms
import dev.nightjar.mast.policy.triggers.schedule.ScheduleSource
import dev.nightjar.mast.policy.triggers.schedule.ScheduleTarget
import dev.nightjar.mast.policy.triggers.schedule.ScheduleTrigger
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Test
import java.time.DayOfWeek
import java.time.LocalTime
import java.time.ZoneOffset

@OptIn(ExperimentalCoroutinesApi::class)
class DesiredStateRefresherTest {
    private val sim0 = SimSlot(0)
    private val key = "block_2g"

    private fun entry(value: FeatureValue) =
        PresetEntry(key = key, value = value, capabilities = emptySet(), minInstallLevel = InstallLevel.L1)

    private val presets = PresetSet(
        watch = Preset(Level.WATCH, listOf(entry(FeatureValue.Off))),
        guard = Preset(Level.GUARD, listOf(entry(FeatureValue.Off))),
        lockdown = Preset(Level.LOCKDOWN, listOf(entry(FeatureValue.On))),
    )

    private val noDescriptors = object : FeatureDescriptorSource {
        override suspend fun descriptors(): List<FeatureDescriptor> = emptyList()
    }

    private class MemoryOverlays : OverlayStore {
        var records: List<StoredOverlay> = emptyList()

        override suspend fun load(): List<StoredOverlay> = records

        override suspend fun save(overlays: List<StoredOverlay>) {
            records = overlays
        }
    }

    private class MemoryOverrides : OverridePersistence {
        override suspend fun load(): OverrideMap = emptyMap()

        override suspend fun save(overrides: OverrideMap) = Unit
    }

    private class Rig(
        val refresher: DesiredStateRefresher,
        val store: MemoryPolicyStore,
        val bus: MemoryBus,
    ) {
        fun value(feature: String): String? = store.entries.singleOrNull { it.featureId == feature }?.value
    }

    /** The refresher over the real merge, the shield and trigger layer and [triggers]. */
    private fun TestScope.rig(
        clock: PolicyClock,
        triggers: Set<Trigger> = emptySet(),
        holds: Map<String, String> = emptyMap(),
    ): Rig {
        val runtime = TriggerRuntime(triggers, clock, MemoryOverlays())
        runtime.start(backgroundScope)
        val base = PolicyMergeInputsSource {
            listOf(
                MergeInputs(
                    sim = sim0,
                    level = Level.GUARD,
                    installLevels = setOf(InstallLevel.L1),
                    nowMs = clock.wallMs(),
                ),
            )
        }
        val layered = ShieldTriggerMergeLayer(ShieldOverrideStore(MemoryOverrides()), runtime::overlaysAt).over(base)
        val store = MemoryPolicyStore()
        val bus = MemoryBus()
        val refresher = DesiredStateRefresher(
            presets = { presets },
            inputs = layered,
            repository = PolicyStateRepository(store, bus, clock),
            holds = { holds },
        )
        runCurrent()
        return Rig(refresher, store, bus)
    }

    @Test
    fun `a schedule window changes the merged desired state and its end restores it`() = runTest {
        val clock = testClock()
        val schedules = object : ScheduleSource {
            override val schedules = MutableStateFlow(
                listOf(
                    Schedule(
                        "work",
                        DayOfWeek.entries.toSet(),
                        LocalTime.of(9, 0),
                        LocalTime.of(10, 0),
                        ScheduleTarget.ToValues(mapOf(key to PresetValue.On)),
                        true,
                    ),
                ),
            )
        }
        val wakes = MutableSharedFlow<Unit>(extraBufferCapacity = 1)
        val alarms = object : ScheduleAlarms {
            override fun set(wallMs: Long?) = Unit

            override val wakeups: Flow<Unit> = wakes
        }
        val trigger = ScheduleTrigger(schedules, noDescriptors, clock, { ZoneOffset.UTC }, alarms)
        val rig = rig(clock, setOf(trigger))

        rig.refresher.refresh()
        assertThat(rig.value(key)).isEqualTo("off")

        // 08:00 UTC now: the window opens at 09:00.
        // The exact alarm of the window start is the event; no timer runs in between.
        advanceTimeBy(HOUR_MS + MINUTE_MS)
        wakes.emit(Unit)
        runCurrent()
        rig.refresher.refresh()
        assertThat(rig.value(key)).isEqualTo("on")
        assertThat(rig.bus.published).isNotEmpty()

        advanceTimeBy(HOUR_MS)
        wakes.emit(Unit)
        runCurrent()
        rig.refresher.refresh()
        assertThat(rig.value(key)).isEqualTo("off")
    }

    @Test
    fun `entering a place changes the merged desired state`() = runTest {
        val clock = testClock()
        val transitions = MutableSharedFlow<PlaceTransition>(extraBufferCapacity = 8)
        val proximity = object : PlaceProximitySource {
            override fun transitions(places: List<Place>): Flow<PlaceTransition> = transitions
        }
        val places = object : PlaceSource {
            override val places = MutableStateFlow(
                listOf(Place("home", LAT, LON, target = PlaceTarget.ToValues(mapOf(key to PresetValue.On)))),
            )
        }
        val trigger = PlaceTrigger(places, proximity, { true }, noDescriptors, MemoryHealthRegistry())
        val rig = rig(clock, setOf(trigger))
        rig.refresher.refresh()
        assertThat(rig.value(key)).isEqualTo("off")

        transitions.tryEmit(PlaceTransition("home", entering = true))
        runCurrent()
        rig.refresher.refresh()

        assertThat(rig.value(key)).isEqualTo("on")
    }

    @Test
    fun `a drift hold goes into the merge as a safety hold`() = runTest {
        val rig = rig(testClock(), holds = mapOf(key to "drift_hold"))

        rig.refresher.refresh()

        assertThat(rig.value(key)).isEqualTo("unavailable:hold:drift_hold")
    }

    @Test
    fun `an unchanged desired state is not committed again`() = runTest {
        val rig = rig(testClock())
        rig.refresher.refresh()
        val events = rig.bus.published.size

        val result = rig.refresher.refresh()

        assertThat(result).isEqualTo(RefreshResult.Done(emptyList(), emptyMap()))
        assertThat(rig.bus.published).hasSize(events)
    }

    @Test
    fun `no presets commit nothing`() = runTest {
        val clock = testClock()
        val store = MemoryPolicyStore()
        val refresher = DesiredStateRefresher(
            presets = { null },
            inputs = { emptyList() },
            repository = PolicyStateRepository(store, MemoryBus(), clock),
            holds = { emptyMap() },
        )

        assertThat(refresher.refresh()).isEqualTo(RefreshResult.NoPresets)
        assertThat(store.entries).isEmpty()
    }

    private companion object {
        const val MINUTE_MS: Long = 60_000L
        const val HOUR_MS: Long = 60 * MINUTE_MS

        /** A synthetic position, not a real place. */
        const val LAT: Double = 10.0
        const val LON: Double = 20.0
    }
}
