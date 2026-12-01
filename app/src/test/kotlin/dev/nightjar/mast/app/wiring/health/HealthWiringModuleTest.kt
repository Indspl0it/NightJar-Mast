package dev.nightjar.mast.app.wiring.health

import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.app.wiring.capability.UnboundBridgeConnection
import dev.nightjar.mast.app.wiring.resume.ResumeSignal
import dev.nightjar.mast.app.wiring.startup.AppStartOrder
import dev.nightjar.mast.backend.bridgeclient.health.BridgeHealthMonitor
import dev.nightjar.mast.backend.bridgeclient.health.RootCheck
import dev.nightjar.mast.core.api.event.BusStats
import dev.nightjar.mast.core.api.event.EventBus
import dev.nightjar.mast.core.api.event.EventFilter
import dev.nightjar.mast.core.api.model.entity.CellSample
import dev.nightjar.mast.core.api.read.SourceState
import dev.nightjar.mast.core.api.read.TimeSpan
import dev.nightjar.mast.core.api.store.SampleRollup
import dev.nightjar.mast.core.api.store.SampleStore
import dev.nightjar.mast.dal.api.plugin.SimSlot
import dev.nightjar.mast.dal.api.capability.AvailabilityStatus
import dev.nightjar.mast.dal.api.capability.CapabilityId
import dev.nightjar.mast.dal.registry.capability.CapabilityRegistry
import dev.nightjar.mast.dal.registry.capability.ProbeOutcome
import dev.nightjar.mast.dal.registry.capability.RuntimeProbe
import dev.nightjar.mast.detection.health.registry.PipelineHealthRegistry
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.launch
import kotlinx.coroutines.plus
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import nightjar.contract.v1.Confidence
import nightjar.contract.v1.NormalizedEvent
import nightjar.contract.v1.RegistrationState
import nightjar.contract.v1.Source
import org.junit.Test
import nightjar.contract.v1.PipelineHealth as HealthEvent

@OptIn(ExperimentalCoroutinesApi::class)
class HealthWiringModuleTest {

    /** A bus that passes each published event to the subscribers whose filter matches. */
    private class PassingBus : EventBus {
        val flow = MutableSharedFlow<NormalizedEvent>(extraBufferCapacity = 16)
        val filters = mutableListOf<EventFilter>()

        override suspend fun publish(events: List<NormalizedEvent>) {
            events.forEach { flow.emit(it) }
        }

        override fun tryPublish(event: NormalizedEvent): Boolean = flow.tryEmit(event)

        override fun events(filter: EventFilter): Flow<NormalizedEvent> {
            filters += filter
            return flow.filter { filter.matches(it) }
        }

        override val stats: StateFlow<BusStats> = MutableStateFlow(BusStats.EMPTY)
    }

    private val blind = setOf(
        AvailabilityStatus.UNAVAILABLE,
        AvailabilityStatus.NEEDS_INSTALL,
        AvailabilityStatus.NEEDS_PERMISSION,
        AvailabilityStatus.UNVERIFIED,
    )

    private fun expectedBlind(registry: CapabilityRegistry): Set<CapabilityId> =
        registry.availability.value.filterValues { it.status in blind }.keys

    private fun blindCapabilities(registry: PipelineHealthRegistry): Set<CapabilityId> =
        registry.blindSpots.value.mapNotNull { it.capability }.toSet()

    private fun analyzerEvent(state: HealthEvent.State) = NormalizedEvent(
        seq = 1,
        ts_elapsed_ns = 1,
        sim = 0,
        source = Source.SOURCE_APP,
        confidence = Confidence.CONFIDENCE_HIGH,
        backend = "app",
        pipeline_health = HealthEvent(
            component = HealthEvent.Component.COMPONENT_ANALYZER,
            component_id = "null_cipher",
            state = state,
            detail_code = "throttled_over_budget",
        ),
    )

    private fun feedTask(
        registry: PipelineHealthRegistry,
        capabilities: CapabilityRegistry,
        bus: EventBus,
        scope: CoroutineScope,
        monitor: BridgeHealthMonitor = BridgeHealthMonitor(
            rootAccess = { RootCheck.UNKNOWN },
            connection = UnboundBridgeConnection,
            diagProbe = { null },
            scope = scope,
        ),
    ) = HealthWiringModule.healthFeedTask(
        registry = { registry },
        capabilities = { capabilities },
        bus = { bus },
        bridge = { monitor },
        feed = { RegistryHealthFeed(registry, { 1_000L }) },
        fold = ForwardingFold(),
        resume = ResumeSignal(),
        scope = scope,
    )

    @Test
    fun resumeEventsGiveOnlyEventsAfterTheCollectionStarts() = runTest {
        val resume = ResumeSignal()
        resume.fire()
        val seen = mutableListOf<Unit>()
        val job = launch(UnconfinedTestDispatcher(testScheduler)) {
            HealthWiringModule.resumeEvents(resume).collect { seen += it }
        }

        // The event before the collection started is not given again.
        assertThat(seen).isEmpty()
        resume.fire()
        assertThat(seen).hasSize(1)
        job.cancel()
    }

    @Test
    fun theBridgeMonitorReportsTheBridgeAndTheModemData() = runTest {
        val registry = PipelineHealthRegistry { 1_000L }
        val scope = backgroundScope + UnconfinedTestDispatcher(testScheduler)

        feedTask(registry, CapabilityRegistry(), PassingBus(), scope).start()

        // The monitor has not started: both read unknown, never live.
        val statuses = registry.statuses.value
        assertThat(statuses.getValue(BridgeHealthSources.BRIDGE).state).isEqualTo(SourceState.UNKNOWN)
        assertThat(statuses.getValue(BridgeHealthSources.MODEM_DATA).state).isEqualTo(SourceState.UNKNOWN)
    }

    @Test
    fun theFeedTaskConnectsCapabilitiesAndAnalyzerHealthToTheRegistry() = runTest {
        val registry = PipelineHealthRegistry { 1_000L }
        val capabilities = CapabilityRegistry()
        val bus = PassingBus()
        val scope = backgroundScope + UnconfinedTestDispatcher(testScheduler)
        val task = feedTask(registry, capabilities, bus, scope)

        // Before the task runs, the capabilities are a blind spot, never healthy.
        assertThat(registry.blindSpots.value.map { it.component })
            .containsExactly(PipelineHealthRegistry.CAPABILITIES_COMPONENT)
        task.start()

        assertThat(blindCapabilities(registry)).isEqualTo(expectedBlind(capabilities))

        // A capability change reaches the blind spots.
        val root = CapabilityId("sys.root")
        capabilities.setRuntimeProbe(root, RuntimeProbe("test_probe", ProbeOutcome.Failed("probe_failed")))
        assertThat(blindCapabilities(registry)).isEqualTo(expectedBlind(capabilities))

        bus.tryPublish(analyzerEvent(HealthEvent.State.STATE_DEGRADED))
        assertThat(registry.statuses.value.getValue("analyzer:null_cipher@0").state).isEqualTo(SourceState.DEGRADED)
    }

    @Test
    fun onlyPipelineHealthEventsReachTheRegistry() = runTest {
        val registry = PipelineHealthRegistry { 1_000L }
        val bus = PassingBus()
        val scope = backgroundScope + UnconfinedTestDispatcher(testScheduler)
        feedTask(registry, CapabilityRegistry(), bus, scope).start()

        bus.tryPublish(
            analyzerEvent(HealthEvent.State.STATE_OK).copy(
                pipeline_health = null,
                registration_state = RegistrationState(state = RegistrationState.State.STATE_REGISTERED_HOME),
            ),
        )

        // Only the bridge monitor reported; the registration event added nothing.
        assertThat(registry.statuses.value.keys)
            .containsExactly(BridgeHealthSources.BRIDGE, BridgeHealthSources.MODEM_DATA)
        assertThat(bus.filters).isNotEmpty()
        bus.filters.forEach { assertThat(it.types).isNotNull() }
    }

    @Test
    fun theFeedTaskStartsOnce() {
        var starts = 0
        val task = HealthFeedTask { starts++ }

        task.start()
        task.start()

        assertThat(starts).isEqualTo(1)
        assertThat(task.order).isGreaterThan(AppStartOrder.CAPABILITY_WIRING)
    }

    @Test
    fun detectionAndTheCorrelatorAreBlindSpotsUntilTheyReport() {
        val registry = HealthWiringModule.pipelineHealthRegistry()
        val blind = registry.blindSpots.value.map { it.component }
        // A detection that never started, or failed before it reported, never reads as all clear.
        assertThat(blind).containsAtLeastElementsIn(HealthWiringModule.CORE_COMPONENTS)
        assertThat(HealthWiringModule.CORE_COMPONENTS).containsExactly("detector_scheduler", "correlator")
    }

    @Test
    fun theApiBindingIsTheOneRegistry() {
        val registry = HealthWiringModule.pipelineHealthRegistry()

        assertThat(HealthWiringModule.healthRegistry(registry)).isSameInstanceAs(registry)
    }

    @Test
    fun `seen time is the whole range except the stored monitoring gaps`() {
        val gaps = listOf(TimeSpan(40_000L, 50_000L), TimeSpan(10_000L, 20_000L), TimeSpan(45_000L, 60_000L))

        val spans = HealthWiringModule.seenSpansOf(0L, 100_000L, gaps)

        assertThat(spans.map { it.startMs to it.endMs }).containsExactly(
            0L to 10_000L,
            20_000L to 40_000L,
            60_000L to 100_000L,
        ).inOrder()
    }

    @Test
    fun `a range without a gap is seen from start to end`() {
        assertThat(HealthWiringModule.seenSpansOf(5L, 25L, emptyList()).map { it.startMs to it.endMs })
            .containsExactly(5L to 25L)
    }

    @Test
    fun `a gap that covers the whole range leaves no seen time`() {
        assertThat(HealthWiringModule.seenSpansOf(5L, 25L, listOf(TimeSpan(0L, 30L)))).isEmpty()
    }

    private class FirstSampleStore(private val firstMinute: Long?) : SampleStore {
        override suspend fun appendSamples(samples: List<CellSample>) = Unit
        override suspend fun samples(sim: SimSlot, fromMs: Long, toMs: Long): List<CellSample> = emptyList()
        override suspend fun rollups(sim: SimSlot, fromMs: Long, toMs: Long, bucketMs: Long): List<SampleRollup> =
            emptyList()

        override suspend fun activeBuckets(sim: SimSlot, fromMs: Long, toMs: Long, bucketMs: Long): List<Long> {
            val minute = firstMinute ?: return emptyList()
            if (sim != SimSlot(0)) return emptyList()
            val start = Math.floorDiv(minute, bucketMs) * bucketMs
            return if (start in fromMs until toMs) listOf(start) else emptyList()
        }

        override suspend fun purgeBefore(cutoffMs: Long): Int = 0
    }

    @Test
    fun `a quiet radio is seen time and only the stored gaps are blind`() = runTest {
        val day = 24L * 60L * 60L * 1000L
        val first = 3 * day + 5 * 60_000L
        val seen = HealthWiringModule.StoredSeen(
            samples = { FirstSampleStore(first) },
            gaps = { _, _ -> listOf(TimeSpan(first + 60 * 60_000L, first + 90 * 60_000L)) },
        )

        val spans = seen.spans(0L, first + 120 * 60_000L)

        assertThat(spans.map { it.startMs to it.endMs }).containsExactly(
            first to first + 60 * 60_000L,
            first + 90 * 60_000L to first + 120 * 60_000L,
        ).inOrder()
    }

    @Test
    fun `no stored sample gives no seen time`() = runTest {
        val seen = HealthWiringModule.StoredSeen(samples = { FirstSampleStore(null) }, gaps = { _, _ -> emptyList() })

        assertThat(seen.spans(0L, 1_000L)).isEmpty()
    }
}
