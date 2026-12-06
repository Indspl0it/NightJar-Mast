package dev.nightjar.mast.alerts.content

import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.alerts.decide.TestIncidents
import dev.nightjar.mast.core.api.analyzer.descriptor.AnalyzerStrings
import dev.nightjar.mast.core.api.feature.StringRef
import dev.nightjar.mast.core.api.model.detection.GateId
import dev.nightjar.mast.core.api.model.detection.GateResult
import dev.nightjar.mast.core.api.model.detection.IncidentType
import dev.nightjar.mast.core.api.model.detection.SignalClass
import dev.nightjar.mast.core.api.model.detection.Verdict
import nightjar.contract.v1.CellKey
import org.junit.Test
import java.time.ZoneOffset
import java.util.Locale
import kotlin.test.assertFailsWith

class AlertContentBuilderTest {

    private val downgradeTexts = AnalyzerStrings(
        title = StringRef("@string/network_downgrade_title"),
        summary = StringRef("@string/network_downgrade_summary"),
        innocentCauses = listOf(StringRef("@string/network_downgrade_innocent_coverage")),
    )
    private val warnings = mutableListOf<String>()

    private val knownTexts = AnalyzerTexts { if (it == "network_downgrade") downgradeTexts else null }

    private fun builder(texts: AnalyzerTexts = knownTexts) =
        AlertContentBuilder(texts, { ZoneOffset.UTC }, { Locale.US }, { warnings += it })

    private val now = TestIncidents.T0 + 29 * TestIncidents.MINUTE + 30_000L

    @Test
    fun theTechnicalContentHoldsEveryField() {
        val roaming = GateId.ROAMING_FOREIGN_PLMN
        val gate = GateResult(roaming, fired = true, explanationKey = "gate_roaming_explained", evidence = emptyMap())
        val finding = TestIncidents.finding().copy(gatesEvaluated = listOf(gate), evidenceSeqs = listOf(7L, 8L))
        val incident = TestIncidents.incident(signals = listOf(finding)).copy(gatesApplied = setOf(roaming))
        val tower = TowerFacts(firstSeenMs = now - 1_000L, daysSeen = 1)

        val content = builder().build(incident, tower, now, AlertLevel.TECHNICAL)

        assertThat(content.verdict).isEqualTo(Verdict.LIKELY_ATTACK)
        assertThat(content.title).isEqualTo(TextRef("alert_forced_2g_title"))
        assertThat(content.sim).isEqualTo(SimLabel(TextRef(AlertContentBuilder.SIM_ONE, listOf("1")), SimChip.SIM_1))
        assertThat(content.tower).isEqualTo(TextRef(TowerPhrase.NEW.key))
        assertThat(content.whenPhrase).isEqualTo(TextRef(AlertContentBuilder.WHEN_JUST_NOW))
        assertThat(content.summary).isEqualTo(TextRef("alert_forced_2g_summary"))
        assertThat(content.harmless).containsExactly(TextRef("network_downgrade_innocent_coverage"))
        assertThat(content.action).isEqualTo(AlertAction("lockdown", TextRef("alert_action_lockdown_sim", listOf("1"))))
        assertThat(content.evidence)
            .containsExactly(EvidenceLine(TextRef("network_downgrade_title"), EvidenceWeight.STRONG))
        assertThat(content.gates).containsExactly(TextRef("gate_roaming_explained"))
        assertThat(content.gateIds).containsExactly(GateId.ROAMING_FOREIGN_PLMN)
        assertThat(content.honestLimit).isEqualTo(TextRef("alert_forced_2g_limit"))
        assertThat(content.technical)
            .isEqualTo(TechnicalDetail(listOf(AnalyzerRef("network_downgrade", 1)), listOf(7L, 8L)))
        assertThat(warnings).isEmpty()
    }

    @Test
    fun theContentNamesTheFirstCellWithAnIdAndTheStartAndEndTimes() {
        val cells = listOf(CellKey(cell_id = 0L), CellKey(cell_id = 50_117L), CellKey(cell_id = 9L))
        val ended = TestIncidents.incident(open = false).copy(cells = cells)

        val content = builder().build(ended, null, now, AlertLevel.GLANCE)

        assertThat(content.cell).isEqualTo(TextRef(AlertContentBuilder.CELL, listOf("50117")))
        assertThat(content.startEpochMs).isEqualTo(TestIncidents.T0)
        assertThat(content.endEpochMs).isEqualTo(TestIncidents.T0 + 29 * TestIncidents.MINUTE)
    }

    @Test
    fun anOpenIncidentWithNoCellHasNoCellAndNoEndTime() {
        val content = builder().build(TestIncidents.incident(open = true), null, now, AlertLevel.GLANCE)

        assertThat(content.cell).isNull()
        assertThat(content.endEpochMs).isNull()
    }

    @Test
    fun aWorthALookOfACellTypeOffersMarkUntrustedAndANoteOffersNoChange() {
        val worth = builder().build(TestIncidents.incident(verdict = Verdict.WORTH_A_LOOK), null, now, AlertLevel.GLANCE)
        val note = builder().build(
            TestIncidents.incident(verdict = Verdict.INFO, type = IncidentType.NETWORK_DOWNGRADED),
            null,
            now,
            AlertLevel.GLANCE,
        )

        assertThat(worth.action).isEqualTo(AlertAction("avoid_suspect_cell", TextRef("alert_action_avoid_suspect_cell")))
        assertThat(note.action.featureId).isEqualTo(IncidentRuleCards.REVIEW_FEATURE)
    }

    @Test
    fun withoutAnInnocentLineTheRuleCardDefaultIsUsedWithAWarning() {
        val content = builder(AnalyzerTexts { null }).build(TestIncidents.incident(), null, now, AlertLevel.TAP)

        assertThat(content.harmless).containsExactly(IncidentRuleCards.of(IncidentType.FORCED_2G).defaultHarmless)
        assertThat(warnings).hasSize(1)
        assertThat(content.evidence.single().signal.key).isEqualTo(AlertContentBuilder.UNKNOWN_SIGNAL)
    }

    @Test
    fun theGlanceLevelShowsNoAnalyzerDetails() {
        val content = builder().build(TestIncidents.incident(), TowerFacts(null, 30), now, AlertLevel.GLANCE)

        assertThat(content.evidence).isEmpty()
        assertThat(content.gates).isEmpty()
        assertThat(content.gateIds).isEmpty()
        assertThat(content.technical).isNull()
        assertThat(content.honestLimit).isNull()
        assertThat(content.harmless).hasSize(1)
        // The only arguments are the SIM number and the time phrase: no IDs, versions or percentages.
        val texts = listOfNotNull(content.title, content.sim.text, content.tower, content.whenPhrase, content.summary)
            .plus(content.harmless)
            .plus(content.action.label)
        assertThat(texts.flatMap { it.args }.all { it.length <= 2 && it.all(Char::isDigit) }).isTrue()
        assertThat(texts.map { it.key }.none { it.startsWith("network_downgrade_title") }).isTrue()
    }

    @Test
    fun theTapLevelDropsOnlyTheTechnicalDetails() {
        val content = builder().build(TestIncidents.incident(), null, now, AlertLevel.TAP)

        assertThat(content.technical).isNull()
        assertThat(content.evidence).isNotEmpty()
        assertThat(content.honestLimit).isNotNull()
    }

    @Test
    fun aLevelCannotBeRaised() {
        val glance = builder().build(TestIncidents.incident(), null, now, AlertLevel.GLANCE)

        assertFailsWith<IllegalArgumentException> { glance.at(AlertLevel.TAP) }
    }

    @Test
    fun evidenceKeepsTheStrongestWeightPerAnalyzerStrongestFirst() {
        val weak = TestIncidents.finding().copy(analyzerId = "other", signalClass = SignalClass.CORROBORATION)
        val medium = TestIncidents.finding().copy(signalClass = SignalClass.MEDIUM)
        val strong = TestIncidents.finding().copy(signalClass = SignalClass.STRONG)
        val incident = TestIncidents.incident(signals = listOf(weak, medium, strong))

        val content = builder().build(incident, null, now, AlertLevel.TAP)

        assertThat(content.evidence.map { it.weight })
            .containsExactly(EvidenceWeight.STRONG, EvidenceWeight.WEAK)
            .inOrder()
    }

    @Test
    fun theTowerPhraseFollowsAgeAndFamiliarity() {
        val day = AlertContentBuilder.NEW_TOWER_MS
        assertThat(AlertContentBuilder.towerPhrase(null, now)).isNull()
        assertThat(AlertContentBuilder.towerPhrase(TowerFacts(null, null), now)).isNull()
        assertThat(AlertContentBuilder.towerPhrase(TowerFacts(now - day + 1, 40), now)).isEqualTo(TowerPhrase.NEW)
        assertThat(AlertContentBuilder.towerPhrase(TowerFacts(now - 10 * day, 1), now)).isEqualTo(TowerPhrase.NEW)
        assertThat(AlertContentBuilder.towerPhrase(TowerFacts(now - 10 * day, 3), now)).isEqualTo(TowerPhrase.RARE)
        assertThat(AlertContentBuilder.towerPhrase(TowerFacts(now - 10 * day, 5), now)).isEqualTo(TowerPhrase.USUAL)
        assertThat(AlertContentBuilder.towerPhrase(TowerFacts(now - 10 * day, null), now)).isNull()
    }

    @Test
    fun theWhenPhraseFollowsTheAge() {
        val incident = TestIncidents.incident()
        val end = incident.endEpochMs
        val b = builder()

        assertThat(b.build(incident, null, end + 5 * TestIncidents.MINUTE, AlertLevel.GLANCE).whenPhrase)
            .isEqualTo(TextRef(AlertContentBuilder.WHEN_MINUTES, listOf("5")))
        assertThat(b.build(incident, null, end + 3 * 60 * TestIncidents.MINUTE, AlertLevel.GLANCE).whenPhrase.key)
            .isEqualTo(AlertContentBuilder.WHEN_TODAY)
        assertThat(b.build(incident, null, end + 24 * 60 * TestIncidents.MINUTE, AlertLevel.GLANCE).whenPhrase.key)
            .isEqualTo(AlertContentBuilder.WHEN_YESTERDAY)
        assertThat(b.build(incident, null, end + 5 * 24 * 60 * TestIncidents.MINUTE, AlertLevel.GLANCE).whenPhrase.key)
            .isEqualTo(AlertContentBuilder.WHEN_DATE)
    }

    @Test
    fun theSimLabelNamesTheSimTheDeviceOrBoth() {
        val both = TestIncidents.incident(sims = setOf(TestIncidents.SIM_1, TestIncidents.SIM_2))
        val second = TestIncidents.incident(sims = setOf(TestIncidents.SIM_2))

        assertThat(AlertContentBuilder.simLabel(both).chip).isEqualTo(SimChip.BOTH_SIMS)
        val expected = SimLabel(TextRef(AlertContentBuilder.SIM_ONE, listOf("2")), SimChip.SIM_2)
        assertThat(AlertContentBuilder.simLabel(second)).isEqualTo(expected)
    }
}
