package dev.nightjar.mast.detection.analyzers.location_mismatch

import com.google.common.truth.Truth.assertThat
import com.google.common.truth.Truth.assertWithMessage
import dev.nightjar.mast.core.api.analyzer.descriptor.AnalyzerDescriptorYaml
import dev.nightjar.mast.core.api.model.detection.GateId
import dev.nightjar.mast.core.api.model.detection.IncidentType
import dev.nightjar.mast.core.api.model.detection.RawSeverity
import dev.nightjar.mast.core.api.model.detection.SignalClass
import dev.nightjar.mast.dal.api.capability.AvailabilityStatus
import dev.nightjar.mast.dal.api.capability.CapabilityId
import dev.nightjar.mast.detection.analyzers.location_inconsistent_cell.LocationInconsistentCellState
import dev.nightjar.mast.detection.analyzers.network_downgrade.CORPUS
import dev.nightjar.mast.detection.analyzers.network_downgrade.Lane
import dev.nightjar.mast.detection.analyzers.network_downgrade.corpus
import dev.nightjar.mast.detection.analyzers.network_downgrade.fixtureDir
import dev.nightjar.mast.detection.analyzers.network_downgrade.fixtures
import dev.nightjar.mast.detection.analyzers.network_downgrade.laneFor
import dev.nightjar.mast.detection.analyzers.positioning_disagreement.PositioningDisagreementState
import dev.nightjar.mast.detection.analyzers.support.BundledAnalyzers
import dev.nightjar.mast.detection.runtime.exec.ActivationInputs
import dev.nightjar.mast.detection.runtime.exec.ActivationPlanner
import dev.nightjar.mast.detection.runtime.exec.available
import dev.nightjar.mast.detection.runtime.exec.simContext
import dev.nightjar.mast.detection.runtime.exec.withStatus
import nightjar.contract.v1.Confidence
import nightjar.contract.v1.NormalizedEvent
import nightjar.contract.v1.PositionObserved
import nightjar.contract.v1.Source
import org.junit.Test

class LocationMismatchAnalyzerTest {
    private val analyzer = LocationMismatchAnalyzer()

    @Test
    fun `the descriptor copy matches the asset and compiles with the analyzer`() {
        assertThat(analyzer.descriptor).isEqualTo(BundledAnalyzers.descriptor(STEM))
        assertThat(AnalyzerDescriptorYaml.decode(BundledAnalyzers.text(STEM))).isEqualTo(analyzer.descriptor)
        val compiled = BundledAnalyzers.compile(STEM, mapOf(LocationMismatchAnalyzer.ID to analyzer))
        assertThat(compiled.id).isEqualTo(LocationMismatchAnalyzer.ID)
        assertThat(analyzer.descriptor.id).isEqualTo(analyzer.meta.id)
        assertThat(analyzer.descriptor.version).isEqualTo(LocationMismatchAnalyzer.VERSION)
    }

    @Test
    fun `every reason of both groups keeps the severity class incident type gates and call rule of its old check`() {
        val descriptor = analyzer.descriptor
        assertThat(descriptor.signals.map { it.key }).containsExactly(
            "far_from_prior", "impossible_speed", "position_disagreement", "nfw_position_context",
        )
        for (reason in listOf("far_from_prior", "impossible_speed")) {
            val signal = descriptor.signals.single { it.key == reason }
            assertWithMessage(reason).that(signal.raw).isEqualTo(RawSeverity.LOW)
            assertWithMessage(reason).that(signal.resolvedClass).isEqualTo(SignalClass.WEAK)
            assertWithMessage(reason).that(signal.incidentType).isEqualTo(IncidentType.UNTRUSTED_TOWER)
            assertWithMessage(reason).that(descriptor.gatesFor(reason)).containsExactly(GateId.ROAMING_FOREIGN_PLMN)
            assertWithMessage(reason).that(descriptor.quietDuringEmergencyCallFor(reason)).isFalse()
        }
        for (reason in listOf("position_disagreement", "nfw_position_context")) {
            val signal = descriptor.signals.single { it.key == reason }
            assertWithMessage(reason).that(signal.raw).isEqualTo(RawSeverity.INFO)
            assertWithMessage(reason).that(signal.resolvedClass).isEqualTo(SignalClass.WEAK)
            assertWithMessage(reason).that(signal.incidentType).isEqualTo(IncidentType.LOCATION_REQUESTED)
            assertWithMessage(reason).that(descriptor.gatesFor(reason)).isEmpty()
            assertWithMessage(reason).that(descriptor.quietDuringEmergencyCallFor(reason)).isTrue()
        }
        assertThat(descriptor.severityOut).containsExactly(RawSeverity.LOW, RawSeverity.INFO)
    }

    @Test
    fun `the position source is required and the tower and delivery sources are optional`() {
        val descriptor = analyzer.descriptor
        val compiled = BundledAnalyzers.compile(STEM, mapOf(LocationMismatchAnalyzer.ID to analyzer))
        val required = descriptor.requires.all
        fun inputs(usable: Set<CapabilityId>, missing: Set<CapabilityId>) = ActivationInputs(
            capabilities = usable.associateWith { available() } + missing.associateWith { withStatus(AvailabilityStatus.UNAVAILABLE) },
            reachableConfidence = descriptor.consumes.associateWith { Confidence.CONFIDENCE_HIGH },
            providedEventTypes = (usable + missing).associateWith { descriptor.consumes.toSet() },
        )
        val optional = descriptor.optional.toSet()
        assertThat(optional).containsExactly(
            CapabilityId("obs.cell.serving"), CapabilityId("data.cell_history"), CapabilityId("obs.loc.nfw"),
        )
        assertThat(ActivationPlanner.evaluate(listOf(compiled), inputs(required, optional)).activeIds).containsExactly(descriptor.id)
        for (missing in required) {
            assertWithMessage(missing.value)
                .that(ActivationPlanner.evaluate(listOf(compiled), inputs(required - missing, setOf(missing))).activeIds).isEmpty()
        }
    }

    @Test
    fun `every string of the descriptor exists`() {
        val strings = BundledAnalyzers.stringNames(DETECTOR)
        val descriptor = analyzer.descriptor
        val refs = descriptor.unavailable.map { it.reason } +
            descriptor.signals.flatMap { listOfNotNull(it.strings?.title, it.strings?.summary) } +
            listOfNotNull(descriptor.strings.title, descriptor.strings.summary, descriptor.strings.learnMore, descriptor.fpNote) +
            descriptor.strings.innocentCauses + descriptor.strings.whatToDo
        for (ref in refs) {
            val name = ref.value.removePrefix("@string/")
            assertWithMessage(name).that(strings).contains(name)
        }
    }

    @Test
    fun `every fixture of the former tower check gives its findings under the new analyzer`() {
        runFixtures("location_inconsistent_cell")
    }

    @Test
    fun `every fixture of the former position check gives its findings under the new analyzer`() {
        runFixtures("positioning_disagreement")
    }

    @Test
    fun `every fixture of the new analyzer gives its findings, with a positive and a negative one for each group`() {
        runFixtures(DETECTOR)
        val all = fixtures(fixtureDir(DETECTOR))
        for (group in listOf("tower", "position")) {
            val ofGroup = all.filter { it.name.startsWith(group) }
            assertWithMessage(group).that(ofGroup.any { it.expected.isNotEmpty() }).isTrue()
            assertWithMessage(group).that(ofGroup.any { it.expected.isEmpty() }).isTrue()
        }
    }

    @Test
    fun `the reference captures give no finding on either SIM`() {
        for (name in CORPUS) {
            val events = corpus(name)
            for (sim in 0..1) {
                assertWithMessage("$name SIM $sim").that(Lane(LocationMismatchAnalyzer(), sim).feedAll(events)).isEmpty()
            }
        }
    }

    @Test
    fun `a position of low confidence never reaches the position check`() {
        val lane = Lane(analyzer)
        val low = NormalizedEvent(
            seq = 1,
            ts_elapsed_ns = 1_000_000_000L,
            sim = 0,
            source = Source.SOURCE_FW,
            confidence = Confidence.CONFIDENCE_LOW,
            backend = "aosp",
            ts_wall_ms = 1_700_000_000_000L,
            schema_minor = 1,
            position_observed = PositionObserved(
                provider = PositionObserved.Provider.PROVIDER_GNSS,
                lat_e7 = 5_000_000,
                lon_e7 = 5_000_000,
                accuracy_m = 8,
                valid = true,
            ),
        )
        val before = lane.stateBytes()
        lane.feed(low)
        val parts = LocationMismatchState.decode(lane.stateBytes())
        assertThat(parts).isNotNull()
        // The position check kept its empty memory: no skipped count and no fix.
        assertThat(parts!!.position).isEqualTo(LocationMismatchState.decode(before)!!.position)
    }

    @Test
    fun `the checkpoint keeps both memories and a damaged checkpoint starts both checks empty`() {
        val initial = analyzer.initialState()
        val parts = LocationMismatchState.decode(initial)
        assertThat(parts).isNotNull()
        assertThat(LocationMismatchState(parts!!.tower, parts.position).encode()).isEqualTo(initial)

        for (damaged in listOf(ByteArray(0), byteArrayOf(9), initial.copyOf(initial.size - 1), initial + byteArrayOf(0))) {
            assertThat(LocationMismatchState.decode(damaged)).isNull()
            // The analyzer does not throw and goes on with fresh memories.
            val step = analyzer.onTick(simContext(), damaged, 5L)
            assertThat(LocationMismatchState.decode(step.state)).isNotNull()
        }
    }

    @Test
    fun `the checkpoint of the former checks becomes the checkpoint of the new analyzer`() {
        val tower = analyzerTowerState()
        val position = analyzerPositionState()
        val joined = LocationMismatchState.decode(LocationMismatchAnalyzer.stateFromFormer(tower, position))!!
        assertThat(joined.tower).isEqualTo(tower)
        assertThat(joined.position).isEqualTo(position)

        // A check with no saved state starts empty.
        val onlyTower = LocationMismatchState.decode(LocationMismatchAnalyzer.stateFromFormer(tower, null))!!
        assertThat(onlyTower.tower).isEqualTo(tower)
        assertThat(onlyTower.position).isEqualTo(LocationMismatchState.decode(analyzer.initialState())!!.position)
        val onlyPosition = LocationMismatchState.decode(LocationMismatchAnalyzer.stateFromFormer(null, position))!!
        assertThat(onlyPosition.tower).isEqualTo(LocationMismatchState.decode(analyzer.initialState())!!.tower)
        assertThat(onlyPosition.position).isEqualTo(position)
    }

    @Test
    fun `the next deadline is none for the first state and the position window end when a disagreement is open`() {
        assertThat(analyzer.nextDeadlineNs(analyzer.initialState(), 0L)).isNull()
        assertThat(analyzer.nextDeadlineNs(byteArrayOf(1, 2, 3), 0L)).isNull()

        val lastFarNs = 11_000_000_000L
        val open = LocationMismatchState(
            analyzer.initialState().let { LocationMismatchState.decode(it)!!.tower },
            PositioningDisagreementState(openSeqs = listOf(1L, 2L), openLastFarNs = lastFarNs).encode(),
        ).encode()

        assertThat(analyzer.nextDeadlineNs(open, 0L))
            .isEqualTo(lastFarNs + dev.nightjar.mast.detection.analyzers.positioning_disagreement.PositioningDisagreementAnalyzer.OPEN_IDLE_NS + 1)
    }

    /** A tower memory that is not the empty one. */
    private fun analyzerTowerState(): ByteArray = LocationInconsistentCellState(firstEventNs = 42L).encode()

    /** A position memory that is not the empty one. */
    private fun analyzerPositionState(): ByteArray = PositioningDisagreementState(skipped = 3L).encode()

    private fun runFixtures(detector: String) {
        val all = fixtures(fixtureDir(detector))
        assertThat(all).isNotEmpty()
        for (fixture in all) {
            val found = laneFor(LocationMismatchAnalyzer(), fixture).feedAll(fixture.events.events)
            assertWithMessage(fixture.name)
                .that(found.map { Triple(it.reason, it.rawSeverity, it.evidenceSeqs) })
                .isEqualTo(fixture.expected.map { Triple(it.reason, it.severity, it.evidenceSeqs) })
            for (finding in found) {
                assertWithMessage(fixture.name).that(finding.analyzerId).isEqualTo(LocationMismatchAnalyzer.ID)
                assertWithMessage(fixture.name).that(finding.analyzerVersion).isEqualTo(LocationMismatchAnalyzer.VERSION)
                assertWithMessage(fixture.name).that(finding.signalKey).isEqualTo("${LocationMismatchAnalyzer.ID}.${finding.reason}")
            }
        }
    }

    private companion object {
        const val STEM = "location-mismatch"
        const val DETECTOR = "location_mismatch"
    }
}
