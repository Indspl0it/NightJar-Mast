package dev.nightjar.mast.app.wiring.detection

import com.google.common.truth.Truth.assertThat
import com.google.common.truth.Truth.assertWithMessage
import dev.nightjar.mast.context.gates.ContextAnalyzerSource
import dev.nightjar.mast.context.gates.ContextGateProvider
import dev.nightjar.mast.context.gates.EventHistories
import dev.nightjar.mast.context.gates.WitnessLog
import dev.nightjar.mast.context.state.ContextRecords
import dev.nightjar.mast.core.api.event.BusStats
import dev.nightjar.mast.core.api.event.EventBus
import dev.nightjar.mast.core.api.event.EventFilter
import dev.nightjar.mast.core.api.model.detection.Finding
import dev.nightjar.mast.core.api.model.detection.IncidentType
import dev.nightjar.mast.core.api.model.detection.RawSeverity
import dev.nightjar.mast.core.api.model.detection.SignalClass
import dev.nightjar.mast.app.wiring.health.HealthWiringModule
import dev.nightjar.mast.core.api.read.SourceState
import dev.nightjar.mast.dal.api.model.Plmn
import dev.nightjar.mast.detection.health.registry.PipelineHealthRegistry
import dev.nightjar.mast.core.api.service.platform.Clock
import dev.nightjar.mast.dal.api.capability.Availability
import dev.nightjar.mast.dal.api.capability.AvailabilityConfidence
import dev.nightjar.mast.dal.api.capability.AvailabilityStatus
import dev.nightjar.mast.dal.api.capability.CapabilityId
import dev.nightjar.mast.dal.api.plugin.SimSlot
import dev.nightjar.mast.dal.registry.capability.MergeReasons
import dev.nightjar.mast.detection.runtime.compile.ClassPathAnalyzerSource
import dev.nightjar.mast.detection.runtime.exec.BlockReason
import dev.nightjar.mast.detection.runtime.exec.DetectorScheduler
import dev.nightjar.mast.detection.runtime.exec.MonotonicClock
import dev.nightjar.mast.detection.runtime.exec.ThreadCpuClock
import dev.nightjar.mast.detection.runtime.exec.WallClock
import dev.nightjar.mast.replay.pipeline.detection.BaselineMetricNames
import dev.nightjar.mast.replay.pipeline.detection.ContextGateChecker
import dev.nightjar.mast.store.api.AnalyzerStateDao
import dev.nightjar.mast.store.api.AnalyzerStateRow
import dev.nightjar.mast.store.api.FindingDao
import dev.nightjar.mast.store.api.FindingEvidenceRow
import dev.nightjar.mast.store.api.FindingRow
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import nightjar.contract.v1.CellKey
import nightjar.contract.v1.CellObserved
import nightjar.contract.v1.Confidence
import nightjar.contract.v1.ImsStatus
import nightjar.contract.v1.NetType
import nightjar.contract.v1.NormalizedEvent
import nightjar.contract.v1.Source
import org.junit.Test
import java.io.File
import java.io.FileInputStream
import java.net.URLClassLoader
import dev.nightjar.mast.core.api.service.detection.FindingSink as CorrelatorSink

/**
 * Feeds synthetic event streams through the real detection wiring: the bundled descriptor files,
 * the contract guard schema, the activation planner over a registry map, the scheduler, the
 * finding sink and the checkpoint store. Only the bus, the clocks and the store tables are fakes.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class DetectionWiringTest {

    @Test
    fun `a fixture stream through the real wiring gives the expected finding`() = runTest {
        val h = Harness(this, correlated = true)
        h.capabilities.value = caps(available())
        runCurrent()
        assertThat(h.scheduler().activation.value.activeIds).contains(UNTRUSTED_WIFI)

        // A familiar Wi-Fi network: no finding. No registration: no finding. The third one fires.
        h.bus.send(untrustedWifi(1, registered = true, trusted = true))
        h.bus.send(untrustedWifi(2, registered = false, trusted = false))
        h.bus.send(untrustedWifi(3))
        runCurrent()

        val finding = h.correlator.received.single()
        assertThat(finding.analyzerId).isEqualTo(UNTRUSTED_WIFI)
        assertThat(finding.reason).isEqualTo("vowifi_untrusted")
        assertThat(finding.sim).isEqualTo(SimSlot(0))
        assertThat(finding.evidenceSeqs).containsExactly(3L)
        // With the correlator bound, nothing goes to the store table directly.
        assertThat(h.findings.rows).isEmpty()
    }

    @Test
    fun `an analyzer whose capability is missing stays inactive until it becomes usable`() = runTest {
        val h = Harness(this, correlated = true)
        h.capabilities.value = mapOf(CapabilityId("obs.cell.serving") to available())
        runCurrent()
        val missing = h.scheduler().activation.value.of(UNTRUSTED_WIFI)
        assertThat(missing?.active).isFalse()
        assertThat(missing?.blockers?.map { it.reason }).contains(BlockReason.CAPABILITY_UNKNOWN)

        h.bus.send(untrustedWifi(1))
        runCurrent()
        assertThat(h.correlator.received).isEmpty()

        // Known but not usable: still inactive.
        h.capabilities.value = caps(availability(AvailabilityStatus.UNAVAILABLE, AvailabilityConfidence.PROBED))
        runCurrent()
        val unavailable = h.scheduler().activation.value.of(UNTRUSTED_WIFI)
        assertThat(unavailable?.blockers?.map { it.reason }).contains(BlockReason.CAPABILITY_UNAVAILABLE)

        // A capability change plans activation again; the next event fires.
        h.capabilities.value = caps(available())
        runCurrent()
        assertThat(h.scheduler().activation.value.activeIds).contains(UNTRUSTED_WIFI)
        h.bus.send(untrustedWifi(2))
        runCurrent()
        assertThat(h.correlator.received.map { it.evidenceSeqs }).containsExactly(listOf(2L))
    }

    @Test
    fun `a capability only inferred is below the analyzer minimum and stays inactive`() = runTest {
        val h = Harness(this, correlated = true)
        h.capabilities.value = caps(availability(AvailabilityStatus.AVAILABLE, AvailabilityConfidence.INFERRED))
        runCurrent()
        val activation = h.scheduler().activation.value.of(UNTRUSTED_WIFI)
        assertThat(activation?.blockers?.map { it.reason }).contains(BlockReason.CONFIDENCE_TOO_LOW)
    }

    @Test
    fun `without the correlator each finding is written to the store table`() = runTest {
        val h = Harness(this, correlated = false)
        h.capabilities.value = caps(available())
        runCurrent()
        h.bus.send(untrustedWifi(7))
        runCurrent()

        val row = h.findings.rows.single()
        assertThat(row.analyzerId).isEqualTo(UNTRUSTED_WIFI)
        assertThat(row.analyzerOrigin).isEqualTo("bundled")
        assertThat(row.reasonKey).isEqualTo("vowifi_untrusted")
        assertThat(row.signalId).isEqualTo("vowifi_untrusted_wifi.vowifi_untrusted")
        assertThat(row.severity).isEqualTo("INFO")
        assertThat(row.strength).isEqualTo("weak")
        assertThat(row.gatesEvaluated).isEqualTo("[]")
        assertThat(row.incidentId).isNull()
        assertThat(row.replayRunId).isNull()
        // The SIM row that holds slot 0 at the finding time.
        assertThat(row.simId).isEqualTo(SIM_ROW_ID)
        assertThat(h.lookups).containsExactly(SimSlot(0))
    }

    @Test
    fun `a failed SIM lookup keeps the finding with an empty SIM`() = runTest {
        val h = Harness(this, correlated = false)
        h.failLookup = true
        h.capabilities.value = caps(available())
        runCurrent()
        h.bus.send(untrustedWifi(1))
        runCurrent()
        val row = h.findings.rows.single()
        assertThat(row.analyzerId).isEqualTo(UNTRUSTED_WIFI)
        assertThat(row.simId).isNull()
    }

    @Test
    fun `a lane reads its saved checkpoints before its first event`() = runTest {
        val h = Harness(this, correlated = true)
        h.capabilities.value = caps(available())
        runCurrent()
        assertThat(h.states.reads).isEmpty()

        h.bus.send(untrustedWifi(1))
        runCurrent()
        // The restore asks the table for each loaded analyzer on lane 0.
        assertThat(h.states.reads).contains(UNTRUSTED_WIFI to 0L)
        assertThat(h.states.reads.map { it.second }.toSet()).containsExactly(0L)
    }

    @Test
    fun `the bundled Wi-Fi calling descriptor compiles against the contract schema`() = runTest {
        val h = Harness(this, correlated = true)
        runCurrent()
        val state = h.runtime.state.value
        assertWithMessage("runtime state: $state").that(state).isInstanceOf(DetectionState.Running::class.java)
        val running = state as DetectionState.Running
        assertWithMessage("rejected: ${running.rejected}").that(running.loaded).isAtLeast(1)
        assertThat(running.rejected.filter { "vowifi-untrusted-wifi" in it }).isEmpty()
        assertThat(running.scheduler.activation.value.of(UNTRUSTED_WIFI)).isNotNull()
    }

    @Test
    fun `each finding with a tower cluster is written to the second SIM witness log`() {
        val witnesses = WitnessLog()
        val records = ContextRecords(listOf(SimSlot(0), SimSlot(1)))
        val observe = DetectionWiring.witnessObserver(witnesses, records)
        val finding = witnessFinding(SimSlot(0))
        // Before SIM 0 has a known network, its entry never witnesses: it may be the same operator.
        observe(finding)
        val unknownNetwork = witnesses.witness(SimSlot(1), OTHER_PLMN, listOf("downgrade"), CLUSTER, finding.tsElapsedNs)
        assertThat(unknownNetwork.known).isTrue()
        assertThat(unknownNetwork.witness).isNull()

        // SIM 0 serves on 001-01; SIM 1 on 001-02 sees the same tag on the same cluster.
        records.apply(servingCell(finding.tsElapsedNs - 1))
        observe(finding)
        observe(witnessFinding(SimSlot.DEVICE))
        val seen = witnesses.witness(SimSlot(1), OTHER_PLMN, listOf("downgrade"), CLUSTER, finding.tsElapsedNs)
        assertThat(seen.witness?.sim).isEqualTo(SimSlot(0))
        assertThat(seen.witness?.plmn).isEqualTo(Plmn("001", "01"))
    }

    @Test
    fun `an observer that throws never stops the finding`() = runTest {
        val dao = MemoryFindingDao()
        val sink = DetectionFindingSink(null, dao, { _, _ -> null }) { error("synthetic observer failure") }
        sink.accept(listOf(witnessFinding(SimSlot(0))))
        assertThat(dao.rows).hasSize(1)
    }

    @Test
    fun `a running scheduler reports live to Health`() = runTest {
        val h = Harness(this, correlated = true)
        runCurrent()
        val status = h.health.statuses.value.getValue(DetectionRuntime.HEALTH_COMPONENT)
        assertThat(status.state).isEqualTo(SourceState.LIVE)
        assertThat(h.health.blindSpots.value.map { it.component }).doesNotContain(DetectionRuntime.HEALTH_COMPONENT)
    }

    @Test
    fun `every bundled analyzer descriptor loads`() = runTest {
        val h = Harness(this, correlated = true)
        runCurrent()
        val running = h.runtime.state.value as DetectionState.Running
        assertWithMessage("rejected bundled descriptors").that(running.rejected).isEmpty()
        val status = h.health.statuses.value.getValue(DetectionRuntime.HEALTH_COMPONENT)
        assertThat(status.state).isEqualTo(SourceState.LIVE)
        assertThat(status.reasonKey).isNotEqualTo(DetectionRuntime.REASON_SOME_REJECTED)
    }

    @Test
    fun `a rejected descriptor makes the checks degraded on Health while the others run`() = runTest {
        // A copy of a bundled descriptor with a new ID and an enum value that the contract does not have.
        val root = kotlin.io.path.createTempDirectory("analyzer-root").toFile()
        try {
            val dir = File(root, ANALYZER_ROOT).apply { mkdirs() }
            val text = File(DETECTION_MAIN, "${ANALYZER_ROOT}/null-cipher.yaml").readText()
            File(dir, "broken-copy.yaml").writeText(
                text.replace("id: null_cipher", "id: broken_copy").replace("event.anomaly == SC_ZERO", "event.anomaly == NOT_A_VALUE"),
            )
            val h = Harness(this, correlated = true, extraRoots = listOf(root))
            runCurrent()

            val running = h.runtime.state.value as DetectionState.Running
            assertThat(running.rejected.single()).contains("broken-copy.yaml")
            assertThat(running.loaded).isAtLeast(1)
            val status = h.health.statuses.value.getValue(DetectionRuntime.HEALTH_COMPONENT)
            assertThat(status.state).isEqualTo(SourceState.DEGRADED)
            assertThat(status.reasonKey).isEqualTo(DetectionRuntime.REASON_SOME_REJECTED)
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun `an analyzer whose Kotlin code is not built yet is named on Health, not hidden in the log`() = runTest {
        val h = Harness(this, correlated = true)
        runCurrent()
        val running = h.runtime.state.value as DetectionState.Running
        // The jamming descriptor names a Kotlin analyzer that this app does not have yet.
        assertThat(running.notBuilt).contains("jamming")
        assertThat(running.rejected.filter { "jamming" in it }).isEmpty()
        val status = h.health.statuses.value.getValue(DetectionRuntime.HEALTH_COMPONENT)
        assertThat(status.reasonKey).isAnyOf(DetectionRuntime.REASON_NOT_BUILT, DetectionRuntime.REASON_SOME_REJECTED)
        if (running.rejected.isEmpty()) assertThat(status.reasonKey).isEqualTo(DetectionRuntime.REASON_NOT_BUILT)
    }

    @Test
    fun `a detection with no analyzer is a blind spot on Health, never all clear`() = runTest {
        val h = Harness(this, correlated = true, noDescriptors = true)
        runCurrent()
        assertThat(h.runtime.state.value).isInstanceOf(DetectionState.Failed::class.java)
        val status = h.health.statuses.value.getValue(DetectionRuntime.HEALTH_COMPONENT)
        assertThat(status.state).isEqualTo(SourceState.OFF)
        assertThat(h.health.blindSpots.value.map { it.component }).contains(DetectionRuntime.HEALTH_COMPONENT)
    }

    @Test
    fun `start runs once`() = runTest {
        val h = Harness(this, correlated = true)
        runCurrent()
        assertThat(h.runtime.start(backgroundScope)).isNull()
        assertThat(h.bus.subscribers.value).isEqualTo(1)
    }

    private class Harness(
        scope: TestScope,
        correlated: Boolean,
        noDescriptors: Boolean = false,
        extraRoots: List<File> = emptyList(),
    ) {
        val health = PipelineHealthRegistry { BASE_WALL_MS }.also { HealthWiringModule.expectCoreComponents(it) }
        val bus = TestBus()
        val capabilities = MutableStateFlow<Map<CapabilityId, Availability>>(emptyMap())
        val correlator = RecordingCorrelator()
        val findings = MemoryFindingDao()
        val states = MemoryAnalyzerStateDao()
        val lookups = ArrayList<SimSlot>()
        var failLookup = false
        val records = ContextRecords(listOf(SimSlot(0)))
        val witnesses = WitnessLog()
        private val dispatcher = StandardTestDispatcher(scope.testScheduler)

        val runtime: DetectionRuntime = DetectionWiring.runtime(
            source = ClassPathAnalyzerSource(
                URLClassLoader(
                    if (noDescriptors) emptyArray() else (listOf(DETECTION_MAIN) + extraRoots).map { it.toURI().toURL() }.toTypedArray(),
                    null,
                ),
            ),
            metricsConfig = { FileInputStream(File(DETECTION_MAIN, "assets/" + BaselineMetricNames.ASSET_PATH)) },
            kotlinAnalyzers = emptyMap(),
            bus = bus,
            capabilities = capabilities,
            contextSource = null,
            gates = ContextAnalyzerSource(
                records,
                EventHistories(listOf(SimSlot(0))),
                object : Clock {
                    override fun elapsedNs(): Long = scope.testScheduler.currentTime * NANOS_PER_MS
                    override fun wallMs(): Long = BASE_WALL_MS + scope.testScheduler.currentTime
                },
            ),
            correlator = if (correlated) correlator else null,
            findingDao = findings,
            simIds = { slot, _ ->
                lookups += slot
                if (failLookup) throw IllegalStateException("synthetic lookup failure")
                if (slot == SimSlot(0)) SIM_ROW_ID else null
            },
            analyzerStateDao = states,
            simDispatcher = { dispatcher },
            loadDispatcher = dispatcher,
            clock = MonotonicClock { scope.testScheduler.currentTime * NANOS_PER_MS },
            wallClock = WallClock { BASE_WALL_MS + scope.testScheduler.currentTime },
            cpuClock = ThreadCpuClock { 0L },
            log = DetectionLog { _, _ -> },
            gateChecker = ContextGateChecker(ContextGateProvider(records, witnesses)),
            observeFinding = DetectionWiring.witnessObserver(witnesses, records),
            health = health,
            backgrounded = { emptyFlow() },
        )

        init {
            runtime.start(scope.backgroundScope)
            scope.runCurrent()
        }

        fun scheduler(): DetectorScheduler {
            val state = runtime.state.value
            check(state is DetectionState.Running) { "The runtime is not running: $state" }
            return state.scheduler
        }
    }

    /** An event bus that hands each sent event to the current subscribers. */
    private class TestBus : EventBus {
        private val flow = MutableSharedFlow<NormalizedEvent>(extraBufferCapacity = 256)
        val subscribers: StateFlow<Int> = flow.subscriptionCount

        fun send(event: NormalizedEvent) {
            check(flow.tryEmit(event)) { "The test bus is full." }
        }

        override suspend fun publish(events: List<NormalizedEvent>) {
            events.forEach { flow.emit(it) }
        }

        override fun tryPublish(event: NormalizedEvent): Boolean = flow.tryEmit(event)

        override fun events(filter: EventFilter): Flow<NormalizedEvent> = flow

        override val stats: StateFlow<BusStats> = MutableStateFlow(BusStats(0, 0, 0, 0))
    }

    private class RecordingCorrelator : CorrelatorSink {
        val received = ArrayList<Finding>()

        override suspend fun submit(findings: List<Finding>) {
            received += findings
        }
    }

    private class MemoryFindingDao : FindingDao {
        val rows = ArrayList<FindingRow>()

        override suspend fun insertFinding(row: FindingRow): Long {
            rows += row.copy(id = rows.size + 1L)
            return rows.size.toLong()
        }

        override suspend fun finding(id: Long): FindingRow? = rows.firstOrNull { it.id == id }

        override suspend fun assignIncident(findingIds: Collection<Long>, incidentId: Long) {
            for (i in rows.indices) if (rows[i].id in findingIds) rows[i] = rows[i].copy(incidentId = incidentId)
        }

        override suspend fun findingsForIncident(incidentId: Long): List<FindingRow> = rows.filter { it.incidentId == incidentId }

        override suspend fun findingsForReplay(replayRunId: Long): List<FindingRow> = rows.filter { it.replayRunId == replayRunId }

        override suspend fun findingsBySignal(signalId: String, fromMs: Long, toMs: Long): List<FindingRow> =
            rows.filter { it.replayRunId == null && it.signalId == signalId && it.tsMs in fromMs..toMs }

        override suspend fun insertEvidence(rows: List<FindingEvidenceRow>) = Unit

        override suspend fun evidence(findingId: Long): List<FindingEvidenceRow> = emptyList()
    }

    private class MemoryAnalyzerStateDao : AnalyzerStateDao {
        val rows = LinkedHashMap<Pair<String, Long>, AnalyzerStateRow>()
        val reads = ArrayList<Pair<String, Long>>()

        override suspend fun upsert(row: AnalyzerStateRow) {
            rows[row.analyzerId to row.simId] = row
        }

        override suspend fun get(analyzerId: String, simId: Long): AnalyzerStateRow? {
            reads += analyzerId to simId
            return rows[analyzerId to simId]
        }

        override suspend fun forAnalyzer(analyzerId: String): List<AnalyzerStateRow> =
            rows.values.filter { it.analyzerId == analyzerId }.sortedBy { it.simId }

        override suspend fun delete(analyzerId: String, simId: Long): Boolean = rows.remove(analyzerId to simId) != null
    }

    private companion object {
        const val UNTRUSTED_WIFI = "vowifi_untrusted_wifi"
        const val CLUSTER = "lte:001-01:1:25601"
        val OTHER_PLMN = Plmn("001", "02")

        /** A serving cell on SIM 0 in the test network 001-01. */
        fun servingCell(atNs: Long) = NormalizedEvent(
            seq = 100,
            ts_elapsed_ns = atNs,
            sim = 0,
            source = Source.SOURCE_QMI,
            confidence = Confidence.CONFIDENCE_HIGH,
            backend = "qualcomm",
            ts_wall_ms = BASE_WALL_MS,
            cell_observed = CellObserved(
                serving = true,
                cell = CellKey(net_type = NetType.NET_TYPE_LTE, mcc = "001", mnc = "01", tac_or_lac = 1, cell_id = 25601),
            ),
        )

        /** A downgrade finding on [sim] on [CLUSTER]. All values are synthetic. */
        fun witnessFinding(sim: SimSlot) = Finding(
            analyzerId = "network_downgrade",
            analyzerVersion = 1,
            sim = sim,
            rawSeverity = RawSeverity.HIGH,
            signalClass = SignalClass.STRONG,
            incidentType = IncidentType.FORCED_2G,
            reason = "to_geran",
            signalKey = "network_downgrade.to_geran",
            phenomenon = "downgrade.to_geran",
            tags = listOf("downgrade"),
            clusterKey = CLUSTER,
            evidenceSeqs = listOf(1L),
            gatesEvaluated = emptyList(),
            rateBased = false,
            confidence = Confidence.CONFIDENCE_HIGH,
            cellKey = null,
            tsElapsedNs = 60_000 * NANOS_PER_MS,
            tsEpochMs = BASE_WALL_MS + 60_000,
        )
        const val NANOS_PER_MS = 1_000_000L

        /** Time since boot of the test events: one hour, far after the attach window. */
        const val UPTIME_NS = 3_600_000L * NANOS_PER_MS
        const val BASE_WALL_MS = 1_700_000_000_000L
        const val SIM_ROW_ID = 42L
        val WIFI_CALLING_CAPABILITIES = listOf(
            CapabilityId("obs.ims.registration"),
            CapabilityId("obs.fw.wifi_ssid"),
            CapabilityId("data.trusted_wifi"),
        )

        fun caps(availability: Availability): Map<CapabilityId, Availability> =
            WIFI_CALLING_CAPABILITIES.associateWith { availability }

        // The unit test runs in the app module folder; the descriptors live in the detection module.
        val DETECTION_MAIN = File("../core/detection/src/main")

        /** The folder of the bundled analyzer descriptors inside a class path root. */
        const val ANALYZER_ROOT: String = "assets/analyzers"

        fun available(): Availability = availability(AvailabilityStatus.AVAILABLE, AvailabilityConfidence.PROBED)

        fun availability(status: AvailabilityStatus, confidence: AvailabilityConfidence) = Availability(
            status = status,
            reasonKey = MergeReasons.AVAILABLE,
            requiredLevel = null,
            confidence = confidence,
        )

        /**
         * An IMS status event on SIM 0. By default it is a Wi-Fi calling registration on a Wi-Fi
         * network that is not familiar. All values are synthetic.
         */
        fun untrustedWifi(seq: Long, registered: Boolean = true, trusted: Boolean = false) = NormalizedEvent(
            seq = seq,
            ts_elapsed_ns = seq * NANOS_PER_MS,
            sim = 0,
            source = Source.SOURCE_FW,
            confidence = Confidence.CONFIDENCE_HIGH,
            backend = "aosp",
            ts_wall_ms = BASE_WALL_MS + seq,
            ims_status = ImsStatus(
                registered = registered,
                tech = ImsStatus.Tech.TECH_IWLAN,
                wifi_trusted = trusted,
            ),
        )
    }
}
