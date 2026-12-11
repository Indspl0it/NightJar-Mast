package dev.nightjar.mast.core.api.fakes.service

import app.cash.turbine.test
import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.core.api.action.RevertResult
import dev.nightjar.mast.core.api.model.detection.GateId
import dev.nightjar.mast.core.api.model.detection.GateResult
import dev.nightjar.mast.core.api.model.detection.Incident
import dev.nightjar.mast.core.api.model.detection.IncidentId
import dev.nightjar.mast.core.api.model.detection.IncidentType
import dev.nightjar.mast.core.api.model.detection.UserVerdict
import dev.nightjar.mast.core.api.model.detection.Verdict
import dev.nightjar.mast.core.api.model.detection.testFinding
import dev.nightjar.mast.core.api.model.policy.Level
import dev.nightjar.mast.core.api.model.policy.LockdownEnd
import dev.nightjar.mast.core.api.read.IncidentChange
import dev.nightjar.mast.core.api.read.SourceState
import dev.nightjar.mast.core.api.read.TimeSpan
import dev.nightjar.mast.core.api.service.control.AlertRequest
import dev.nightjar.mast.core.api.service.control.BridgeState
import dev.nightjar.mast.core.api.service.control.ReconcileReason
import dev.nightjar.mast.core.api.service.detection.FeatureAvailability
import dev.nightjar.mast.core.api.service.detection.GapReason
import dev.nightjar.mast.core.api.service.detection.MonitoringGap
import dev.nightjar.mast.core.api.service.detection.PinResult
import dev.nightjar.mast.core.api.service.detection.PipelineHealth
import dev.nightjar.mast.core.api.service.detection.ProbeOutcome
import dev.nightjar.mast.core.api.service.platform.DownloadRequest
import dev.nightjar.mast.core.api.service.platform.DownloadResult
import dev.nightjar.mast.core.api.service.platform.ExportRequest
import dev.nightjar.mast.core.api.service.platform.ExportResult
import dev.nightjar.mast.core.api.service.platform.ExportedRecord
import dev.nightjar.mast.core.api.service.platform.PrefCodec
import dev.nightjar.mast.core.api.service.platform.PrefKey
import dev.nightjar.mast.core.api.service.platform.Verification
import dev.nightjar.mast.dal.api.capability.Availability
import dev.nightjar.mast.dal.api.capability.AvailabilityConfidence
import dev.nightjar.mast.dal.api.capability.AvailabilityStatus
import dev.nightjar.mast.dal.api.capability.CapabilityId
import dev.nightjar.mast.dal.api.capability.CapabilityRequirement
import dev.nightjar.mast.dal.api.plugin.SimSlot
import dev.nightjar.mast.dal.api.plugin.TxnId
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import kotlin.test.assertFailsWith
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.seconds

/** Behaviour of the service fakes beyond the shared contract. Identifiers are synthetic. */
@OptIn(ExperimentalCoroutinesApi::class)
class ServiceFakesTest {
    @get:Rule
    val tmp = TemporaryFolder()

    private val sim0 = SimSlot(0)
    private val sim1 = SimSlot(1)

    // ---- Clock -------------------------------------------------------------------------------

    @Test
    fun theClockMovesOnlyByHand() {
        val clock = FakeClock(startElapsedNs = 5, startWallMs = 1_000)
        clock.advance(2.seconds)
        assertThat(clock.elapsedNs()).isEqualTo(2_000_000_005L)
        assertThat(clock.wallMs()).isEqualTo(3_000L)

        clock.setWall(0)
        assertThat(clock.elapsedNs()).isEqualTo(2_000_000_005L)
        clock.advanceMs(Long.MAX_VALUE)
        assertThat(clock.elapsedNs()).isEqualTo(Long.MAX_VALUE)
        assertFailsWith<IllegalArgumentException> { clock.advance((-1).seconds) }
    }

    // ---- Capability registry and probe -------------------------------------------------------

    private fun availability(status: AvailabilityStatus, reason: String = "r") =
        Availability(status, reason, requiredLevel = null, confidence = AvailabilityConfidence.PROBED)

    @Test
    fun resolveIsUnknownBeforeTheFirstMergeAndBlocksUnknownIds() {
        val registry = FakeCapabilityRegistry()
        val a = CapabilityId("obs.raw.diag")
        assertThat(registry.resolve(CapabilityRequirement(all = setOf(a)))).isEqualTo(FeatureAvailability.Unknown)

        registry.setAvailability(emptyMap())
        val result = registry.resolve(CapabilityRequirement(all = setOf(a)))
        assertThat(result).isInstanceOf(FeatureAvailability.Unavailable::class.java)
        assertThat((result as FeatureAvailability.Unavailable).reasonKey)
            .isEqualTo(FakeCapabilityRegistry.REASON_UNKNOWN_CAPABILITY)
        assertThat(registry.resolve(CapabilityRequirement())).isEqualTo(FeatureAvailability.Available())
    }

    @Test
    fun resolveChecksAllAndAnyAndListsDegraded() {
        val registry = FakeCapabilityRegistry()
        val a = CapabilityId("obs.raw.diag")
        val b = CapabilityId("obs.efs.read")
        val c = CapabilityId("sys.root")
        registry.set(a, availability(AvailabilityStatus.AVAILABLE))
        registry.set(b, availability(AvailabilityStatus.DEGRADED))
        registry.set(c, availability(AvailabilityStatus.NEEDS_INSTALL, "needs_boot_module"))

        assertThat(registry.resolve(CapabilityRequirement(all = setOf(a, b))))
            .isEqualTo(FeatureAvailability.Available(setOf(b)))
        val blocked = registry.resolve(CapabilityRequirement(all = setOf(a, c))) as FeatureAvailability.Unavailable
        assertThat(blocked.blockedBy).isEqualTo(c)
        assertThat(blocked.status).isEqualTo(AvailabilityStatus.NEEDS_INSTALL)
        assertThat(registry.resolve(CapabilityRequirement(any = setOf(c, a)))).isEqualTo(FeatureAvailability.Available())
        val none = registry.resolve(CapabilityRequirement(any = setOf(c))) as FeatureAvailability.Unavailable
        assertThat(none.reasonKey).isEqualTo("needs_boot_module")
    }

    @Test
    fun aConcurrentProbeCallJoinsTheRunningProbe() = runTest {
        val gate = CompletableDeferred<Unit>()
        val outcome = ProbeOutcome(true, null, emptySet(), emptyList(), 0, 1)
        val probe = FakeProbeService {
            gate.await()
            outcome
        }

        val first = async { probe.runProbe() }
        val second = async { probe.runProbe() }
        runCurrent()
        gate.complete(Unit)

        assertThat(first.await()).isEqualTo(outcome)
        assertThat(second.await()).isEqualTo(outcome)
        assertThat(probe.runs).isEqualTo(1)
        assertThat(probe.lastProbe.value).isEqualTo(outcome)
    }

    // ---- Context, baselines, findings --------------------------------------------------------

    @Test
    fun contextIsUnknownUntilSetAndGatesDefaultToNotFired() {
        val context = FakeContextService()
        assertThat(context.context(sim0).value).isNull()
        assertFailsWith<IllegalArgumentException> { context.context(SimSlot.DEVICE) }

        val gates = context.gates(sim0)
        assertThat(gates.evaluate(GateId.ATTACH_WINDOW, 0).fired).isFalse()
        gates.set(GateResult(GateId.ATTACH_WINDOW, fired = true, explanationKey = "gate_attach_window", evidence = emptyMap()))
        assertThat(context.gates(sim0).evaluate(GateId.ATTACH_WINDOW, 0).fired).isTrue()
        assertThat(context.gates(sim1).evaluate(GateId.ATTACH_WINDOW, 0).fired).isFalse()
    }

    @Test
    fun anUnknownSimIsStillLearning() {
        val baselines = FakeBaselineQuery()
        assertThat(baselines.learning(sim0)).isTrue()
        baselines.setLearning(sim0, false)
        assertThat(baselines.learning(sim0)).isFalse()
        assertThat(baselines.learning(sim1)).isTrue()
    }

    @Test
    fun aFullFindingQueueSuspendsTheProducer() = runTest {
        val sink = FakeFindingSink(capacity = 1)
        sink.submit(listOf(testFinding()))

        val second = launch { sink.submit(listOf(testFinding(tsElapsedNs = 2_000))) }
        runCurrent()
        assertThat(second.isCompleted).isFalse()

        assertThat(sink.drain()).hasSize(1)
        runCurrent()
        assertThat(second.isCompleted).isTrue()
        assertThat(sink.received).hasSize(2)
    }

    // ---- Incident feed and rules -------------------------------------------------------------

    private fun incident(id: Long, verdict: Verdict, open: Boolean = true, atMs: Long = FakeClock.DEFAULT_WALL_MS) = Incident(
        id = IncidentId(id),
        type = IncidentType.ENCRYPTION_OFF,
        verdict = verdict,
        verdictBeforeGates = verdict,
        sims = setOf(sim0),
        cells = emptyList(),
        startNs = 0,
        endNs = 0,
        startEpochMs = atMs,
        endEpochMs = atMs,
        open = open,
        foldCount = 1,
        signals = emptyList(),
        gatesApplied = emptySet(),
        actionsTaken = emptyList(),
        userVerdict = UserVerdict.NONE,
        reviewed = false,
    )

    @Test
    fun theFeedIsNotAllClearBeforeItIsReady() = runTest {
        val feed = FakeIncidentFeed()
        feed.upsert(incident(1, Verdict.LIKELY_ATTACK))

        assertThat(feed.ready.value).isFalse()
        assertThat(feed.worstOpen24h.value).isNull()
        feed.markReady()
        assertThat(feed.worstOpen24h.value).isEqualTo(Verdict.LIKELY_ATTACK)
    }

    @Test
    fun theFeedEmitsOpenedUpdatedAndClosed() = runTest {
        val feed = FakeIncidentFeed()
        feed.changes().test {
            feed.upsert(incident(1, Verdict.INFO))
            assertThat(awaitItem().change).isEqualTo(IncidentChange.OPENED)
            feed.upsert(incident(1, Verdict.WORTH_A_LOOK))
            val updated = awaitItem()
            assertThat(updated.change).isEqualTo(IncidentChange.UPDATED)
            assertThat(updated.previousVerdict).isEqualTo(Verdict.INFO)
            feed.upsert(incident(1, Verdict.WORTH_A_LOOK, open = false))
            assertThat(awaitItem().change).isEqualTo(IncidentChange.CLOSED)
        }
        assertThat(feed.open.value).isEmpty()
    }

    @Test
    fun worstOpen24hIgnoresOlderIncidents() = runTest {
        val clock = FakeClock()
        val feed = FakeIncidentFeed(clock)
        feed.markReady()
        feed.upsert(incident(1, Verdict.LIKELY_ATTACK))
        feed.upsert(incident(2, Verdict.INFO, atMs = clock.wallMs() + 2.hours.inWholeMilliseconds))

        clock.advance(25.hours)
        feed.refresh()

        assertThat(feed.worstOpen24h.value).isEqualTo(Verdict.INFO)
    }

    @Test
    fun aRuleThatThrowsGivesNull() {
        val rule = FakeCorrelationRule { _, _ -> error("broken rule") }
        val candidate = dev.nightjar.mast.core.api.service.detection.IncidentCandidate(
            IncidentType.ENCRYPTION_OFF, setOf(sim0), "lte:001-01:1", emptyList(), 0, 0,
        )
        assertThat(rule.match(candidate, emptyList())).isNull()
    }

    // ---- Health and recorder -----------------------------------------------------------------

    @Test
    fun blindSpotsListSilentAndNotLiveComponents() {
        val clock = FakeClock()
        val health = FakeHealthRegistry(clock)
        health.expect("bridge_client")
        clock.advanceMs(10)
        health.report("framework_provider", PipelineHealth(SourceState.OFF, reasonKey = "permission_missing"))
        health.report("recorder", PipelineHealth(SourceState.LIVE))

        assertThat(health.blindSpots.value.map { it.component }).containsExactly("bridge_client", "framework_provider").inOrder()

        health.report("bridge_client", PipelineHealth(SourceState.LIVE))
        health.report("framework_provider", PipelineHealth(SourceState.LIVE))
        assertThat(health.blindSpots.value).isEmpty()
    }

    @Test
    fun badComponentIdsAreDropped() {
        val health = FakeHealthRegistry()
        health.report(" ", PipelineHealth(SourceState.LIVE))
        health.report("x".repeat(65), PipelineHealth(SourceState.LIVE))

        assertThat(health.statuses.value).isEmpty()
        assertThat(health.droppedReports).isEqualTo(2L)
    }

    @Test
    fun pinsMergeAndOtherResultsChangeNothing() = runTest {
        val recorder = FakeRecorderControl(maxPins = 2)
        assertThat(recorder.pin(TimeSpan(10, 20))).isEqualTo(PinResult.NO_DATA)

        recorder.dataSpans = listOf(TimeSpan(0, 1_000))
        assertThat(recorder.pin(TimeSpan(10, 20))).isEqualTo(PinResult.PINNED)
        assertThat(recorder.pin(TimeSpan(12, 18))).isEqualTo(PinResult.ALREADY_PINNED)
        assertThat(recorder.pin(TimeSpan(15, 30))).isEqualTo(PinResult.PINNED)
        assertThat(recorder.pins).containsExactly(TimeSpan(10, 30))
        assertThat(recorder.pin(TimeSpan(100, 200))).isEqualTo(PinResult.PINNED)
        assertThat(recorder.pin(TimeSpan(300, 400))).isEqualTo(PinResult.PIN_QUOTA_FULL)
        recorder.failNextPin()
        assertThat(recorder.pin(TimeSpan(25, 50))).isEqualTo(PinResult.FAILED)
        assertThat(recorder.pins).containsExactly(TimeSpan(10, 30), TimeSpan(100, 200)).inOrder()
    }

    @Test
    fun gapsEmitKeptThenNewOnes() = runTest {
        val recorder = FakeRecorderControl()
        recorder.addGap(MonitoringGap(TimeSpan(0, 10), GapReason.BRIDGE_DOWN))
        recorder.gaps().test {
            assertThat(awaitItem().reason).isEqualTo(GapReason.BRIDGE_DOWN)
            recorder.addGap(MonitoringGap(TimeSpan(20, 30), GapReason.MODEM_RESTART))
            assertThat(awaitItem().reason).isEqualTo(GapReason.MODEM_RESTART)
        }
    }

    // ---- Policy, reconciler, enforcement, notifier, bridge -----------------------------------

    @Test
    fun lockdownHereWithoutAPlaceRunsUntilStoppedAndEndRestoresTheLevel() = runTest {
        val policy = FakePolicyEngine()
        policy.setLevel(sim0, Level.GUARD)
        policy.lockdown(null, LockdownEnd.HERE)

        assertThat(policy.level(sim0).value.lockdown?.end).isEqualTo(LockdownEnd.UNTIL_STOPPED)
        assertThat(policy.level(sim1).value.level).isEqualTo(Level.LOCKDOWN)

        policy.endLockdown()
        assertThat(policy.level(sim0).value.level).isEqualTo(Level.GUARD)
        assertThat(policy.level(sim1).value.level).isEqualTo(Level.WATCH)
        assertThat(policy.level(sim0).value.lockdown).isNull()
    }

    @Test
    fun overridesSitOnTopOfThePresetAndNullRemovesThem() = runTest {
        val policy = FakePolicyEngine()
        policy.setOverride(sim0, "block_2g", "on")
        assertThat(policy.desired.value.single().value).isEqualTo("on")
        policy.setOverride(sim0, "block_2g", null)
        assertThat(policy.desired.value).isEmpty()
        assertFailsWith<IllegalArgumentException> { policy.setOverride(SimSlot(5), "block_2g", "on") }
    }

    @Test
    fun requestsDuringARunJoinIntoOneMoreRun() {
        val reconciler = FakeReconciler()
        reconciler.requestRun(ReconcileReason.BOOT)
        reconciler.runActive = true
        reconciler.requestRun(ReconcileReason.TRIGGER)
        reconciler.requestRun(ReconcileReason.USER)
        reconciler.finishRun()

        assertThat(reconciler.runs).isEqualTo(2)
        assertThat(reconciler.requests).hasSize(3)
    }

    @Test
    fun restoreEverythingRevertsNewestFirstAndReportsFailures() = runTest {
        val enforcement = FakeEnforcementControl()
        enforcement.recordApplied(TxnId(1))
        enforcement.recordApplied(TxnId(2))
        enforcement.recordApplied(TxnId(3))
        enforcement.revertResults[TxnId(1)] = RevertResult.Failed("modem error")

        val progress = enforcement.restoreEverything().toList()

        assertThat(progress.dropLast(1).map { it.current }).containsExactly(TxnId(3), TxnId(2), TxnId(1)).inOrder()
        val last = progress.last()
        assertThat(last.finished).isTrue()
        assertThat(last.reverted).isEqualTo(2)
        assertThat(last.failed).containsExactly(TxnId(1))
        assertThat(enforcement.appliedTxns).containsExactly(TxnId(1))
    }

    @Test
    fun oneNotificationPerIncident() = runTest {
        val notifier = FakeNotifier()
        val alert = AlertRequest(IncidentId(7), IncidentType.ENCRYPTION_OFF, Verdict.WORTH_A_LOOK, sim0, openedMs = 0)
        notifier.post(alert)
        notifier.post(alert.copy(verdict = Verdict.LIKELY_ATTACK))
        notifier.resolve(IncidentId(7))
        notifier.resolve(IncidentId(8))

        assertThat(notifier.notifications).hasSize(1)
        assertThat(notifier.notifications.getValue(IncidentId(7)).alert.verdict).isEqualTo(Verdict.LIKELY_ATTACK)
        assertThat(notifier.notifications.getValue(IncidentId(7)).resolved).isTrue()
        notifier.cancel(IncidentId(7))
        assertThat(notifier.notifications).isEmpty()
    }

    @Test
    fun bridgeRestartFailsAtOnceWithoutAWait() = runTest {
        val bridge = FakeBridgeControl()
        bridge.startSucceeds = false
        bridge.restart()

        assertThat(bridge.state.value).isEqualTo(BridgeState.FAILED)

        bridge.startSucceeds = true
        bridge.start()
        assertThat(bridge.state.value).isEqualTo(BridgeState.RUNNING)
        bridge.available = false
        bridge.stop()
        bridge.start()
        assertThat(bridge.state.value).isEqualTo(BridgeState.UNAVAILABLE)
    }

    // ---- Platform: preferences, faults, verifier, exporter, downloads -------------------------

    @Test
    fun aCorruptStoredPreferenceReadsAsTheDefault() = runTest {
        val prefs = FakePreferenceStore()
        val key = PrefKey("alerts.quiet", default = false, codec = PrefCodec.BOOLEAN)
        assertThat(prefs.get(key).first()).isFalse()
        prefs.set(key, true)
        assertThat(prefs.get(key).first()).isTrue()
        prefs.setRaw("alerts.quiet", "maybe")
        assertThat(prefs.get(key).first()).isFalse()
    }

    @Test
    fun onlyARegisteredUnchangedFileIsValid() = runTest {
        val verifier = FakeSignedDataVerifier()
        val file = tmp.newFile("towers.db").apply { writeBytes(byteArrayOf(1, 2, 3)) }
        val sig = tmp.newFile("towers.db.sig").apply { writeBytes(ByteArray(64)) }

        assertThat(verifier.verify(file, sig)).isInstanceOf(Verification.Invalid::class.java)
        verifier.register(file, sig)
        assertThat(verifier.verify(file, sig)).isEqualTo(Verification.Valid("release"))
        file.writeBytes(byteArrayOf(9))
        assertThat(verifier.verify(file, sig)).isInstanceOf(Verification.Invalid::class.java)
        assertThat(verifier.verify(tmp.root.resolve("missing"), sig)).isInstanceOf(Verification.Unreadable::class.java)
    }

    @Test
    fun theExporterKeepsTheWindowAndTheRedactionDefault() = runTest {
        val exporter = FakeExporter()
        exporter.records = listOf(
            ExportedRecord("incident", 10, "{\"id\":1}"),
            ExportedRecord("incident", 20, "{\"id\":2}"),
        )

        assertThat(exporter.export(ExportRequest(fromMs = 30, toMs = 40))).isEqualTo(ExportResult.Empty)
        assertThat(exporter.export(ExportRequest(fromMs = 40, toMs = 30))).isInstanceOf(ExportResult.Refused::class.java)
        assertThat(exporter.export(ExportRequest(0, 100, formatId = "other/1"))).isInstanceOf(ExportResult.Refused::class.java)
        val written = exporter.export(ExportRequest(fromMs = 0, toMs = 20)) as ExportResult.Written

        assertThat(written.recordCount).isEqualTo(1L)
        assertThat(written.chainHead).isEqualTo(FakeExporter.chainHead(exporter.records.take(1)))
        assertThat(exporter.lastBundleBytes?.toString(Charsets.UTF_8)).isEqualTo("incident\t{\"id\":1}\n")
        assertThat(exporter.requests.all { it.redact }).isTrue()
    }

    @Test
    fun aDownloadWithAWrongHashOrTooManyBytesLeavesTheDestination() = runTest {
        val downloader = FakeDownloader(setOf("data.example.org"))
        val destination = tmp.root.resolve("region.bin").apply { writeBytes(byteArrayOf(7)) }
        downloader.respond("https://data.example.org/r", FakeResponse.Body(byteArrayOf(1, 2, 3)))
        fun req(maxBytes: Long, sha: String?) = DownloadRequest(
            url = "https://data.example.org/r",
            jobId = "job-1",
            purpose = "region",
            destination = destination,
            maxBytes = maxBytes,
            expectedSha256 = sha,
        )

        assertThat(downloader.fetch(req(2, null))).isInstanceOf(DownloadResult.Failed::class.java)
        assertThat(downloader.fetch(req(10, "00".repeat(32)))).isInstanceOf(DownloadResult.Failed::class.java)
        assertThat(destination.readBytes()).isEqualTo(byteArrayOf(7))

        val sha = FakeDownloader.sha256Hex(byteArrayOf(1, 2, 3))
        assertThat(downloader.fetch(req(10, sha))).isEqualTo(DownloadResult.Done(destination, 3, sha))
        assertThat(destination.readBytes()).isEqualTo(byteArrayOf(1, 2, 3))
        assertThat(downloader.connections).isEqualTo(3)
    }

    @Test
    fun anUnknownAddressAnswers404AndIsLogged() = runTest {
        val downloader = FakeDownloader(setOf("data.example.org"))

        val result = downloader.fetch(
            DownloadRequest("https://data.example.org/none", "job-1", "region", tmp.root.resolve("x"), maxBytes = 10),
        )

        assertThat(result).isEqualTo(DownloadResult.Failed("HTTP 404", 404))
        assertThat(downloader.logEntries.single().status).isEqualTo(404)
    }
}
