package dev.nightjar.mast.app.wiring.bringup

import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.app.wiring.resume.ResumeSignal
import dev.nightjar.mast.backend.bridgeclient.health.BridgeAvailability
import dev.nightjar.mast.backend.bridgeclient.health.BridgeAvailabilityState
import dev.nightjar.mast.backend.bridgeclient.health.RootCheck
import dev.nightjar.mast.core.api.event.BusStats
import dev.nightjar.mast.core.api.event.EventBus
import dev.nightjar.mast.core.api.event.EventFilter
import dev.nightjar.mast.dal.api.capability.Availability
import dev.nightjar.mast.dal.api.capability.AvailabilityConfidence
import dev.nightjar.mast.dal.api.capability.AvailabilityStatus
import dev.nightjar.mast.dal.api.capability.CapabilityCatalog
import dev.nightjar.mast.dal.api.capability.CapabilityId
import dev.nightjar.mast.dal.api.capability.InstallLevel
import dev.nightjar.mast.dal.api.model.ObservationConfig
import dev.nightjar.mast.dal.api.model.ProbeContext
import dev.nightjar.mast.dal.api.model.ProviderHealth
import dev.nightjar.mast.dal.api.plugin.PluginMeta
import dev.nightjar.mast.dal.api.provider.ObservationProvider
import dev.nightjar.mast.dal.registry.capability.CapabilityRegistry
import dev.nightjar.mast.dal.registry.capability.MergeInputs
import dev.nightjar.mast.dal.registry.capability.ProviderProbeFailure
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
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
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class ProviderRunnerTest {

    private val capA: CapabilityId = CapabilityCatalog.entries[0].id
    private val capB: CapabilityId = CapabilityCatalog.entries[1].id

    private val burst = 20

    private val granted = BridgeAvailability(BridgeAvailabilityState.CONNECTING, rootCheck = RootCheck.GRANTED)

    @Test
    fun publishesEveryBackendEventAndPutsEachProbeIntoTheRegistry() = runTest {
        val a = TestProvider("a", mapOf(capA to available()), flowOf(event(1), event(2)))
        val b = TestProvider("b", mapOf(capB to available()), flowOf(event(3)))
        val bus = RecordingBus()
        val registry = CapabilityRegistry()
        val runner = runner(listOf(a, b), registry, bus, MutableStateFlow(granted))

        assertThat(runner.start()).isTrue()
        runCurrent()

        assertThat(bus.published.map { it.seq }).containsExactly(1L, 2L, 3L)
        assertThat(runner.eventsPublished).isEqualTo(3)
        val inputs = inputsOf(registry)
        assertThat(inputs.providers.map { it.meta.id }).containsExactly("a", "b")
        assertThat(inputs.install.level).isEqualTo(InstallLevel.L1)
        assertThat(a.starts).isEqualTo(1)
        assertThat(b.starts).isEqualTo(1)
        assertThat(a.lastConfig).isEqualTo(ProviderRunner.CONFIG)
    }

    @Test
    fun aSecondStartDoesNothing() = runTest {
        val a = TestProvider("a", emptyMap(), emptyFlow())
        val runner = runner(listOf(a), CapabilityRegistry(), RecordingBus(), MutableStateFlow(granted))

        assertThat(runner.start()).isTrue()
        assertThat(runner.start()).isFalse()
        runCurrent()

        assertThat(a.starts).isEqualTo(1)
    }

    @Test
    fun noRootGivesNoInstallLevelNeverLevelOne() = runTest {
        val noRoot = BridgeAvailability(BridgeAvailabilityState.NO_ROOT, rootCheck = RootCheck.DENIED)
        val registry = CapabilityRegistry()
        val runner = runner(listOf(TestProvider("a", emptyMap(), emptyFlow())), registry, RecordingBus(), MutableStateFlow(noRoot))

        runner.start()
        runCurrent()

        assertThat(inputsOf(registry).install.level).isNull()
        assertThat(ProviderRunner.installStateFor(null).level).isNull()
        assertThat(ProviderRunner.installStateFor(RootCheck.UNKNOWN).level).isNull()
    }

    @Test
    fun aBridgeStateChangeProbesAgainAndRestartsABackendThatGainedCapabilities() = runTest {
        val a = TestProvider("a", mapOf(capA to unavailable()), emptyFlow())
        val availability = MutableStateFlow(granted)
        val runner = runner(listOf(a), CapabilityRegistry(), RecordingBus(), availability)
        runner.start()
        runCurrent()
        assertThat(a.starts).isEqualTo(1)
        assertThat(a.stops).isEqualTo(0)

        a.claims = mapOf(capA to available())
        availability.value = BridgeAvailability(BridgeAvailabilityState.UP, rootCheck = RootCheck.GRANTED)
        runCurrent()

        assertThat(a.probes).isEqualTo(2)
        assertThat(a.stops).isEqualTo(1)
        assertThat(a.starts).isEqualTo(2)
    }

    @Test
    fun aProbeWithNoNewCapabilityDoesNotRestartTheBackend() = runTest {
        val a = TestProvider("a", mapOf(capA to available()), emptyFlow())
        val availability = MutableStateFlow(granted)
        val runner = runner(listOf(a), CapabilityRegistry(), RecordingBus(), availability)
        runner.start()
        runCurrent()

        availability.value = BridgeAvailability(BridgeAvailabilityState.DOWN, rootCheck = RootCheck.GRANTED)
        runCurrent()

        assertThat(a.probes).isEqualTo(2)
        assertThat(a.starts).isEqualTo(1)
        assertThat(a.stops).isEqualTo(0)
    }

    @Test
    fun aProbeTriggerProbesAgainAndRestartsABackendThatGainedACapability() = runTest {
        val a = TestProvider("a", mapOf(capA to unavailable()), emptyFlow())
        val triggers = MutableStateFlow(0)
        val runner = runner(listOf(a), CapabilityRegistry(), RecordingBus(), MutableStateFlow(granted), probeTriggers = triggers)
        runner.start()
        runCurrent()
        val before = a.probes

        // A hook installed in a process: the claim changes, and the trigger asks for the probe.
        a.claims = mapOf(capA to available())
        triggers.value = 1
        runCurrent()

        assertThat(a.probes).isGreaterThan(before)
        assertThat(a.starts).isEqualTo(2)
    }

    @Test
    fun aResumeEventProbesAgainAndTimeAloneDoesNot() = runTest {
        val a = TestProvider("a", emptyMap(), emptyFlow())
        val resume = ResumeSignal()
        val runner = runner(listOf(a), CapabilityRegistry(), RecordingBus(), MutableStateFlow(granted), resume)
        runner.start()
        runCurrent()
        assertThat(a.probes).isEqualTo(1)

        advanceTimeBy(3_600_000L)
        runCurrent()
        assertThat(a.probes).isEqualTo(1)

        resume.fire()
        runCurrent()
        assertThat(a.probes).isEqualTo(2)
    }

    @Test
    fun theFirstEventOfATypeIsProofSoItProbesAgainAndStartsTheBackend() = runTest {
        // The backend proves its capability only with its first events, some time after the bridge is up.
        val stream = MutableSharedFlow<NormalizedEvent>()
        val a = TestProvider("a", mapOf(capA to unverified()), stream)
        val availability = MutableStateFlow(granted)
        val registry = CapabilityRegistry()
        val runner = runner(listOf(a), registry, RecordingBus(), availability)
        runner.start()
        runCurrent()

        availability.value = BridgeAvailability(BridgeAvailabilityState.UP, rootCheck = RootCheck.GRANTED)
        runCurrent()
        assertThat(a.probes).isEqualTo(2)
        assertThat(a.starts).isEqualTo(1)

        // No timer probes again, however long the proof is late.
        advanceTimeBy(3_600_000L)
        runCurrent()
        assertThat(a.probes).isEqualTo(2)

        a.claims = mapOf(capA to available())
        stream.emit(typedEvent(1))
        runCurrent()

        assertThat(a.probes).isEqualTo(3)
        assertThat(a.starts).isEqualTo(2)
        assertThat(registry[capA]?.isUsable).isTrue()
    }

    @Test
    fun onlyTheFirstEventOfATypeProbesAndABridgeStateChangeStartsTheProofAgain() = runTest {
        val stream = MutableSharedFlow<NormalizedEvent>()
        val a = TestProvider("a", mapOf(capA to unverified()), stream)
        val up = BridgeAvailability(BridgeAvailabilityState.UP, rootCheck = RootCheck.GRANTED)
        val availability = MutableStateFlow(up)
        val runner = runner(listOf(a), CapabilityRegistry(), RecordingBus(), availability)
        runner.start()
        runCurrent()
        assertThat(a.probes).isEqualTo(1)

        stream.emit(typedEvent(1))
        runCurrent()
        assertThat(a.probes).isEqualTo(2)
        stream.emit(typedEvent(2))
        runCurrent()
        assertThat(a.probes).isEqualTo(2)

        availability.value = BridgeAvailability(BridgeAvailabilityState.DOWN, rootCheck = RootCheck.GRANTED)
        runCurrent()
        availability.value = up
        runCurrent()
        val afterReconnect = a.probes
        assertThat(afterReconnect).isEqualTo(4)

        stream.emit(typedEvent(3))
        runCurrent()
        assertThat(a.probes).isEqualTo(afterReconnect + 1)
    }

    @Test
    fun aProbeThatThrowsMarksOnlyThatBackendAsFailedAndStillStartsIt() = runTest {
        val bad = TestProvider("bad", mapOf(capA to available()), emptyFlow()).apply { probeError = IllegalStateException("boom") }
        val good = TestProvider("good", mapOf(capB to available()), emptyFlow())
        val registry = CapabilityRegistry()
        val runner = runner(listOf(bad, good), registry, RecordingBus(), MutableStateFlow(granted))

        runner.start()
        runCurrent()

        val inputs = inputsOf(registry)
        assertThat(inputs.providers.first { it.meta.id == "bad" }.probeFailure).isEqualTo(ProviderProbeFailure.ERROR)
        assertThat(inputs.providers.first { it.meta.id == "good" }.probeFailure).isNull()
        assertThat(bad.starts).isEqualTo(1)
        assertThat(good.starts).isEqualTo(1)
    }

    @Test
    fun aStartThatThrowsIsTriedAgainAtTheNextEventNotOnATimer() = runTest {
        val a = TestProvider("a", emptyMap(), emptyFlow()).apply { startError = IllegalStateException("not yet") }
        val resume = ResumeSignal()
        val runner = runner(listOf(a), CapabilityRegistry(), RecordingBus(), MutableStateFlow(granted), resume)
        runner.start()
        runCurrent()
        assertThat(a.starts).isEqualTo(1)

        a.startError = null
        advanceTimeBy(3_600_000L)
        runCurrent()
        assertThat(a.starts).isEqualTo(1)

        resume.fire()
        runCurrent()
        assertThat(a.starts).isEqualTo(2)
        resume.fire()
        runCurrent()
        assertThat(a.starts).isEqualTo(2)
    }

    @Test
    fun failedEventsStartAgainAtTheNextEventAndAnEndedFlowDoesNot() = runTest {
        var attempts = 0
        val flaky = flow {
            attempts++
            if (attempts <= 2) throw IllegalStateException("socket closed")
            emit(event(7))
        }
        val bus = RecordingBus()
        val resume = ResumeSignal()
        val runner = runner(listOf(TestProvider("a", emptyMap(), flaky)), CapabilityRegistry(), bus, MutableStateFlow(granted), resume)
        runner.start()
        runCurrent()
        // The first try fails at once. The first start of the backend is an event, so it tries again and fails again.
        assertThat(bus.published).isEmpty()
        assertThat(attempts).isEqualTo(2)

        // No timer: waiting does not try again.
        advanceTimeBy(3_600_000L)
        runCurrent()
        assertThat(attempts).isEqualTo(2)

        resume.fire()
        runCurrent()
        assertThat(bus.published.map { it.seq }).containsExactly(7L)
        assertThat(attempts).isEqualTo(3)

        // The flow ended on its own, so a later event does not start it again.
        resume.fire()
        runCurrent()
        assertThat(attempts).isEqualTo(3)
    }

    /**
     * Two coroutines meet: the runner is inside a backend start, and a resume event arrives. The old
     * code cancelled the start half way, left the backend unrecorded, and the next round started it
     * again with no stop.
     */
    @Test
    fun aTriggerDuringABackendStartDoesNotCancelItOrStartTheBackendTwice() = runTest {
        val gate = CompletableDeferred<Unit>()
        val a = TestProvider("a", mapOf(capA to available()), emptyFlow()).apply { startGate = gate }
        val resume = ResumeSignal()
        val runner = runner(listOf(a), CapabilityRegistry(), RecordingBus(), MutableStateFlow(granted), resume)
        runner.start()
        runCurrent()
        assertThat(a.starts).isEqualTo(1)

        // The start runs. A resume event comes now.
        resume.fire()
        runCurrent()
        gate.complete(Unit)
        runCurrent()

        // The start ended; the merged round after it found nothing new to start.
        assertThat(a.probes).isEqualTo(2)
        assertThat(a.starts).isEqualTo(1)
        assertThat(a.stops).isEqualTo(0)
    }

    @Test
    fun aBurstOfTriggersDuringAProbeRoundGivesOneMoreRound() = runTest {
        val gate = CompletableDeferred<Unit>()
        val a = TestProvider("a", mapOf(capA to available()), emptyFlow()).apply { probeGate = gate }
        val resume = ResumeSignal()
        val runner = runner(listOf(a), CapabilityRegistry(), RecordingBus(), MutableStateFlow(granted), resume)
        runner.start()
        runCurrent()
        assertThat(a.probes).isEqualTo(1)

        // About 20 first events of new types at start-up, all during the first round.
        repeat(burst) {
            resume.fire()
            runCurrent()
        }
        a.probeGate = null
        gate.complete(Unit)
        runCurrent()

        // The old code restarted the round at each trigger: 1 + 20 probes.
        assertThat(a.probes).isEqualTo(2)
        assertThat(a.starts).isEqualTo(1)
    }

    @Test
    fun usableCountsAvailableAndDegradedOnly() {
        val input = dev.nightjar.mast.dal.registry.capability.ProviderInput(
            meta = PluginMeta("p", 1, 1..1, emptySet(), setOf(capA, capB)),
            kind = dev.nightjar.mast.dal.registry.capability.ProviderKind.BACKEND,
            claims = mapOf(capA to available(), capB to unavailable()),
        )
        assertThat(ProviderRunner.usable(input)).containsExactly(capA)
    }

    private fun TestScope.runner(
        providers: List<ObservationProvider>,
        registry: CapabilityRegistry,
        bus: EventBus,
        availability: MutableStateFlow<BridgeAvailability>,
        resume: ResumeSignal = ResumeSignal(),
        probeTriggers: kotlinx.coroutines.flow.Flow<Any> = emptyFlow(),
    ) = ProviderRunner(
        providers = providers,
        registry = registry,
        bus = bus,
        availability = availability,
        scope = backgroundScope,
        resume = resume,
        probeTriggers = probeTriggers,
    )

    private fun inputsOf(registry: CapabilityRegistry): MergeInputs {
        var captured: MergeInputs? = null
        registry.update { inputs -> inputs.also { captured = it } }
        return checkNotNull(captured)
    }

    private fun available() = Availability(AvailabilityStatus.AVAILABLE, "ok", null, AvailabilityConfidence.PROBED)

    private fun unavailable() = Availability(AvailabilityStatus.UNAVAILABLE, "no", null, AvailabilityConfidence.PROBED)

    private fun unverified() = Availability(AvailabilityStatus.UNVERIFIED, "wait", null, AvailabilityConfidence.INFERRED)

    private fun event(seq: Long) = NormalizedEvent(seq = seq)

    /** An event with a body, so that it has an event type. */
    private fun typedEvent(seq: Long) = NormalizedEvent(
        seq = seq,
        registration_state = nightjar.contract.v1.RegistrationState(
            state = nightjar.contract.v1.RegistrationState.State.STATE_NO_SERVICE,
        ),
    )

    private class TestProvider(
        id: String,
        var claims: Map<CapabilityId, Availability>,
        private val stream: Flow<NormalizedEvent>,
    ) : ObservationProvider {
        override val backendId: String = id
        override val meta: PluginMeta = PluginMeta(id, 1, 1..1, emptySet(), claims.keys)
        override val health: StateFlow<ProviderHealth> = MutableStateFlow(ProviderHealth.STOPPED)
        var probes = 0
        var starts = 0
        var stops = 0
        var lastConfig: ObservationConfig? = null
        var probeError: Exception? = null
        var startError: Exception? = null

        /** When set, each probe waits for it. */
        var probeGate: CompletableDeferred<Unit>? = null

        /** When set, each start waits for it. */
        var startGate: CompletableDeferred<Unit>? = null

        override suspend fun probe(ctx: ProbeContext): Map<CapabilityId, Availability> {
            probes++
            probeGate?.await()
            probeError?.let { throw it }
            return claims
        }

        override suspend fun start(config: ObservationConfig) {
            starts++
            lastConfig = config
            startGate?.await()
            startError?.let { throw it }
        }

        override suspend fun stop() {
            stops++
        }

        override fun events(): Flow<NormalizedEvent> = stream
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
