package dev.nightjar.mast.replay.conformance.correlation

import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.core.api.analyzer.descriptor.AnalyzerDescriptor
import dev.nightjar.mast.core.api.analyzer.descriptor.AnalyzerKind
import dev.nightjar.mast.core.api.analyzer.descriptor.AnalyzerStrings
import dev.nightjar.mast.core.api.analyzer.descriptor.ChangelogEntry
import dev.nightjar.mast.core.api.analyzer.descriptor.MinConfidence
import dev.nightjar.mast.core.api.analyzer.descriptor.SignalMapping
import dev.nightjar.mast.core.api.analyzer.descriptor.SourceRef
import dev.nightjar.mast.core.api.fakes.store.FakeIncidentStore
import dev.nightjar.mast.core.api.feature.StringRef
import dev.nightjar.mast.core.api.model.detection.Finding
import dev.nightjar.mast.core.api.model.detection.GateId
import dev.nightjar.mast.core.api.model.detection.GateResult
import dev.nightjar.mast.core.api.model.detection.Incident
import dev.nightjar.mast.core.api.model.detection.IncidentType
import dev.nightjar.mast.core.api.model.detection.RawSeverity
import dev.nightjar.mast.core.api.model.detection.SignalClass
import dev.nightjar.mast.core.api.model.detection.Verdict
import dev.nightjar.mast.correlation.group.ElapsedClock
import dev.nightjar.mast.correlation.group.FindingGroup
import dev.nightjar.mast.correlation.group.GroupingConfig
import dev.nightjar.mast.correlation.group.IncidentGrouper
import dev.nightjar.mast.correlation.group.ServingFixSource
import dev.nightjar.mast.correlation.group.TowerClusterer
import dev.nightjar.mast.correlation.incident.IncidentConfig
import dev.nightjar.mast.correlation.incident.IncidentManager
import dev.nightjar.mast.correlation.incident.StatusCalculator
import dev.nightjar.mast.correlation.incident.StatusVerdict
import dev.nightjar.mast.correlation.incident.WallClock
import dev.nightjar.mast.correlation.signal.DescriptorLookup
import dev.nightjar.mast.correlation.signal.SignalClassifier
import dev.nightjar.mast.correlation.types.CardFile
import dev.nightjar.mast.correlation.types.IncidentTypeCardLoader
import dev.nightjar.mast.correlation.types.IncidentTypeSelector
import dev.nightjar.mast.dal.api.capability.CapabilityRequirement
import dev.nightjar.mast.dal.api.plugin.SimSlot
import dev.nightjar.mast.replay.conformance.ConfigYaml
import dev.nightjar.mast.replay.conformance.int
import dev.nightjar.mast.replay.conformance.text
import kotlinx.coroutines.test.runTest
import nightjar.contract.v1.CellKey
import nightjar.contract.v1.Confidence
import nightjar.contract.v1.NetType
import org.junit.Test
import java.io.File
import java.time.ZoneOffset

/**
 * Drives the real correlator (grouper, signal classifier and merger, verdict rules and incident
 * manager) with the times of the shipped `incident-correlator.yaml`, through the design scenarios:
 * corroboration, repeats, one source event seen by two detectors, SIMs and tower clusters, gates,
 * closing, a reload of a changed window, the return to normal of the status and a restart over the
 * saved incidents.
 *
 * The analyzers here are synthetic descriptors, so their findings count.
 *
 * Synthetic data only: SIM 1 and SIM 2 on test network 001-01, made-up cells and times.
 */
class CorrelationEngineConformanceTest {
    private val config = ConfigYaml.read("incident-correlator")

    @Test
    fun `the engine defaults are the times of the shipped file`() {
        val grouping = grouping(config)
        assertThat(grouping.joinWindowNs).isEqualTo(GroupingConfig.DEFAULT_JOIN_WINDOW_NS)
        assertThat(grouping.closeAfterNs).isEqualTo(GroupingConfig.DEFAULT_CLOSE_AFTER_NS)
        assertThat(incidentConfig(config).foldWindowMs).isEqualTo(IncidentConfig.DEFAULT_FOLD_WINDOW_MS)
        assertThat(config.int("status_lookback_hours") * HOUR_MS).isEqualTo(StatusCalculator.WINDOW_MS)
        assertThat(config.int("gates_lower_steps")).isEqualTo(1)
        assertThat(config.text("gates_may_raise")).isEqualTo("false")
    }

    @Test
    fun `a strong null cipher and a medium 2G redirect 4 minutes apart are a threat`() = runTest {
        val correlator = Correlator(config)
        correlator.feed(finding(NULL_CIPHER, minute = 0.0))
        correlator.feed(finding(REDIRECT, minute = 4.0))

        val incident = correlator.incidents().single()
        assertThat(incident.verdict).isEqualTo(Verdict.LIKELY_ATTACK)
        assertThat(correlator.manager.status.value.verdict).isEqualTo(StatusVerdict.LIKELY_ATTACK)
    }

    @Test
    fun `596 repeats of one medium signal on one tower in 30 minutes are one information incident`() = runTest {
        val correlator = Correlator(config)
        // One signal about every 3 seconds for 30 minutes.
        for (i in 0 until 596) correlator.feed(finding(LOCATION, minute = i * 30.0 / 596))

        val incident = correlator.incidents().single()
        assertThat(incident.verdict).isEqualTo(Verdict.INFO)
        assertThat(incident.signals).isNotEmpty()
        assertThat(correlator.manager.status.value.verdict).isEqualTo(StatusVerdict.ALL_CLEAR)
    }

    @Test
    fun `two detectors that report one phenomenon count once at the higher class`() = runTest {
        val correlator = Correlator(config)
        correlator.feed(finding(REDIRECT, minute = 0.0, phenomenon = DOWNGRADE))
        correlator.feed(finding(DOWNGRADE_STRONG, minute = 0.0, phenomenon = DOWNGRADE))

        // One strong signal, not a strong and a medium: suspicious, not a threat.
        assertThat(correlator.incidents().single().verdict).isEqualTo(Verdict.WORTH_A_LOOK)
    }

    @Test
    fun `uncorroborated signs stay information only`() = runTest {
        val lone = Correlator(config)
        lone.feed(finding(LOCATION, minute = 0.0))
        assertThat(lone.incidents().single().verdict).isEqualTo(Verdict.INFO)
        assertThat(lone.manager.status.value.verdict).isEqualTo(StatusVerdict.ALL_CLEAR)
        // A weak sign alone opens an Info incident and never a higher one: it only joins an alert-level
        // incident that a medium or strong sign opened.
        val weakOnly = Correlator(config)
        weakOnly.feed(finding(LONESOME, minute = 0.0))
        assertThat(weakOnly.incidents().single().verdict).isEqualTo(Verdict.INFO)
        assertThat(weakOnly.manager.heldBackGroupCount()).isEqualTo(0L)
        assertThat(weakOnly.manager.status.value.verdict).isEqualTo(StatusVerdict.ALL_CLEAR)
        // Two medium signs are suspicious; a medium and a weak one on the same tower too.
        val twoMedium = Correlator(config)
        twoMedium.feed(finding(LOCATION, minute = 0.0))
        twoMedium.feed(finding(REDIRECT, minute = 1.0))
        assertThat(twoMedium.incidents().single().verdict).isEqualTo(Verdict.WORTH_A_LOOK)

        val mediumWeak = Correlator(config)
        mediumWeak.feed(finding(LOCATION, minute = 0.0))
        mediumWeak.feed(finding(LONESOME, minute = 1.0))
        assertThat(mediumWeak.incidents().single().verdict).isEqualTo(Verdict.WORTH_A_LOOK)
    }

    @Test
    fun `signals on two SIMs or on two tower clusters make separate incidents`() = runTest {
        val sims = Correlator(config)
        sims.feed(finding(NULL_CIPHER, minute = 0.0, sim = SIM_1))
        sims.feed(finding(LOCATION, minute = 0.0, sim = SIM_2))
        assertThat(sims.incidents().map { it.sims.single() to it.verdict })
            .containsExactly(SIM_1 to Verdict.WORTH_A_LOOK, SIM_2 to Verdict.INFO)

        val clusters = Correlator(config)
        clusters.feed(finding(NULL_CIPHER, minute = 0.0, cell = CELL_A))
        clusters.feed(finding(REDIRECT, minute = 1.0, cell = CELL_B))
        assertThat(clusters.incidents().map { it.verdict }).containsExactly(Verdict.WORTH_A_LOOK, Verdict.INFO)
    }

    @Test
    fun `a fired gate lowers one step, two gates still one step, and information stays information`() = runTest {
        val oneGate = Correlator(config)
        oneGate.feed(finding(NULL_CIPHER, minute = 0.0, gates = listOf(fired(GateId.ATTACH_WINDOW))))
        oneGate.feed(finding(REDIRECT, minute = 1.0, gates = listOf(fired(GateId.ATTACH_WINDOW))))
        val lowered = oneGate.incidents().single()
        assertThat(lowered.verdictBeforeGates).isEqualTo(Verdict.LIKELY_ATTACK)
        assertThat(lowered.verdict).isEqualTo(Verdict.WORTH_A_LOOK)

        val twoGates = Correlator(config)
        val both = listOf(fired(GateId.ATTACH_WINDOW), fired(GateId.ROAMING_FOREIGN_PLMN))
        twoGates.feed(finding(NULL_CIPHER, minute = 0.0, gates = both))
        twoGates.feed(finding(REDIRECT, minute = 1.0, gates = both))
        assertThat(twoGates.incidents().single().verdict).isEqualTo(Verdict.WORTH_A_LOOK)

        val info = Correlator(config)
        info.feed(finding(LOCATION, minute = 0.0, gates = both))
        assertThat(info.incidents().single().verdict).isEqualTo(Verdict.INFO)
    }

    @Test
    fun `when the gate stops firing the lowered verdict comes back`() = runTest {
        val correlator = Correlator(config)
        correlator.feed(finding(NULL_CIPHER, minute = 0.0, gates = listOf(fired(GateId.ATTACH_WINDOW))))
        correlator.feed(finding(REDIRECT, minute = 1.0, gates = listOf(fired(GateId.ATTACH_WINDOW))))
        assertThat(correlator.incidents().single().verdict).isEqualTo(Verdict.WORTH_A_LOOK)

        correlator.manager.onGateStates(mapOf(GateId.ATTACH_WINDOW to false))
        assertThat(correlator.incidents().single().verdict).isEqualTo(Verdict.LIKELY_ATTACK)
    }

    @Test
    fun `an incident closes after 15 quiet minutes and the status clears 24 hours after it opened`() = runTest {
        val correlator = Correlator(config)
        correlator.feed(finding(NULL_CIPHER, minute = 0.0))
        correlator.feed(finding(REDIRECT, minute = 2.0))
        val quiet = config.int("close_after_quiet_minutes")

        correlator.advanceTo(minutes(2.0 + quiet) - SECOND_NS)
        assertThat(correlator.incidents().single().open).isTrue()
        correlator.advanceTo(minutes(2.0 + quiet))
        val closed = correlator.incidents().single()
        assertThat(closed.open).isFalse()
        assertThat(closed.verdict).isEqualTo(Verdict.LIKELY_ATTACK)

        // A closed incident that the user did not review keeps the status for 24 hours.
        assertThat(correlator.manager.refreshStatus().verdict).isEqualTo(StatusVerdict.LIKELY_ATTACK)
        correlator.advanceTo(minutes(0.0) + config.int("status_lookback_hours") * HOUR_NS + MINUTE_NS)
        assertThat(correlator.manager.refreshStatus().verdict).isEqualTo(StatusVerdict.ALL_CLEAR)
    }

    @Test
    fun `a changed window takes effect after a reload`() = runTest {
        val apart = listOf(finding(NULL_CIPHER, minute = 0.0), finding(REDIRECT, minute = 12.0))
        val shipped = Correlator(config)
        apart.forEach { shipped.feed(it) }
        assertThat(shipped.incidents().map { it.verdict }).containsExactly(Verdict.WORTH_A_LOOK, Verdict.INFO)

        val text = ConfigYaml.text("incident-correlator")
        val changed = text.replace(Regex("(?m)^window_minutes: 10$"), "window_minutes: 14")
        assertThat(changed).isNotEqualTo(text)
        val reloadedConfig = ConfigYaml.parse(changed)
        assertThat(grouping(reloadedConfig).joinWindowNs).isEqualTo(14 * MINUTE_NS)

        val reloaded = Correlator(reloadedConfig)
        apart.forEach { reloaded.feed(it) }
        assertThat(reloaded.incidents().single().verdict).isEqualTo(Verdict.LIKELY_ATTACK)
    }

    @Test
    fun `after a restart an incident left open is closed and keeps its verdict until reviewed`() = runTest {
        val store = FakeIncidentStore()
        val before = Correlator(config, store)
        before.feed(finding(NULL_CIPHER, minute = 0.0))
        before.feed(finding(REDIRECT, minute = 1.0))
        val saved = store.all.single()
        assertThat(saved.open).isTrue()

        // The process stops. A new correlator over the saved incidents starts.
        val after = Correlator(config, store, startNs = minutes(5.0))
        val updates = after.manager.closeOrphans()
        assertThat(updates.map { it.incident.id }).containsExactly(saved.id)
        val reopened = store.get(saved.id)!!
        assertThat(reopened.open).isFalse()
        assertThat(reopened.verdict).isEqualTo(Verdict.LIKELY_ATTACK)
        assertThat(after.manager.refreshStatus().verdict).isEqualTo(StatusVerdict.LIKELY_ATTACK)

        // Reviewed: the status is back to all clear.
        store.markReviewed(saved.id)
        assertThat(after.manager.refreshStatus().verdict).isEqualTo(StatusVerdict.ALL_CLEAR)
    }

    /** The real correlator parts with a clock that the test moves. */
    private class Correlator(
        config: Map<String, Any>,
        val store: FakeIncidentStore = FakeIncidentStore(),
        startNs: Long = 0L,
    ) {
        var nowNs: Long = startNs
        private val grouper = IncidentGrouper(
            TowerClusterer(ServingFixSource { emptyList() }),
            ElapsedClock { nowNs },
            grouping(config),
        )
        val manager = IncidentManager(
            store = store,
            selector = SELECTOR,
            classify = SignalClassifier(LOOKUP)::classify,
            clock = WallClock { BASE_MS + nowNs / NS_PER_MS },
            config = incidentConfig(config),
            zone = { ZoneOffset.UTC },
        )

        /** Takes [finding] as the pipeline does: the grouper first, then every changed group. */
        suspend fun feed(finding: Finding) {
            nowNs = maxOf(nowNs, finding.tsElapsedNs)
            val update = grouper.accept(finding)
            val snapshots = ArrayList<FindingGroup>()
            update.closed.filter { it.id != update.group.id }.forEach { snapshots += it }
            snapshots += update.group
            manager.onGroups(snapshots)
        }

        /** Moves the clock to [ns] and closes the groups that are idle by then, as a tick does. */
        suspend fun advanceTo(ns: Long) {
            nowNs = ns
            manager.onGroups(grouper.closeIdle())
        }

        suspend fun incidents(): List<Incident> = manager.trackedIncidents().sortedBy { it.startNs }
    }

    private companion object {
        const val SECOND_NS = 1_000_000_000L
        const val MINUTE_NS = 60 * SECOND_NS
        const val HOUR_NS = 60 * MINUTE_NS
        const val NS_PER_MS = 1_000_000L
        const val HOUR_MS = 3_600_000L
        const val BASE_MS = 1_791_158_400_000L
        const val DOWNGRADE = "downgrade.to_geran"

        val SIM_1 = SimSlot(0)
        val SIM_2 = SimSlot(1)

        /** Two synthetic 4G cells of test network 001-01 on different base stations. */
        val CELL_A = lteCell(0x10165L)
        val CELL_B = lteCell(0x20265L)

        val NULL_CIPHER =
            TestSignal("test_null_cipher", "null_security", SignalClass.STRONG, IncidentType.ENCRYPTION_OFF)
        val DOWNGRADE_STRONG =
            TestSignal("test_downgrade", "redirect_before_security", SignalClass.STRONG, IncidentType.FORCED_2G)
        val REDIRECT = TestSignal("test_redirect", "redirect", SignalClass.MEDIUM, IncidentType.FORCED_2G)
        val LOCATION = TestSignal("test_location", "burst", SignalClass.MEDIUM, IncidentType.LOCATION_REQUESTED)
        val LONESOME = TestSignal("test_lonesome", "no_neighbours", SignalClass.WEAK, IncidentType.UNTRUSTED_TOWER)

        val LOOKUP: DescriptorLookup = run {
            val byId = listOf(NULL_CIPHER, DOWNGRADE_STRONG, REDIRECT, LOCATION, LONESOME)
                .associate { it.analyzer to it.descriptor() }
            DescriptorLookup { id, version -> byId[id]?.takeIf { it.version == version } }
        }

        val SELECTOR: IncidentTypeSelector by lazy {
            val files = requireNotNull(File("../core/correlation/src/main/assets/incident-types").listFiles()) {
                "The incident type cards are missing."
            }.filter { it.name.endsWith(".yaml") }.map { CardFile(it.name, it.readText()) }
            IncidentTypeSelector(IncidentTypeCardLoader.load(files).cards)
        }

        fun minutes(value: Double): Long = (value * MINUTE_NS).toLong()

        fun grouping(config: Map<String, Any>): GroupingConfig = GroupingConfig(
            joinWindowNs = config.int("window_minutes") * MINUTE_NS,
            closeAfterNs = config.int("close_after_quiet_minutes") * MINUTE_NS,
        )

        fun incidentConfig(config: Map<String, Any>): IncidentConfig =
            IncidentConfig(foldWindowMs = config.int("fold_same_signature_minutes") * 60_000L)

        fun lteCell(eci: Long): CellKey =
            CellKey(net_type = NetType.NET_TYPE_LTE, mcc = "001", mnc = "01", tac_or_lac = 0x101, cell_id = eci)

        fun fired(gate: GateId): GateResult =
            GateResult(gate, fired = true, explanationKey = "gate_${gate.id}", evidence = emptyMap())

        fun finding(
            signal: TestSignal,
            minute: Double,
            sim: SimSlot = SIM_1,
            cell: CellKey = CELL_A,
            gates: List<GateResult> = emptyList(),
            phenomenon: String = "${signal.analyzer}.${signal.reason}",
        ): Finding {
            val atNs = minutes(minute)
            return Finding(
                analyzerId = signal.analyzer,
                analyzerVersion = 1,
                sim = sim,
                rawSeverity = signal.raw,
                signalClass = signal.signalClass,
                incidentType = signal.type,
                reason = signal.reason,
                signalKey = "${signal.analyzer}.${signal.reason}",
                phenomenon = phenomenon,
                tags = emptyList(),
                clusterKey = "lte:001-01:enb:${cell.cell_id shr 8}",
                evidenceSeqs = listOf(atNs / SECOND_NS + 1),
                gatesEvaluated = gates,
                rateBased = false,
                confidence = Confidence.CONFIDENCE_HIGH,
                cellKey = cell,
                tsElapsedNs = atNs,
                tsEpochMs = BASE_MS + atNs / NS_PER_MS,
            )
        }
    }

    /** One synthetic analyzer with one reason. */
    private data class TestSignal(
        val analyzer: String,
        val reason: String,
        val signalClass: SignalClass,
        val type: IncidentType,
    ) {
        val raw: RawSeverity = when (signalClass) {
            SignalClass.STRONG -> RawSeverity.HIGH
            SignalClass.MEDIUM -> RawSeverity.LOW
            SignalClass.WEAK, SignalClass.CORROBORATION -> RawSeverity.INFO
        }

        fun descriptor(): AnalyzerDescriptor = AnalyzerDescriptor(
            id = analyzer,
            version = 1,
            featureId = analyzer,
            kind = AnalyzerKind.CONSISTENCY,
            requires = CapabilityRequirement(),
            consumes = emptyList(),
            minConfidence = MinConfidence.MEDIUM,
            defaultEnabled = true,
            severityOut = listOf(raw),
            gates = emptyList(),
            strings = AnalyzerStrings(
                title = StringRef("@string/test_title"),
                summary = StringRef("@string/test_summary"),
            ),
            sources = listOf(SourceRef("Synthetic test source")),
            changelog = listOf(ChangelogEntry(1, "2026-11-01", "Test version.")),
            signals = listOf(SignalMapping(key = reason, raw = raw, signalClass = signalClass, incidentType = type)),
            implementation = "kotlin:dev.nightjar.mast.detection.analyzers.test.TestAnalyzer",
        )
    }
}
