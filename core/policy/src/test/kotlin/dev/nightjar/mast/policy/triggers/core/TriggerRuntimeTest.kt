package dev.nightjar.mast.policy.triggers.core

import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.core.api.fakes.plugin.FakeTrigger
import dev.nightjar.mast.core.api.fakes.plugin.pluginFakeMeta
import dev.nightjar.mast.core.api.feature.PresetValue
import dev.nightjar.mast.core.api.model.policy.Level
import dev.nightjar.mast.core.api.trigger.PolicyOverlay
import dev.nightjar.mast.core.api.trigger.Trigger
import dev.nightjar.mast.core.api.trigger.TriggerKind
import dev.nightjar.mast.core.api.trigger.TriggerState
import dev.nightjar.mast.dal.api.capability.AvailabilityStatus
import dev.nightjar.mast.dal.api.capability.InstallLevel
import dev.nightjar.mast.dal.api.plugin.PluginMeta
import dev.nightjar.mast.dal.api.plugin.SimSlot
import dev.nightjar.mast.policy.merge.MergeInputs
import dev.nightjar.mast.policy.merge.MergeLayer
import dev.nightjar.mast.policy.merge.PolicyClock
import dev.nightjar.mast.policy.merge.PolicyMerge
import dev.nightjar.mast.policy.merge.Resolution
import dev.nightjar.mast.policy.model.FeatureValue
import dev.nightjar.mast.policy.model.PresetCondition
import dev.nightjar.mast.policy.model.PresetParser
import dev.nightjar.mast.policy.model.PresetSet
import dev.nightjar.mast.policy.model.PresetSetResult
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Test
import java.io.File
import java.io.IOException
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.minutes

@OptIn(ExperimentalCoroutinesApi::class)
class TriggerRuntimeTest {

    private val presets: PresetSet = run {
        fun text(level: String) = File("src/main/assets/presets/$level.json").readText()
        (PresetParser.parseSet(text("watch"), text("guard"), text("lockdown")) as PresetSetResult.Ok).presets
    }

    private class MemoryStore(
        var records: List<StoredOverlay> = emptyList(),
        var fail: Boolean = false,
    ) : OverlayStore {
        var saves = 0

        override suspend fun load(): List<StoredOverlay> = records

        override suspend fun save(overlays: List<StoredOverlay>) {
            saves++
            if (fail) throw IOException("disk full")
            records = overlays
        }
    }

    private fun TestScope.clock() = object : PolicyClock {
        override fun wallMs(): Long = BASE_MS + testScheduler.currentTime

        override fun elapsedNs(): Long = testScheduler.currentTime * 1_000_000
    }

    private fun trigger(id: String, kind: TriggerKind = TriggerKind.SCHEDULE) =
        FakeTrigger(kind = kind, meta = pluginFakeMeta(id))

    private fun overlay(vararg values: Pair<String, PresetValue>) = PolicyOverlay(values.toMap())

    private fun TestScope.runtime(store: OverlayStore, vararg triggers: Trigger): TriggerRuntime {
        val runtime = TriggerRuntime(triggers.toSet(), clock(), store)
        runtime.start(backgroundScope)
        runCurrent()
        return runtime
    }

    private fun inputs(
        runtime: TriggerRuntime,
        nowMs: Long,
        overrides: Map<String, FeatureValue> = emptyMap(),
    ): MergeInputs {
        val capabilities = Level.entries.flatMap { level ->
            presets.forLevel(level).entries.flatMap { e ->
                e.capabilities + e.conditions.filterIsInstance<PresetCondition.Capability>().map { it.id }
            }
        }.toSet()
        return MergeInputs(
            sim = SimSlot(0),
            level = Level.WATCH,
            overrides = overrides,
            overlays = runtime.overlaysAt(nowMs),
            availability = capabilities.associateWith { AvailabilityStatus.AVAILABLE },
            installLevels = InstallLevel.entries.toSet(),
            nowMs = nowMs,
        )
    }

    @Test
    fun `an active trigger adds an overlay below the user overrides`() = runTest {
        val night = trigger("night")
        val runtime = runtime(MemoryStore(), night)
        night.activate(overlay("block_2g" to PresetValue.On, "block_3g" to PresetValue.Block))
        runCurrent()
        val now = BASE_MS + testScheduler.currentTime
        val merged = PolicyMerge.merge(presets, inputs(runtime, now, overrides = mapOf("block_3g" to FeatureValue.Off)))
            .associateBy { it.key }
        assertThat(merged.getValue("block_2g").resolution).isEqualTo(Resolution.Value(FeatureValue.On))
        assertThat(merged.getValue("block_2g").layer).isEqualTo(MergeLayer.OVERLAY)
        assertThat(merged.getValue("block_2g").source).isEqualTo("overlay:night")
        assertThat(merged.getValue("block_3g").resolution).isEqualTo(Resolution.Value(FeatureValue.Off))
        assertThat(merged.getValue("block_3g").layer).isEqualTo(MergeLayer.OVERRIDE)

        night.deactivate()
        runCurrent()
        assertThat(runtime.snapshot.value).isEqualTo(TriggerSnapshot.EMPTY)
        val after = PolicyMerge.merge(presets, inputs(runtime, now)).associateBy { it.key }
        assertThat(after.getValue("block_2g").layer).isEqualTo(MergeLayer.PRESET)
    }

    @Test
    fun `the stricter value wins per feature and both triggers stay listed`() = runTest {
        val first = trigger("first")
        val second = trigger("second", TriggerKind.PLACE)
        val runtime = runtime(MemoryStore(), first, second)
        first.activate(overlay("block_2g" to PresetValue.Off, "block_3g" to PresetValue.On))
        advanceTimeBy(1.minutes)
        second.activate(overlay("block_2g" to PresetValue.On, "block_3g" to PresetValue.Off))
        runCurrent()

        val snapshot = runtime.snapshot.value
        assertThat(snapshot.active.map { it.triggerId }).containsExactly("first", "second").inOrder()
        assertThat(snapshot.overlays.associate { it.id to it.values }).containsExactly(
            "first", mapOf("block_3g" to FeatureValue.On),
            "second", mapOf("block_2g" to FeatureValue.On),
        )
        val now = BASE_MS + testScheduler.currentTime
        val merged = PolicyMerge.merge(presets, inputs(runtime, now)).associateBy { it.key }
        assertThat(merged.getValue("block_2g").source).isEqualTo("overlay:second")
        assertThat(merged.getValue("block_3g").source).isEqualTo("overlay:first")
        assertThat(merged.getValue("block_3g").resolution).isEqualTo(Resolution.Value(FeatureValue.On))
    }

    @Test
    fun `for equal or not comparable values the later trigger wins`() {
        fun entry(id: String, start: Long, value: FeatureValue) = ActiveTriggerOverlay(
            triggerId = id,
            kind = TriggerKind.SCHEDULE,
            reasonKey = "reason",
            startMs = start,
            untilMs = null,
            values = mapOf("disable_mdt" to value),
            dropped = emptySet(),
        )
        val equal = TriggerRuntime.effectiveOverlays(
            listOf(entry("b", 10, FeatureValue.On), entry("a", 20, FeatureValue.On)),
            nowMs = 30,
        )
        assertThat(equal.map { it.id }).containsExactly("a")
        val modes = TriggerRuntime.effectiveOverlays(
            listOf(entry("a", 10, FeatureValue.Mode("x")), entry("b", 10, FeatureValue.Mode("y"))),
            nowMs = 30,
        )
        assertThat(modes.map { it.id }).containsExactly("b")
    }

    @Test
    fun `an overlay is not read after its end time and no timer runs`() = runTest {
        val window = trigger("window")
        val store = MemoryStore()
        val runtime = runtime(store, window)
        val until = BASE_MS + 2.hours.inWholeMilliseconds
        window.activate(overlay("block_2g" to PresetValue.On), untilWallMs = until)
        runCurrent()
        assertThat(runtime.snapshot.value.overlays).hasSize(1)
        assertThat(store.records.map { it.triggerId }).containsExactly("window")
        // No timer runs: the merge reads the end time at its own decision time.
        assertThat(runtime.overlaysAt(until - 1)).hasSize(1)
        assertThat(runtime.overlaysAt(until)).isEmpty()
    }

    @Test
    fun `stored overlays come back until their end and never after it`() = runTest {
        val record = { id: String, until: Long? ->
            StoredOverlay(
                triggerId = id,
                kind = TriggerKind.SCHEDULE,
                reasonKey = "reason_night",
                startMs = BASE_MS - 1_000,
                untilMs = until,
                values = mapOf("block_2g" to "on"),
            )
        }
        val store = MemoryStore(
            listOf(
                record("live", BASE_MS + 60_000),
                record("passed", BASE_MS),
                record("no_end", null),
                record("unknown_trigger", BASE_MS + 60_000),
            ),
        )
        // The triggers report nothing, as before their first state after a restart.
        val silent = { id: String ->
            object : Trigger {
                override val kind: TriggerKind = TriggerKind.SCHEDULE
                override val meta: PluginMeta = pluginFakeMeta(id)
                override fun states(): Flow<TriggerState> = flow { }
            }
        }
        val runtime = runtime(store, silent("live"), silent("passed"), silent("no_end"))
        assertThat(runtime.snapshot.value.active.map { it.triggerId }).containsExactly("live")
        assertThat(runtime.snapshot.value.active.single().restored).isTrue()
        assertThat(store.records.map { it.triggerId }).containsExactly("live")
        assertThat(runtime.overlaysAt(BASE_MS + 60_000)).isEmpty()
    }

    @Test
    fun `the first state of a trigger replaces its restored overlay`() = runTest {
        val store = MemoryStore(
            listOf(
                StoredOverlay(
                    "night", TriggerKind.SCHEDULE, "r", BASE_MS - 10, BASE_MS + 60_000, mapOf("block_2g" to "on"),
                ),
            ),
        )
        val night = trigger("night")
        val runtime = runtime(store, night)
        assertThat(runtime.snapshot.value).isEqualTo(TriggerSnapshot.EMPTY)
        assertThat(store.records).isEmpty()
    }

    @Test
    fun `values the merge cannot use are dropped and listed`() = runTest {
        val night = trigger("night")
        val runtime = runtime(MemoryStore(), night)
        night.activate(overlay("block_2g" to PresetValue.On, "unknown_towers" to PresetValue.Interval(15.minutes)))
        runCurrent()
        val active = runtime.snapshot.value.active.single()
        assertThat(active.values).containsExactly("block_2g", FeatureValue.On)
        assertThat(active.dropped).containsExactly("unknown_towers")
    }

    @Test
    fun `a trigger that only marks the condition is listed without an overlay`() = runTest {
        val marker = trigger("marker", TriggerKind.INCIDENT)
        val runtime = runtime(MemoryStore(), marker)
        marker.activate(null)
        runCurrent()
        assertThat(runtime.snapshot.value.active.map { it.triggerId }).containsExactly("marker")
        assertThat(runtime.snapshot.value.overlays).isEmpty()
    }

    @Test
    fun `a failed trigger loses its overlay and a store failure keeps the overlay`() = runTest {
        val good = trigger("good")
        val broken = object : Trigger {
            override val kind: TriggerKind = TriggerKind.WIFI
            override val meta: PluginMeta = pluginFakeMeta("broken")
            override fun states(): Flow<TriggerState> = flow {
                emit(TriggerState(true, PolicyOverlay(mapOf("block_3g" to PresetValue.On)), "reason", null))
                error("trigger failed on purpose")
            }
        }
        val runtime = runtime(MemoryStore(fail = true), good, broken)
        good.activate(overlay("block_2g" to PresetValue.On))
        runCurrent()
        assertThat(runtime.snapshot.value.active.map { it.triggerId }).containsExactly("good")
    }

    @Test
    fun `invalid and repeated trigger IDs are ignored`() {
        val usable = TriggerRuntime.usable(
            setOf(trigger("b"), trigger("a"), FakeTrigger(meta = pluginFakeMeta("a")), trigger("x".repeat(129))),
        )
        assertThat(usable.map { it.meta.id }).containsExactly("a", "b").inOrder()
    }

    @Test
    fun `start runs once`() = runTest {
        val store = MemoryStore()
        val night = trigger("night")
        val runtime = runtime(store, night)
        runtime.start(backgroundScope)
        runCurrent()
        assertThat(night.callLog.callsTo("states")).hasSize(1)
    }

    private companion object {
        const val BASE_MS: Long = 1_700_000_000_000L
    }
}
