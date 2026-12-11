package dev.nightjar.mast.app.e2e.t5

import com.google.common.truth.Truth.assertThat
import com.google.common.truth.Truth.assertWithMessage
import dev.nightjar.mast.app.wiring.capability.BridgeCapabilityWiring
import dev.nightjar.mast.app.wiring.capability.BridgeHealthOverrides
import dev.nightjar.mast.backend.bridgeclient.health.BridgeAvailabilityReasons
import dev.nightjar.mast.backend.bridgeclient.health.BridgeAvailabilityState
import dev.nightjar.mast.backend.bridgeclient.health.BridgeHealthMonitor
import dev.nightjar.mast.backend.bridgeclient.health.DegradedCapabilities
import dev.nightjar.mast.backend.bridgeclient.health.RootCheck
import dev.nightjar.mast.backend.bridgeclient.ipc.BridgeHealth
import dev.nightjar.mast.backend.bridgeclient.ipc.BridgeState
import dev.nightjar.mast.dal.api.capability.AvailabilityStatus
import dev.nightjar.mast.dal.api.capability.CapabilityCatalog
import dev.nightjar.mast.dal.registry.capability.DecisionSource
import dev.nightjar.mast.dal.registry.resolve.RegistryFeatureResolver
import dev.nightjar.mast.dal.registry.resolve.Resolution
import dev.nightjar.mast.dal.registry.resolve.ResolveReasons
import dev.nightjar.mast.detection.runtime.exec.ActivationPlanner
import dev.nightjar.mast.detection.runtime.exec.BlockReason
import dev.nightjar.mast.detection.runtime.exec.Blocker
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import org.junit.Test

/**
 * The phone without root and without the bridge, end to end through the real app wiring
 * ([BridgeCapabilityWiring] and [BridgeHealthOverrides]), the real bridge health monitor, the real
 * capability registry, the real feature resolver and the real analyzer activation, with the
 * bundled analyzer descriptors. No bridge runs: the root check, the connection, the DIAG probe and
 * the bridge backend are fakes.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class NoRootPipelineTest {

    private class Rig(
        val root: SwitchableRootAccess,
        val connection: FakeBridgeConnection,
        val probe: FakeDiagProbe,
        val monitor: BridgeHealthMonitor,
        val wiring: BridgeCapabilityWiring,
        val pipeline: T5Pipeline,
        val states: MutableList<BridgeAvailabilityState>,
    )

    /** Builds the pipeline in [scope] and starts the wiring; nothing runs before the scheduler does. */
    private fun TestScope.rig(
        scope: CoroutineScope,
        root: RootCheck,
        connection: FakeBridgeConnection = FakeBridgeConnection(),
        probe: FakeDiagProbe = FakeDiagProbe(),
        pipeline: T5Pipeline = T5Pipeline(),
    ): Rig {
        val rootAccess = SwitchableRootAccess(root)
        val monitor = BridgeHealthMonitor(rootAccess, connection, probe, scope)
        val wiring = BridgeCapabilityWiring(
            monitor = monitor,
            overrides = BridgeHealthOverrides(pipeline.registry),
            scope = scope,
        )
        val states = ArrayList<BridgeAvailabilityState>()
        scope.launch {
            monitor.availability.collect { if (states.size < MAX_STATES) states += it.state }
        }
        scope.launch { pipeline.followBridgeBackend(connection.health) }
        wiring.start()
        return Rig(rootAccess, connection, probe, monitor, wiring, pipeline, states)
    }

    private fun TestScope.noRootRig(root: RootCheck = RootCheck.DENIED): Rig {
        val rig = rig(backgroundScope, root)
        runCurrent()
        return rig
    }

    // ---- Without root ----

    @Test
    fun `denied or absent root publishes no root and never starts the bridge`() {
        for (root in listOf(RootCheck.DENIED, RootCheck.ABSENT, RootCheck.UNKNOWN)) {
            runTest {
                val rig = noRootRig(root)
                val availability = rig.monitor.availability.value
                assertWithMessage("state for $root").that(availability.state).isEqualTo(BridgeAvailabilityState.NO_ROOT)
                assertWithMessage("reason for $root").that(availability.reason).isEqualTo(BridgeAvailabilityReasons.NO_ROOT)
                assertWithMessage("bridge starts for $root").that(rig.connection.starts).isEqualTo(0)
                assertWithMessage("probes for $root").that(rig.probe.probes).isEqualTo(0)
            }
        }
    }

    @Test
    fun `without root only the framework backend supplies usable capabilities`() = runTest {
        val rig = noRootRig()
        val usable = rig.pipeline.registry.availability.value.filterValues { it.isUsable }
        assertThat(usable.keys).containsExactly(T5Ids.SERVING, T5Ids.REG_STATE, T5Ids.NET_TYPE)
        assertThat(usable.values.map { it.providedBy }.distinct()).containsExactly(T5Ids.AOSP)
    }

    @Test
    fun `without root every bridge-only capability is unavailable with the no-root reason`() = runTest {
        val rig = noRootRig()
        val merged = rig.pipeline.registry.availability.value
        val bridgeOnly = CapabilityCatalog.entries.filter { DegradedCapabilities.bridgeOnly(it) }
        assertThat(bridgeOnly).isNotEmpty()
        for (descriptor in bridgeOnly + listOfNotNull(CapabilityCatalog[T5Ids.ROOT])) {
            val entry = merged[descriptor.id]
            assertWithMessage("entry for ${descriptor.id.value}").that(entry).isNotNull()
            assertWithMessage("status of ${descriptor.id.value}").that(entry?.status).isEqualTo(AvailabilityStatus.UNAVAILABLE)
            assertWithMessage("reason of ${descriptor.id.value}")
                .that(entry?.availability?.reasonKey).isEqualTo(BridgeHealthOverrides.NO_ROOT_REASON)
        }
    }

    @Test
    fun `a stale bridge probe never makes a bridge capability usable without root`() = runTest {
        val rig = noRootRig()
        // A backend still holds a probe result from an earlier run, when root was granted.
        rig.pipeline.putBridgeClaims()
        assertThat(rig.pipeline.registry.inputs.providers.map { it.meta.id }).contains(T5Ids.BRIDGE)

        val entry = rig.pipeline.registry[T5Ids.LOG_META]
        assertThat(entry?.status).isEqualTo(AvailabilityStatus.UNAVAILABLE)
        assertThat(entry?.availability?.reasonKey).isEqualTo(BridgeHealthOverrides.NO_ROOT_REASON)
        assertThat(entry?.decidedBy).isEqualTo(DecisionSource.RUNTIME_PROBE)
        // The identity request row is also reported by the Android radio interface 3.0 events, so it
        // is not a bridge-only row: the no-root rule leaves a claim for it alone, and the analyzer
        // stays blocked by the two rows that only the bridge gives.
        assertThat(ActivationPlanner.blockersOf(BundledAnalyzers.byId(T5Ids.LOG_ANALYZER), rig.pipeline.activationInputs()))
            .containsExactlyElementsIn(T5Ids.LOG_ANALYZER_BLOCKERS.filter { it.subject != T5Ids.LOG_IDENTITY_REQUEST.value })
    }

    @Test
    fun `without root an analyzer that needs modem log data is not activated and nothing throws`() = runTest {
        val rig = noRootRig()
        val inputs = rig.pipeline.activationInputs()
        val logAnalyzer = BundledAnalyzers.byId(T5Ids.LOG_ANALYZER)
        val frameworkAnalyzer = BundledAnalyzers.byId(T5Ids.FRAMEWORK_ANALYZER)

        assertThat(ActivationPlanner.blockersOf(logAnalyzer, inputs))
            .containsExactlyElementsIn(T5Ids.LOG_ANALYZER_BLOCKERS)
        // The framework still feeds analyzers that need only the framework.
        assertThat(ActivationPlanner.blockersOf(frameworkAnalyzer, inputs)).isEmpty()
    }

    @Test
    fun `without root no bundled analyzer that needs a bridge-only capability is activated`() = runTest {
        val rig = noRootRig()
        val inputs = rig.pipeline.activationInputs()
        val bundled = BundledAnalyzers.all()
        assertThat(bundled).isNotEmpty()
        var bridgeBound = 0
        for ((file, descriptor) in bundled) {
            // Every descriptor is evaluated; an exception fails the test with the file name.
            val blockers = try {
                ActivationPlanner.blockersOf(descriptor, inputs)
            } catch (e: RuntimeException) {
                throw AssertionError("Activation of $file threw", e)
            }
            val needsBridge = descriptor.requires.all.any { id ->
                val catalogEntry = CapabilityCatalog[id]
                catalogEntry != null && DegradedCapabilities.bridgeOnly(catalogEntry)
            }
            if (needsBridge) {
                bridgeBound++
                assertWithMessage("$file needs a bridge-only capability").that(blockers).isNotEmpty()
            }
        }
        // The check above must have covered at least the modem log analyzer.
        assertThat(bridgeBound).isAtLeast(1)
    }

    @Test
    fun `without root the feature of the modem log analyzer reads not available with a reason`() = runTest {
        val rig = noRootRig()
        val logAnalyzer = BundledAnalyzers.byId(T5Ids.LOG_ANALYZER)
        val resolution = RegistryFeatureResolver(rig.pipeline.registry).resolve(BundledAnalyzers.featureOf(logAnalyzer))

        assertThat(resolution).isInstanceOf(Resolution.Blocked::class.java)
        val blocked = resolution as Resolution.Blocked
        assertThat(blocked.capability).isIn(listOf(T5Ids.LOG_IDENTITY_REQUEST, T5Ids.LOG_REJECT, T5Ids.LOG_META))
        assertThat(blocked.status).isEqualTo(AvailabilityStatus.UNAVAILABLE)
        // The screen key always has a string.
        assertThat(ResolveReasons.all).contains(blocked.reasonKey)
        // The analyzer gives the user text for this state: "not available on this device".
        val text = logAnalyzer.unavailable.firstOrNull { it.state.status == blocked.status }?.reason
        assertThat(text).isNotNull()
        // The registry keeps the cause, which has its own text.
        assertThat(rig.pipeline.registry[T5Ids.LOG_META]?.availability?.reasonKey)
            .isEqualTo(BridgeHealthOverrides.NO_ROOT_REASON)
    }

    // ---- Without DIAG ----

    @Test
    fun `without DIAG the DIAG capabilities are unavailable and QMI and EFS2 stay as probed`() = runTest {
        val rig = rig(backgroundScope, RootCheck.GRANTED, probe = FakeDiagProbe(FakeDiagProbe.WITHOUT_DIAG))
        runCurrent()

        assertThat(rig.monitor.availability.value.state).isEqualTo(BridgeAvailabilityState.NO_DIAG)
        val registry = rig.pipeline.registry
        for (id in listOf(T5Ids.LOG_META, T5Ids.LOG_UMID, T5Ids.F3_MAP, T5Ids.RAW_DIAG)) {
            assertWithMessage("status of ${id.value}").that(registry[id]?.status).isEqualTo(AvailabilityStatus.UNAVAILABLE)
            assertWithMessage("reason of ${id.value}")
                .that(registry[id]?.availability?.reasonKey).isEqualTo(BridgeHealthOverrides.NO_DIAG_REASON)
        }
        for (id in listOf(T5Ids.EFS_READ, T5Ids.QMI_CONSOLE, T5Ids.ROOT)) {
            assertWithMessage("status of ${id.value}").that(registry[id]?.status).isEqualTo(AvailabilityStatus.AVAILABLE)
            assertWithMessage("provider of ${id.value}").that(registry[id]?.providedBy).isEqualTo(T5Ids.BRIDGE)
        }
        val inputs = rig.pipeline.activationInputs()
        assertThat(ActivationPlanner.blockersOf(BundledAnalyzers.byId(T5Ids.LOG_ANALYZER), inputs))
            .containsExactlyElementsIn(T5Ids.LOG_ANALYZER_BLOCKERS)
    }

    // ---- Recovery ----

    @Test
    fun `root granted later re-resolves the capabilities within 5 seconds without a restart`() = runTest {
        val rig = noRootRig()
        val registry = rig.pipeline.registry
        assertThat(registry[T5Ids.LOG_META]?.isUsable).isFalse()

        rig.root.result = RootCheck.GRANTED
        val begin = testScheduler.currentTime
        // The user comes back to the app after granting root.
        assertThat(rig.wiring.onForeground()).isTrue()
        withTimeout(RECOVERY_BUDGET_MS) {
            registry.availability.first { it[T5Ids.LOG_META]?.isUsable == true }
        }
        assertThat(testScheduler.currentTime - begin).isAtMost(RECOVERY_BUDGET_MS)
        runCurrent()

        assertThat(rig.connection.starts).isEqualTo(1)
        assertThat(rig.monitor.availability.value.state).isEqualTo(BridgeAvailabilityState.UP)
        assertThat(registry[T5Ids.LOG_META]?.providedBy).isEqualTo(T5Ids.BRIDGE)
        assertThat(registry[T5Ids.ROOT]?.status).isEqualTo(AvailabilityStatus.AVAILABLE)
        // The wiring released every capability it marked.
        assertThat(registry.inputs.runtime.values.none { it.probeId == BridgeHealthOverrides.PROBE_ID }).isTrue()

        val logAnalyzer = BundledAnalyzers.byId(T5Ids.LOG_ANALYZER)
        assertThat(ActivationPlanner.blockersOf(logAnalyzer, rig.pipeline.activationInputs())).isEmpty()
        val resolution = RegistryFeatureResolver(registry).resolve(BundledAnalyzers.featureOf(logAnalyzer))
        assertThat(resolution).isEqualTo(Resolution.Available(emptyList()))
        // The same pipeline objects did the whole run: no new registry, no restart.
        assertThat(rig.states).containsAtLeast(
            BridgeAvailabilityState.NO_ROOT,
            BridgeAvailabilityState.UP,
        ).inOrder()
    }

    @Test
    fun `the bridge coming up later re-resolves the capabilities within 5 seconds`() = runTest {
        val connection = FakeBridgeConnection(
            healthOnStart = BridgeHealth(BridgeState.DOWN, reason = "connect_failed"),
        )
        val rig = rig(backgroundScope, RootCheck.GRANTED, connection = connection)
        runCurrent()
        val registry = rig.pipeline.registry
        assertThat(rig.monitor.availability.value.state).isEqualTo(BridgeAvailabilityState.DOWN)
        // A bridge that is down claims nothing: its capabilities are not provided, never available.
        assertThat(registry[T5Ids.LOG_META]?.isUsable).isFalse()
        assertThat(ActivationPlanner.blockersOf(BundledAnalyzers.byId(T5Ids.LOG_ANALYZER), rig.pipeline.activationInputs()))
            .isNotEmpty()

        val begin = testScheduler.currentTime
        connection.emit(BridgeHealth(BridgeState.UP, sessionId = 2L))
        withTimeout(RECOVERY_BUDGET_MS) {
            registry.availability.first { it[T5Ids.LOG_META]?.isUsable == true }
        }
        assertThat(testScheduler.currentTime - begin).isAtMost(RECOVERY_BUDGET_MS)
        runCurrent()

        assertThat(rig.probe.probes).isEqualTo(1)
        assertThat(rig.monitor.availability.value.state).isEqualTo(BridgeAvailabilityState.UP)
        assertThat(ActivationPlanner.blockersOf(BundledAnalyzers.byId(T5Ids.LOG_ANALYZER), rig.pipeline.activationInputs()))
            .isEmpty()
    }

    @Test
    fun `losing the bridge again blocks the modem log analyzer again`() = runTest {
        val rig = rig(backgroundScope, RootCheck.GRANTED)
        runCurrent()
        val registry = rig.pipeline.registry
        assertThat(registry[T5Ids.LOG_META]?.isUsable).isTrue()

        rig.connection.emit(BridgeHealth(BridgeState.DOWN, reason = "peer_down"))
        runCurrent()

        assertThat(rig.monitor.availability.value.state).isEqualTo(BridgeAvailabilityState.DOWN)
        assertThat(registry[T5Ids.LOG_META]?.isUsable).isFalse()
        assertThat(ActivationPlanner.blockersOf(BundledAnalyzers.byId(T5Ids.LOG_ANALYZER), rig.pipeline.activationInputs()))
            .isNotEmpty()
        // The framework analyzer never stops.
        assertThat(ActivationPlanner.blockersOf(BundledAnalyzers.byId(T5Ids.FRAMEWORK_ANALYZER), rig.pipeline.activationInputs()))
            .isEmpty()
    }

    private companion object {
        /** The longest time from the recovery to the re-resolved capabilities. */
        const val RECOVERY_BUDGET_MS: Long = 5_000L

        const val MAX_STATES: Int = 256
    }
}
