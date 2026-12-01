package dev.nightjar.mast.detection.health.registry

import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.core.api.read.SourceState
import dev.nightjar.mast.core.api.service.detection.HealthRegistry
import dev.nightjar.mast.core.api.service.detection.PipelineHealth
import dev.nightjar.mast.dal.api.capability.Availability
import dev.nightjar.mast.dal.api.capability.AvailabilityConfidence
import dev.nightjar.mast.dal.api.capability.AvailabilityStatus
import dev.nightjar.mast.dal.api.capability.CapabilityId
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.plus
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import nightjar.contract.v1.Confidence
import nightjar.contract.v1.NormalizedEvent
import nightjar.contract.v1.Source
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import nightjar.contract.v1.PipelineHealth as HealthEvent

@OptIn(ExperimentalCoroutinesApi::class)
class PipelineHealthRegistryTest {

    private var now = 1_000L
    private val registry = PipelineHealthRegistry { now }

    private fun availability(status: AvailabilityStatus, reason: String = "cap_reason") =
        Availability(status, reason, requiredLevel = null, confidence = AvailabilityConfidence.PROBED)

    private val live = PipelineHealth(SourceState.LIVE)
    private fun degraded(reason: String = "slow") = PipelineHealth(SourceState.DEGRADED, reasonKey = reason)

    private fun healthEvent(state: HealthEvent.State, id: String = "null_cipher", sim: Int = 0, detail: String = "x") =
        NormalizedEvent(
            seq = 1,
            ts_elapsed_ns = 1,
            sim = sim,
            source = Source.SOURCE_APP,
            confidence = Confidence.CONFIDENCE_HIGH,
            backend = "app",
            ts_wall_ms = 5_000L,
            pipeline_health = HealthEvent(
                component = HealthEvent.Component.COMPONENT_ANALYZER,
                component_id = id,
                state = state,
                detail_code = detail,
            ),
        )

    @Test
    fun aLaterReportReplacesTheEarlierOne() {
        registry.report("bridge", degraded())
        registry.report("bridge", live)

        assertThat(registry.statuses.value).containsExactly("bridge", live)
        assertThat(registry.blindSpots.value.map { it.component }).doesNotContain("bridge")
    }

    @Test
    fun anExpectedComponentWithNoReportShowsUnknownNotHealthy() {
        registry.updateCapabilities(emptyMap())
        assertThat(registry.expect("recorder")).isTrue()

        val status = registry.statuses.value.getValue("recorder")
        assertThat(status.state).isEqualTo(SourceState.UNKNOWN)
        assertThat(status.reasonKey).isEqualTo(PipelineHealthRegistry.REASON_NO_REPORT)
        assertThat(registry.blindSpots.value.single().component).isEqualTo("recorder")

        registry.report("recorder", live)
        assertThat(registry.statuses.value.getValue("recorder")).isEqualTo(live)
        assertThat(registry.blindSpots.value).isEmpty()
    }

    @Test
    fun capabilitiesThatAreNotKnownYetAreABlindSpot() {
        val spot = registry.blindSpots.value.single()

        assertThat(spot.component).isEqualTo(PipelineHealthRegistry.CAPABILITIES_COMPONENT)
        assertThat(spot.reasonKey).isEqualTo(PipelineHealthRegistry.REASON_CAPABILITIES_UNKNOWN)
    }

    @Test
    fun blindSpotsFollowCapabilityChanges() {
        val diag = CapabilityId("obs.diag_log")
        val qmi = CapabilityId("obs.qmi_nas")
        registry.updateCapabilities(
            mapOf(
                diag to availability(AvailabilityStatus.NEEDS_INSTALL, "needs_root"),
                qmi to availability(AvailabilityStatus.AVAILABLE),
            ),
        )
        val first = registry.blindSpots.value.single()
        assertThat(first.capability).isEqualTo(diag)
        assertThat(first.reasonKey).isEqualTo("needs_root")
        assertThat(first.sinceMs).isEqualTo(1_000L)

        now = 2_000L
        registry.updateCapabilities(
            mapOf(
                diag to availability(AvailabilityStatus.NEEDS_INSTALL, "needs_root"),
                qmi to availability(AvailabilityStatus.UNVERIFIED),
            ),
        )
        assertThat(registry.blindSpots.value.map { it.capability }).containsExactly(diag, qmi).inOrder()
        // A blind spot that stays keeps its start.
        assertThat(registry.blindSpots.value.first().sinceMs).isEqualTo(1_000L)

        registry.updateCapabilities(mapOf(diag to availability(AvailabilityStatus.AVAILABLE)))
        assertThat(registry.blindSpots.value).isEmpty()
    }

    @Test
    fun everyCapabilityThatDoesNotWorkOrIsNotConfirmedIsABlindSpot() {
        val all = AvailabilityStatus.entries
            .associateBy({ CapabilityId("obs.${it.name.lowercase()}") }) { availability(it) }

        registry.updateCapabilities(all)

        assertThat(registry.blindSpots.value.mapNotNull { it.capability?.value }).containsExactly(
            "obs.unavailable",
            "obs.needs_install",
            "obs.needs_permission",
            "obs.unverified",
        )
    }

    @Test
    fun aComponentThatIsNotLiveIsABlindSpot() {
        registry.updateCapabilities(emptyMap())
        registry.report("bridge", degraded("bridge_slow"))
        registry.report("hook", PipelineHealth(SourceState.UNKNOWN, reasonKey = "hook_unknown"))
        registry.report("qmi", live)

        assertThat(registry.blindSpots.value.map { it.component to it.reasonKey })
            .containsExactly("bridge" to "bridge_slow", "hook" to "hook_unknown")
    }

    @Test
    fun invalidAndExcessComponentsAreDroppedAndCounted() {
        registry.report(" ", live)
        registry.report("x".repeat(HealthRegistry.MAX_COMPONENT_ID + 1), live)
        repeat(HealthRegistry.MAX_COMPONENTS) { registry.report("c$it", live) }
        registry.report("one-more", live)
        // A known component still updates when the registry is full.
        registry.report("c0", degraded())

        assertThat(registry.statuses.value).hasSize(HealthRegistry.MAX_COMPONENTS)
        assertThat(registry.statuses.value.getValue("c0").state).isEqualTo(SourceState.DEGRADED)
        assertThat(registry.droppedReports).isEqualTo(3)
    }

    @Test
    fun analyzerHealthEventsFeedTheRegistry() = runTest {
        val events = MutableSharedFlow<NormalizedEvent>()
        val capabilities = MutableStateFlow<Map<CapabilityId, Availability>>(emptyMap())
        registry.start(capabilities, events, backgroundScope + UnconfinedTestDispatcher(testScheduler))

        events.emit(healthEvent(HealthEvent.State.STATE_DEGRADED, detail = "throttled_over_budget"))
        val health = registry.statuses.value.getValue("analyzer:null_cipher@0")
        assertThat(health.state).isEqualTo(SourceState.DEGRADED)
        assertThat(health.reasonKey).isEqualTo("health_detail_throttled_over_budget")
        assertThat(health.lastDataMs).isEqualTo(5_000L)

        events.emit(healthEvent(HealthEvent.State.STATE_DISABLED, sim = 1))
        assertThat(registry.statuses.value.getValue("analyzer:null_cipher@1").state).isEqualTo(SourceState.OFF)

        capabilities.value = mapOf(CapabilityId("obs.diag_log") to availability(AvailabilityStatus.UNAVAILABLE))
        assertThat(registry.blindSpots.value.mapNotNull { it.capability }).containsExactly(CapabilityId("obs.diag_log"))
    }

    @Test
    fun aFailedCapabilityFeedIsCollectedAgainOnlyAtTheNextRestartEvent() = runTest {
        var attempts = 0
        val capabilities = flow<Map<CapabilityId, Availability>> {
            attempts++
            if (attempts == 1) throw IllegalStateException("The capability probe failed.")
            emit(mapOf(CapabilityId("obs.diag_log") to availability(AvailabilityStatus.AVAILABLE)))
            awaitCancellation()
        }
        val restart = MutableSharedFlow<Unit>()
        registry.start(capabilities, emptyFlow(), backgroundScope + UnconfinedTestDispatcher(testScheduler), restart)

        assertThat(attempts).isEqualTo(1)
        assertThat(registry.droppedReports).isEqualTo(1)
        assertThat(registry.blindSpots.value.map { it.component })
            .contains(PipelineHealthRegistry.CAPABILITIES_COMPONENT)

        // No timer: time alone does not collect the feed again.
        advanceTimeBy(DAY_MS)
        runCurrent()
        assertThat(attempts).isEqualTo(1)

        restart.emit(Unit)
        assertThat(attempts).isEqualTo(2)
        assertThat(registry.blindSpots.value.map { it.component })
            .doesNotContain(PipelineHealthRegistry.CAPABILITIES_COMPONENT)

        // The feed works now: a later event does not start a second collection.
        restart.emit(Unit)
        assertThat(attempts).isEqualTo(2)
    }

    @Test
    fun aFailedCapabilityFeedWithoutRestartEventsStaysStopped() = runTest {
        var attempts = 0
        val capabilities = flow<Map<CapabilityId, Availability>> {
            attempts++
            throw IllegalStateException("The capability probe failed.")
        }
        registry.start(capabilities, emptyFlow(), backgroundScope + UnconfinedTestDispatcher(testScheduler))
        advanceTimeBy(DAY_MS)
        runCurrent()

        assertThat(attempts).isEqualTo(1)
        assertThat(registry.blindSpots.value.map { it.component })
            .contains(PipelineHealthRegistry.CAPABILITIES_COMPONENT)
    }

    @Test
    fun aCapabilityFeedThatFailsAgainWaitsForTheNextEventEachTime() = runTest {
        var attempts = 0
        val capabilities = flow<Map<CapabilityId, Availability>> {
            attempts++
            throw IllegalStateException("The capability probe failed.")
        }
        val restart = MutableSharedFlow<Unit>()
        registry.start(capabilities, emptyFlow(), backgroundScope + UnconfinedTestDispatcher(testScheduler), restart)

        restart.emit(Unit)
        runCurrent()
        restart.emit(Unit)
        runCurrent()

        // One try per event, never a loop.
        assertThat(attempts).isEqualTo(3)
        assertThat(registry.droppedReports).isEqualTo(3)
    }

    @Test
    fun anEventWithAnUnknownStateNeverReadsLive() {
        registry.onEvent(healthEvent(HealthEvent.State.STATE_UNSPECIFIED, detail = ""))

        val health = registry.statuses.value.getValue("analyzer:null_cipher@0")
        assertThat(health.state).isEqualTo(SourceState.UNKNOWN)
        assertThat(health.reasonKey).isEqualTo(PipelineHealthRegistry.REASON_NOT_LIVE)
    }

    @Test
    fun eventsWithoutHealthOrWithABadKeyAreIgnored() {
        val plain = healthEvent(HealthEvent.State.STATE_OK).copy(pipeline_health = null)
        val badKey = healthEvent(HealthEvent.State.STATE_OK, id = "y".repeat(HealthRegistry.MAX_COMPONENT_ID))

        assertThat(registry.onEvent(plain)).isFalse()
        assertThat(registry.onEvent(badKey)).isFalse()
        assertThat(registry.statuses.value).isEmpty()
        assertThat(registry.droppedReports).isEqualTo(1)
    }

    @Test
    fun reportsFromManyThreadsAreAllKept() {
        val pool = Executors.newFixedThreadPool(THREADS)
        val done = CountDownLatch(THREADS)
        try {
            repeat(THREADS) { thread ->
                pool.execute {
                    repeat(PER_THREAD) { registry.report("t$thread-$it", live) }
                    done.countDown()
                }
            }
            assertThat(done.await(10, TimeUnit.SECONDS)).isTrue()
        } finally {
            pool.shutdownNow()
        }

        assertThat(registry.statuses.value).hasSize(THREADS * PER_THREAD)
    }

    private companion object {
        const val THREADS = 4
        const val PER_THREAD = 30
        const val DAY_MS = 24L * 60L * 60L * 1_000L
    }
}
