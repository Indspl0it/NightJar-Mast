package dev.nightjar.mast.alerts.content

import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.core.api.model.detection.GateId
import dev.nightjar.mast.core.api.model.detection.IncidentType
import dev.nightjar.mast.core.api.model.detection.Verdict
import dev.nightjar.mast.dal.api.plugin.SimSlot
import org.junit.Test
import org.w3c.dom.Element
import java.io.File
import javax.xml.parsers.DocumentBuilderFactory

/** Checks the rule cards against the default-language strings of the alert content. */
class IncidentRuleCardsTest {

    private val strings: Map<String, String> by lazy {
        val file = File("src/main/res/values/strings_alert_content.xml")
        val document = DocumentBuilderFactory.newInstance().newDocumentBuilder().parse(file)
        val nodes = document.getElementsByTagName("string")
        (0 until nodes.length).associate { index ->
            val element = nodes.item(index) as Element
            element.getAttribute("name") to element.textContent
        }
    }

    @Test
    fun everyIncidentTypeHasADefaultHarmlessLineAndADefaultAction() {
        for (type in IncidentType.entries) {
            val card = IncidentRuleCards.of(type)
            assertThat(strings).containsKey(card.defaultHarmless.key)
            assertThat(strings).containsKey(card.action.label.key)
            assertThat(card.action.featureId).isNotEmpty()
        }
    }

    @Test
    fun everyRuleCardKeyHasAText() {
        assertThat(strings.keys).containsAtLeastElementsIn(IncidentRuleCards.allKeys())
    }

    @Test
    fun titlesAndLinesFitTheTextBudget() {
        for (type in IncidentType.entries) {
            val card = IncidentRuleCards.of(type)
            val title = strings.getValue(card.title.key)
            assertThat(title.length).isAtMost(MAX_TITLE)
            for (line in listOf(card.summary, card.defaultHarmless, card.honestLimit, card.action.label)) {
                assertThat(strings.getValue(line.key).length).isAtMost(MAX_LINE)
            }
        }
    }

    @Test
    fun everyFixedKeyOfTheBuilderHasAText() {
        val keys = listOf(
            AlertContentBuilder.WHEN_JUST_NOW,
            AlertContentBuilder.WHEN_MINUTES,
            AlertContentBuilder.WHEN_TODAY,
            AlertContentBuilder.WHEN_YESTERDAY,
            AlertContentBuilder.WHEN_DATE,
            AlertContentBuilder.UNKNOWN_SIGNAL,
            AlertContentBuilder.SIM_ONE,
            AlertContentBuilder.SIM_BOTH,
            AlertContentBuilder.SIM_DEVICE,
            AlertContentBuilder.CELL,
        ) + TowerPhrase.entries.map { it.key } + EvidenceWeight.entries.map { it.key } +
            GateId.entries.map { "alert_gate_${it.id}" }

        assertThat(strings.keys).containsAtLeastElementsIn(keys)
    }

    @Test
    fun everyWorthALookOfACellTypeMarksTheCellUntrusted() {
        val cellTypes = IncidentType.entries - setOf(
            IncidentType.FORWARDING_CHANGED,
            IncidentType.MODEM_CRASHED,
            IncidentType.DEVICE_INTEGRITY,
            IncidentType.NETWORK_DOWNGRADED,
            IncidentType.SIM_COMMAND,
        )
        for (type in cellTypes) {
            assertThat(IncidentRuleCards.of(type).action.featureId).isEqualTo(IncidentRuleCards.MARK_UNTRUSTED_FEATURE)
            assertThat(strings.getValue(IncidentRuleCards.of(type).action.label.key)).isEqualTo("Mark untrusted")
        }
    }

    @Test
    fun aSimCommandHasNoCellToMarkAndOpensTheIncident() {
        val action = IncidentRuleCards.of(IncidentType.SIM_COMMAND).action
        assertThat(action.featureId).isEqualTo(IncidentRuleCards.REVIEW_FEATURE)
        assertThat(strings.getValue(action.label.key)).isEqualTo("See what happened")
    }

    @Test
    fun theLikelyAttackActionNamesTheSimOrTheWholePhone() {
        val one = IncidentRuleCards.primaryAction(IncidentType.FORCED_2G, Verdict.LIKELY_ATTACK, SimSlot(1))
        val device = IncidentRuleCards.primaryAction(IncidentType.FORCED_2G, Verdict.LIKELY_ATTACK, SimSlot.DEVICE)
        val none = IncidentRuleCards.primaryAction(IncidentType.FORCED_2G, Verdict.LIKELY_ATTACK, null)

        assertThat(one.label).isEqualTo(TextRef("alert_action_lockdown_sim", listOf("2")))
        assertThat(strings.getValue("alert_action_lockdown_sim")).isEqualTo("Lock down SIM %1\$s")
        assertThat(device.label).isEqualTo(TextRef("alert_action_lockdown"))
        assertThat(none).isEqualTo(device)
    }

    @Test
    fun everyPrimaryActionKeyHasAText() {
        assertThat(strings.keys).containsAtLeastElementsIn(IncidentRuleCards.allKeys())
    }

    @Test
    fun aSimIdentityInClearHasItsOwnCardWithNoCellAction() {
        val suci = listOf(IncidentRuleCards.SUCI_CLEAR_REASON)
        val card = IncidentRuleCards.of(IncidentType.SIM_ID_REQUESTED, suci)

        assertThat(card).isNotEqualTo(IncidentRuleCards.of(IncidentType.SIM_ID_REQUESTED))
        assertThat(strings.getValue(card.title.key)).isEqualTo("Identity sent in clear")
        assertThat(strings.getValue(card.title.key)).isNotEqualTo(strings.getValue("alert_sim_id_asked_title"))
        assertThat(card.action.featureId).isEqualTo(IncidentRuleCards.REVIEW_FEATURE)
        assertThat(card.action.featureId).isNotEqualTo(IncidentRuleCards.MARK_UNTRUSTED_FEATURE)
        assertThat(strings.getValue(card.action.label.key)).isEqualTo("Ask the carrier for a SIM that hides the identity")
        assertThat(strings.getValue(card.title.key).length).isAtMost(MAX_TITLE)
        for (line in listOf(card.summary, card.defaultHarmless, card.honestLimit, card.action.label)) {
            assertThat(strings.getValue(line.key).length).isAtMost(MAX_LINE)
        }
    }

    @Test
    fun theSimSettingActionIsTheAdviceForSuspiciousAndTheReviewForInfo() {
        val suci = listOf(IncidentRuleCards.SUCI_CLEAR_REASON)
        val worth = IncidentRuleCards.primaryAction(IncidentType.SIM_ID_REQUESTED, Verdict.WORTH_A_LOOK, SimSlot(0), suci)
        val info = IncidentRuleCards.primaryAction(IncidentType.SIM_ID_REQUESTED, Verdict.INFO, SimSlot(0), suci)

        assertThat(worth.featureId).isEqualTo(IncidentRuleCards.REVIEW_FEATURE)
        assertThat(worth.label.key).isEqualTo("alert_action_suci_clear")
        assertThat(info.label.key).isEqualTo("alert_action_review_incident")
    }

    @Test
    fun anIncidentWithAnotherReasonOrAnotherTypeKeepsTheCardOfItsType() {
        val suci = IncidentRuleCards.SUCI_CLEAR_REASON
        val mixed = listOf(suci, "identity_request_rate")

        assertThat(IncidentRuleCards.of(IncidentType.SIM_ID_REQUESTED, mixed))
            .isEqualTo(IncidentRuleCards.of(IncidentType.SIM_ID_REQUESTED))
        assertThat(IncidentRuleCards.of(IncidentType.SIM_ID_REQUESTED, emptyList()))
            .isEqualTo(IncidentRuleCards.of(IncidentType.SIM_ID_REQUESTED))
        assertThat(IncidentRuleCards.of(IncidentType.FORCED_2G, listOf(suci)))
            .isEqualTo(IncidentRuleCards.of(IncidentType.FORCED_2G))
        assertThat(
            IncidentRuleCards.primaryAction(IncidentType.SIM_ID_REQUESTED, Verdict.WORTH_A_LOOK, SimSlot(0), mixed).featureId,
        ).isEqualTo(IncidentRuleCards.MARK_UNTRUSTED_FEATURE)
        // The three-argument call is the card of the type.
        assertThat(
            IncidentRuleCards.primaryAction(IncidentType.SIM_ID_REQUESTED, Verdict.WORTH_A_LOOK, SimSlot(0)).featureId,
        ).isEqualTo(IncidentRuleCards.MARK_UNTRUSTED_FEATURE)
    }

    @Test
    fun theTextsUseTowerNotCell() {
        // The glossary word is "tower". Only the resource names and the fixed technical names keep "cell".
        for ((name, text) in strings) {
            val withoutFixedTerms = FIXED_CELL_TERMS.fold(text.lowercase()) { rest, term -> rest.replace(term, "") }
            assertThat(withoutFixedTerms).doesNotContain("cell")
            assertThat(text).doesNotContain("?")
            assertThat(name).isNotEmpty()
        }
    }

    private companion object {
        const val MAX_TITLE = 30
        const val MAX_LINE = 80

        /** Standard technical names that keep the word "cell" in user text. */
        val FIXED_CELL_TERMS = listOf("physical cell id", "cell id", "cell broadcast", "small cell", "cell info")
    }
}
