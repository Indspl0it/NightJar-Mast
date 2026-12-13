package dev.nightjar.mast.app.wiring.oem

import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.app.wiring.resume.ResumeSignal
import dev.nightjar.mast.core.api.event.BusStats
import dev.nightjar.mast.core.api.event.EventBus
import dev.nightjar.mast.core.api.event.EventFilter
import dev.nightjar.mast.dal.api.capability.Availability
import dev.nightjar.mast.dal.api.capability.AvailabilityConfidence
import dev.nightjar.mast.dal.api.capability.AvailabilityStatus
import dev.nightjar.mast.dal.api.capability.CapabilityId
import dev.nightjar.mast.dal.api.capability.InstallLevel
import dev.nightjar.mast.dal.api.model.DeviceProfileView
import dev.nightjar.mast.dal.api.model.ProbeContext
import dev.nightjar.mast.dal.api.plugin.CORE_API_LEVEL
import dev.nightjar.mast.dal.api.plugin.Plugin
import dev.nightjar.mast.dal.api.plugin.PluginMeta
import dev.nightjar.mast.dal.api.provider.OemExtension
import dev.nightjar.mast.dal.api.provider.extra.HookState
import dev.nightjar.mast.dal.registry.capability.CapabilityRegistry
import dev.nightjar.mast.dal.registry.capability.MergeInputs
import dev.nightjar.mast.dal.registry.capability.ProviderKind
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import nightjar.contract.v1.NormalizedEvent
import nightjar.contract.v1.PipelineHealth
import nightjar.contract.v1.Source
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class OemExtensionRunnerTest {
    private val cap = CapabilityId("oem.fakebs.blocked_event")
    private val view = DeviceProfileView(profileId = "test-profile", manufacturer = "TestMaker", model = "TEST-1", device = "test", sdkInt = 35)

    private val health = NormalizedEvent(
        seq = 1,
        source = Source.SOURCE_OKL,
        pipeline_health = PipelineHealth(component_id = "test_hook", state = PipelineHealth.State.STATE_DEGRADED),
    )
    private val other = NormalizedEvent(seq = 3, source = Source.SOURCE_QMI)

    @Test
    fun activatesForTheProfileProbesIntoTheRegistryAndPublishesTheEvents() = runTest {
        val ext = TestExtension("oem_test", matchesProfile = true, events = flowOf(health, other))
        val bus = RecordingBus()
        val registry = CapabilityRegistry()
        val runner = runner(listOf(ext), registry, bus, MutableStateFlow(HookState.ACTIVE), profile = { view })

        assertThat(runner.start()).isTrue()
        assertThat(runner.start()).isFalse()
        runCurrent()

        assertThat(ext.matched).containsExactly(view)
        assertThat(ext.probes.single().profile).isEqualTo(view)
        assertThat(ext.probes.single().installLevel).isEqualTo(InstallLevel.L3)
        val input = inputsOf(registry).providers.single()
        assertThat(input.meta.id).isEqualTo("oem_test")
        assertThat(input.kind).isEqualTo(ProviderKind.OEM_EXTENSION)
        assertThat(bus.published.map { it.seq }).containsExactly(1L, 3L).inOrder()
        assertThat(runner.eventsPublished).isEqualTo(2)
    }

    @Test
    fun withoutAProfileNothingActivatesButTheProbeStillRuns() = runTest {
        val ext = TestExtension("oem_test", matchesProfile = true)
        val runner = runner(listOf(ext), CapabilityRegistry(), RecordingBus(), MutableStateFlow(HookState.ABSENT), profile = { null })
        runner.start()
        runCurrent()

        assertThat(ext.matched).isEmpty()
        assertThat(ext.probes.single().profile).isNull()
        assertThat(ext.probes.single().installLevel).isEqualTo(InstallLevel.L1)
    }

    @Test
    fun aFailingProfileReadCountsAsNoProfile() = runTest {
        val ext = TestExtension("oem_test", matchesProfile = true)
        val runner = runner(listOf(ext), CapabilityRegistry(), RecordingBus(), MutableStateFlow(HookState.ABSENT), profile = { error("no assets") })
        runner.start()
        runCurrent()
        assertThat(ext.matched).isEmpty()
        assertThat(ext.probes).hasSize(1)
    }

    @Test
    fun aHookStateChangeProbesAgainWithTheNewLevel() = runTest {
        val ext = TestExtension("oem_test", matchesProfile = true)
        val hook = MutableStateFlow(HookState.LOADING)
        val runner = runner(listOf(ext), CapabilityRegistry(), RecordingBus(), hook, profile = { view })
        runner.start()
        runCurrent()
        hook.value = HookState.DEGRADED
        runCurrent()
        assertThat(ext.probes.map { it.installLevel }).containsExactly(InstallLevel.L1, InstallLevel.L3).inOrder()
    }

    @Test
    fun aHookedProcessThatLinksLaterProbesAgainWhileTheHookStateStaysTheSame() = runTest {
        val ext = TestExtension("oem_test", matchesProfile = true)
        val statuses = MutableStateFlow(mapOf("phone_hook" to hookHealth("phone_hook", PipelineHealth.State.STATE_OK)))
        val runner = runner(
            listOf(ext),
            CapabilityRegistry(),
            RecordingBus(),
            MutableStateFlow(HookState.ACTIVE),
            profile = { view },
            statuses = statuses,
        )
        runner.start()
        runCurrent()
        assertThat(ext.probes).hasSize(1)

        // The OEM radio service links after the phone process: its hook appears.
        statuses.value = statuses.value + ("oem_hook" to hookHealth("oem_hook", PipelineHealth.State.STATE_OK))
        runCurrent()
        assertThat(ext.probes).hasSize(2)

        // A change of a field that the probe does not read probes nothing.
        statuses.value = statuses.value.mapValues { (_, health) -> health.copy(since_elapsed_ns = 42L) }
        runCurrent()
        assertThat(ext.probes).hasSize(2)

        // The hook becomes unresolved: probe again.
        statuses.value = statuses.value + ("oem_hook" to hookHealth("oem_hook", PipelineHealth.State.STATE_DOWN, "unresolved"))
        runCurrent()
        assertThat(ext.probes).hasSize(3)
        assertThat(ext.probes.map { it.installLevel }.toSet()).containsExactly(InstallLevel.L3)
    }

    private fun hookHealth(id: String, state: PipelineHealth.State, detail: String = "") = PipelineHealth(
        component = PipelineHealth.Component.COMPONENT_HOOK,
        component_id = id,
        state = state,
        detail_code = detail,
    )

    @Test
    fun aFailingEventFlowIsCollectedAgainAtTheNextResumeEventNotOnATimer() = runTest {
        var collections = 0
        val flaky = flow<NormalizedEvent> {
            collections++
            if (collections == 1) error("hook source failed")
            emit(other)
        }
        val ext = TestExtension("oem_test", matchesProfile = false, events = flaky)
        val bus = RecordingBus()
        val resume = ResumeSignal()
        val runner = runner(listOf(ext), CapabilityRegistry(), bus, MutableStateFlow(HookState.ABSENT), profile = { view }, resume = resume)
        runner.start()
        runCurrent()
        advanceTimeBy(3_600_000L)
        runCurrent()
        assertThat(collections).isEqualTo(1)
        resume.fire()
        runCurrent()
        assertThat(collections).isEqualTo(2)
        assertThat(bus.published.map { it.seq }).containsExactly(3L)
    }

    private fun TestScope.runner(
        extensions: List<OemExtension>,
        registry: CapabilityRegistry,
        bus: EventBus,
        hook: Flow<HookState>,
        profile: () -> DeviceProfileView?,
        resume: ResumeSignal = ResumeSignal(),
        statuses: Flow<Map<String, PipelineHealth>> = OemExtensionRunner.NO_STATUSES,
    ) = OemExtensionRunner(
        extensions = extensions,
        registry = registry,
        bus = bus,
        profile = profile,
        hookState = hook,
        scope = backgroundScope,
        resume = resume,
        hookStatuses = statuses,
    )

    private fun inputsOf(registry: CapabilityRegistry): MergeInputs {
        var captured: MergeInputs? = null
        registry.update { inputs -> inputs.also { captured = it } }
        return checkNotNull(captured)
    }

    private inner class TestExtension(
        id: String,
        private val matchesProfile: Boolean,
        private val events: Flow<NormalizedEvent> = emptyFlow(),
    ) : OemExtension {
        val matched = mutableListOf<DeviceProfileView>()
        val probes = mutableListOf<ProbeContext>()

        override val vendor: String = "test"
        override val meta: PluginMeta = PluginMeta(id, 1, CORE_API_LEVEL..CORE_API_LEVEL, emptySet(), setOf(cap))

        override fun matches(profile: DeviceProfileView): Boolean {
            matched += profile
            return matchesProfile
        }

        override suspend fun probe(ctx: ProbeContext): Map<CapabilityId, Availability> {
            probes += ctx
            return mapOf(cap to Availability(AvailabilityStatus.AVAILABLE, "ok", null, AvailabilityConfidence.PROBED))
        }

        override fun events(): Flow<NormalizedEvent> = events

        override fun actions(): List<Plugin> = emptyList()

        override fun uiContributionIds(): Set<String> = emptySet()
    }

    private class RecordingBus : EventBus {
        val published = mutableListOf<NormalizedEvent>()

        override suspend fun publish(events: List<NormalizedEvent>) {
            published += events
        }

        override fun tryPublish(event: NormalizedEvent): Boolean = published.add(event)

        override fun events(filter: EventFilter): Flow<NormalizedEvent> = emptyFlow()

        override val stats: StateFlow<BusStats> = MutableStateFlow(BusStats(0, 0, 0, 0))
    }
}
