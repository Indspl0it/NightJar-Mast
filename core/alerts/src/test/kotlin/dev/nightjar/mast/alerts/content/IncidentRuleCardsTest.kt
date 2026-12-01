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
            IncidentType.INFO_ONLY,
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
    fun theTextsUseCellNotTower() {
        // The glossary word is "cell". Only the resource names keep the old word.
        for ((name, text) in strings) {
            assertThat(text.lowercase()).doesNotContain("tower")
            assertThat(text).doesNotContain("?")
            assertThat(name).isNotEmpty()
        }
    }

    private companion object {
        const val MAX_TITLE = 30
        const val MAX_LINE = 80
    }
}
