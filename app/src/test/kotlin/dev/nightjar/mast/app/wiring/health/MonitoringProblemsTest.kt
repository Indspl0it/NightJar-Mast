package dev.nightjar.mast.app.wiring.health

import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.app.wiring.bringup.InstallFacts
import dev.nightjar.mast.app.wiring.detection.DetectionRuntime
import dev.nightjar.mast.app.wiring.monitoring.MonitoringServiceWiringModule
import dev.nightjar.mast.backend.bridgeclient.health.BridgeAvailability
import dev.nightjar.mast.backend.bridgeclient.health.BridgeAvailabilityState
import dev.nightjar.mast.backend.bridgeclient.health.DiagPresence
import dev.nightjar.mast.core.api.read.MonitoringPart
import dev.nightjar.mast.core.api.read.MonitoringState
import dev.nightjar.mast.core.api.read.ProblemAction
import dev.nightjar.mast.core.api.read.ProblemCause
import dev.nightjar.mast.core.api.read.SourceState
import dev.nightjar.mast.core.api.service.detection.PipelineHealth
import dev.nightjar.mast.detection.health.registry.PipelineHealthRegistry
import dev.nightjar.mast.recorder.budget.PinnedDataHealth
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.runTest
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

@OptIn(ExperimentalCoroutinesApi::class)
class MonitoringProblemsTest {

    private var now = 10_000_000L
    private val registry = PipelineHealthRegistry { now }
    private val feed = RegistryHealthFeed(registry, { now }, { java.time.ZoneOffset.UTC })

    private val up = BridgeAvailability(BridgeAvailabilityState.UP, diag = DiagPresence.PRESENT)

    private fun report(state: BridgeAvailabilityState, diag: DiagPresence = DiagPresence.UNKNOWN) =
        BridgeHealthSources.report(registry, BridgeAvailability(state, diag = diag))

    // ---- the rules, on registry states ----

    @Test
    fun aStockPhoneWithAWorkingBridgeHasNoProblem() = runTest {
        BridgeHealthSources.report(registry, up)

        val status = feed.health().first()

        assertThat(status.monitoring).isEqualTo(MonitoringState.LIVE)
        assertThat(status.problems).isEmpty()
    }

    @Test
    fun unknownNotAvailableAndConnectingStatesAreNeverProblems() {
        val unknown = mapOf(
            BridgeHealthSources.BRIDGE to PipelineHealth(SourceState.UNKNOWN, "x"),
            BridgeHealthSources.MODEM_DATA to PipelineHealth(SourceState.UNKNOWN, "x"),
            "hook:telephony" to PipelineHealth(SourceState.NOT_AVAILABLE, "x"),
            "correlator" to PipelineHealth(SourceState.UNKNOWN, "x"),
        )
        assertThat(MonitoringProblems.faultsOf(unknown)).isEmpty()

        val connecting = mapOf(
            BridgeHealthSources.BRIDGE to PipelineHealth(SourceState.OFF, BridgeHealthSources.REASON_BRIDGE_CONNECTING),
            BridgeHealthSources.MODEM_DATA to PipelineHealth(SourceState.OFF, BridgeHealthSources.REASON_MODEM_OFF),
        )
        assertThat(MonitoringProblems.faultsOf(connecting)).isEmpty()

        val noDiag = mapOf(
            BridgeHealthSources.BRIDGE to PipelineHealth(SourceState.LIVE),
            BridgeHealthSources.MODEM_DATA to PipelineHealth(SourceState.NOT_AVAILABLE, BridgeHealthSources.REASON_MODEM_NO_DIAG),
        )
        assertThat(MonitoringProblems.faultsOf(noDiag)).isEmpty()
    }

    @Test
    fun noRootIsOneRootProblemWithTheGrantAction() = runTest {
        report(BridgeAvailabilityState.NO_ROOT)

        val problems = feed.health().first().problems

        assertThat(problems.map { it.part }).containsExactly(MonitoringPart.ROOT)
        assertThat(problems.single().cause).isEqualTo(ProblemCause.NOT_GRANTED)
        assertThat(problems.single().action).isEqualTo(ProblemAction.GRANT_ROOT)
    }

    @Test
    fun aBridgeTheUserStoppedIsNotWatchingByChoiceWithNoRow() = runTest {
        report(BridgeAvailabilityState.STOPPED)

        val status = feed.health().first()

        assertThat(status.monitoring).isEqualTo(MonitoringState.BLIND)
        assertThat(status.problems).isEmpty()
    }

    @Test
    fun aDownBridgeIsOneBridgeProblemAndNotAlsoAModemLinkProblem() = runTest {
        report(BridgeAvailabilityState.DOWN)

        val problems = feed.health().first().problems

        assertThat(problems.map { it.part }).containsExactly(MonitoringPart.BRIDGE)
        assertThat(problems.single().cause).isEqualTo(ProblemCause.STOPPED)
        assertThat(problems.single().action).isEqualTo(ProblemAction.RESTART_MONITORING)
    }

    @Test
    fun aRefusedBridgeCouldNotStart() = runTest {
        report(BridgeAvailabilityState.REFUSED)

        assertThat(feed.health().first().problems.single().cause).isEqualTo(ProblemCause.FAILED_TO_START)
    }

    @Test
    fun aLiveBridgeWithADownModemLinkIsAModemLinkProblem() {
        val faults = MonitoringProblems.faultsOf(
            mapOf(
                BridgeHealthSources.BRIDGE to PipelineHealth(SourceState.LIVE),
                BridgeHealthSources.MODEM_DATA to PipelineHealth(SourceState.OFF, BridgeHealthSources.REASON_MODEM_OFF),
            ),
        )

        assertThat(faults.map { it.part }).containsExactly(MonitoringPart.MODEM_LINK)
        assertThat(faults.single().cause).isEqualTo(ProblemCause.LINK_DOWN)
        assertThat(faults.single().action).isEqualTo(ProblemAction.RESTART_MODEM)
    }

    @Test
    fun aDegradedCorrelatorIsAProblemSinceTheTimeItReported() = runTest {
        BridgeHealthSources.report(registry, up)
        val stoppedAt = now - 20 * 60_000L
        registry.report("correlator", PipelineHealth(SourceState.DEGRADED, "step_failed", lastDataMs = stoppedAt))

        val status = feed.health().first()

        assertThat(status.monitoring).isEqualTo(MonitoringState.DEGRADED)
        val problem = status.problems.single()
        assertThat(problem.part).isEqualTo(MonitoringPart.CORRELATOR)
        assertThat(problem.sinceMs).isEqualTo(stoppedAt)
        assertThat(problem.action).isEqualTo(ProblemAction.RESTART_MONITORING)
        // A degraded part still runs, so it is never "stopped".
        assertThat(problem.cause).isEqualTo(ProblemCause.PARTLY_FAILING)
    }

    @Test
    fun aProblemKeepsItsStartTimeWhileItLastsAndIsDroppedWhenThePartRecovers() = runTest {
        BridgeHealthSources.report(registry, up)
        registry.report("correlator", PipelineHealth(SourceState.DEGRADED, "step_failed"))
        val first = feed.health().first().problems.single().sinceMs
        assertThat(first).isEqualTo(now)

        now += 60_000L
        // A new report with the same cause and a later data time keeps the start.
        registry.report("correlator", PipelineHealth(SourceState.DEGRADED, "step_failed", lastDataMs = now))
        assertThat(feed.health().first().problems.single().sinceMs).isEqualTo(first)

        registry.report("correlator", PipelineHealth(SourceState.LIVE))
        assertThat(feed.health().first().problems).isEmpty()

        now += 60_000L
        registry.report("correlator", PipelineHealth(SourceState.DEGRADED, "step_failed"))
        assertThat(feed.health().first().problems.single().sinceMs).isEqualTo(now)
    }

    @Test
    fun theDetectorAnalyzersAndPolicyComponentsAreChecksAndProtectionThatArePartlyFailing() {
        val faults = MonitoringProblems.faultsOf(
            mapOf(
                BridgeHealthSources.BRIDGE to PipelineHealth(SourceState.LIVE),
                "analyzer:null_cipher@0" to PipelineHealth(SourceState.DEGRADED, "x"),
                "detector_scheduler" to PipelineHealth(SourceState.DEGRADED, "x"),
                "policy.reconcile" to PipelineHealth(SourceState.DEGRADED, "x"),
                "policy.place" to PipelineHealth(SourceState.DEGRADED, "x"),
            ),
        )
        assertThat(faults.map { it.part }).containsExactly(MonitoringPart.CHECKS, MonitoringPart.PROTECTION).inOrder()
        assertThat(faults.map { it.cause }.toSet()).containsExactly(ProblemCause.PARTLY_FAILING)
        assertThat(faults.map { it.action }.toSet()).containsExactly(ProblemAction.RESTART_MONITORING)
    }

    @Test
    fun aLostModemLogStreamWhileTheModemDataIsLiveIsAFaultAndTheStateAgrees() = runTest {
        BridgeHealthSources.report(registry, up)
        // The bridge reports a lost stream as silent, detail "diag_silent".
        registry.report("diag_stream", PipelineHealth(SourceState.OFF, "health_detail_diag_silent"))

        val status = feed.health().first()

        assertThat(status.monitoring).isEqualTo(MonitoringState.DEGRADED)
        val problem = status.problems.single()
        assertThat(problem.part).isEqualTo(MonitoringPart.MODEM_LOGS)
        assertThat(problem.cause).isEqualTo(ProblemCause.STOPPED)
        assertThat(problem.action).isEqualTo(ProblemAction.RESTART_MONITORING)
    }

    @Test
    fun encryptedModemLogsAndAPhoneWithoutDiagStayNeutral() = runTest {
        // Encrypted logs: neutral also when a stream reports off.
        BridgeHealthSources.report(registry, up)
        registry.report("f3_decoder", PipelineHealth(SourceState.OFF, "health_detail_encrypted_logs"))
        assertThat(feed.health().first().monitoring).isEqualTo(MonitoringState.LIVE)
        assertThat(feed.health().first().problems).isEmpty()

        // No DIAG on this phone: the modem data is not available, so a stream that is off is no fault.
        val noDiag = MonitoringProblems.faultsOf(
            mapOf(
                BridgeHealthSources.BRIDGE to PipelineHealth(SourceState.LIVE),
                BridgeHealthSources.MODEM_DATA to
                    PipelineHealth(SourceState.NOT_AVAILABLE, BridgeHealthSources.REASON_MODEM_NO_DIAG),
                "diag_stream" to PipelineHealth(SourceState.OFF, "health_detail_lost"),
            ),
        )
        assertThat(noDiag).isEmpty()
    }

    @Test
    fun aMissingQdbNoMaskAndLogsHeldByAnotherToolStayNeutralOnALivePhone() = runTest {
        // The details the bridge sends: a missing qdb is a limit of the firmware, "no mask" says only
        // that no mask set was handed over, and another tool of the user can hold the modem logs.
        BridgeHealthSources.report(registry, up)
        registry.report("qdb", PipelineHealth(SourceState.OFF, "health_detail_missing"))
        registry.report("log_mask", PipelineHealth(SourceState.OFF, "health_detail_no_mask"))
        registry.report("diag_stream", PipelineHealth(SourceState.OFF, "health_detail_log_in_use_by_other_tool"))

        val status = feed.health().first()

        assertThat(status.monitoring).isEqualTo(MonitoringState.LIVE)
        assertThat(status.problems).isEmpty()
    }

    @Test
    fun aBridgeTheUserStoppedIsNotWatchingWithNoRowAlsoWhileOtherPartsRun() = runTest {
        report(BridgeAvailabilityState.STOPPED)
        registry.report("correlator", PipelineHealth(SourceState.LIVE))

        val status = feed.health().first()

        assertThat(status.monitoring).isEqualTo(MonitoringState.BLIND)
        assertThat(status.problems).isEmpty()
        assertThat(feed.monitoring().first()).isEqualTo(MonitoringState.BLIND)
    }

    @Test
    fun aRefusedOrStoppedMonitoringServiceIsAServiceRowWithRestartAndTheStateAgrees() = runTest {
        BridgeHealthSources.report(registry, up)

        registry.report(
            MonitoringServiceWiringModule.HEALTH_COMPONENT,
            PipelineHealth(SourceState.OFF, MonitoringServiceWiringModule.REASON_REFUSED),
        )
        val refused = feed.health().first()
        assertThat(refused.monitoring).isEqualTo(MonitoringState.DEGRADED)
        assertThat(refused.problems.single().part).isEqualTo(MonitoringPart.SERVICE)
        assertThat(refused.problems.single().cause).isEqualTo(ProblemCause.FAILED_TO_START)
        assertThat(refused.problems.single().action).isEqualTo(ProblemAction.RESTART_MONITORING)

        registry.report(
            MonitoringServiceWiringModule.HEALTH_COMPONENT,
            PipelineHealth(SourceState.OFF, MonitoringServiceWiringModule.REASON_STOPPED),
        )
        val stopped = feed.health().first()
        assertThat(stopped.monitoring).isEqualTo(MonitoringState.DEGRADED)
        assertThat(stopped.problems.single().part).isEqualTo(MonitoringPart.SERVICE)
        assertThat(stopped.problems.single().cause).isEqualTo(ProblemCause.STOPPED)

        // Switched off by the user: a choice, no row, no fault.
        registry.report(
            MonitoringServiceWiringModule.HEALTH_COMPONENT,
            PipelineHealth(SourceState.OFF, MonitoringServiceWiringModule.REASON_OFF),
        )
        val off = feed.health().first()
        assertThat(off.monitoring).isEqualTo(MonitoringState.LIVE)
        assertThat(off.problems).isEmpty()
    }

    @Test
    fun checksThatDidNotLoadFailedToStartAndAnAnalyzerOffAfterFailuresIsPartlyFailing() {
        val base = mapOf(
            BridgeHealthSources.BRIDGE to PipelineHealth(SourceState.LIVE),
            BridgeHealthSources.MODEM_DATA to PipelineHealth(SourceState.LIVE),
        )
        val notLoaded = MonitoringProblems.faultsOf(
            base + (DetectionRuntime.HEALTH_COMPONENT to PipelineHealth(SourceState.OFF, DetectionRuntime.REASON_LOAD_FAILED)),
        )
        assertThat(notLoaded.single().part).isEqualTo(MonitoringPart.CHECKS)
        assertThat(notLoaded.single().cause).isEqualTo(ProblemCause.FAILED_TO_START)

        val oneOff = MonitoringProblems.faultsOf(
            base + ("analyzer:null_cipher@0" to PipelineHealth(SourceState.OFF, "health_detail_failures")),
        )
        assertThat(oneOff.single().part).isEqualTo(MonitoringPart.CHECKS)
        assertThat(oneOff.single().cause).isEqualTo(ProblemCause.PARTLY_FAILING)
    }

    @Test
    fun anOffHookAndAnOffUnmappedComponentAreNotJudged() {
        val faults = MonitoringProblems.faultsOf(
            mapOf(
                BridgeHealthSources.BRIDGE to PipelineHealth(SourceState.LIVE),
                BridgeHealthSources.MODEM_DATA to PipelineHealth(SourceState.LIVE),
                "hook:telephony" to PipelineHealth(SourceState.OFF, "health_detail_killed"),
                "monitoring_service" to PipelineHealth(SourceState.OFF, "x"),
                "policy.reconcile" to PipelineHealth(SourceState.OFF, "x"),
            ),
        )
        assertThat(faults).isEmpty()
    }

    // ---- the pinned-data warning ----

    @Test
    fun theSavedDataWarningDoesNotMakeMonitoringDegradedAndGivesNoProblem() = runTest {
        BridgeHealthSources.report(registry, up)
        registry.report(
            PinnedDataHealth.COMPONENT,
            PinnedDataHealth.healthOf(overLimit = true),
        )

        val status = feed.health().first()

        assertThat(status.monitoring).isEqualTo(MonitoringState.LIVE)
        assertThat(status.problems).isEmpty()
        // The Health screen still reads the warning from the sources.
        assertThat(status.sources.single { it.sourceId == PinnedDataHealth.COMPONENT }.state)
            .isEqualTo(SourceState.DEGRADED)
        assertThat(feed.monitoring().first()).isEqualTo(MonitoringState.LIVE)
    }

    @Test
    fun theSavedDataComponentNeverCountsAsAnotherPartThatStillRuns() = runTest {
        report(BridgeAvailabilityState.DOWN)
        registry.report(PinnedDataHealth.COMPONENT, PinnedDataHealth.healthOf(overLimit = false))

        // Nothing watches: only the data store runs. That is Not watching, not Limited.
        assertThat(feed.health().first().monitoring).isEqualTo(MonitoringState.BLIND)
    }

    @Test
    fun aRealFaultStillDegradesNextToTheSavedDataWarning() = runTest {
        BridgeHealthSources.report(registry, up)
        registry.report(PinnedDataHealth.COMPONENT, PinnedDataHealth.healthOf(overLimit = true))
        registry.report("correlator", PipelineHealth(SourceState.DEGRADED, "step_failed"))

        assertThat(feed.health().first().monitoring).isEqualTo(MonitoringState.DEGRADED)
    }

    // ---- when monitoring started ----

    @Test
    fun monitoringStartIsNullUntilTheBridgeIsLiveThenSetAndMovesOnTheNextStart() = runTest {
        assertThat(feed.health().first().monitoringSinceMs).isNull()

        report(BridgeAvailabilityState.CONNECTING)
        assertThat(feed.health().first().monitoringSinceMs).isNull()

        now += 5_000L
        BridgeHealthSources.report(registry, up)
        val started = feed.health().first().monitoringSinceMs
        assertThat(started).isEqualTo(now)

        // The same live state again does not move it.
        now += 5_000L
        registry.report("correlator", PipelineHealth(SourceState.LIVE))
        assertThat(feed.health().first().monitoringSinceMs).isEqualTo(started)

        // The bridge drops: the last start stays. It moves when the bridge is live again.
        now += 5_000L
        report(BridgeAvailabilityState.DOWN)
        assertThat(feed.health().first().monitoringSinceMs).isEqualTo(started)
        now += 5_000L
        BridgeHealthSources.report(registry, up)
        assertThat(feed.health().first().monitoringSinceMs).isEqualTo(now)
    }

    // ---- boot module and LSPosed hook ----

    @Test
    fun theBootModuleAndTheHookAreSourcesThatReadLiveOrOff() = runTest {
        BridgeHealthSources.report(registry, up)
        val withBoth = RegistryHealthFeed(
            registry, { now }, { java.time.ZoneOffset.UTC },
            access = flowOf(InstallFacts(moduleActive = true, hookLoaded = false)),
        )

        val status = withBoth.health().first { s -> s.sources.any { it.sourceId == MonitoringProblems.SOURCE_BOOT_MODULE } }

        assertThat(status.sources.single { it.sourceId == MonitoringProblems.SOURCE_BOOT_MODULE }.state)
            .isEqualTo(SourceState.LIVE)
        assertThat(status.sources.single { it.sourceId == MonitoringProblems.SOURCE_HOOK }.state)
            .isEqualTo(SourceState.OFF)
    }

    @Test
    fun aMissingBootModuleAndHookAreNeutral() = runTest {
        BridgeHealthSources.report(registry, up)
        val none = RegistryHealthFeed(
            registry, { now }, { java.time.ZoneOffset.UTC },
            access = flowOf(InstallFacts.NONE),
        )

        val status = none.health().first { s -> s.sources.any { it.sourceId == MonitoringProblems.SOURCE_HOOK } }

        assertThat(status.monitoring).isEqualTo(MonitoringState.LIVE)
        assertThat(status.problems).isEmpty()
        assertThat(status.sources.map { it.state }.filter { it == SourceState.DEGRADED }).isEmpty()
    }

    @Test
    fun healthDoesNotWaitForTheInstallFacts() = runTest {
        BridgeHealthSources.report(registry, up)
        // A flow that never emits models a root read that hangs.
        val hung = RegistryHealthFeed(
            registry, { now }, { java.time.ZoneOffset.UTC },
            access = flow { awaitCancellation() },
        )

        val status = hung.health().first()

        assertThat(status.monitoring).isEqualTo(MonitoringState.LIVE)
        assertThat(status.sources.map { it.sourceId })
            .containsNoneOf(MonitoringProblems.SOURCE_BOOT_MODULE, MonitoringProblems.SOURCE_HOOK)
    }

    @Test
    fun anUnknownInstallStateGivesNoSources() {
        assertThat(AccessSources.sourcesOf(null)).isEmpty()
    }

    // ---- the tracker with two threads ----

    @Test
    fun twoThreadsThatResolveTheSameFaultAgreeOnItsStartTime() {
        // The clock moves on each read, so a tracker that is not atomic gives each thread its own
        // start time. Only one settled value may win.
        val clock = java.util.concurrent.atomic.AtomicLong(1_000L)
        val tracker = ProblemTracker { clock.incrementAndGet() }
        val fault = MonitoringProblems.Fault(MonitoringPart.CORRELATOR, ProblemCause.STOPPED, ProblemAction.RESTART_MONITORING)
        val threads = 8
        val pool = Executors.newFixedThreadPool(threads)
        val ready = CountDownLatch(threads)
        val go = CountDownLatch(1)
        val results = java.util.concurrent.ConcurrentLinkedQueue<Long>()
        try {
            repeat(threads) {
                pool.execute {
                    ready.countDown()
                    go.await()
                    results += tracker.resolve(listOf(fault), bridgeLive = true).problems.single().sinceMs
                }
            }
            assertThat(ready.await(5, TimeUnit.SECONDS)).isTrue()
            go.countDown()
        } finally {
            pool.shutdown()
        }
        assertThat(pool.awaitTermination(5, TimeUnit.SECONDS)).isTrue()
        clock.set(9_000L)
        assertThat(results).hasSize(threads)
        assertThat(results.toSet()).hasSize(1)
        assertThat(tracker.resolve(listOf(fault), bridgeLive = true).problems.single().sinceMs).isEqualTo(results.first())
    }

    // ---- start times without a screen that collects ----

    @Test
    fun theStartTimesAreRecordedWhileNoScreenCollectsTheHealth() = runTest {
        val job = feed.start(backgroundScope)
        assertThat(job).isNotNull()
        testScheduler.runCurrent()

        val liveAt = now
        BridgeHealthSources.report(registry, up)
        testScheduler.runCurrent()

        now += 10 * 60_000L
        val stoppedAt = now
        registry.report("correlator", PipelineHealth(SourceState.DEGRADED, "step_failed"))
        testScheduler.runCurrent()

        // The screen opens much later: the rows show when each thing happened, not when it opened.
        now += 60 * 60_000L
        val status = feed.health().first()

        assertThat(status.monitoringSinceMs).isEqualTo(liveAt)
        assertThat(status.problems.single().sinceMs).isEqualTo(stoppedAt)
    }

    @Test
    fun theRegistryNotLiveTimeIsTheStartOfABridgeProblem() = runTest {
        val downAt = now
        report(BridgeAvailabilityState.DOWN)

        now += 30 * 60_000L
        val problem = feed.health().first().problems.single()

        assertThat(problem.part).isEqualTo(MonitoringPart.BRIDGE)
        assertThat(problem.sinceMs).isEqualTo(downAt)
    }

    @Test
    fun aBridgeHealthEventKeyMapsToTheBridgePart() {
        assertThat(MonitoringProblems.partOf("bridge@0")).isEqualTo(MonitoringPart.BRIDGE)
        assertThat(MonitoringProblems.partOf("bridge:session")).isEqualTo(MonitoringPart.BRIDGE)
    }
}
