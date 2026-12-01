package dev.nightjar.mast.correlation.signal

import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.core.api.model.detection.Finding
import dev.nightjar.mast.core.api.model.detection.IncidentType
import dev.nightjar.mast.core.api.model.detection.RawSeverity
import dev.nightjar.mast.core.api.model.detection.SignalClass
import dev.nightjar.mast.correlation.group.CloseReason
import dev.nightjar.mast.correlation.group.FindingGroup
import dev.nightjar.mast.dal.api.plugin.SimSlot
import org.junit.Test
import kotlin.test.assertFailsWith

class PhenomenonMergerTest {

    // The redirect example: one redirect seen by two sources is one strong signal.

    @Test
    fun `a redirect from the modem log and a drop from the framework for one redirect give one strong signal`() {
        val signals = signalsOf(redirect(atNs = 0, seq = 1), netTypeDrop(atNs = 3 * MINUTE_NS, seq = 2))
        val signal = signals.single()
        assertThat(signal.signalClass).isEqualTo(SignalClass.STRONG)
        assertThat(signal.phenomenon).isEqualTo(TO_GERAN)
        assertThat(signal.memberCount).isEqualTo(2)
        assertThat(signal.evidenceSeqs).containsExactly(1L, 2L).inOrder()
        assertThat(signal.decidingStep).isEqualTo(MappingStep(MappingSource.DEFAULT, SignalClass.STRONG, "severity:high"))
        // One strong signal, not strong plus medium.
        assertThat(SignalSummary.of(signals)).isEqualTo(SignalSummary(1, 0, 0, 0, 0))
    }

    @Test
    fun `a drop to 2G first and a stronger redirect later still give one strong signal`() {
        val signal = signalsOf(netTypeDrop(atNs = 0), redirect(atNs = 2 * MINUTE_NS)).single()
        assertThat(signal.signalClass).isEqualTo(SignalClass.STRONG)
        assertThat(signal.firstNs).isEqualTo(0)
        assertThat(signal.lastNs).isEqualTo(2 * MINUTE_NS)
    }

    // Window edges.

    @Test
    fun `the same phenomenon exactly 60 s later merges`() {
        val signals = signalsOf(pagingRate(atNs = 0), pagingRate(atNs = 60 * SECOND_NS, evidence = listOf(5L)))
        assertThat(signals).hasSize(1)
        assertThat(signals.single().evidenceSeqs).containsExactly(4L, 5L).inOrder()
    }

    @Test
    fun `the same phenomenon 60 s and 1 ns later is a new signal`() {
        val signals = signalsOf(pagingRate(atNs = 0), pagingRate(atNs = 60 * SECOND_NS + 1))
        assertThat(signals).hasSize(2)
    }

    @Test
    fun `a drop to 2G merges for exactly 10 min`() {
        assertThat(signalsOf(redirect(atNs = 0), netTypeDrop(atNs = 10 * MINUTE_NS))).hasSize(1)
    }

    @Test
    fun `a drop to 2G 10 min and 1 ns after the redirect is a new signal`() {
        val signals = signalsOf(redirect(atNs = 0), netTypeDrop(atNs = 10 * MINUTE_NS + 1))
        assertThat(signals.map { it.signalClass }).containsExactly(SignalClass.STRONG, SignalClass.MEDIUM).inOrder()
    }

    @Test
    fun `the window counts from the latest member, so a run with short gaps is one signal`() {
        val signals = signalsOf(
            pagingRate(atNs = 0),
            pagingRate(atNs = 50 * SECOND_NS, evidence = listOf(5L)),
            pagingRate(atNs = 100 * SECOND_NS, evidence = listOf(6L)),
        )
        assertThat(signals.single().memberCount).isEqualTo(3)
    }

    @Test
    fun `a configured window replaces the default for its phenomenon only`() {
        val merger = PhenomenonMerger(MergeConfig(windowsByPhenomenon = mapOf("paging.rate_high" to 5 * MINUTE_NS)))
        assertThat(signalsOf(pagingRate(atNs = 0), pagingRate(atNs = 4 * MINUTE_NS), merger = merger)).hasSize(1)
        // The drop to 2G has no entry now, so it falls back to 60 s.
        assertThat(signalsOf(redirect(atNs = 0), netTypeDrop(atNs = 2 * MINUTE_NS), merger = merger)).hasSize(2)
    }

    // What never merges.

    @Test
    fun `the same phenomenon on two SIM slots never merges`() {
        val signals = signalsOf(redirect(sim = SIM_0), netTypeDrop(sim = SIM_1))
        assertThat(signals.map { it.sim }).containsExactly(SIM_0, SIM_1).inOrder()
    }

    @Test
    fun `device-wide findings never merge with a SIM slot`() {
        val signals = signalsOf(pagingRate(sim = SimSlot.DEVICE), pagingRate(sim = SIM_0))
        assertThat(signals.map { it.sim }).containsExactly(SimSlot.DEVICE, SIM_0).inOrder()
    }

    @Test
    fun `different phenomena never merge`() {
        val signals = signalsOf(redirect(atNs = 0), fakeBs(atNs = 0))
        assertThat(signals.map { it.phenomenon }).containsExactly(FAKE_BS, TO_GERAN).inOrder()
    }

    @Test
    fun `a finding of an unknown analyzer never raises a signal`() {
        val signals = signalsOf(
            netTypeDrop(atNs = 0),
            finding("no_such_analyzer", "x", RawSeverity.HIGH, TO_GERAN, atNs = 1, signalClass = SignalClass.STRONG),
        )
        assertThat(signals.single { it.countsForVerdict }.signalClass).isEqualTo(SignalClass.MEDIUM)
        assertThat(signals.single { !it.countsForVerdict }.exclusion).isEqualTo(Exclusion.UNKNOWN_ANALYZER)
    }

    // Unknown time.

    @Test
    fun `with unknown time every signal is excluded and nothing counts`() {
        val signals = signalsOf(redirect(), fakeBs(), timeKnown = false)
        assertThat(signals.map { it.exclusion }).containsExactly(Exclusion.UNKNOWN_TIME, Exclusion.UNKNOWN_TIME)
        assertThat(signals.none { it.countsForVerdict }).isTrue()
        assertThat(SignalSummary.of(signals)).isEqualTo(SignalSummary(0, 0, 0, 0, 2))
    }

    @Test
    fun `a group closed for unknown time gives no signal that counts`() {
        val signals = PhenomenonMerger().mergeGroup(group(CloseReason.UNKNOWN_TIME, fakeBs()), classifier)
        assertThat(signals.single().exclusion).isEqualTo(Exclusion.UNKNOWN_TIME)
        assertThat(SignalSummary.of(signals).strong).isEqualTo(0)
    }

    @Test
    fun `an idle or open group gives signals that count`() {
        val idle = PhenomenonMerger().mergeGroup(group(CloseReason.IDLE, redirect(), netTypeDrop(atNs = 1)), classifier)
        val open = PhenomenonMerger().mergeGroup(group(null, fakeBs()), classifier)
        assertThat(idle.single().countsForVerdict).isTrue()
        assertThat(idle.single().signalClass).isEqualTo(SignalClass.STRONG)
        assertThat(open.single().countsForVerdict).isTrue()
    }

    // Order and determinism.

    @Test
    fun `the same findings in any order give the same signals`() {
        val script = listOf(
            redirect(atNs = 0, seq = 1),
            fakeBs(atNs = 10 * SECOND_NS, seq = 2),
            netTypeDrop(atNs = 3 * MINUTE_NS, seq = 3),
            pagingRate(atNs = 4 * MINUTE_NS, evidence = listOf(4L)),
            pagingRate(atNs = 4 * MINUTE_NS + 30 * SECOND_NS, evidence = listOf(5L)),
            redirect(atNs = 0, sim = SIM_1, seq = 6),
        )
        val forward = signalsOf(*script.toTypedArray())
        val backward = signalsOf(*script.reversed().toTypedArray())
        assertThat(backward).isEqualTo(forward)
        assertThat(forward.map { "${it.sim.index} ${it.phenomenon} ${it.signalClass.key}" }).containsExactly(
            "0 downgrade.to_geran strong",
            "1 downgrade.to_geran strong",
            "0 cell.fake_base_station strong",
            "0 paging.rate_high medium",
        ).inOrder()
    }

    @Test
    fun `on a class tie the earliest member gives the incident type`() {
        val first = pagingRate(atNs = 0)
        val second = finding(
            "paging_rate",
            "paging_rate_high",
            RawSeverity.LOW,
            "paging.rate_high",
            atNs = 1,
            incidentType = IncidentType.LOCATION_REQUESTED,
        )
        assertThat(signalsOf(second, first).single().incidentType).isEqualTo(IncidentType.LOCATION_REQUESTED)
    }

    @Test
    fun `the strongest member gives the incident type`() {
        val signal = signalsOf(
            netTypeDrop(atNs = 0),
            finding(
                "redirect_downgrade",
                "redirect_before_security",
                RawSeverity.HIGH,
                TO_GERAN,
                atNs = 1,
                incidentType = IncidentType.ENCRYPTION_OFF,
            ),
        ).single()
        assertThat(signal.incidentType).isEqualTo(IncidentType.ENCRYPTION_OFF)
    }

    @Test
    fun `no findings give no signals`() {
        assertThat(PhenomenonMerger().merge(emptyList())).isEmpty()
    }

    @Test
    fun `duplicate findings merge and their evidence counts once`() {
        val signal = signalsOf(redirect(seq = 7), redirect(seq = 7)).single()
        assertThat(signal.memberCount).isEqualTo(2)
        assertThat(signal.evidenceSeqs).containsExactly(7L)
        assertThat(signal.mappingPath).hasSize(1)
    }

    @Test
    fun `times at the ends of the range neither overflow nor merge`() {
        val signals = signalsOf(pagingRate(atNs = Long.MIN_VALUE), pagingRate(atNs = Long.MAX_VALUE))
        assertThat(signals.map { it.firstNs }).containsExactly(Long.MIN_VALUE, Long.MAX_VALUE).inOrder()
    }

    @Test
    fun `negative times from an earlier boot merge like other times`() {
        val signals = signalsOf(pagingRate(atNs = -90 * SECOND_NS), pagingRate(atNs = -45 * SECOND_NS))
        assertThat(signals.single().memberCount).isEqualTo(2)
    }

    // Limits.

    @Test
    fun `the evidence limit keeps the lowest numbers and counts the rest`() {
        val merger = PhenomenonMerger(MergeConfig(maxEvidencePerSignal = 3))
        val signal = signalsOf(pagingRate(evidence = listOf(5L, 1L, 4L, 3L, 2L)), merger = merger).single()
        assertThat(signal.evidenceSeqs).containsExactly(1L, 2L, 3L).inOrder()
        assertThat(signal.droppedEvidence).isEqualTo(2)
    }

    @Test
    fun `the member limit keeps the first members but the class counts every member`() {
        val merger = PhenomenonMerger(MergeConfig(maxMembersPerSignal = 2))
        val signal = signalsOf(
            netTypeDrop(atNs = 0, seq = 1),
            netTypeDrop(atNs = 1, seq = 2),
            redirect(atNs = 2, seq = 3),
            merger = merger,
        ).single()
        assertThat(signal.members).hasSize(2)
        assertThat(signal.memberCount).isEqualTo(3)
        assertThat(signal.droppedMembers).isEqualTo(1)
        assertThat(signal.signalClass).isEqualTo(SignalClass.STRONG)
        assertThat(signal.evidenceSeqs).containsExactly(1L, 2L, 3L).inOrder()
        assertThat(signal.lastNs).isEqualTo(2)
    }

    @Test
    fun `the step limit counts dropped steps and always keeps the deciding step`() {
        val merger = PhenomenonMerger(MergeConfig(maxMappingSteps = 1))
        val signal = signalsOf(netTypeDrop(atNs = 0), redirect(atNs = 1), merger = merger).single()
        assertThat(signal.mappingPath.map { it.line }).containsExactly("default medium severity:low")
        assertThat(signal.droppedMappingSteps).isEqualTo(1)
        assertThat(signal.decidingStep.line).isEqualTo("default strong severity:high")
    }

    @Test
    fun `a bad configuration is refused`() {
        assertFailsWith<IllegalArgumentException> { MergeConfig(defaultWindowNs = 0) }
        assertFailsWith<IllegalArgumentException> { MergeConfig(windowsByPhenomenon = mapOf(TO_GERAN to -1L)) }
        assertFailsWith<IllegalArgumentException> { MergeConfig(windowsByPhenomenon = mapOf(" " to SECOND_NS)) }
        assertFailsWith<IllegalArgumentException> { MergeConfig(maxMembersPerSignal = 0) }
        assertFailsWith<IllegalArgumentException> { MergeConfig(maxEvidencePerSignal = 0) }
        assertFailsWith<IllegalArgumentException> { MergeConfig(maxMappingSteps = 0) }
    }

    @Test
    fun `the default windows are 60 s and 10 min for a drop to 2G`() {
        val config = MergeConfig()
        assertThat(config.windowFor("paging.rate_high")).isEqualTo(60 * SECOND_NS)
        assertThat(config.windowFor(TO_GERAN)).isEqualTo(10 * MINUTE_NS)
    }

    // One source event gives one signal.

    @Test
    fun `two detectors that fire on one source event count once at the higher class`() {
        val strong = redirect(seq = 7).copy(sourceEventSeq = 7)
        val medium = netTypeDrop(seq = 7).copy(phenomenon = OTHER_NAME, sourceEventSeq = 7)
        val signals = signalsOf(strong, medium)
        val signal = signals.single()
        assertThat(signal.signalClass).isEqualTo(SignalClass.STRONG)
        assertThat(signal.phenomenon).isEqualTo(TO_GERAN)
        assertThat(signal.memberCount).isEqualTo(2)
        assertThat(signal.evidenceSeqs).containsExactly(7L)
        // One strong signal, never strong plus medium, so strong-plus-medium cannot match.
        assertThat(SignalSummary.of(signals)).isEqualTo(SignalSummary(1, 0, 0, 0, 0))
    }

    @Test
    fun `the signal takes the phenomenon of the strongest member in any input order`() {
        // The weaker phenomenon sorts first at the same time; the strong one still names the signal.
        val strong = redirect(seq = 7).copy(sourceEventSeq = 7)
        val medium = netTypeDrop(seq = 7).copy(phenomenon = "aaa.first", sourceEventSeq = 7)
        val forward = signalsOf(medium, strong)
        val backward = signalsOf(strong, medium)
        assertThat(forward).isEqualTo(backward)
        assertThat(forward.single().phenomenon).isEqualTo(TO_GERAN)
        assertThat(forward.single().signalClass).isEqualTo(SignalClass.STRONG)
    }

    @Test
    fun `findings of one source event merge also when their times are further apart than the window`() {
        val strong = redirect(atNs = 0, seq = 7).copy(sourceEventSeq = 7)
        val medium = netTypeDrop(atNs = 20 * MINUTE_NS, seq = 7).copy(phenomenon = OTHER_NAME, sourceEventSeq = 7)
        val signal = signalsOf(strong, medium).single()
        assertThat(signal.signalClass).isEqualTo(SignalClass.STRONG)
        // A member that joins only through its source event does not move the window end.
        assertThat(signal.lastNs).isEqualTo(0L)
        assertThat(signal.memberCount).isEqualTo(2)
    }

    @Test
    fun `a late finding of an old event does not hold the signal open for an independent event`() {
        val first = redirect(atNs = 0, seq = 1).copy(sourceEventSeq = 1)
        val late = netTypeDrop(atNs = 20 * MINUTE_NS, seq = 1).copy(phenomenon = OTHER_NAME, sourceEventSeq = 1)
        val second = redirect(atNs = 25 * MINUTE_NS, seq = 2).copy(sourceEventSeq = 2)
        val signals = signalsOf(first, late, second)
        assertThat(signals).hasSize(2)
        assertThat(signals.map { it.signalClass }).containsExactly(SignalClass.STRONG, SignalClass.STRONG)
        assertThat(signals.first().memberCount).isEqualTo(2)
        assertThat(signals.last().evidenceSeqs).containsExactly(2L)
    }

    @Test
    fun `the same event number from two sources stays two signals`() {
        val strong = redirect(seq = 7).copy(sourceEventSeq = 7, sourceEventSource = 1, sourceEventBackend = "qualcomm")
        val medium = netTypeDrop(seq = 7).copy(
            phenomenon = OTHER_NAME,
            sourceEventSeq = 7,
            sourceEventSource = 2,
            sourceEventBackend = "qualcomm",
        )
        assertThat(signalsOf(strong, medium)).hasSize(2)
    }

    @Test
    fun `the same event number from two backends stays two signals`() {
        val strong = redirect(seq = 7).copy(sourceEventSeq = 7, sourceEventSource = 1, sourceEventBackend = "qualcomm")
        val medium = netTypeDrop(seq = 7).copy(
            phenomenon = OTHER_NAME,
            sourceEventSeq = 7,
            sourceEventSource = 1,
            sourceEventBackend = "oplus",
        )
        assertThat(signalsOf(strong, medium)).hasSize(2)
    }

    @Test
    fun `the same event from one source and backend still merges`() {
        val strong = redirect(seq = 7).copy(sourceEventSeq = 7, sourceEventSource = 1, sourceEventBackend = "qualcomm")
        val medium = netTypeDrop(seq = 7).copy(
            phenomenon = OTHER_NAME,
            sourceEventSeq = 7,
            sourceEventSource = 1,
            sourceEventBackend = "qualcomm",
        )
        assertThat(signalsOf(strong, medium)).hasSize(1)
    }

    @Test
    fun `a later finding of one source event joins its signal after another signal of that name opened`() {
        val strong = redirect(atNs = 0, seq = 7).copy(sourceEventSeq = 7)
        // A new redirect run opens 15 min later, then a late finding of the first event arrives.
        val laterRun = redirect(atNs = 15 * MINUTE_NS, seq = 8).copy(sourceEventSeq = 8)
        val late = netTypeDrop(atNs = 16 * MINUTE_NS, seq = 7).copy(phenomenon = OTHER_NAME, sourceEventSeq = 7)
        val signals = signalsOf(strong, laterRun, late)
        assertThat(signals).hasSize(2)
        assertThat(signals.first().memberCount).isEqualTo(2)
        assertThat(signals.first().evidenceSeqs).containsExactly(7L)
        assertThat(signals.last().memberCount).isEqualTo(1)
        assertThat(signals.last().evidenceSeqs).containsExactly(8L)
    }

    @Test
    fun `findings that share only a supporting event stay separate`() {
        val strong = redirect(seq = 1).copy(evidenceSeqs = listOf(1L, 9L), sourceEventSeq = 1)
        val medium = netTypeDrop(seq = 2).copy(phenomenon = OTHER_NAME, evidenceSeqs = listOf(2L, 9L), sourceEventSeq = 2)
        val signals = signalsOf(strong, medium)
        assertThat(signals).hasSize(2)
        assertThat(SignalSummary.of(signals)).isEqualTo(SignalSummary(1, 1, 0, 0, 0))
    }

    @Test
    fun `a source event merges only when both findings name it`() {
        val strong = redirect(seq = 7).copy(sourceEventSeq = 7)
        val unnamed = netTypeDrop(seq = 7).copy(phenomenon = OTHER_NAME)
        assertThat(signalsOf(strong, unnamed)).hasSize(2)
    }

    @Test
    fun `a window-close finding and a detector firing on the same unrelated event stay two signals`() {
        // The window-close finding lists only its window (events 3 and 4) and has no trigger; the
        // other detector fired on event 9, which only closed the window.
        val windowClose = redirect(atNs = 0, seq = 3).copy(evidenceSeqs = listOf(3L, 4L), sourceEventSeq = null)
        val firedOnEvent = netTypeDrop(atNs = 0, seq = 9).copy(phenomenon = OTHER_NAME, sourceEventSeq = 9)
        val signals = signalsOf(windowClose, firedOnEvent)
        assertThat(signals).hasSize(2)
        assertThat(SignalSummary.of(signals)).isEqualTo(SignalSummary(1, 1, 0, 0, 0))
    }

    @Test
    fun `findings without a source event merge by phenomenon only, as before`() {
        assertThat(signalsOf(redirect(seq = 7), netTypeDrop(seq = 7).copy(phenomenon = OTHER_NAME))).hasSize(2)
        assertThat(signalsOf(redirect(seq = 1), netTypeDrop(atNs = 1, seq = 2))).hasSize(1)
    }

    @Test
    fun `one source event of two incident types stays apart`() {
        val strong = redirect(seq = 7).copy(sourceEventSeq = 7)
        val tower = fakeBs(seq = 7).copy(sourceEventSeq = 7)
        val signals = signalsOf(strong, tower)
        assertThat(signals).hasSize(2)
        assertThat(signals.map { it.incidentType }).containsExactly(IncidentType.UNTRUSTED_TOWER, IncidentType.FORCED_2G)
    }

    @Test
    fun `one source event on two SIM slots stays apart`() {
        val strong = redirect(seq = 7).copy(sourceEventSeq = 7)
        val otherSim = netTypeDrop(seq = 7, sim = SIM_1).copy(phenomenon = OTHER_NAME, sourceEventSeq = 7)
        assertThat(signalsOf(strong, otherSim).map { it.sim }).containsExactly(SIM_0, SIM_1).inOrder()
    }

    @Test
    fun `a finding that does not count never joins a counting signal through its source event`() {
        val strong = redirect(seq = 7).copy(sourceEventSeq = 7)
        val unknown = finding("no_such_analyzer", "x", RawSeverity.HIGH, OTHER_NAME, evidence = listOf(7L))
            .copy(sourceEventSeq = 7)
        val signals = signalsOf(strong, unknown)
        assertThat(signals).hasSize(2)
        assertThat(signals.single { it.countsForVerdict }.memberCount).isEqualTo(1)
    }

    @Test
    fun `with unknown time findings of one source event give one excluded signal`() {
        val strong = redirect(seq = 7).copy(sourceEventSeq = 7)
        val medium = netTypeDrop(seq = 7).copy(phenomenon = OTHER_NAME, sourceEventSeq = 7)
        val signal = signalsOf(strong, medium, timeKnown = false).single()
        assertThat(signal.exclusion).isEqualTo(Exclusion.UNKNOWN_TIME)
        assertThat(signal.countsForVerdict).isFalse()
    }

    private fun group(reason: CloseReason?, vararg findings: Finding): FindingGroup {
        val first = findings.minOf { it.tsElapsedNs }
        val last = findings.maxOf { it.tsElapsedNs }
        return FindingGroup(
            id = 1L,
            sim = SIM_0,
            clusterKey = null,
            findings = findings.toList(),
            firstNs = first,
            lastNs = last,
            firstEpochMs = findings.first().tsEpochMs,
            lastEpochMs = findings.last().tsEpochMs,
            lastActivityNs = last,
            droppedFindings = 0,
            replacedFindings = 0,
            closeReason = reason,
        )
    }

    private companion object {
        /** A phenomenon name that no other test finding uses. */
        const val OTHER_NAME: String = "redirect.any"
    }
}
